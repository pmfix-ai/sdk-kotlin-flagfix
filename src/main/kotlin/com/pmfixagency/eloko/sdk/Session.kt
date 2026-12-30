package com.pmfixagency.eloko.kotlin

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class PersistedSession(
    val anonymousId: String,
    val userId: String?,
    val traits: Map<String, Any?>,
    val events: List<JSONObject>,
)

/** File et identité. Même rôle que `StorageAdapter` du SDK TypeScript. */
interface EventStorage {
    fun load(): PersistedSession?
    fun save(session: PersistedSession)
}

interface Connectivity {
    fun isOnline(): Boolean
    fun observe(listener: (Boolean) -> Unit): () -> Unit
}

class MemoryEventStorage : EventStorage {
    private var session: PersistedSession? = null
    override fun load(): PersistedSession? = session
    override fun save(session: PersistedSession) {
        this.session = session
    }
}

class FileEventStorage(private val file: File) : EventStorage {
    override fun load(): PersistedSession? {
        if (!file.exists()) return null
        val root = JSONObject(file.readText())
        val traitsJson = root.optJSONObject("traits") ?: JSONObject()
        val traits = traitsJson.keys().asSequence().associateWith { traitsJson.get(it) }
        val eventsJson = root.optJSONArray("events") ?: JSONArray()
        val events = (0 until eventsJson.length()).map { eventsJson.getJSONObject(it) }
        return PersistedSession(
            anonymousId = root.optString("anonymousId"),
            userId = root.optString("userId").ifBlank { null },
            traits = traits,
            events = events,
        )
    }

    override fun save(session: PersistedSession) {
        file.parentFile?.mkdirs()
        val root = JSONObject()
            .put("anonymousId", session.anonymousId)
            .put("traits", JSONObject(session.traits))
            .put("events", JSONArray(session.events))
        if (session.userId != null) root.put("userId", session.userId)
        file.writeText(root.toString())
    }
}

class AlwaysOnline : Connectivity {
    override fun isOnline() = true
    override fun observe(listener: (Boolean) -> Unit): () -> Unit {
        listener(true)
        return {}
    }
}

class ManualConnectivity(online: Boolean = true) : Connectivity {
    private val listeners = mutableListOf<(Boolean) -> Unit>()
    var online: Boolean = online
        set(value) {
            field = value
            listeners.toList().forEach { it(value) }
        }

    override fun isOnline() = online

    override fun observe(listener: (Boolean) -> Unit): () -> Unit {
        listeners += listener
        listener(online)
        return { listeners.remove(listener) }
    }
}
