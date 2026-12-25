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
import jav.brain.HttpSessionControl
import jav.brain.Knowledge
import jav.brain.LocalLlm
import jav.brain.LogLevel
import jav.brain.MultiOutput
import jav.brain.OpenAiLlm
import jav.brain.OutputSink
import jav.brain.ProxyKnowledge
import jav.brain.StaticKnowledge
import jav.brain.Supervisor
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
    private var speaker: AndroidSpeaker? = null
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
                    val f = File(config.model.path).let { if (it.isAbsolute) it else File(modelDir(app), config.model.path) }
                    _status.value = "Loading ${f.name}…"
                    // 4 threads: the big cores of a phone SoC (little cores slow llama.cpp down).
                    LocalLlm.open(f.absolutePath, config.model.contextSize, if (config.model.threads > 0) config.model.threads else 4, { startup += it }, 0)
                }
            }
            lateinit var b: Supervisor
            val cap = if (config.capUrl.isNotBlank()) CapClient(config.capUrl, config.capPassword, config.capFingerprint) { fp ->
                b.log(LogLevel.WARN, "proxy certificate not pinned: trusting $fp for this run")
            } else null
            val cache = File(app.filesDir, "brain-knowledge.json")
            val fallback = DefaultKnowledge.of(config)
            val knowledge = if (cap != null && config.knowledgeSync) ProxyKnowledge(
                { cap }, config.knowledgeTimeoutMs,
                runCatching { BrainJson.decodeFromString(Knowledge.serializer(), cache.readText()).copy(source = "cache") }.getOrNull(),
                fallback, { k -> runCatching { cache.writeText(BrainJson.encodeToString(Knowledge.serializer(), k)) } },
                { b.log(LogLevel.INFO, it) },
            ) else StaticKnowledge(fallback)
            val session = if (config.vaControlUrl.isNotBlank()) HttpSessionControl(config.vaControlUrl, config.vaControlToken) else null
            val sinks = mutableListOf<OutputSink>()
            if (config.outputUrl.isNotBlank()) sinks += HttpOutput(config.outputUrl)
            if (config.speakLocally) sinks += AndroidSpeaker(app, { s, e -> b.onSpoke(s, e) }, { b.log(LogLevel.WARN, it) }).also { speaker = it }
            val fmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)
            b = Supervisor(config, llm, { cap }, knowledge, { session }, MultiOutput(sinks) { b.log(LogLevel.WARN, it) },
                System::currentTimeMillis, { LocalDateTime.now().format(fmt) })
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
        speaker?.close(); speaker = null
        b?.close()
        logJob?.cancel()
        _status.value = "Not running"
    }

    fun restart(context: Context) { stop(); start(context) }

    fun loadConfig(context: Context): BrainConfig {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
        val cfg = json?.let { runCatching { BrainJson.decodeFromString(BrainConfig.serializer(), it) }.getOrNull() } ?: BrainConfig()
        return if (cfg.deviceId.isBlank()) cfg.copy(deviceId = "${Build.MANUFACTURER} ${Build.MODEL}") else cfg
    }

    fun saveConfig(context: Context, config: BrainConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CONFIG, BrainJson.encodeToString(BrainConfig.serializer(), config)).apply()
    }
}
