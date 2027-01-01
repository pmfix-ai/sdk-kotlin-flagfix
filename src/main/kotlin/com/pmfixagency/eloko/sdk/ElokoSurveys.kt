package com.pmfixagency.eloko.kotlin

import org.json.JSONArray
import org.json.JSONObject
import java.util.Timer
import java.util.TimerTask
import java.util.UUID

/*
 * Questionnaires in-app Eloko, contrat `/api/v1/runtime/surveys` (le même pour tous les SDK).
 * Le serveur décide du ciblage et de la pression (segments, échantillon, plafond, délai de grâce) ;
 * le SDK choisit seulement le moment : écran, événement `track`, délai.
 */

data class SurveyChoice(val id: String, val label: String)

data class SurveyScale(val min: Int, val max: Int, val minLabel: String?, val maxLabel: String?)

data class SurveyQuestion(
    val id: String,
    val type: String,
    val label: String,
    val required: Boolean,
    val choices: List<SurveyChoice>,
    val scale: SurveyScale?,
)

data class SurveyTrigger(val event: String?, val pages: List<String>, val delaySeconds: Int)

data class InAppSurvey(
    val distributionId: String,
    val campaignId: String,
    val surveyVersion: Int,
    val title: String,
    val description: String?,
    val consentRequired: Boolean,
    val consentPolicyVersion: String?,
    val questions: List<SurveyQuestion>,
    val trigger: SurveyTrigger,
    val position: String,
)

/** Valeur : String, Number, Boolean ou List<String> (choix multiples). */
data class SurveyAnswer(val questionId: String, val value: Any)

data class SurveyReceipt(val receiptId: String, val submittedAt: String)

/** Questionnaire à afficher, remis au rendu (dialogue Eloko ou interface de l'application). */
interface SurveyPrompt {
    val survey: InAppSurvey

    /** À appeler quand le questionnaire est réellement visible (compte un affichage). */
    fun shown()

    /** Bloquant (réseau) : ne pas appeler sur le thread UI. */
    fun submit(answers: List<SurveyAnswer>, consentAccepted: Boolean = false): SurveyReceipt

    fun dismiss()
}

/** Planification des délais d'affichage. Remplaçable en test. */
fun interface SurveyScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

class TimerSurveyScheduler : SurveyScheduler {
    private val timer = Timer("eloko-surveys", true)
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        val timerTask = object : TimerTask() {
            override fun run() = task()
        }
        timer.schedule(timerTask, delayMs)
        return { timerTask.cancel() }
    }
}

class SurveyException(message: String) : RuntimeException(message)

/**
 * Moteur headless. `refresh` et `submit` font des appels réseau bloquants.
 * Les écouteurs `onSurvey` sont appelés sur le thread qui a déclenché (refresh, setScreen, track
 * ou minuterie) : le rendu doit repasser sur son thread UI.
 */
