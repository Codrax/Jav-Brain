package jav.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI

/** A language model the app can download. [file] is relative to the model folder (what `ModelConfig.path` holds). */
@Serializable
data class ModelEntry(
    val id: String,
    val name: String,
    val file: String,
    val url: String,
    val size: Long = 0,
    val note: String = "",
    val custom: Boolean = false,
)

/**
 * The built-in models per kind of device (owner's Models page): the first one is the recommended one.
 *  - "android-npu": a phone with the Snapdragon NPU build (Q4_0 is what the NPU runs)
 *  - "android": other phones (CPU)
 *  - "desktop": a PC
 */
object ModelCatalog {
    private const val HF = "https://huggingface.co/unsloth"
    private fun qwen(size: String, quant: String, bytes: Long, note: String) = ModelEntry(
        "qwen3.5-${size.lowercase()}-${quant.lowercase()}", "Qwen3.5 $size · $quant", "llm/Qwen3.5-$size-$quant.gguf",
        "$HF/Qwen3.5-$size-GGUF/resolve/main/Qwen3.5-$size-$quant.gguf", bytes, note)

    private val q2b0 = qwen("2B", "Q4_0", 1_214_873_856, "Fast on the phone's NPU (~2.5 s a turn)")
    private val q2bK = qwen("2B", "Q4_K_M", 1_280_835_840, "Small and quick; simple commands")
    private val q4b0 = qwen("4B", "Q4_0", 2_583_221_408, "Smarter, but ~8 s a turn on a phone")
    private val q4bK = qwen("4B", "Q4_K_M", 2_740_937_888, "Good with follow-ups; ~1–2 s on a GPU")
    private val q9bK = qwen("9B", "Q4_K_M", 5_680_522_464, "Smartest; needs ~7 GB of GPU memory")
    private val q08 = qwen("0.8B", "Q4_0", 507_154_688, "Tiny and fastest; often wrong")

    private val visionSize = mapOf("0.8B" to 0L, "2B" to 668_227_264L, "4B" to 672_423_616L, "9B" to 918_166_080L)

    /** The vision file for a Qwen3.5 model ("Qwen3.5-4B-Q4_K_M.gguf" → its mmproj), null for others. */
    fun visionFor(e: ModelEntry): ModelEntry? {
        val size = Regex("""Qwen3\.5-([0-9.]+B)-""").find(e.file)?.groupValues?.get(1) ?: return null
        return ModelEntry("qwen3.5-${size.lowercase()}-vision", "Vision for Qwen3.5 $size", "llm/Qwen3.5-$size-mmproj-F16.gguf",
            "$HF/Qwen3.5-$size-GGUF/resolve/main/mmproj-F16.gguf", visionSize[size] ?: 0, "Lets Jav look at your screen")
    }

    fun forDevice(kind: String): List<ModelEntry> = when (kind) {
        "android-npu" -> listOf(q2b0, q08, q4b0, q2bK)
        "android" -> listOf(q2bK, q08, q2b0, q4bK)
        else -> listOf(q4bK, q9bK, q2bK, q2b0)
    }
}

/** A model row as the Models page shows it. */
data class ModelRow(val entry: ModelEntry, val installed: Boolean, val recommended: Boolean, val vision: Boolean = false)

/** A download in progress (or failed). */
data class ModelDownload(val id: String, val done: Long, val total: Long, val error: String? = null, val bytesPerSec: Long = 0) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * The model folder: which models are there, downloads (resumable, `.part` files) and deletes. Custom models (from a
 * URL) are remembered in `custom-models.json`; deleting one forgets it.
 */
