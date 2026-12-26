package jav.brain

import jav.dcm.Capability
import jav.dcm.DcmConfig
import jav.dcm.DcmEngine
import jav.link.TlsIdentity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Offline (owner): no proxy, or it's down → this device alone, its actions run in the app. */
class LocalDeviceTest {
    private fun engine(): DcmEngine {
        val dir = kotlin.io.path.createTempDirectory("jav-local").toFile()
        val ping = object : Capability("echo", "Echo", "test") {
            override val actions: Map<String, suspend (JsonObject) -> JsonObject> = mapOf("say" to { a: JsonObject -> buildJsonObject { put("said", a["text"] ?: JsonPrimitive("")) } })
        }
        val cfg = DcmConfig(uuid = "pc-1", name = "my-pc", key = "k", capabilities = mapOf("echo" to true))
        return DcmEngine(cfg, TlsIdentity.loadOrCreate(java.io.File(dir, "t.p12"), "t"), "linux", listOf(ping))
    }

    private val down = object : DeviceGateway {
        override suspend fun devices(): List<DeviceInfo> = error("connection refused")
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome = error("connection refused")
    }

    @Test fun noProxyMeansThisDeviceAlone() = runBlocking {
        val e = engine()
        val g = WithLocalDevice({ null }, { e })
        val d = g.devices().single()
        assertEquals("my-pc", d.name); assertTrue(d.connected); assertTrue("echo.say" in d.actions)
        val r = g.control("pc-1", "echo.say", buildJsonObject { put("text", JsonPrimitive("hi")) })
        assertTrue(r.ok); assertEquals("\"hi\"", r.data!!["said"].toString())
        val other = g.control("phone-9", "echo.say", JsonObject(emptyMap()))
        assertEquals(false, other.ok)
    }

    @Test fun proxyDownFallsBackToThisDevice() = runBlocking {
        val e = engine()
        val g = WithLocalDevice({ down }, { e })
        assertEquals(listOf("my-pc"), g.devices().map { it.name })
        assertTrue(g.control("pc-1", "echo.say", buildJsonObject { put("text", JsonPrimitive("x")) }).ok)
    }
}
