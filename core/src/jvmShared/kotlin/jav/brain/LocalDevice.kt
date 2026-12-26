package jav.brain

import jav.dcm.DcmEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * This device without a proxy (owner: "even with no proxy, Javy should simulate the local device as a connected
 * device, so it can do things offline"). Wraps the proxy's gateway: when there's no proxy, or it can't be reached,
 * the device list is this device alone (from the in-process device control, [engine]) and its actions run here.
 * Online, everything goes through the proxy as before (its audit log, other devices).
 */
class WithLocalDevice(
    private val proxy: () -> DeviceGateway?,
    private val engine: () -> DcmEngine?,
    private val log: (String) -> Unit = {},
) : DeviceGateway {
    @Volatile private var offline = false

    private fun localInfo(e: DcmEngine): DeviceInfo {
        val c = e.config.value
        val active = e.capabilityInfo().filter { it.enabled && it.available }
        return DeviceInfo(c.uuid, c.name, e.platform, connected = true, capabilities = active.map { it.id },
            actions = active.flatMap { it.actions }, model = null)
    }

    override suspend fun devices(): List<DeviceInfo> {
        val p = proxy()
        val e = engine()
        if (p == null) return listOfNotNull(e?.let(::localInfo))
        return try {
            withTimeout(5_000) { p.devices() }.also { if (offline) { offline = false; log("proxy reachable again: devices through it") } }
        } catch (x: CancellationException) { throw x
        } catch (x: Exception) {
            if (e == null) throw x
            if (!offline) { offline = true; log("proxy unreachable (${x.message}): this device only, offline") }
            listOf(localInfo(e))
        }
    }

    override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
        val e = engine()
        val here = e != null && uuid == e.config.value.uuid
        val p = proxy()
        if (p != null && !(here && offline)) {
            try { return p.control(uuid, action, args, timeoutMs) } catch (x: CancellationException) { throw x
            } catch (x: Exception) { if (!here) throw x; offline = true }
        }
        if (!here) return ActionOutcome(uuid, action, false, error = if (p == null) "no proxy: only this device works offline" else "the proxy can't be reached: only this device works offline")
        return try {
            ActionOutcome(uuid, action, true, withTimeout(timeoutMs + 5_000) { e!!.run(action, args) })
        } catch (x: CancellationException) { throw x
        } catch (x: Exception) { ActionOutcome(uuid, action, false, error = x.message ?: x::class.simpleName) }
    }
}
