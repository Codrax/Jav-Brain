package jav.brain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream

/** JNI binding to native/jni/jav_llama.cpp (libjavllama). Same on desktop and Android. */
object LlamaNative {
    @Volatile private var loaded = false

    /** `-Djav.llama.lib=/path/libjavllama.so` if set, else java.library.path (desktop) or the APK (Android). */
    @Synchronized
    fun load() {
        if (loaded) return
        val explicit = System.getProperty("jav.llama.lib")
        if (explicit != null) System.load(explicit) else System.loadLibrary("javllama")
        loaded = true
    }

    fun interface PieceCallback { fun onPiece(utf8: ByteArray): Boolean }

    external fun init(modelPath: String, nCtx: Int, nThreads: Int, gpuLayers: Int): Long
    external fun free(handle: Long)
    external fun systemInfo(): String
    external fun complete(handle: Long, prefix: String, suffix: String, grammar: String, maxTokens: Int, temperature: Float, callback: PieceCallback): String
}

@Serializable
private data class NativeCompletion(
    val text: String = "", val promptTokens: Int = 0, val prefixTokens: Int = 0, val prefixCached: Boolean = false,
    val promptMs: Long = 0, val genTokens: Int = 0, val genMs: Long = 0, val stopped: Boolean = false, val error: String? = null,
    /** 0 = nothing reused, 1 = system prompt, 2 = system prompt + conversation so far. */
    val cache: Int = 0, val cachedTokens: Int = 0, val stateBytes: Long = 0,
)

/** llama.cpp on this device. The system prompt's state is cached natively, so only the conversation is processed per request. */
class LocalLlm private constructor(private var handle: Long, modelFile: String, val systemInfo: String, val threads: Int) : Llm {
    override val name = "llama.cpp · ${modelFile.substringAfterLast('/').substringAfterLast('\\')}"
    override val ready get() = handle != 0L
    private val lock = Mutex()
    @Volatile var lastPrefixCached = false
        private set
    @Volatile var lastPrefixTokens = 0
        private set
    @Volatile var lastCache = ""
        private set

    override suspend fun warm(system: String) {
        lock.withLock { withContext(Dispatchers.Default) { LlamaNative.complete(handle, ChatMl.system(system), "", "", 0, 0f) { true } } }
    }

    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult =
        lock.withLock {
            withContext(Dispatchers.Default) {
                val bytes = ByteArrayOutputStream()
                val json = LlamaNative.complete(handle, ChatMl.system(prompt.system), ChatMl.turns(prompt.messages), grammar ?: "",
                    maxTokens, temperature) { piece ->
                    bytes.write(piece)
                    // A cancelled turn (the owner closed Jav) stops generating at the next token.
                    isActive && onText(bytes.toString(Charsets.UTF_8))
                }
                val r = BrainJson.decodeFromString(NativeCompletion.serializer(), json)
                lastPrefixCached = r.prefixCached; lastPrefixTokens = r.prefixTokens
                lastCache = "${listOf("none", "system", "conversation")[r.cache.coerceIn(0, 2)]} (${r.cachedTokens} tokens reused, state ${r.stateBytes / 1_048_576} MB)"
                LlmResult(r.text, r.promptTokens, r.promptMs, r.genTokens, r.genMs, r.stopped, r.error, lastCache)
            }
        }

    override fun close() {
        if (handle != 0L) LlamaNative.free(handle)
        handle = 0L
    }

    companion object {
        fun defaultThreads() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 8)

        /** Loads the library and the model; on failure returns a [MissingLlm] saying why. */
        fun open(path: String, contextSize: Int, threads: Int, log: (String) -> Unit = {}, gpuLayers: Int = -1): Llm {
            try { LlamaNative.load() } catch (e: Throwable) { return MissingLlm("libjavllama not loaded: ${e.message}") }
            if (!java.io.File(path).isFile) return MissingLlm("model not found: $path")
            val t = if (threads > 0) threads else defaultThreads()
            val t0 = System.currentTimeMillis()
            val h = LlamaNative.init(path, contextSize, t, gpuLayers)
            if (h == 0L) return MissingLlm("llama.cpp could not load $path")
            val info = LlamaNative.systemInfo()
            log("llama.cpp: model loaded in ${System.currentTimeMillis() - t0} ms, $t threads · $info")
            return LocalLlm(h, path, info, t)
        }
    }
}
