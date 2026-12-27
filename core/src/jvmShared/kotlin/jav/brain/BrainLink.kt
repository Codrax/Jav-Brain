package jav.brain

import jav.dcm.ActionException
import jav.dcm.Capability
import jav.dcm.DcmConfigFile
import jav.dcm.DcmEngine
import jav.dcm.act
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import jav.link.TlsIdentity
import java.io.File
import java.net.URI

/**
 * This brain as a device of the proxy (owner's design: Javs are registered in cap.conf like any device). It links
 * with the device module's engine (TLS + pairing key, WebSocket to the proxy's HTTPS port) and offers one
 * capability, "ai". Identity lives in [dir]: brain.conf (uuid, key) and brain-tls.p12; the block for cap.conf is
 * [pairing].
 */
class BrainLink(
    dir: File,
    name: String,
    capUrl: String,
    brain: () -> Supervisor?,
) {
    val engine: DcmEngine
    val created: Boolean

    init {
        dir.mkdirs()
        val confFile = File(dir, "brain.conf")
        val caps = listOf(AiCapability(brain))
        var (config, isNew) = DcmConfigFile.load(confFile, name)
        val uri = runCatching { URI(capUrl.trim()) }.getOrNull()
        // Dial the proxy's HTTPS port (wss://…/device); never listen.
        config = config.copy(name = name, proxyHost = uri?.host.orEmpty(), proxyPort = proxyPortOf(uri), listenPort = 0)
        DcmConfigFile.save(confFile, config, caps)
        created = isNew
        val identity = TlsIdentity.loadOrCreate(File(dir, "brain-tls.p12"), "jav-brain ${config.uuid}")
        engine = DcmEngine(config, identity, "brain", caps, saveConfig = { DcmConfigFile.save(confFile, it, caps) })
    }

    val uuid: String get() = engine.config.value.uuid
    /** The block for the proxy's cap.conf. */
    val pairing: String get() = engine.config.value.proxyEntry()

    fun start() = engine.start()
    fun close() = engine.close()
}

/**
 *   ai.tell {text, from?}  a message for this Jav (another Jav's jav→jav message): it becomes input, and this Jav
 *                          tells the owner or acts on it
 *   ai.ask {text}          a question: this Jav thinks it through and answers ({answer})
 *   ai.info                name, model, processor, state
 *   ai.quiet {minutes, from?}  another Jav silences this one for a while ("silence the other Javs"), only when it's idle:
 *                          {quiet: true} or {quiet: false, reason: listening | busy with a request | speaking}
 *   ai.unquiet {from?}     ends that early ("unmute the other Javs"): {unquiet: true} or {unquiet: false, reason}
 *   ai.complete {system, messages, grammar?, maxTokens?, temperature?}  one model call for a Jav that offloads to this one
 *                          (Proxy Offload) → {text, promptTokens, promptMs, genTokens, genMs}
 */
class AiCapability(private val brain: () -> Supervisor?) :
    Capability("ai", "Jav brain", "Messages and questions for this Jav, and its status") {
    private fun b() = brain() ?: throw ActionException("this Jav isn't running yet")
    override val actions = mapOf(
        "tell" to act { a ->
            b().onPeerMessage(a.strOrNull("from") ?: "another Jav", a.str("text"))
            result("delivered" to true)
        },
        "ask" to act { a -> result("answer" to b().ask(a.str("text"))) },
        "complete" to act { a ->
            val s = b()
            // Its own model only: never passed on to a third Jav (no loops).
            val own = (s.llm as? OffloadLlm)?.let { it.local } ?: s.llm.takeIf { s.config.model.kind != "none" }
                ?: throw ActionException("${s.config.name} on ${s.config.deviceId} has no model of its own")
            val msgs = (a["messages"] as? kotlinx.serialization.json.JsonArray).orEmpty().map { m ->
                val o = m as kotlinx.serialization.json.JsonObject
                Msg((o["role"] as kotlinx.serialization.json.JsonPrimitive).content, (o["content"] as kotlinx.serialization.json.JsonPrimitive).content)
            }
            val temp = (a["temperature"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toFloatOrNull() ?: 0f
            s.log(LogLevel.INFO, "model call for another Jav (Proxy Offload)")
            val r = own.complete(Prompt(a.str("system"), msgs), a.strOrNull("grammar"), a.intOr("maxTokens", 400), temp)
            r.error?.let { throw ActionException(it) }
            result("text" to r.text, "promptTokens" to r.promptTokens, "promptMs" to r.promptMs, "genTokens" to r.genTokens, "genMs" to r.genMs)
        },
        "quiet" to act { a ->
            val min = (a["minutes"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { it > 0 }
                ?: throw ActionException("minutes: how long to be quiet")
            val why = b().quietFromPeer(min.coerceIn(0.25, 1440.0), a.strOrNull("from") ?: "another Jav")
            if (why == null) result("quiet" to true, "minutes" to min) else result("quiet" to false, "reason" to why)
        },
        "unquiet" to act { a ->
            val why = b().unquietFromPeer(a.strOrNull("from") ?: "another Jav")
            if (why == null) result("unquiet" to true) else result("unquiet" to false, "reason" to why)
        },
        "info" to act { _ ->
            val s = b()
            result("name" to s.config.name, "device" to s.config.deviceId, "model" to s.llm.name,
                "processor" to s.config.model.processor, "state" to s.state.value)
        },
    )
}

/**
 * The port for a proxy address: the one written, else the scheme's own (https 443, http 80), as the HTTPS client uses
 * (owner: behind nginx, https://javy.example.com dialed :7720). A bare host without a scheme: 7720.
 */
fun proxyPortOf(uri: java.net.URI?): Int = uri?.port?.takeIf { it > 0 } ?: when (uri?.scheme?.lowercase()) {
    "https", "wss" -> 443
    "http", "ws" -> 80
    else -> 7720
}
