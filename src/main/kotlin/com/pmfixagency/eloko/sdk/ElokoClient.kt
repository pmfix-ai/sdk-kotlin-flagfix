package com.pmfixagency.eloko.kotlin

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

interface Transport {
    fun exchange(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResult
}

data class HttpResult(val status: Int, val headers: Map<String, String>, val body: ByteArray)

class UrlTransport(private val timeoutMs: Int = 10_000) : Transport {
    override fun exchange(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResult {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body) }
            }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val responseHeaders = connection.headerFields
            .filterKeys { it != null }
            .mapKeys { it.key.lowercase() }
            .mapValues { it.value.firstOrNull().orEmpty() }
        return HttpResult(status, responseHeaders, bytes)
    }
}

data class Flag(
    val key: String,
    val enabled: Boolean,
    val value: Any?,
    val reason: String?,
    val variant: String?,
    val configurationVersion: Long,
    val experiment: Experiment?,
)

data class Experiment(val id: String?, val variant: String?, val inExperiment: Boolean, val subjectType: String?)

data class TrackReceipt(val eventId: String, val queued: Boolean, val reason: String?)

data class FlushResult(val flushed: Int, val remaining: Int)

/**
 * Client Kotlin pour la JVM et Android (`HttpURLConnection`, pas `java.net.http`).
 * `storage` persiste la file et l'identité. `connectivity` bloque l'envoi hors ligne.
 */
