package jav.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A running brain with everything around it: the proxy client, this Jav's device link (capability "ai"),
 * knowledge through the proxy, the API / VPU socket server. Hosts (the Javy app, the standalone apps) pick the
 * model and the folders; the wiring is the same everywhere.
 */
class BrainRuntime private constructor(
    val brain: Supervisor,
    val server: BrainServer?,
    val link: BrainLink?,
    private val scope: CoroutineScope,
) {
    fun close() {
        server?.stop()
        link?.close()
        brain.close()
        scope.cancel()
    }

    companion object {
        /**
         * [dataDir]: knowledge cache + digest. [linkDir]: this Jav's device identity (brain.conf, brain-tls.p12).
         * [startupLog]: lines from loading the model, logged once the brain exists.
         */
        fun start(
            config: BrainConfig,
            llm0: Llm,
            dataDir: File,
            linkDir: File,
            startupLog: List<String> = emptyList(),
            serve: Boolean = true,
            /** Ask the owner about an unknown / changed proxy certificate (CapClient.askTrust); null = trust on first use. */
            askTrust: ((seen: String, pinned: String) -> Unit)? = null,
            /** This device's own device control in the same app (Javy): its actions work with no proxy (offline). */
            localDevice: (() -> jav.dcm.DcmEngine?)? = null,
            /** When the owner last used this device (mouse, keyboard, touch), epoch ms: the wake referee prefers it. */
            lastInput: (suspend () -> Long?)? = null,
        ): BrainRuntime {
            dataDir.mkdirs()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            lateinit var brain: Supervisor
            // Things started before the brain exists (the voice socket connects in a few seconds on the phone) log through
            // this: kept until it's there (owner: "Javy keeps stopping": "lateinit property brain has not been initialized"
            // from OutputLink's "voice connected").
            val ready = java.util.concurrent.atomic.AtomicReference<Supervisor?>(null)
            val early = java.util.concurrent.ConcurrentLinkedQueue<Pair<LogLevel, String>>()
            fun blog(l: LogLevel, m: String) { val b = ready.get(); if (b != null) b.log(l, m) else early.add(l to m) }
            val link = if (config.capUrl.isNotBlank()) BrainLink(linkDir, "Jav on ${config.deviceId}", config.capUrl) { brain } else null
            val cap = if (config.capUrl.isNotBlank()) CapClient(config.capUrl, config.capPassword, config.capFingerprint, { fp ->
                blog(LogLevel.WARN, "proxy certificate not pinned: trusting $fp for this run. Pin it: \"capFingerprint\": \"$fp\"")
            }, brainId = link?.uuid ?: config.deviceId, askTrust = askTrust,
                deviceKey = { link?.engine?.config?.value?.let { it.uuid to it.key } }) else null
            val cacheFile = File(dataDir, "brain-knowledge.json")
            val fallback = DefaultKnowledge.of(config)
            val knowledge = if (config.knowledgeSync && cap != null) ProxyKnowledge(
                { cap }, config.knowledgeTimeoutMs,
                runCatching { BrainJson.decodeFromString(Knowledge.serializer(), cacheFile.readText()).copy(source = "cache") }.getOrNull(),
                fallback, { k -> runCatching { cacheFile.writeText(BrainJson.encodeToString(Knowledge.serializer(), k)) } },
                { blog(LogLevel.INFO, it) },
            ) else if (cap == null) LocalKnowledge(File(dataDir, "knowledge"), fallback)   // owner: no proxy → memory on this device
            else StaticKnowledge(fallback)
            var server: BrainServer? = null
            // No model / Proxy Offload (owner): nothing loaded here; offload calls another Jav's model through the proxy.
            val llm = when {
                config.model.kind == "none" -> MissingLlm("no model selected")
                config.model.offload == "on" -> OffloadLlm({ cap }, { (ready.get()?.config ?: config).model.offloadJavs }, null, System::currentTimeMillis)
                config.model.offload == "available" -> OffloadLlm({ cap }, { (ready.get()?.config ?: config).model.offloadJavs }, llm0, System::currentTimeMillis)
                else -> llm0
            }
            if (llm !== llm0 && (llm as? OffloadLlm)?.local !== llm0) llm0.close()
            // Jav's voice: a socket kept open (ws://, Jav-Output), or POSTs (http://, older outputs).
            val voice = config.outputUrl.trim()
            val output = MultiOutput(when {
                voice.startsWith("ws") -> listOf(OutputLink(scope, voice, System::currentTimeMillis, { s, e -> ready.get()?.onSpoke(s, e) }, { l, m -> blog(l, m) }))
                voice.isNotBlank() -> listOf(HttpOutput(voice))
                else -> emptyList()
            }) { blog(LogLevel.WARN, it) }
            val fmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)
            val devices: DeviceGateway? = if (localDevice != null) WithLocalDevice({ cap }, localDevice) { blog(LogLevel.INFO, it) } else cap
            brain = Supervisor(config, llm, { devices }, knowledge, { server?.sessionControl }, output, System::currentTimeMillis,
                { LocalDateTime.now().format(fmt) }, FileDigestCache(File(dataDir, "brain-knowledge-digest.json")),
                { RelativeDates.resolve(it) }, network = { cap }, selfUuid = { link?.uuid })
            brain.lastInput = lastInput
            startupLog.forEach { brain.log(LogLevel.DEBUG, it) }
            ready.set(brain)
            while (true) { val (l, m) = early.poll() ?: break; brain.log(l, m) }
            link?.let { l ->
                brain.log(LogLevel.INFO, "this Jav on the proxy: ${l.uuid} (capability ai)" + if (l.created) ". New: add it to cap.conf:\n" + l.pairing else "")
                scope.launch { l.engine.logEvents.collect { e -> brain.log(LogLevel.valueOf(e.level.name), "link: ${e.message}") } }
                l.start()
            }
            // Self-registration (owner): with the password, this Jav and this app's device control add themselves to
            // the proxy's cap.conf. Retried until both are in (the proxy may be down, or the device control not up yet).
            if (cap != null && config.capPassword.isNotEmpty()) scope.launch {   // older setups with a stored password
                val done = mutableSetOf<String>()
                while (true) {
                    val engines = listOfNotNull(link?.engine, localDevice?.invoke())
                    for (e in engines) {
                        val c = e.config.value
                        if (c.uuid in done) continue
                        try {
                            val r = cap.register(c.uuid, c.name, c.key)
                            done += c.uuid
                            if (r != "known") {
                                brain.log(LogLevel.INFO, "registered ${c.name} on the proxy ($r)")
                                if (!e.linkState.value.connected) { e.stop(); e.start() }   // dial again now
                            }
                        } catch (x: kotlinx.coroutines.CancellationException) { throw x
                        } catch (x: Exception) { brain.log(LogLevel.DEBUG, "can't register ${c.name} yet: ${x.message}") }
                    }
                    if (engines.isNotEmpty() && engines.all { it.config.value.uuid in done } && (localDevice == null || localDevice() != null)) break
                    kotlinx.coroutines.delay(30_000)
                }
            }
            if (!llm.ready) brain.log(LogLevel.ERROR, "model not ready: ${llm.name}")
            brain.start()
            if (serve) {
                server = BrainServer(brain, { config.deviceId }, { config.authToken }).also {
                    try { it.start(config.listenHost, config.listenPort) } catch (e: Exception) {
                        brain.log(LogLevel.ERROR, "brain API failed to start on port ${config.listenPort}: ${e.message}")
                    }
                }
            }
            brain.log(LogLevel.INFO, "API on http://${config.listenHost}:${config.listenPort} · proxy ${config.capUrl.ifBlank { "off" }} · knowledge ${knowledge.description}")
            return BrainRuntime(brain, server, link, scope)
        }
    }
}