class ElokoSurveys(
    private val client: ElokoClient,
    private val platform: String = "ANDROID",
    private val locale: String? = null,
    private val scheduler: SurveyScheduler = TimerSurveyScheduler(),
    private val onError: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var surveys: List<InAppSurvey> = emptyList()
    private var screen: String? = null
    private var active: SurveyPrompt? = null
    private var pending: (() -> Unit)? = null
    private val presented = mutableSetOf<String>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(SurveyPrompt) -> Unit>()
    private var stopTracking: (() -> Unit)? = null

    /** Écoute les `track` du client. À appeler une fois, après `client.start()`. */
    fun start() {
        if (stopTracking == null) stopTracking = client.addTrackListener { name -> onEvent(name) }
    }

    fun stop() {
        stopTracking?.invoke()
        stopTracking = null
        synchronized(lock) {
            pending?.invoke()
            pending = null
        }
    }

    /** Recharge les questionnaires éligibles. Bloquant. */
    fun refresh(): List<InAppSurvey> {
        val body = JSONObject()
            .put("targetingKey", client.targetingKey)
            .put("traits", JSONObject(client.currentTraits()))
            .put("platform", platform)
        if (locale != null) body.put("locale", locale)
        try {
            val response = client.runtimePost("/api/v1/runtime/surveys/eligible", body)
            if (response.status !in 200..299) throw SurveyException("Surveys HTTP ${response.status}")
            val root = JSONObject(response.body.toString(Charsets.UTF_8))
            val next = parseSurveys(root.optJSONArray("surveys") ?: JSONArray())
            synchronized(lock) { surveys = next }
        } catch (error: Exception) {
            onError(error)
        }
        evaluate(null)
        return getSurveys()
    }

    fun getSurveys(): List<InAppSurvey> = synchronized(lock) { surveys.toList() }

    /** Écran courant (nom de route, d'activité ou de fragment), comparé aux motifs `pages`. */
    fun setScreen(name: String?) {
        synchronized(lock) {
            if (name == screen) return
            screen = name
        }
        evaluate(null)
    }

    fun onEvent(name: String) = evaluate(name)

    fun onSurvey(listener: (SurveyPrompt) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** Affiche tout de suite un questionnaire éligible (id de campagne ou de diffusion). */
    fun show(id: String): Boolean {
        val survey = synchronized(lock) {
            if (active != null) return false
            surveys.firstOrNull { it.campaignId == id || it.distributionId == id }
        } ?: return false
        present(survey)
        return true
    }

    private fun evaluate(event: String?) {
        val survey: InAppSurvey
        val currentScreen: String?
        synchronized(lock) {
            if (active != null || pending != null) return
            currentScreen = screen
            survey = surveys.firstOrNull {
                it.distributionId !in presented && shouldTrigger(it, event, currentScreen)
            } ?: return
        }
        val delayMs = survey.trigger.delaySeconds.coerceAtLeast(0) * 1000L
        if (delayMs == 0L) {
            present(survey)
            return
        }
        synchronized(lock) {
            pending = scheduler.schedule(delayMs) {
                val moved = synchronized(lock) {
                    pending = null
                    screen != currentScreen && survey.trigger.pages.isNotEmpty()
                }
                if (moved) evaluate(null) else present(survey)
            }
        }
    }

    private fun present(survey: InAppSurvey) {
        val prompt = synchronized(lock) {
            if (survey.distributionId in presented || active != null) return
            if (listeners.isEmpty()) return
            presented += survey.distributionId
            Prompt(survey).also { active = it }
        }
        listeners.forEach { listener ->
            try {
                listener(prompt)
            } catch (error: Exception) {
                onError(error)
            }
        }
    }

    private inner class Prompt(override val survey: InAppSurvey) : SurveyPrompt {
        private val submissionId = UUID.randomUUID().toString()
        private var shownSent = false
        private var closed = false

        private fun finish() {
            synchronized(lock) {
                closed = true
                if (active === this) active = null
                surveys = surveys.filter { it.distributionId != survey.distributionId }
            }
        }

        override fun shown() {
            synchronized(lock) {
                if (shownSent || closed) return
                shownSent = true
            }
            impression("SHOWN")
        }

        override fun dismiss() {
            synchronized(lock) { if (closed) return }
            finish()
            impression("DISMISSED")
        }

        override fun submit(answers: List<SurveyAnswer>, consentAccepted: Boolean): SurveyReceipt {
            val missing = missingRequired(survey, answers)
            if (missing.isNotEmpty()) throw SurveyException("Required answers missing: $missing")
            val body = JSONObject()
                .put("targetingKey", client.targetingKey)
                .put("surveyVersion", survey.surveyVersion)
                .put("answers", JSONArray(answers.filterNot { isEmptyAnswer(it.value) }.map { answer ->
                    JSONObject().put("questionId", answer.questionId).put("value", jsonValue(answer.value))
                }))
                .put("clientSubmissionId", submissionId)
                .put("context", JSONObject()
                    .put("platform", platform)
                    .putOpt("screen", synchronized(lock) { screen })
                    .putOpt("locale", locale)
                    .put("sdk", "${ElokoClient.SDK_NAME}/${ElokoClient.SDK_VERSION}"))
            if (survey.consentRequired) {
                body.put("consent", JSONObject()
                    .put("accepted", consentAccepted)
                    .putOpt("policyVersion", survey.consentPolicyVersion))
            }
            val response = client.runtimePost(path("responses"), body)
            if (response.status !in 200..299) {
                throw SurveyException("Survey submit HTTP ${response.status}: ${response.body.toString(Charsets.UTF_8)}")
            }
            val root = JSONObject(response.body.toString(Charsets.UTF_8))
            finish()
            return SurveyReceipt(root.optString("receiptId"), root.optString("submittedAt"))
        }

        private fun impression(kind: String) {
            try {
                val body = JSONObject().put("targetingKey", client.targetingKey).put("kind", kind)
                val response = client.runtimePost(path("impressions"), body)
                if (response.status !in 200..299) throw SurveyException("Survey impression HTTP ${response.status}")
            } catch (error: Exception) {
                onError(error)
            }
        }

        private fun path(suffix: String) = "/api/v1/runtime/surveys/${survey.distributionId}/$suffix"
    }

    companion object {
        /** Motif avec joker `*` (ex. `Checkout*`), sans casse. Liste vide = partout. */
        fun pageMatches(patterns: List<String>, page: String?): Boolean {
            if (patterns.isEmpty()) return true
            if (page == null) return false
            val target = page.lowercase()
            return patterns.any { raw ->
                val pattern = raw.trim().lowercase()
                when {
                    pattern.isEmpty() -> false
                    '*' !in pattern -> target == pattern
                    else -> Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) }).matches(target)
                }
            }
        }

        fun shouldTrigger(survey: InAppSurvey, event: String?, page: String?): Boolean {
            if (!pageMatches(survey.trigger.pages, page)) return false
            val wanted = survey.trigger.event ?: return event == null
            return event == wanted
        }

        fun isEmptyAnswer(value: Any?): Boolean = when (value) {
            null -> true
            is String -> value.isBlank()
            is Collection<*> -> value.isEmpty()
            else -> false
        }

        fun missingRequired(survey: InAppSurvey, answers: List<SurveyAnswer>): List<String> {
            val byId = answers.associate { it.questionId to it.value }
            return survey.questions.filter { it.required && isEmptyAnswer(byId[it.id]) }.map { it.id }
        }

        private fun jsonValue(value: Any): Any = if (value is Collection<*>) JSONArray(value) else value

        fun parseSurveys(array: JSONArray): List<InAppSurvey> = (0 until array.length()).map { index ->
            val raw = array.getJSONObject(index)
            val trigger = raw.optJSONObject("trigger") ?: JSONObject()
            InAppSurvey(
                distributionId = raw.getString("distributionId"),
                campaignId = raw.optString("campaignId"),
                surveyVersion = raw.optInt("surveyVersion", 1),
                title = raw.optString("title"),
                description = raw.optStringOrNull("description"),
                consentRequired = raw.optBoolean("consentRequired", false),
                consentPolicyVersion = raw.optStringOrNull("consentPolicyVersion"),
                questions = parseQuestions(raw.optJSONArray("questions") ?: JSONArray()),
                trigger = SurveyTrigger(
                    event = trigger.optStringOrNull("event"),
                    pages = trigger.optJSONArray("pages").strings(),
                    delaySeconds = trigger.optInt("delaySeconds", 0),
                ),
                position = raw.optString("position", "BOTTOM_SHEET"),
            )
        }

        private fun parseQuestions(array: JSONArray): List<SurveyQuestion> = (0 until array.length()).map { index ->
            val raw = array.getJSONObject(index)
            val choices = raw.optJSONArray("choices")
            val scale = raw.optJSONObject("scale")
            SurveyQuestion(
                id = raw.getString("id"),
                type = raw.optString("type"),
                label = raw.optString("label"),
                required = raw.optBoolean("required", false),
                choices = if (choices == null) emptyList() else (0 until choices.length()).map {
                    val choice = choices.getJSONObject(it)
                    SurveyChoice(choice.optString("id"), choice.optString("label"))
                },
                scale = scale?.let {
                    SurveyScale(it.optInt("min"), it.optInt("max"), it.optStringOrNull("minLabel"), it.optStringOrNull("maxLabel"))
                },
            )
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (!has(key) || isNull(key)) null else optString(key).ifBlank { null }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { getString(it) }
    }
}
