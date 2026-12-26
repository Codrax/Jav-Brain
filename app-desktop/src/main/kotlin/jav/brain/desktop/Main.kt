package jav.brain.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import jav.brain.ActionOutcome
import jav.brain.BrainConfig
import jav.brain.loadsLocally
import jav.brain.MissingLlm
import jav.brain.BrainJson
import jav.brain.BrainServer
import jav.brain.CapClient
import jav.brain.DefaultKnowledge
import jav.brain.DeviceGateway
import jav.brain.DeviceInfo
import jav.brain.HttpOutput
import jav.brain.Knowledge
import jav.brain.LocalLlm
import jav.brain.LogLevel
import jav.brain.MultiOutput
import jav.brain.OpenAiLlm
import jav.brain.OutputDirective
import jav.brain.OutputSink
import jav.brain.ProxyKnowledge
import jav.brain.StaticKnowledge
import jav.brain.Supervisor
import jav.brain.upgraded
import jav.brain.withContext
import jav.brain.FileDigestCache
import jav.brain.debugui.BrainDebugScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.net.InetAddress
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.system.exitProcess

private const val USAGE = """
Jav brain: reads what the VPU hears, decides whether it was meant for Jav, acts through the proxy, says things.

  --debug-ui             open the realtime debug window
  --config <file>        JSON config (default: ./brain-config.json if present)
  --models <dir>         model folder (default: ./models)
  --model <file>         local GGUF (relative to --models, or absolute)
  --openai <url> --name <model> [--key <k>]   use an OpenAI-compatible server instead (Ollama: http://127.0.0.1:11434/v1)
  --cap <url> --cap-password <pw> [--cap-pin <fp>]   the proxy (device actions + knowledge)
  --port <port>          API port (7740)
  --say "<text>"         decide on one utterance, print the turn as JSON, exit (actions run!)
  --bench <file>         one transcript per line: decide on each (no actions run), JSON lines with timings
  --fake-devices         pretend a PC and a phone are connected (prompt testing without a proxy)
  --render-png <file>    after 6 s, render the debug UI offscreen to a PNG and exit
"""

private val FAKE_DEVICES = listOf(
    DeviceInfo("pc", "PC", "linux", true, emptyList(), listOf("info.get", "notify.show", "browser.open", "launch.app", "launch.open",
        "clipboard.get", "clipboard.set", "media.key", "media.volume", "process.run", "filesystem.list", "filesystem.write",
        "input.text", "input.key", "window.focus", "window.desktop", "window.minimize", "window.maximize", "lock.screen",
        "filesystem.create", "filesystem.append")),
    DeviceInfo("phone", "Phone", "android", true, emptyList(), listOf("info.get", "notify.show", "browser.open", "launch.app",
        "clipboard.set", "media.key", "media.volume", "torch.set", "android-contacts.search", "android-call.dial", "android-message.send")),
)

private val READ_ONLY = setOf("media.info", "info.get")