class ModelStore(val dir: File, private val deviceKind: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val customFile = File(dir, "custom-models.json")
    private val jobs = HashMap<String, Job>()

    private val _downloads = MutableStateFlow<Map<String, ModelDownload>>(emptyMap())
    val downloads: StateFlow<Map<String, ModelDownload>> = _downloads.asStateFlow()

    /** Bumped when the folder changed (download finished, delete, custom added). */
    private val _tick = MutableStateFlow(0)
    val tick: StateFlow<Int> = _tick.asStateFlow()

    private fun custom(): List<ModelEntry> = runCatching {
        BrainJson.decodeFromString(ListSerializer(ModelEntry.serializer()), customFile.readText())
    }.getOrDefault(emptyList())

    private fun saveCustom(l: List<ModelEntry>) {
        dir.mkdirs()
        customFile.writeText(BrainJson.encodeToString(ListSerializer(ModelEntry.serializer()), l))
    }

    fun file(e: ModelEntry) = File(dir, e.file)
    fun isInstalled(e: ModelEntry) = file(e).let { it.isFile && (e.size <= 0 || it.length() == e.size) }

    /** Built-in (recommended first), then custom. */
    fun rows(): List<ModelRow> {
        val built = ModelCatalog.forDevice(deviceKind)
        return built.mapIndexed { i, e -> ModelRow(e, isInstalled(e), i == 0) } + custom().map { ModelRow(it, file(it).isFile, false) }
    }

    /** Vision files for the Qwen3.5 sizes installed here (one per size). */
    fun visionRows(): List<ModelRow> = rows().filter { it.installed }.mapNotNull { ModelCatalog.visionFor(it.entry) }
        .distinctBy { it.id }.map { ModelRow(it, isInstalled(it), false, vision = true) }

    fun download(e: ModelEntry) {
        synchronized(jobs) {
            if (jobs[e.id]?.isActive == true) return
            jobs[e.id] = scope.launch { fetch(e) }
        }
    }

    fun cancel(e: ModelEntry) {
        synchronized(jobs) { jobs.remove(e.id)?.cancel() }
        _downloads.update { it - e.id }
    }

    /** Deletes the file (and a half-downloaded one). A custom model is forgotten too. */
    fun delete(e: ModelEntry) {
        cancel(e)
        file(e).delete()
        File(file(e).path + ".part").delete()
        if (e.custom) saveCustom(custom().filter { it.id != e.id })
        _tick.update { it + 1 }
    }

    /** "For developers": any GGUF by URL. Listed under Custom and downloaded right away. */
    fun addCustom(url: String): ModelEntry {
        val u = url.trim()
        require(u.startsWith("https://") || u.startsWith("http://")) { "not a web address" }
        val name = URI(u).path.substringAfterLast('/').ifBlank { "model.gguf" }
        require(name.endsWith(".gguf", true)) { "not a .gguf file" }
        val e = ModelEntry("custom-" + name.lowercase(), name.removeSuffix(".gguf"), "llm/custom/$name", u, custom = true)
        saveCustom(custom().filter { it.id != e.id } + e)
        _tick.update { it + 1 }
        download(e)
        return e
    }

    private suspend fun fetch(e: ModelEntry) {
        val out = file(e)
        val part = File(out.path + ".part")
        out.parentFile?.mkdirs()
        try {
            var have = if (part.isFile) part.length() else 0L
            val c = (URI(e.url).toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000; readTimeout = 60_000
                setRequestProperty("User-Agent", "Jav")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val code = c.responseCode
            if (code !in 200..299) error("HTTP $code")
            if (code == 200) have = 0   // the server ignored the range: start over
            val total = have + c.contentLengthLong.coerceAtLeast(0)
            _downloads.update { it + (e.id to ModelDownload(e.id, have, total)) }
            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(have); raf.seek(have)
                c.inputStream.use { input ->
                    val buf = ByteArray(1 shl 16)
                    var done = have
                    // Speed over the last ~2 s, shown twice a second.
                    var markAt = System.nanoTime(); var markBytes = have; var speed = 0L; var shownAt = 0L
                    while (kotlin.coroutines.coroutineContext.isActive) {
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        done += n
                        val now = System.nanoTime()
                        if (now - markAt > 2_000_000_000L) {
                            speed = (done - markBytes) * 1_000_000_000L / (now - markAt); markAt = now; markBytes = done
                        } else if (speed == 0L && now - markAt > 500_000_000L) speed = (done - markBytes) * 1_000_000_000L / (now - markAt)
                        if (now - shownAt > 500_000_000L) { shownAt = now; _downloads.update { it + (e.id to ModelDownload(e.id, done, total, bytesPerSec = speed)) } }
                    }
                }
            }
            if (!kotlin.coroutines.coroutineContext.isActive) return
            if (e.size > 0 && part.length() != e.size) error("download incomplete (${part.length()} of ${e.size} bytes)")
            out.delete()
            if (!part.renameTo(out)) error("could not move the file into place")
            _downloads.update { it - e.id }
            _tick.update { it + 1 }
        } catch (ex: Exception) {
            if (ex is kotlinx.coroutines.CancellationException) throw ex
            _downloads.update { it + (e.id to ModelDownload(e.id, part.length(), e.size, ex.message ?: "failed")) }
        } finally {
            synchronized(jobs) { jobs.remove(e.id) }
        }
    }
}
