package jav.brain

import kotlinx.serialization.Serializable

@Serializable
data class ModelConfig(
    /** "local" = llama.cpp on this device (GGUF file); "openai" = any OpenAI-compatible server (Ollama, LM Studio, online APIs). */
    val kind: String = "local",
    /** local: GGUF file, relative to the model folder or absolute. */
    val path: String = "llm/Qwen3.5-2B-Q4_K_M.gguf",
    /** local: context window in tokens (prompt + history + reply). */
    val contextSize: Int = 4096,
    /** local: CPU threads, 0 = pick for this device. */
    val threads: Int = 0,
    /** local: layers on the GPU when the build has one (desktop Vulkan build). -1 = all, 0 = CPU only. */
    val gpuLayers: Int = -1,
    /** openai: base URL up to /v1, e.g. http://127.0.0.1:11434/v1 (Ollama) or https://api.openai.com/v1. */
    val url: String = "",
    /** openai: model name on that server. */
    val name: String = "",
    /** openai: API key (Bearer), if the server wants one. */
    val apiKey: String = "",
    /** Longest reply in tokens. */
    val maxTokens: Int = 256,
    val temperature: Float = 0f,
)

@Serializable
data class BrainConfig(
    val deviceId: String = "",
    /** The assistant's name, as it introduces itself. */
    val name: String = "Jav",
    /** What to call the owner (empty = don't). */
    val ownerName: String = "",
    /** Where the VPU sends live text, transcripts and session events (VPU's `brainUrl` points here). */
    val listenHost: String = "127.0.0.1",
    val listenPort: Int = 7740,
    /** If set, the API needs `Authorization: Bearer <token>`. */
    val authToken: String = "",
    val model: ModelConfig = ModelConfig(),
    /** Voice activation's control API: the brain keeps the session open while it thinks and ends it when done. */
    val vaControlUrl: String = "http://127.0.0.1:7701",
    val vaControlToken: String = "",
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
    /** Output module: POSTs every "say" directive here. Empty = only the debug UI and /outputs. */
    val outputUrl: String = "",
    /** Temporary: speak "say" directives with the system's text-to-speech until the output module exists. */
    val speakLocally: Boolean = true,
    /** Keep the VA session open this long while thinking / acting. */
    val thinkExtendMs: Long = 20_000,
    /** Conversation turns kept per session (older ones are dropped from the prompt). */
    val historyTurns: Int = 8,
    /** A new session within this time continues the previous conversation. */
    val conversationGapMs: Long = 5 * 60_000,
    /** Rounds of "act, look at the results, decide again". */
    val maxActionRounds: Int = 2,
    /** Start deciding on the live text as soon as the user stops talking (the final transcript confirms it or restarts). */
    val speculative: Boolean = true,
)