class ElokoClient(
    private val sdkKey: String,
    apiHost: String,
    private val mode: String = "server",
    ingestHost: String? = null,
    transport: Transport? = null,
    private val maxEvents: Int = 20,
    defaultFlags: Map<String, Any?> = emptyMap(),
    private val storage: EventStorage = MemoryEventStorage(),
    private val connectivity: Connectivity = AlwaysOnline(),
) {
    private val apiHost = apiHost.trimEnd('/')
    private val ingest = resolveIngestHost(apiHost, ingestHost)
    private val transport = transport ?: UrlTransport()
    private val defaults = defaultFlags.toMap()
    private val lock = ReentrantLock()

    private var anonymousId = "\$device:${UUID.randomUUID()}"
    private var userId: String? = null
    private val traits = linkedMapOf<String, Any?>()
    private val flags = linkedMapOf<String, Flag>()
    private val queue = mutableListOf<JSONObject>()
    private val exposureSeen = mutableSetOf<String>()
    private var version = 0L
    private var etag: String? = null
    private var sequence = 0L
    private val sourceId = "src_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private var started = false
    private var shuttingDown = false
    private var suspended = false
    private var online = true
    private var stopObserving: (() -> Unit)? = null
    private var generation = 0L
    private var accepted = 0
    private var lastError: String? = null
    private val trackListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    init {
        require(sdkKey.isNotBlank()) { "sdkKey is required" }
        require(apiHost.isNotBlank()) { "apiHost is required" }
        require(mode == "server" || mode == "client") { "mode must be server or client" }
        online = connectivity.isOnline()
        applyDefaults()
    }

    fun start() {
        check(!shuttingDown) { "SHUTTING_DOWN" }
        if (started) return
        storage.load()?.let { stored ->
            if (stored.anonymousId.isNotBlank()) {
                anonymousId = stored.anonymousId
                userId = stored.userId
                traits.clear()
                traits.putAll(stored.traits)
                queue.clear()
                queue.addAll(stored.events)
            }
        }
        stopObserving = connectivity.observe { value -> setOnline(value) }
        refreshFlags()
        started = true
    }

    fun setOnline(value: Boolean) {
        val was = online
        online = value
        if (value && !was) flush()
    }

    fun shutdown(): FlushResult {
        shuttingDown = true
        stopObserving?.invoke()
        val result = flush()
        started = false
        return result
    }

    fun identify(userId: String, traits: Map<String, Any?> = emptyMap()): TrackReceipt {
        val next = LinkedHashMap(this.traits).apply { putAll(traits) }
        if (this.userId == userId && JSONObject(this.traits).similar(JSONObject(next))) {
            return TrackReceipt("", false, "IDENTIFY_UNCHANGED")
        }
        this.userId = userId
        this.traits.clear()
        this.traits.putAll(next)
        exposureSeen.clear()
        applyDefaults()
        generation++
        refreshFlags()
        return capture("identify", "\$identify", traits, null)
    }

    fun track(name: String, properties: Map<String, Any?> = emptyMap()): TrackReceipt {
        val receipt = capture("track", name, properties, null)
        if (receipt.queued) trackListeners.toList().forEach { listener -> runCatching { listener(name) } }
        return receipt
    }

    /** Clé de ciblage courante : l'utilisateur identifié, sinon l'appareil anonyme. */
    val targetingKey: String get() = userId ?: anonymousId

    /** Traits courants (copie), envoyés au ciblage des questionnaires. */
    fun currentTraits(): Map<String, Any?> = traits.toMap()

    /** Appelé après chaque `track` accepté (utilisé par [ElokoSurveys]). Retourne le désabonnement. */
    fun addTrackListener(listener: (String) -> Unit): () -> Unit {
        trackListeners += listener
        return { trackListeners -= listener }
    }

    /** POST JSON vers l'API runtime avec la clé SDK (questionnaires in-app). */
    fun runtimePost(path: String, body: JSONObject): HttpResult = transport.exchange(
        "POST",
        apiHost + path,
        linkedMapOf(HEADER to sdkKey, "Content-Type" to "application/json"),
        body.toString().toByteArray(),
    )

    fun trackExperimentExposure(key: String, details: Map<String, Any?> = emptyMap()): TrackReceipt {
        val experiment = flags[key]?.experiment
        if (experiment == null || !experiment.inExperiment || experiment.id.isNullOrBlank()) {
            return TrackReceipt("", false, "NOT_IN_EXPERIMENT")
        }
        return emitExposure(key, details, true)
    }

    fun getExperimentFlag(key: String): Map<String, Any?> {
        val flag = flags[key]
        val experiment = flag?.experiment
        val exposure = if (experiment?.inExperiment == true && !experiment.id.isNullOrBlank()) {
            emitExposure(key, emptyMap(), true)
        } else {
            TrackReceipt("", false, "NOT_IN_EXPERIMENT")
        }
        val variant = flag?.variant?.takeIf { it.isNotBlank() } ?: experiment?.variant
        return mapOf(
            "value" to (if (flag == null) null else if (flag.value != null) flag.value else flag.enabled),
            "enabled" to (flag?.enabled ?: false),
            "variant" to variant,
            "exposure" to exposure,
        )
    }

    fun hasFeature(key: String, fallback: Boolean? = null): Boolean {
        flags[key]?.let { return it.enabled }
        if (fallback != null) return fallback
        if (!defaults.containsKey(key)) return false
        val value = defaults[key]
        return if (value is Boolean) value else value != null
    }

    fun getValue(key: String): Any? {
        val flag = flags[key] ?: return defaults[key]
        return flag.value ?: flag.enabled
    }

    fun refreshFlags() {
        val seen = generation
        val context = linkedMapOf<String, Any?>("anonymousId" to anonymousId)
        if (userId != null) context["userId"] = userId
        context.putAll(traits)
        val path = if (mode == "server") "/api/v1/runtime/evaluate-all" else "/api/v1/runtime/evaluate-public"
        val headers = linkedMapOf(HEADER to sdkKey, "Content-Type" to "application/json")
        etag?.let { headers["If-None-Match"] = it }
        val response = try {
            transport.exchange(
                "POST",
                apiHost + path,
                headers,
                JSONObject(mapOf("targetingKey" to (userId ?: anonymousId), "context" to context)).toString().toByteArray(),
            )
        } catch (error: Exception) {
            lastError = error.message
            return
        }
        if (response.status == 304) {
            if (seen == generation) lastError = null
            return
        }
        if (response.status !in 200..299) {
            lastError = "Flags HTTP ${response.status}"
            return
        }
        if (seen != generation) return
        val root = JSONObject(response.body.toString(Charsets.UTF_8))
        val next = linkedMapOf<String, Flag>()
        val list = root.optJSONArray("flags") ?: JSONArray()
        for (index in 0 until list.length()) {
            val flag = parseFlag(list.getJSONObject(index))
            next[flag.key] = flag
        }
        defaultFlags().forEach { (key, flag) -> next.putIfAbsent(key, flag) }
        flags.clear()
        flags.putAll(next)
        if (root.has("configurationVersion")) version = root.getLong("configurationVersion")
        header(response.headers, "etag")?.let { etag = it }
        lastError = null
    }

    fun flush(): FlushResult {
        if (!online) {
            persist()
            return FlushResult(0, queue.size)
        }
        lock.lock()
        try {
            var flushed = 0
            while (true) {
                if (suspended || queue.isEmpty()) return FlushResult(flushed, queue.size)
                val batch = takeBatch()
                val response = try {
                    transport.exchange(
                        "POST",
                        "$ingest/api/v1/ingest/events",
                        mapOf(HEADER to sdkKey, "Content-Type" to "application/json"),
                        JSONObject().put("events", JSONArray(batch)).toString().toByteArray(),
                    )
                } catch (error: Exception) {
                    queue.addAll(0, batch)
                    lastError = error.message
                    return FlushResult(flushed, queue.size)
                }
                if (response.status == 401 || response.status == 403) {
                    queue.addAll(0, batch)
                    suspended = true
                    lastError = "Ingest HTTP ${response.status}"
                    return FlushResult(flushed, queue.size)
                }
                if (response.status == 202 || response.status in 200..299) {
                    val body = if (response.body.isEmpty()) JSONObject() else JSONObject(response.body.toString(Charsets.UTF_8))
                    val kept = reconcile(batch, body)
                    accepted += body.optJSONArray("acceptedIds")?.length() ?: 0
                    queue.addAll(0, kept)
                    flushed += batch.size - kept.size
                    lastError = null
                    if (kept.isNotEmpty()) return FlushResult(flushed, queue.size)
                    continue
                }
                queue.addAll(0, batch)
                lastError = "Ingest HTTP ${response.status}"
                return FlushResult(flushed, queue.size)
            }
        } finally {
            persist()
            lock.unlock()
        }
    }

    fun resume() {
        suspended = false
    }

    fun diagnostics(): Map<String, Any?> = mapOf(
        "started" to started,
        "queueSize" to queue.size,
        "accepted" to accepted,
        "exportSuspended" to suspended,
        "lastError" to lastError,
        "configurationVersion" to version,
    )

    private fun capture(kind: String, name: String, properties: Map<String, Any?>, eventId: String?): TrackReceipt {
        val id = eventId ?: "evt_" + UUID.randomUUID().toString().replace("-", "")
        if (name.isBlank()) return TrackReceipt(id, false, "INVALID_EVENT")
        if (shuttingDown) return TrackReceipt(id, false, "SHUTTING_DOWN")
        if (!started) return TrackReceipt(id, false, "NOT_STARTED")
        sequence++
        val event = JSONObject()
            .put("schemaVersion", 1)
            .put("eventId", id)
            .put("kind", kind)
            .put("name", name)
            .put("occurredAt", Instant.now().toString())
            .put("anonymousId", anonymousId)
            .put("properties", JSONObject(properties))
            .put("context", JSONObject(mapOf("library" to mapOf("name" to SDK_NAME, "version" to SDK_VERSION))))
            .put("sdk", JSONObject(mapOf("name" to SDK_NAME, "version" to SDK_VERSION)))
            .put("sourceInstanceId", sourceId)
            .put("sequence", sequence)
        if (userId != null) event.put("userId", userId)
        queue += event
        persist()
        return TrackReceipt(id, true, null)
    }

    private fun persist() {
        storage.save(PersistedSession(anonymousId, userId, traits.toMap(), queue.toList()))
    }

    private fun emitExposure(key: String, details: Map<String, Any?>, requireExperiment: Boolean): TrackReceipt {
        val flag = flags[key]
        val experiment = flag?.experiment
        if (requireExperiment && (experiment == null || !experiment.inExperiment || experiment.id.isNullOrBlank())) {
            return TrackReceipt("", false, "NOT_IN_EXPERIMENT")
        }
        val identity = userId ?: anonymousId
        val experimentId = experiment?.id.orEmpty()
        val dedupe = if (experimentId.isEmpty()) "$identity:$key" else "$identity:exp:$experimentId"
        if (!exposureSeen.add(dedupe)) return TrackReceipt("", false, "DUPLICATE_EXPOSURE")
        val variant = experiment?.variant?.takeIf { it.isNotBlank() }
            ?: flag?.variant?.takeIf { it.isNotBlank() }
            ?: if (flag?.enabled == true) "on" else "off"
        val properties = linkedMapOf<String, Any?>(
            "featureKey" to key,
            "variant" to variant,
            "configurationVersion" to (if (version != 0L) version else flag?.configurationVersion ?: 0L),
        )
        properties.putAll(details)
        if (experimentId.isNotEmpty()) {
            val subjectType = experiment?.subjectType?.takeIf { it.isNotBlank() } ?: "USER"
            properties["experimentId"] = experimentId
            properties["subjectType"] = subjectType
            properties["subjectKey"] = subjectKey(subjectType, traits, userId, anonymousId)
        }
        val receipt = capture("exposure", "\$exposure", properties, UUID.randomUUID().toString())
        if (!receipt.queued) exposureSeen.remove(dedupe)
        return receipt
    }

    private fun takeBatch(): List<JSONObject> {
        val batch = queue.take(maxEvents)
        repeat(batch.size) { queue.removeAt(0) }
        return batch
    }

    private fun applyDefaults() {
        flags.clear()
        flags.putAll(defaultFlags())
        etag = null
    }

    private fun defaultFlags(): Map<String, Flag> = defaults.mapValues { (key, value) ->
        if (value is Boolean) Flag(key, value, null, null, null, 0, null)
        else Flag(key, true, value, null, null, 0, null)
    }

    companion object {
        const val SDK_NAME = "eloko-kotlin"
        const val SDK_VERSION = "0.1.0"
        private const val HEADER = "X-Eloko-Sdk-Key"

        fun server(serverKey: String, apiHost: String) = ElokoClient(serverKey, apiHost, mode = "server")
        fun client(clientKey: String, apiHost: String) = ElokoClient(clientKey, apiHost, mode = "client")

        fun resolveIngestHost(apiHost: String, ingestHost: String?): String {
            if (!ingestHost.isNullOrBlank()) return ingestHost.trimEnd('/')
            val uri = URI.create(apiHost.trimEnd('/'))
            if (uri.port == 18080) return "${uri.scheme}://${uri.host}:18081"
            return apiHost.trimEnd('/')
        }

        private fun parseFlag(raw: JSONObject): Flag {
            val experimentNode = raw.optJSONObject("experiment")
            val experiment = experimentNode?.let {
                Experiment(
                    it.optString("id", "").ifBlank { null },
                    it.optString("variant", "").ifBlank { null },
                    it.optBoolean("inExperiment", false),
                    it.optString("subjectType", "").ifBlank { null },
                )
            }
            val value = if (!raw.has("value") || raw.isNull("value")) null else raw.get("value")
            return Flag(
                raw.optString("key"),
                raw.optBoolean("enabled", false),
                value,
                raw.optString("reason", "").ifBlank { null },
                raw.optString("variant", "").ifBlank { null },
                raw.optLong("configurationVersion"),
                experiment,
            )
        }

        private fun reconcile(batch: List<JSONObject>, body: JSONObject): List<JSONObject> {
            val confirmed = mutableSetOf<String>()
            body.optJSONArray("acceptedIds")?.let { array ->
                for (index in 0 until array.length()) confirmed += array.getString(index)
            }
            body.optJSONArray("duplicateIds")?.let { array ->
                for (index in 0 until array.length()) confirmed += array.getString(index)
            }
            body.optJSONArray("rejected")?.let { array ->
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    if (!item.optBoolean("retryable", false)) confirmed += item.optString("eventId")
                }
            }
            return batch.filter { it.optString("eventId") !in confirmed }
        }

        private fun subjectKey(subjectType: String, traits: Map<String, Any?>, userId: String?, anonymousId: String): String {
            fun pick(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
                (traits[key] as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            }
            val picked = when (subjectType.uppercase()) {
                "ACCOUNT" -> pick("accountId", "account_id")
                "ORGANIZATION" -> pick("organizationId", "organization_id", "orgId")
                "DEVICE" -> pick("deviceId", "device_id") ?: anonymousId.removePrefix("\$device:")
                else -> pick("userId", "user_id", "anonymousId", "anonymous_id")
            }
            return picked ?: userId ?: anonymousId
        }

        private fun header(headers: Map<String, String>, name: String) =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }
}