/** For --bench / --fake-devices: knows devices, only reads (media.info, info.get), does nothing else. */
private class DryGateway(private val real: DeviceGateway?) : DeviceGateway {
    override suspend fun devices() = real?.devices() ?: FAKE_DEVICES
    override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) =
        if (real != null && action in READ_ONLY) real.control(uuid, action, args, timeoutMs)   // reading is harmless
        else ActionOutcome("", action, true, buildJsonObject { put("dryRun", JsonPrimitive(true)) })
}

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    if ("help" in opts) { println(USAGE.trimIndent()); return }

    val configFile = File(opts["config"] ?: "brain-config.json")
    // Context: auto = 16384 on a PC (the GPU has room; the hybrid model keeps the cache small).
    var config = (if (configFile.isFile) BrainJson.decodeFromString(BrainConfig.serializer(), configFile.readText()) else BrainConfig()).upgraded().withContext(16_384)
    if (config.deviceId.isBlank()) config = config.copy(deviceId = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("desktop"))
    opts["port"]?.toIntOrNull()?.let { config = config.copy(listenPort = it) }
    // On a PC the 4B is affordable (3–4 s a turn on the CPU) and much smarter: use it when it's there and nothing chose a model.
    val pc4b = "llm/Qwen3.5-4B-Q4_K_M.gguf"
    if (!configFile.isFile && opts["model"] == null && File(opts["models"] ?: "models", pc4b).isFile) config = config.copy(model = config.model.copy(path = pc4b))
    opts["model"]?.let { config = config.copy(model = config.model.copy(kind = "local", path = it)) }
    opts["openai"]?.let { config = config.copy(model = config.model.copy(kind = "openai", url = it, name = opts["name"] ?: config.model.name, apiKey = opts["key"] ?: config.model.apiKey)) }
    opts["cap"]?.let { config = config.copy(capUrl = it) }
    opts["cap-password"]?.let { config = config.copy(capPassword = it) }
    opts["cap-pin"]?.let { config = config.copy(capFingerprint = it) }

    val modelDir = File(opts["models"] ?: "models")
    val startup = mutableListOf<String>()
    // No model or always offloading: nothing loaded here (BrainRuntime puts the right one in).
    val llm = if (!config.model.loadsLocally && config.model.kind != "openai") jav.brain.MissingLlm(config.model.kind) else when (config.model.kind) {
        "openai" -> OpenAiLlm(config.model, System::currentTimeMillis)
        else -> {
            val f = File(config.model.path).let { if (it.isAbsolute) it else File(modelDir, config.model.path) }
            LocalLlm.open(f.absolutePath, config.model.contextSize, config.model.threads, { startup += it },
                if (config.model.processor == "cpu") 0 else config.model.gpuLayers)
        }
    }

    lateinit var brain: Supervisor
    val dry = "bench" in opts || "fake-devices" in opts
    // This Jav as a device of the proxy (capability "ai"): identity in ~/.config/jav-brain (or next to --config).
    val linkDir = File(opts["link-dir"] ?: (System.getenv("XDG_CONFIG_HOME")?.ifBlank { null } ?: (System.getProperty("user.home") + "/.config")) + "/jav-brain")
    val link = if (config.capUrl.isNotBlank() && !dry) jav.brain.BrainLink(linkDir, "Jav on ${config.deviceId}", config.capUrl) { brain } else null
    fun newCap(c: BrainConfig) = if (c.capUrl.isNotBlank()) CapClient(c.capUrl, c.capPassword, c.capFingerprint, { fp ->
        brain.log(LogLevel.WARN, "proxy certificate not pinned: trusting $fp for this run. Pin it: \"capFingerprint\": \"$fp\"")
    }, brainId = link?.uuid ?: c.deviceId) else null
    // Replaced when Settings → Apply changes the proxy (no restart needed for that).
    var cap = newCap(config)
    val gateway: () -> DeviceGateway? = { if (dry) DryGateway(if ("fake-devices" in opts) null else cap) else cap }
    val cacheFile = File(configFile.absoluteFile.parentFile, "brain-knowledge.json")
    val fallback = DefaultKnowledge.of(config)
    val knowledge = if (config.knowledgeSync) ProxyKnowledge(
        { cap }, config.knowledgeTimeoutMs,
        runCatching { BrainJson.decodeFromString(Knowledge.serializer(), cacheFile.readText()).copy(source = "cache") }.getOrNull(),
        fallback, { k -> runCatching { cacheFile.writeText(BrainJson.encodeToString(Knowledge.serializer(), k)) } },
        { brain.log(LogLevel.INFO, it) },
    ) else StaticKnowledge(fallback)
    // Session commands go back through the VPU's socket (the server is made after the brain).
    var server: BrainServer? = null
    val session: () -> jav.brain.SessionControl? = { if (dry) null else server?.sessionControl }

    val sinks = mutableListOf<OutputSink>()
    if (config.outputUrl.isNotBlank()) sinks += HttpOutput(config.outputUrl)
    val output = MultiOutput(sinks) { brain.log(LogLevel.WARN, it) }

    val fmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)
    brain = Supervisor(config, llm, gateway, knowledge, session, output, System::currentTimeMillis, { LocalDateTime.now().format(fmt) }, FileDigestCache(File(configFile.absoluteFile.parentFile, "brain-knowledge-digest.json")), { jav.brain.RelativeDates.resolve(it) }, network = { if (dry) null else cap }, selfUuid = { link?.uuid })

    startup.forEach { brain.log(LogLevel.DEBUG, it) }
    link?.let { l ->
        if (l.created) println("\nAdd this Jav to the proxy's device list (cap.conf):\n\n" + l.pairing)
        brain.log(LogLevel.INFO, "this Jav on the proxy: ${l.uuid} (capability ai)")
        CoroutineScope(Dispatchers.Default).launch { l.engine.logEvents.collect { e -> brain.log(e.level.let { LogLevel.valueOf(it.name) }, "link: ${e.message}") } }
        l.start()
    }
    if (!llm.ready) brain.log(LogLevel.ERROR, "model not ready: ${llm.name}")
    brain.start()

    opts["say"]?.let { text ->
        runBlocking {
            brain.refreshDevices(force = true)
            brain.input(text)
            val t = withTimeout(300_000) { while (brain.turns.value.firstOrNull()?.status?.let { it == "done" || it == "not for me" || it == "error" } != true) delay(20); brain.turns.value.first() }
            println(BrainJson.encodeToString(jav.brain.Turn.serializer(), t))
        }
        exitProcess(0)
    }

    opts["bench"]?.let { path ->
        runBlocking {
            brain.refreshDevices(force = true)
            brain.input("Jav, hi")   // warm-up: computes and caches the system prompt
            waitTurns(brain, 1)
            val first = brain.turns.value.first()
            System.err.println("warm-up (system prompt ${first.promptTokens} tokens): ${first.promptMs} ms prompt, ${first.genMs} ms gen")
            val lines = File(path).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            for ((i, line) in lines.withIndex()) {
                // Bench inputs are transcripts, not typed text: go through the transcript path (addressing is decided).
                // "@samsung SM-S911B: open WhatsApp" = said on that device.
                val said = line.substringBefore(" ## ").trim()
                val on = Regex("^@([^:]+):\\s*(.*)$").find(said)
                brain.onEvent(jav.brain.BrainEvent("transcript", "bench", deviceId = on?.groupValues?.get(1)?.trim() ?: "",
                    text = on?.groupValues?.get(2) ?: said))
                waitTurns(brain, i + 2)
                val t = brain.turns.value.first()
                println(buildJsonObject {
                    put("input", JsonPrimitive(t.input)); put("expect", JsonPrimitive(line.substringAfter(" ## ", "")))
                    put("status", JsonPrimitive(t.status)); put("raw", JsonPrimitive(t.raw))
                    put("steps", JsonPrimitive(t.steps.joinToString(" | ") { st -> st.actions.joinToString(",") { "${it.action}${it.args}" } + " → " + st.say }))
                    put("promptTokens", JsonPrimitive(t.promptTokens)); put("promptMs", JsonPrimitive(t.promptMs))
                    put("genTokens", JsonPrimitive(t.genTokens)); put("genMs", JsonPrimitive(t.genMs)); put("totalMs", JsonPrimitive(t.totalMs)); put("cache", JsonPrimitive(t.cache ?: ""))
                })
            }
        }
        exitProcess(0)
    }

    server = BrainServer(brain, { config.deviceId }, { config.authToken })
    try { server!!.start(config.listenHost, config.listenPort) } catch (e: Exception) {
        brain.log(LogLevel.ERROR, "brain API failed to start on port ${config.listenPort}: ${e.message}")
    }
    brain.log(LogLevel.INFO, "API on http://${config.listenHost}:${config.listenPort} · proxy ${config.capUrl.ifBlank { "off" }} · knowledge ${knowledge.description}")
    Runtime.getRuntime().addShutdownHook(Thread { server?.stop(); link?.close(); brain.close() })

    opts["render-png"]?.let { out ->
        Thread.sleep(6_000)
        val scene = androidx.compose.ui.ImageComposeScene(820, 1200, androidx.compose.ui.unit.Density(1f)) { BrainDebugScreen(brain) }
        scene.render(0)
        val img = scene.render(1_000_000_000)
        File(out).writeBytes(img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        println("Rendered $out")
        exitProcess(0)
    }

    CoroutineScope(Dispatchers.Default).launch {
        brain.logEvents.collect { e -> println("${LocalTime.now().toString().take(12)} ${e.level.name.padEnd(5)} ${e.message}") }
    }
    if ("debug-ui" in opts) {
        application {
            Window(onCloseRequest = ::exitApplication, title = "Jav · brain · debug", state = rememberWindowState(width = 820.dp, height = 1000.dp)) {
                BrainDebugScreen(brain, processors = listOf("auto", "gpu", "cpu"), hostSettings = { link?.let { LinkCard(it) } }, onConfigChange = { c ->
                    configFile.writeText(BrainJson.encodeToString(BrainConfig.serializer(), c))
                    val old = brain.config
                    // The proxy and the prompt settings apply now; the model and ports need a restart.
                    if (c.capUrl != old.capUrl || c.capPassword != old.capPassword || c.capFingerprint != old.capFingerprint) {
                        cap?.close(); cap = newCap(c)
                    }
                    brain.config = c
                    CoroutineScope(Dispatchers.Default).launch { brain.refreshDevices(force = true) }
                    val restart = c.model != old.model || c.listenPort != old.listenPort || c.listenHost != old.listenHost
                    brain.log(if (restart) LogLevel.WARN else LogLevel.INFO,
                        "saved ${configFile.absolutePath}" + if (restart) ": restart the brain for the model / port change" else ": applied")
                })
            }
        }
        exitProcess(0)
    } else Thread.currentThread().join()
}

