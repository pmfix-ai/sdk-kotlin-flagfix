package sn.pmfix.flagfix.kotlin

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlagFixClientTest {
    @Test
    fun flagsExposureIdentifyAndRetry() {
        assertEquals("http://localhost:18081", FlagFixClient.resolveIngestHost("http://localhost:18080/", null))
        assertFailsWith<IllegalArgumentException> { FlagFixClient(sdkKey = "", apiHost = "https://api.flagfix.test") }

        val fake = FakeTransport()
        val client = FlagFixClient(
            sdkKey = "ff_development_server-sdk.secret",
            apiHost = "https://api.flagfix.test",
            transport = fake,
        )
        client.start()
        assertTrue(client.hasFeature("new_checkout"))
        assertEquals(true, client.getValue("new_checkout"))
        assertEquals("blue", client.getValue("checkout_color"))
        assertEquals(0, client.diagnostics()["queueSize"])
        assertTrue(fake.calls.first().url.contains("/evaluate-all"))

        assertTrue(client.identify("user_123", mapOf("plan" to "pro")).queued)
        assertEquals("IDENTIFY_UNCHANGED", client.identify("user_123", mapOf("plan" to "pro")).reason)
        val viewed = client.getExperimentFlag("checkout_color")
        assertEquals("blue", viewed["variant"])
        assertTrue((viewed["exposure"] as TrackReceipt).queued)
        assertEquals("DUPLICATE_EXPOSURE", client.trackExperimentExposure("checkout_color").reason)
        assertEquals("NOT_IN_EXPERIMENT", client.trackExperimentExposure("new_checkout").reason)

        client.track("checkout_started", mapOf("productId" to "p1"))
        fake.ingestStatus = 500
        assertTrue(client.flush().remaining > 0)
        fake.ingestStatus = 202
        assertEquals(0, client.flush().remaining)

        client.track("checkout_started")
        fake.ingestStatus = 401
        client.flush()
        assertEquals(true, client.diagnostics()["exportSuspended"])
        fake.ingestStatus = 202
        client.flush()
        assertEquals(1, client.diagnostics()["queueSize"])
        client.resume()
        client.flush()
        assertEquals(0, client.diagnostics()["queueSize"])
    }

    @Test
    fun publicHostAndDefaultFlag() {
        val fake = FakeTransport()
        val client = FlagFixClient(
            sdkKey = "ff_development_client-sdk.secret",
            apiHost = "http://localhost:18080/",
            mode = "client",
            transport = fake,
            defaultFlags = mapOf("beta_banner" to false),
        )
        assertFalse(client.hasFeature("beta_banner"))
        client.start()
        assertTrue(fake.calls.first().url.endsWith("/evaluate-public"))
        assertFalse(client.hasFeature("beta_banner"))
        client.refreshFlags()
        assertEquals("\"v3-abc\"", fake.calls[1].headers["If-None-Match"])
        assertTrue(client.hasFeature("new_checkout"))
        client.track("checkout_started", mapOf("productId" to "p1"))
        client.flush()
        val ingest = fake.calls.last { it.url.endsWith("/events") }
        assertEquals("http://localhost:18081/api/v1/ingest/events", ingest.url)
        val event = JSONObject(ingest.raw).getJSONArray("events").getJSONObject(0)
        assertEquals("flagfix-kotlin", event.getJSONObject("sdk").getString("name"))
        assertTrue(event.getString("anonymousId").startsWith("\$device:"))
    }

    @Test
    fun offlineHoldsTheQueueUntilTheLinkReturns() {
        val fake = FakeTransport()
        val link = ManualConnectivity(online = false)
        val client = FlagFixClient(
            sdkKey = "sdk_test_secret",
            apiHost = "https://api.flagfix.test",
            transport = fake,
            connectivity = link,
        )
        client.start()
        assertTrue(client.track("checkout_started").queued)
        val held = client.flush()
        assertEquals(0, held.flushed)
        assertEquals(1, held.remaining)
        assertTrue(fake.calls.none { it.url.endsWith("/events") })
        link.online = true
        assertEquals(0, client.flush().remaining)
        assertTrue(fake.calls.any { it.url.endsWith("/events") })
    }

    @Test
    fun fileStorageRestoresIdentityAndPendingEvents() {
        val file = java.io.File.createTempFile("flagfix", ".json")
        file.delete()
        val fake = FakeTransport()
        fake.ingestStatus = 500
        val first = FlagFixClient(
            sdkKey = "sdk_test_secret",
            apiHost = "https://api.flagfix.test",
            transport = fake,
            storage = FileEventStorage(file),
        )
        first.start()
        assertTrue(first.identify("user_9", mapOf("plan" to "pro")).queued)
        assertTrue(first.track("checkout_started").queued)
        assertTrue(first.flush().remaining > 0)

        val secondFake = FakeTransport()
        val second = FlagFixClient(
            sdkKey = "sdk_test_secret",
            apiHost = "https://api.flagfix.test",
            transport = secondFake,
            storage = FileEventStorage(file),
        )
        second.start()
        assertEquals(2, second.diagnostics()["queueSize"])
        assertEquals(0, second.flush().remaining)
        val names = secondFake.calls.filter { it.url.endsWith("/events") }.flatMap { call ->
            val events = JSONObject(call.raw).getJSONArray("events")
            (0 until events.length()).map { events.getJSONObject(it).getString("name") }
        }
        assertTrue(names.contains("\$identify"))
        assertTrue(names.contains("checkout_started"))
    }
}

private class FakeTransport : Transport {
    data class Call(val url: String, val headers: Map<String, String>, val raw: String)
    val calls = mutableListOf<Call>()
    var ingestStatus = 202
    private var seenEtag = false
    private val flags = """
        {"flags":[
          {"key":"new_checkout","enabled":true,"value":null,"reason":"DEFAULT","configurationVersion":3},
          {"key":"checkout_color","enabled":true,"value":"blue","configurationVersion":3,
            "experiment":{"id":"exp-1","variant":"blue","inExperiment":true,"subjectType":"USER"}}
        ],"matchedSegments":[],"configurationVersion":3}
    """.trimIndent()

    override fun exchange(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResult {
        val raw = body?.toString(Charsets.UTF_8).orEmpty()
        calls += Call(url, headers, raw)
        if (url.endsWith("/events")) {
            val ids = JSONObject(raw).getJSONArray("events")
            val accepted = (0 until ids.length()).joinToString(",") { "\"${ids.getJSONObject(it).getString("eventId")}\"" }
            val payload = if (ingestStatus == 202) {
                """{"acceptedIds":[$accepted],"duplicateIds":[],"rejected":[]}"""
            } else {
                """{"acceptedIds":[],"duplicateIds":[],"rejected":[]}"""
            }
            return HttpResult(ingestStatus, emptyMap(), payload.toByteArray())
        }
        if (seenEtag && headers.containsKey("If-None-Match")) {
            return HttpResult(304, mapOf("etag" to headers.getValue("If-None-Match")), ByteArray(0))
        }
        seenEtag = true
        return HttpResult(200, mapOf("etag" to "\"v3-abc\""), flags.toByteArray())
    }
}
