package jav.brain

import jav.dcm.ActionException
import jav.dcm.Capability
import jav.dcm.DcmConfigFile
import jav.dcm.DcmEngine
import jav.dcm.act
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
        config = config.copy(name = name, proxyHost = uri?.host.orEmpty(), proxyPort = uri?.port?.takeIf { it > 0 } ?: 7720, listenPort = 0)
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
        "info" to act { _ ->
            val s = b()
            result("name" to s.config.name, "device" to s.config.deviceId, "model" to s.llm.name,
                "processor" to s.config.model.processor, "state" to s.state.value)
        },
    )
}