private suspend fun waitTurns(brain: Supervisor, n: Int) = withTimeout(600_000) {
    while (brain.turns.value.size < n || brain.turns.value.first().status !in setOf("done", "not for me", "error", "dropped (empty transcript)")) delay(10)
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val flags = setOf("debug-ui", "help", "fake-devices")
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i].removePrefix("--")
        if (a in flags || a == "h") { out[if (a == "h") "help" else a] = ""; i++ } else { out[a] = args.getOrElse(i + 1) { "" }; i += 2 }
    }
    return out
}

/** This Jav as a device of the proxy: linked or not, and the block for cap.conf. */
@androidx.compose.runtime.Composable
private fun LinkCard(link: jav.brain.BrainLink) {
    val state by link.engine.linkState.collectAsState()
    androidx.compose.material3.Card(androidx.compose.ui.Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(14.dp)) {
            androidx.compose.material3.Text("This Jav on the proxy (capability ai): " + if (state.connected) "linked" else "not linked" +
                (state.lastError?.let { " · $it" } ?: ""), fontSize = 13.sp)
            androidx.compose.material3.Text("Add to the proxy's cap.conf:", fontSize = 12.sp, color = androidx.compose.ui.graphics.Color.Gray)
            androidx.compose.foundation.text.selection.SelectionContainer {
                androidx.compose.material3.Text(link.pairing, fontSize = 12.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            }
        }
    }
}
