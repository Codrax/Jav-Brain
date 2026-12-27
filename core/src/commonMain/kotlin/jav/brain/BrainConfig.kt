package jav.brain

import kotlinx.serialization.Serializable

@Serializable
data class ModelConfig(
    /**
     * "local" = llama.cpp on this device (GGUF file); "openai" = any OpenAI-compatible server (Ollama, LM Studio, online APIs);
     * "none" = no model (owner: Jav answers "No model selected").
     */
    val kind: String = "local",
    /**
     * Proxy Offload (owner): "none" | "on" (always another Jav's model, this one isn't loaded) | "available" (another
     * Jav's model while one of [offloadJavs] is online, else this one).
     */
    val offload: String = "none",
    /** The Javs to offload to (proxy uuids), toggled as pills; empty = any online Jav. */
    val offloadJavs: List<String> = emptyList(),
    /** local: GGUF file, relative to the model folder or absolute. */
    val path: String = "llm/Qwen3.5-2B-Q4_K_M.gguf",
    /** local: context window in tokens (prompt + history + reply). 0 = auto: 16384 on a PC, 8192 on a phone. */
    val contextSize: Int = 0,
    /** local: CPU threads, 0 = pick for this device. */
    val threads: Int = 0,
    /** local: layers on the GPU when the build has one (desktop Vulkan build). -1 = all, 0 = CPU only. */
    val gpuLayers: Int = -1,
    /** local: where the model runs: auto (the NPU on a Snapdragon phone, the GPU on a PC) | npu | gpu | cpu. */
    val processor: String = "auto",
    /** openai: base URL up to /v1, e.g. http://127.0.0.1:11434/v1 (Ollama) or https://api.openai.com/v1. */
    val url: String = "",
    /** openai: model name on that server. */
    val name: String = "",
    /** openai: API key (Bearer), if the server wants one. */
    val apiKey: String = "",
    /** Longest reply in tokens. */
    val maxTokens: Int = 400,
    val temperature: Float = 0f,
)

/** Hosts load a model file only for "local" (no model, an OpenAI server, or always offloading load nothing here). */
val ModelConfig.loadsLocally: Boolean get() = kind != "none" && kind != "openai" && offload != "on"

