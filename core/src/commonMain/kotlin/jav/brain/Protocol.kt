package jav.brain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Wire format. Keep in sync with PROTOCOL.md. */
val BrainJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** What the VPU pushes to POST /brain/events. */
@Serializable
data class BrainEvent(
    /** live | transcript | session */
    val type: String,
    val sessionId: String? = null,
    val deviceId: String = "",
    val timestamp: Long = 0,
    /** type=live / transcript */
    val text: String? = null,
    val audioStart: Long? = null,
    val audioEnd: Long? = null,
    /** type=live: increases with every update */
    val revision: Long? = null,
    /** type=transcript: VPU transcript id */
    val transcriptId: Long? = null,
    /** type=session: wake | speech_end | speech_resume | extended | sleep */
    val event: String? = null,
    val keyword: String? = null,
    /** Wake word confidence (session wake events): the proxy's referee uses it. */
    val score: Double? = null,
)

/** The model's decision for one utterance. */
@Serializable
data class Decision(
    val addressed: Boolean = false,
    /** The model thinking it through first (bounded): what's asked, what the context says, which action fits or why none. */
    val reasoning: String = "",
    /** What the owner wants done, in a few words. */
    val intent: String = "",
    /** False when no listed action (or plain talking) does exactly that: then there are no actions, only an explanation. */
    val possible: Boolean = true,
    val say: String = "",
    val actions: List<PlannedAction> = emptyList(),
    /** continue (run the actions, read the results, think again) | listen (done, owner may follow up) | end (owner closed) */
    val then: String = "listen",
    /** Very short things the owner might say next (suggestion pills), when [BrainConfig.suggestions] is on. */
    val replies: List<String> = emptyList(),
)

/**
 * A pill under the answer (owner: "suggestion pills"). kind: "reply" (tapping sends [text] as if typed), "link" (opens
 * [url] on the device showing it), "action" (runs [action] with [args] on [device] through the brain: open a found file).
 */
@Serializable
data class Suggestion(
    val text: String,
    val kind: String = "reply",
    val url: String? = null,
    val device: String? = null,
    val action: String? = null,
    val args: kotlinx.serialization.json.JsonObject? = null,
)

/** One think → act step of a turn (the debug UI shows them in a collapsed "Thinking" panel). */
@Serializable
data class Step(
    val n: Int,
    val reasoning: String = "",
    /** Said during this step: a progress update, or the answer on the last step. */
    val say: String = "",
    val actions: List<PlannedAction> = emptyList(),
    val outcomes: List<ActionOutcome> = emptyList(),
    val possible: Boolean = true,
    val then: String = "listen",
    val ms: Long = 0,
    /** The workflow step this is, "2. Pause the music" (owner: shown numbered in the output); "" otherwise. */
    val label: String = "",
)

@Serializable
data class PlannedAction(val device: String, val action: String, val args: JsonObject = JsonObject(emptyMap()))

@Serializable
data class ActionOutcome(val device: String, val action: String, val ok: Boolean, val data: JsonObject? = null, val error: String? = null)

/** "Supervisor tells the output what to say." Sent to the output module (outputUrl) and kept for GET /outputs. */
@Serializable
data class OutputDirective(
    val id: Long,
    val sessionId: String?,
    /** say | stop */
    val type: String = "say",
    /** update (progress while working: "Checking your contacts for Alex.") | answer (the final word of a turn) */
    val kind: String = "answer",
    val text: String = "",
    /** Cut off whatever is being said now. */
    val interrupt: Boolean = false,
    val createdAt: Long,
)

/** One utterance through the brain, for the debug UI and GET /turns. */
@Serializable
data class Turn(
    val id: Long,
    val sessionId: String?,
    val input: String,
    /** live (speculative start) | transcript | manual */
    val source: String,
    val status: String,
    val decision: Decision? = null,
    val outcomes: List<ActionOutcome> = emptyList(),
    val rounds: Int = 0,
    val steps: List<Step> = emptyList(),
    val promptTokens: Int = 0,
    val promptMs: Long = 0,
    val genTokens: Int = 0,
    val genMs: Long = 0,
    /** Prompt reuse of the first model call (local models): none | system | conversation. */
    val cache: String? = null,
    val totalMs: Long = 0,
    val raw: String = "",
    val error: String? = null,
    val startedAt: Long,
    /** Pills shown under the finished answer (links first, then replies). */
    val suggestions: List<Suggestion> = emptyList(),
    /** Sent by another Jav ("Jav on samsung SM-S911B"): apps show it as a label; the model isn't told (owner). */
    val from: String = "",
    /** Background jobs this turn started or asked about ([BackgroundJob.key]): apps show their progress bars. */
    val jobs: List<String> = emptyList(),
    /** What the owner attached with the + button (apps show them as chips under the words). */
    val attachments: List<Attachment> = emptyList(),
)

/**
 * A file or the location the owner sent with typed input (owner: the + button). [kind]: file | picture | photo | video |
 * audio | screenshot | location. [path] is on [device] (the one typed on); the location has [lat] / [lon] instead.
 */
@Serializable
data class Attachment(
    val name: String,
    val path: String = "",
    val kind: String = "file",
    val device: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
)

/**
 * Something Jav started that keeps going after its answer (owner: "a new type of process event": a download), watched
 * by the brain; when it ends Jav speaks up again on its own (a turn with source "job").
 */
@Serializable
data class BackgroundJob(
    val key: String,
    val kind: String,
    val device: String,
    val id: String,
    val title: String,
    /** running | done | failed | cancelled */
    val state: String = "running",
    /** 0..100, -1 = unknown. */
    val percent: Int = -1,
    val detail: String = "",
    val path: String? = null,
    val error: String? = null,
    val turnId: Long = 0,
    val startedAt: Long = 0,
    val endedAt: Long = 0,
)

@Serializable
data class BrainStatus(
    val module: String = "jav-brain",
    val version: String = VERSION,
    val deviceId: String,
    val state: String,
    val model: String,
    val modelReady: Boolean,
    val capConnected: Boolean,
    val devices: Int,
    val knowledge: String,
    val sessionId: String?,
    val now: Long,
)

const val VERSION = "0.1.0"
