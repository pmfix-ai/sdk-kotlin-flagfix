package com.pmfixagency.eloko.kotlin

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ElokoSurveysTest {
    private val surveysJson = """
        {"surveys":[
          {"distributionId":"d-event","campaignId":"c-1","surveyVersion":2,"title":"Votre avis",
           "consentRequired":true,"consentPolicyVersion":"v1",
           "questions":[
             {"id":"q-nps","type":"NPS_0_10","label":"Recommanderiez-vous ?","required":true,"scale":{"min":0,"max":10}},
             {"id":"q-why","type":"LONG_TEXT","label":"Pourquoi ?","required":false}
           ],
           "trigger":{"event":"checkout_done","pages":["Checkout*"],"delaySeconds":0},"position":"BOTTOM_SHEET"},
          {"distributionId":"d-screen","campaignId":"c-2","surveyVersion":1,"title":"Profil",
           "consentRequired":false,"questions":[{"id":"q-yes","type":"YES_NO","label":"Utile ?","required":true,
             "choices":[{"id":"yes","label":"Oui"},{"id":"no","label":"Non"}]}],
           "trigger":{"event":null,"pages":["Profile"],"delaySeconds":5},"position":"CENTER"}
        ]}
    """.trimIndent()

    @Test
    fun pageMatching() {
        assertTrue(ElokoSurveys.pageMatches(emptyList(), null))
        assertTrue(ElokoSurveys.pageMatches(listOf("Checkout*"), "checkoutSuccess"))
        assertFalse(ElokoSurveys.pageMatches(listOf("Checkout"), "CheckoutSuccess"))
        assertFalse(ElokoSurveys.pageMatches(listOf("/app/*"), null))
        assertTrue(ElokoSurveys.pageMatches(listOf("/a.b/*"), "/a.b/c"))
        assertFalse(ElokoSurveys.pageMatches(listOf("/a.b/*"), "/axb/c"))
    }

    @Test
    fun eventTriggerSubmitsWithConsentAndContext() {
        val fake = SurveyFakeTransport(surveysJson)
        val client = ElokoClient("sdk_client", "https://api.eloko.test", mode = "client", transport = fake)
        client.start()
        val surveys = ElokoSurveys(client, platform = "ANDROID", locale = "fr", scheduler = ManualScheduler())
        surveys.start()
        val prompts = mutableListOf<SurveyPrompt>()
        surveys.onSurvey { prompts += it }

        assertEquals(2, surveys.refresh().size)
        val eligible = JSONObject(fake.calls.first { it.url.endsWith("/eligible") }.raw)
        assertEquals("ANDROID", eligible.getString("platform"))
        assertEquals(client.targetingKey, eligible.getString("targetingKey"))
        assertTrue(fake.calls.first { it.url.endsWith("/eligible") }.headers.containsKey("X-Eloko-Sdk-Key"))

        client.track("checkout_done")
        assertTrue(prompts.isEmpty(), "wrong screen: nothing shown")
        surveys.setScreen("CheckoutSuccess")
        client.track("checkout_done")
        assertEquals(1, prompts.size)
        val prompt = prompts.single()
        assertEquals("d-event", prompt.survey.distributionId)

        prompt.shown()
        prompt.shown()
        assertEquals(1, fake.calls.count { it.url.endsWith("/d-event/impressions") })

        assertFailsWith<SurveyException> { prompt.submit(listOf(SurveyAnswer("q-why", "rien"))) }
        val receipt = prompt.submit(listOf(SurveyAnswer("q-nps", 9), SurveyAnswer("q-why", "  ")), consentAccepted = true)
        assertEquals("r-1", receipt.receiptId)
        val submitted = JSONObject(fake.calls.last { it.url.endsWith("/d-event/responses") }.raw)
        assertEquals(2, submitted.getInt("surveyVersion"))
        assertEquals(1, submitted.getJSONArray("answers").length(), "blank answers are dropped")
        assertTrue(submitted.getJSONObject("consent").getBoolean("accepted"))
        assertEquals("CheckoutSuccess", submitted.getJSONObject("context").getString("screen"))

        client.track("checkout_done")
        assertEquals(1, prompts.size, "once per session")
        assertEquals(listOf("d-screen"), surveys.getSurveys().map { it.distributionId })
    }

    @Test
    fun screenTriggerWaitsForDelayAndDismissIsReported() {
        val fake = SurveyFakeTransport(surveysJson)
        val client = ElokoClient("sdk_client", "https://api.eloko.test", mode = "client", transport = fake)
        client.start()
        val scheduler = ManualScheduler()
        val surveys = ElokoSurveys(client, scheduler = scheduler)
        val prompts = mutableListOf<SurveyPrompt>()
        surveys.onSurvey { prompts += it }
        surveys.refresh()

        surveys.setScreen("Profile")
        assertTrue(prompts.isEmpty())
        assertEquals(5_000L, scheduler.lastDelay)
        scheduler.runAll()
        assertEquals("d-screen", prompts.single().survey.distributionId)

        prompts.single().dismiss()
        val impression = JSONObject(fake.calls.last { it.url.endsWith("/d-screen/impressions") }.raw)
        assertEquals("DISMISSED", impression.getString("kind"))
        assertNull(surveys.getSurveys().firstOrNull { it.distributionId == "d-screen" })
    }

    @Test
    fun leavingTheScreenDuringDelayCancelsDisplay() {
        val fake = SurveyFakeTransport(surveysJson)
        val client = ElokoClient("sdk_client", "https://api.eloko.test", mode = "client", transport = fake)
        client.start()
        val scheduler = ManualScheduler()
        val surveys = ElokoSurveys(client, scheduler = scheduler)
        val prompts = mutableListOf<SurveyPrompt>()
        surveys.onSurvey { prompts += it }
        surveys.refresh()
        surveys.setScreen("Profile")
        surveys.setScreen("Home")
        scheduler.runAll()
        assertTrue(prompts.isEmpty())
        assertTrue(surveys.show("c-2"))
        assertEquals(1, prompts.size)
    }
}

private class ManualScheduler : SurveyScheduler {
    private val tasks = mutableListOf<() -> Unit>()
    var lastDelay = -1L
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        lastDelay = delayMs
        tasks += task
        return { tasks -= task }
    }

    fun runAll() {
        val snapshot = tasks.toList()
        tasks.clear()
        snapshot.forEach { it() }
    }
}

private class SurveyFakeTransport(private val surveys: String) : Transport {
    data class Call(val url: String, val headers: Map<String, String>, val raw: String)
    val calls = mutableListOf<Call>()

    override fun exchange(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResult {
        val raw = body?.toString(Charsets.UTF_8).orEmpty()
        calls += Call(url, headers, raw)
        return when {
            url.endsWith("/surveys/eligible") -> HttpResult(200, emptyMap(), surveys.toByteArray())
            url.endsWith("/impressions") -> HttpResult(202, emptyMap(), ByteArray(0))
            url.endsWith("/responses") ->
                HttpResult(202, emptyMap(), """{"receiptId":"r-1","submittedAt":"2026-12-30T10:00:00Z"}""".toByteArray())
            url.endsWith("/events") -> HttpResult(202, emptyMap(), """{"acceptedIds":[],"duplicateIds":[],"rejected":[]}""".toByteArray())
            else -> HttpResult(200, emptyMap(), """{"flags":[],"configurationVersion":1}""".toByteArray())
        }
    }
}
