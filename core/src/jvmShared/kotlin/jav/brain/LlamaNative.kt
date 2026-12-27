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
    external fun countTokens(handle: Long, text: String): Int
    external fun complete(handle: Long, prefix: String, suffix: String, grammar: String, maxTokens: Int, temperature: Float, callback: PieceCallback): String
    external fun visionInit(handle: Long, mmprojPath: String, useGpu: Boolean, nThreads: Int, maxImageTokens: Int): Long
    external fun visionFree(vision: Long)
    external fun visionAsk(vision: Long, imagePath: String, prompt: String, maxTokens: Int): String
}

@Serializable
private data class NativeVision(val text: String = "", val imageTokens: Int = 0, val promptMs: Long = 0, val genMs: Long = 0, val genTokens: Int = 0, val error: String? = null)

@Serializable
private data class NativeCompletion(
    val text: String = "", val promptTokens: Int = 0, val prefixTokens: Int = 0, val prefixCached: Boolean = false,
    val promptMs: Long = 0, val genTokens: Int = 0, val genMs: Long = 0, val stopped: Boolean = false, val error: String? = null,
    /** 0 = nothing reused, 1 = system prompt, 2 = system prompt + conversation so far. */
    val cache: Int = 0, val cachedTokens: Int = 0, val stateBytes: Long = 0,
)

/** llama.cpp on this device. The system prompt's state is cached natively, so only the conversation is processed per request. */
class LocalLlm private constructor(private var handle: Long, private val modelFile: String, val systemInfo: String, val threads: Int,
                                   private val gpu: Boolean) : Llm {
    override val name = "llama.cpp · ${modelFile.substringAfterLast('/').substringAfterLast('\\')}"
    override val ready get() = handle != 0L
    private val lock = Mutex()
    @Volatile var lastPrefixCached = false
        private set
    @Volatile var lastPrefixTokens = 0
        private set
    @Volatile var lastCache = ""
        private set

    /** -1 with a native library built before countTokens (the PC's is built apart): then the estimate is used. */
    override suspend fun countTokens(text: String): Int =
        lock.withLock { if (handle == 0L) -1 else withContext(Dispatchers.Default) {
            try { LlamaNative.countTokens(handle, ChatMl.system(text)) } catch (_: UnsatisfiedLinkError) { -1 }
        } }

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

    // ------------------------------------------------------------------------------------------- vision
    // The model's vision file sits next to it: Qwen3.5-4B-Q4_K_M.gguf → Qwen3.5-4B-mmproj*.gguf (Models page). Loaded on
    // first use, so downloading it works without a restart.
    private var vision = 0L
    private val visionFile: java.io.File? get() {
        val f = java.io.File(modelFile)
        val family = f.name.substringBeforeLast("-Q").substringBeforeLast("-q")   // "Qwen3.5-4B"
        return f.parentFile?.listFiles { x -> x.name.startsWith("$family-mmproj") && x.name.endsWith(".gguf") }?.minByOrNull { it.name }
    }
    override val canSee get() = handle != 0L && (vision != 0L || visionFile != null)
    @Volatile var lastVision = ""
        private set

    override suspend fun see(image: ByteArray, question: String): String = lock.withLock {
        withContext(Dispatchers.Default) {
            if (vision == 0L) {
                val vf = visionFile ?: throw IllegalStateException("no vision file for this model (Models page)")
                // Phone: fewer image tokens (speed); PC: enough to read text on a screenshot.
                val maxTok = if (System.getProperty("java.vm.vendor").orEmpty().contains("Android", true)) 768 else 1536
                // The phone runs vision on the CPU (the NPU backend isn't tried with the image encoder).
                val android = System.getProperty("java.vm.vendor").orEmpty().contains("Android", true)
                vision = LlamaNative.visionInit(handle, vf.path, gpu && !android, threads, maxTok)
                if (vision == 0L) throw IllegalStateException("could not load the vision file ${vf.name}")
            }
            val tmp = java.io.File.createTempFile("jav-see", ".img")
            try {
                tmp.writeBytes(image)
                val prompt = "<|im_start|>user\n<__image__>\n$question<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
                val r = BrainJson.decodeFromString(NativeVision.serializer(), LlamaNative.visionAsk(vision, tmp.path, prompt, 300))
                lastVision = "image ${r.imageTokens} tokens · read ${r.promptMs} ms · answer ${r.genTokens} tokens ${r.genMs} ms"
                r.error?.let { throw IllegalStateException(it) }
                r.text.trim()
            } finally { tmp.delete() }   // nothing kept on disk
        }
    }

    override fun close() {
        if (vision != 0L) LlamaNative.visionFree(vision)
        vision = 0L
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
            return LocalLlm(h, path, info, t, gpuLayers != 0)
        }
    }
}
