package jav.brain.android

import android.content.Context
import android.os.Build
import android.util.Log
import jav.brain.BrainConfig
import jav.brain.BrainRuntime
import jav.brain.loadsLocally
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
    private var runtime: BrainRuntime? = null
    private val _link = MutableStateFlow<jav.brain.BrainLink?>(null)
    /** This Jav as a device of the proxy (for the UIs: link state, the cap.conf block). */
    val linkFlow: StateFlow<jav.brain.BrainLink?> = _link.asStateFlow()
    val link: jav.brain.BrainLink? get() = _link.value
    private var startJob: Job? = null
    private var logJob: Job? = null

    /** Models live in the app's external files dir (adb push, see build.gradle.kts pushModel). */
    fun modelDir(context: Context) = File(context.getExternalFilesDir(null), "models")

    /** Set by an app with a screen (Javy) before [start]: ask about unknown proxy certificates (CapClient.askTrust). */
    /** The app's own device control (Javy): this device's actions work without a proxy. */
    @Volatile var localDevice: (() -> jav.dcm.DcmEngine?)? = null
    /** When the owner last touched this phone (epoch ms), for the wake referee; set by the app. */
    @Volatile var lastInput: (suspend () -> Long?)? = null
    /** The recap when the owner is back, as a notification (Supervisor.recapNotify): the app shows it. */
    @Volatile var recapNotify: (suspend (String, String) -> Unit)? = null
    @Volatile var askTrust: ((seen: String, pinned: String) -> Unit)? = null

    @Synchronized
    fun start(context: Context) {
        if (_brain.value != null || startJob?.isActive == true) return
        val app = context.applicationContext
        startJob = scope.launch {
            val config = loadConfig(app)
            val startup = mutableListOf<String>()
            // No model or always offloading: nothing loaded here (BrainRuntime puts the right one in).
    val llm = if (!config.model.loadsLocally && config.model.kind != "openai") jav.brain.MissingLlm(config.model.kind) else when (config.model.kind) {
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
                    // 4 threads: the big cores of a phone SoC (little cores slow llama.cpp down). Freed when idle if the owner
                    // chose so (unloadAfterMin), reloaded on the next request.
                    jav.brain.IdleLlm({
                        LocalLlm.open(f.absolutePath, config.model.contextSize, if (config.model.threads > 0) config.model.threads else 4, { startup += it },
                            if (npu) -1 else 0)
                    }, config.unloadAfterMin * 60_000L, System::currentTimeMillis).also { it.load() }
                }
            }
            if (!llm.ready && config.model.loadsLocally) startup += "model not ready: ${llm.name}. Push it: ./gradlew :app-android:pushModel"
            // The same wiring as every host (BrainRuntime): proxy, this Jav's device link (identity in app storage), API.
            // Hard pages through an off-screen WebView (owner: a headless browser).
            jav.brain.WebSearch.renderer = { url -> WebViewPage.html(app, url) }
            val rt = BrainRuntime.start(config, llm, app.filesDir, File(app.filesDir, "link"), startup, askTrust = askTrust, localDevice = localDevice, lastInput = lastInput)
            val b = rt.brain
            b.recapNotify = recapNotify
            runtime = rt
            _link.value = rt.link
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
            _status.value = "Running"
            _brain.value = b
        }
    }

    @Synchronized
    fun stop() {
        startJob?.cancel()
        val b = _brain.value
        _brain.value = null
        runtime?.close() ?: b?.close()
        runtime = null; _link.value = null
        logJob?.cancel()
        _status.value = "Not running"
    }

    fun restart(context: Context) { stop(); start(context) }

    fun loadConfig(context: Context): BrainConfig {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
        // Context: auto = 8192 on the phone. 12288 (so every action hint fits) got Javy killed by the low-memory killer
        // on the S23 (the cached prompt states grow with it); the prompt is shortened to fit instead.
        val cfg = (json?.let { runCatching { BrainJson.decodeFromString(BrainConfig.serializer(), it) }.getOrNull() } ?: BrainConfig()).upgraded().withContext(AUTO_CONTEXT)
        return if (cfg.deviceId.isBlank()) cfg.copy(deviceId = "${Build.MANUFACTURER} ${Build.MODEL}") else cfg
    }

    fun saveConfig(context: Context, config: BrainConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CONFIG, BrainJson.encodeToString(BrainConfig.serializer(), config.autoContextKept())).apply()
    }

    /** The auto context is saved as auto (0): saving the filled-in number froze the old auto 8192 like an owner's choice. */
    private fun BrainConfig.autoContextKept() = if (model.contextSize == AUTO_CONTEXT) copy(model = model.copy(contextSize = 0)) else this

    private const val AUTO_CONTEXT = 8_192
}