@Serializable
data class BrainConfig(
    val deviceId: String = "",
    /** The assistant's name, as it introduces itself. */
    val name: String = "Jav",
    /** How the assistant refers to itself: "" (not set), "male", "female", "neutral". Its voice comes later. */
    val gender: String = "",
    /** What to call the owner (empty = don't). */
    val ownerName: String = "",
    /** Where the VPU sends live text, transcripts and session events (VPU's `brainUrl` points here). */
    val listenHost: String = "127.0.0.1",
    val listenPort: Int = 7740,
    /** If set, the API needs `Authorization: Bearer <token>`. */
    val authToken: String = "",
    val model: ModelConfig = ModelConfig(),
    /** Client access proxy (Jav-CAP): device actions go through it. Empty = no device actions. */
    val capUrl: String = "",
    val capPassword: String = "",
    /** SHA-256 fingerprint of the CAP's TLS certificate (it prints it at startup). Empty = accept any (LAN testing). */
    val capFingerprint: String = "",
    /**
     * Knowledge & personality, synced through the proxy (GET /knowledge on the CAP; the sync server is linked to the
     * proxy). Checked on every prompt by hash: only downloaded when it changed. Off, or no proxy = built-in personality.
     */
    val knowledgeSync: Boolean = true,
    /** How long a prompt waits for the hash check before going on with the copy it has. */
    val knowledgeTimeoutMs: Long = 800,
    /** Jav's voice (Jav-Output): ws://… = a WebSocket kept open (say / stop out, speaking / spoke back), http://… = POST
     *  each directive. Empty = only the debug UI and /outputs. */
    val outputUrl: String = DEFAULT_OUTPUT_URL,
    /** Keep the VA session open this long while thinking / acting. */
    val thinkExtendMs: Long = 20_000,
    /** Conversation turns kept per session (older ones are dropped from the prompt). */
    val historyTurns: Int = 8,
    /** A new session within this time continues the previous conversation. */
    val conversationGapMs: Long = 5 * 60_000,
    /** Rounds of "act, look at the results, decide again". */
    val maxActionRounds: Int = 2,
    /** Think → act → read steps per request before it must answer. */
    val maxSteps: Int = 15,
    /** Start deciding on the live text as soon as the user stops talking (the final transcript confirms it or restarts). */
    val speculative: Boolean = true,
    /** Web search (the brain's web.search): "duckduckgo" | "wikipedia" | "searxng" | "custom" | "off". */
    val searchEngine: String = "duckduckgo",
    /** searxng: the instance's address (https://searx.example); custom: a URL with %s for the query. */
    val searchUrl: String = "",
    /** Free the language model after this many idle minutes (reloaded on the next request). 0 = keep it loaded. */
    val unloadAfterMin: Int = 0,
    /** Nothing said for this many minutes → the next request starts a fresh conversation (facts stay). 0 = never (owner). */
    val forgetAfterMin: Int = 0,
    /** Away this long (no mouse, keyboard or touch on this device) and then back = "the owner returned": the workflows set
     *  to run on return run, and Jav offers a recap of what came in (owner). */
    val awayMinutes: Int = 30,
    /** Back after [awayMinutes] with notifications waiting: a recap (owner: PC = said, phone = a summary notification). */
    val recapOnReturn: Boolean = true,
    /**
     * Talking while Jav works (thinks, acts or speaks): "keyword" = only after the wake word (owner's default),
     * "anytime" = any words stop the voice and join the request, "add" = words go to the running request as more
     * information (the model decides whether they matter), "never" = Jav finishes first. Words that may not
     * interrupt are ignored and never shown as live text.
     */
    val interrupt: String = "keyword",
    /** Talking over Jav's finished answer while it speaks always works (owner's default); off = [interrupt] covers its
     *  speaking too. */
    val interruptSpeaking: Boolean = true,
    /** Suggestion pills after an answer (owner): short replies the model writes with its answer, and links to what the
     *  actions found (files, folders, sites). */
    val suggestions: Boolean = true,
    /** Home location for weather.get when no place is named ("Bucharest", "Cluj-Napoca, Romania"). Owner's setting. */
    val location: String = "",
    /** Signatures (owner: Settings → Advanced, all on by default, not editable): "\n(sent by Jav Assistant)" under texts
     *  and chat messages Jav sends, the email module's footer under emails. */
    val signSms: Boolean = true,
    val signMessages: Boolean = true,
    val signEmail: Boolean = true,
    /** OpenStreetMap editing (owner: "add OSM login features, so I can add POIs"): the token signing in gave
     *  (Jav's own OSM app, OsmEdit.CLIENT_ID). */
    val osmToken: String = "",
    /** Fast simple tasks (FastTasks): a switch per category id; missing = the host's default (Supervisor.fastDefault). */
    val fastTasks: Map<String, Boolean> = emptyMap(),
    val osmApi: String = "https://api.openstreetmap.org",
)

/**
 * Configs saved before reasoning and steps existed carry the old defaults (4096 context, 256 tokens a reply), which
 * overflow now. Only those exact old defaults are raised; anything the owner chose stays.
 */
fun BrainConfig.upgraded(): BrainConfig = copy(model = model.copy(
    // kind "offload" (one evening's version) → Proxy Offload "Enabled".
    kind = if (model.kind == "offload") "local" else model.kind,
    offload = if (model.kind == "offload") "on" else model.offload,
    contextSize = if (model.contextSize == 4096) 0 else model.contextSize,
    maxTokens = if (model.maxTokens == 256) 400 else model.maxTokens,
), outputUrl = outputUrl.ifBlank { DEFAULT_OUTPUT_URL })

/** The voice on the same device (Jav-Output, port 7750). */
const val DEFAULT_OUTPUT_URL = "ws://127.0.0.1:7750/brain"

/** The context size this device uses when the config says 0 (auto). */
fun BrainConfig.withContext(auto: Int): BrainConfig = if (model.contextSize > 0) this else copy(model = model.copy(contextSize = auto))
