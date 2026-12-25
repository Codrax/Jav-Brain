package jav.brain.android

import android.content.Context
import android.os.Build
import android.util.Log
import jav.brain.BrainConfig
import jav.brain.BrainJson
import jav.brain.BrainServer
import jav.brain.CapClient
import jav.brain.DefaultKnowledge
import jav.brain.HttpOutput
import jav.brain.Knowledge
import jav.brain.LocalLlm
import jav.brain.LogLevel
import jav.brain.MultiOutput
import jav.brain.OpenAiLlm
import jav.brain.OutputSink
import jav.brain.ProxyKnowledge
import jav.brain.StaticKnowledge
import jav.brain.Supervisor
import jav.brain.upgraded
import jav.brain.withContext
import jav.brain.FileDigestCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Process-wide owner of the brain, shared by the service and the activities. */
object BrainHolder {
    private const val TAG = "JavBrain"
    private const val PREFS = "jav_brain"
    private const val KEY_CONFIG = "config"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _brain = MutableStateFlow<Supervisor?>(null)
    val brain: StateFlow<Supervisor?> = _brain.asStateFlow()
    private val _status = MutableStateFlow("Not running")
    val status: StateFlow<String> = _status.asStateFlow()
    private var server: BrainServer? = null
    /** This Jav as a device of the proxy (for the debug UI: link state, the cap.conf block). */
    @Volatile var link: jav.brain.BrainLink? = null
        private set
    private var startJob: Job? = null
    private var logJob: Job? = null

    /** Models live in the app's external files dir (adb push, see build.gradle.kts pushModel). */
    fun modelDir(context: Context) = File(context.getExternalFilesDir(null), "models")

    @Synchronized
    fun start(context: Context) {
        if (_brain.value != null || startJob?.isActive == true) return
        val app = context.applicationContext
        startJob = scope.launch {
            val config = loadConfig(app)
            val startup = mutableListOf<String>()
            val llm = when (config.model.kind) {
                "openai" -> OpenAiLlm(config.model, System::currentTimeMillis)
                else -> {
                    // The NPU runs Q4_0: prefer that file while the config still names the generic default.
                    val q40 = File(modelDir(app), "llm/Qwen3.5-2B-Q4_0.gguf")
                    val path = if (config.model.path == jav.brain.ModelConfig().path && q40.isFile) q40.path else config.model.path
                    val f = File(path).let { if (it.isAbsolute) it else File(modelDir(app), path) }
                    val npu = config.model.processor != "cpu"
                    if (npu) {
                        // The NPU loader finds the DSP half (libggml-htp-v73.so) through ADSP_LIBRARY_PATH: the app's
                        // extracted native libraries, then the vendor's usual places. Must be set before llama.cpp loads.
                        val dirs = listOf(app.applicationInfo.nativeLibraryDir, "/vendor/dsp/cdsp", "/vendor/lib/rfsa/adsp", "/system/lib/rfsa/adsp", "/dsp")
                        android.system.Os.setenv("ADSP_LIBRARY_PATH", dirs.joinToString(";"), true)
                        android.system.Os.setenv("GGML_HEXAGON_DEVICES", "HTP0", true)
                    }
                    _status.value = "Loading ${f.name}${if (npu) " on the NPU" else ""}…"
                    // 4 threads: the big cores of a phone SoC (little cores slow llama.cpp down).
                    LocalLlm.open(f.absolutePath, config.model.contextSize, if (config.model.threads > 0) config.model.threads else 4, { startup += it },
                        if (npu) -1 else 0)
                }
            }
            lateinit var b: Supervisor
            // This Jav as a device of the proxy (capability "ai"): identity in app storage.
            val l = if (config.capUrl.isNotBlank()) jav.brain.BrainLink(File(app.filesDir, "link"), "Jav on ${config.deviceId}", config.capUrl) { _brain.value } else null
            link = l
            val cap = if (config.capUrl.isNotBlank()) CapClient(config.capUrl, config.capPassword, config.capFingerprint, { fp ->
                b.log(LogLevel.WARN, "proxy certificate not pinned: trusting $fp for this run")
            }, brainId = l?.uuid ?: config.deviceId) else null
            val cache = File(app.filesDir, "brain-knowledge.json")
            val fallback = DefaultKnowledge.of(config)
            val knowledge = if (cap != null && config.knowledgeSync) ProxyKnowledge(
                { cap }, config.knowledgeTimeoutMs,
                runCatching { BrainJson.decodeFromString(Knowledge.serializer(), cache.readText()).copy(source = "cache") }.getOrNull(),
                fallback, { k -> runCatching { cache.writeText(BrainJson.encodeToString(Knowledge.serializer(), k)) } },
                { b.log(LogLevel.INFO, it) },
            ) else StaticKnowledge(fallback)
            val sinks = mutableListOf<OutputSink>()
            if (config.outputUrl.isNotBlank()) sinks += HttpOutput(config.outputUrl)
            val fmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)
            b = Supervisor(config, llm, { cap }, knowledge, { server?.sessionControl }, MultiOutput(sinks) { b.log(LogLevel.WARN, it) },
                System::currentTimeMillis, { LocalDateTime.now().format(fmt) },
                FileDigestCache(File(app.filesDir, "brain-knowledge-digest.json")), { jav.brain.RelativeDates.resolve(it) }, network = { cap }, selfUuid = { l?.uuid })
            logJob = scope.launch {
                b.logEvents.collect {
                    when (it.level) {
                        LogLevel.ERROR -> Log.e(TAG, it.message)
                        LogLevel.WARN -> Log.w(TAG, it.message)
                        LogLevel.INFO -> Log.i(TAG, it.message)
                        LogLevel.DEBUG -> Log.d(TAG, it.message)
                    }
                }
            }
            startup.forEach { b.log(LogLevel.DEBUG, it) }
            if (!llm.ready) b.log(LogLevel.ERROR, "model not ready: ${llm.name}. Push it: ./gradlew :app-android:pushModel")
            b.start()
            l?.let { lk ->
                b.log(LogLevel.INFO, "this Jav on the proxy: ${lk.uuid} (capability ai)")
                scope.launch { lk.engine.logEvents.collect { e -> b.log(LogLevel.valueOf(e.level.name), "link: ${e.message}") } }
                lk.start()
            }
            server = BrainServer(b, { config.deviceId }, { config.authToken }).also {
                try { it.start(config.listenHost, config.listenPort) }
                catch (ex: Exception) { b.log(LogLevel.ERROR, "brain API failed: ${ex.message}") }
            }
            _status.value = "Running"
            _brain.value = b
        }
    }

    @Synchronized
    fun stop() {
        startJob?.cancel()
        val b = _brain.value
        _brain.value = null
        server?.stop(); server = null
        link?.close(); link = null
        b?.close()
        logJob?.cancel()
        _status.value = "Not running"
    }

    fun restart(context: Context) { stop(); start(context) }

    fun loadConfig(context: Context): BrainConfig {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
        // Context: auto = 8192 on the phone (CPU, ~17 tok/s: more context = slower first prompt).
        val cfg = (json?.let { runCatching { BrainJson.decodeFromString(BrainConfig.serializer(), it) }.getOrNull() } ?: BrainConfig()).upgraded().withContext(8_192)
        return if (cfg.deviceId.isBlank()) cfg.copy(deviceId = "${Build.MANUFACTURER} ${Build.MODEL}") else cfg
    }

    fun saveConfig(context: Context, config: BrainConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CONFIG, BrainJson.encodeToString(BrainConfig.serializer(), config)).apply()
    }
}
