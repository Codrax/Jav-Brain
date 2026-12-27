package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Owner: "Can I tell Jav to silence the other Javs for a certain time? And they silence for that time only if the current
// state was not listening"; "Also you should be able to unmute".
class QuietOthersTest {
    private val calls = mutableListOf<String>()
    private val gw = object : DeviceGateway {
        override suspend fun devices() = listOf(
            DeviceInfo("p1", "Jav on Phone", "brain", true, listOf("ai"), listOf("ai.tell", "ai.quiet", "ai.unquiet")),
            DeviceInfo("p2", "Jav on Laptop", "brain", true, listOf("ai"), listOf("ai.tell", "ai.quiet", "ai.unquiet")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$uuid $action $args"
            return ActionOutcome(uuid, action, true, when {
                action == "ai.quiet" && uuid == "p1" -> buildJsonObject { put("quiet", JsonPrimitive(true)) }
                action == "ai.quiet" -> buildJsonObject { put("quiet", JsonPrimitive(false)); put("reason", JsonPrimitive("listening")) }
                uuid == "p1" -> buildJsonObject { put("unquiet", JsonPrimitive(true)) }
                else -> buildJsonObject { put("unquiet", JsonPrimitive(false)); put("reason", JsonPrimitive("it wasn't silenced")) }
            })
        }
    }
    private fun brain(plan: String = """{"addressed": true, "say": "Okay.", "actions": [], "then": "listen"}""") =
        Supervisor(BrainConfig(deviceId = "desktop", speculative = false), FakeLlm { plan }, { gw }, StaticKnowledge(Knowledge(personality = "p")),
            { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
    private fun Supervisor.reply(text: String): String {
        val n = turns.value.count { it.status == "done" }
        input(text)
        runBlocking { withTimeout(5_000) { while (turns.value.count { it.status == "done" } <= n) delay(10) } }
        return turns.value.first().decision?.say.orEmpty()
    }

    @Test fun silenceTheOthersOnlyWhenIdle() {
        val b = brain().also { it.start() }
        assertEquals("Silenced Phone for 15 minutes. Laptop was listening, so I left it on.", b.reply("Jav, silence the other Javs for 15 minutes"))
        assertTrue(calls.any { it.startsWith("p1 ai.quiet") && "15" in it })
        assertEquals("Phone is listening again. Laptop wasn't silenced.", b.reply("Jav, unmute the other Javs"))
    }

    @Test fun noTimeAsksForHowLong() {
        val b = brain().also { it.start() }
        assertEquals("For how long?", b.reply("Jav, mute all the other Javs"))
        assertEquals("Silenced Phone for an hour. Laptop was listening, so I left it on.", b.reply("an hour"))
    }

    @Test fun aBusyJavRefuses() = runBlocking {
        var quiet: String? = null
        val b = brain()
        b.appActions = mapOf("app.quiet" to { a -> quiet = (a["minutes"] as JsonPrimitive).content }, "app.unquiet" to { _ -> throw IllegalStateException("it wasn't silenced") })
        assertNull(b.quietFromPeer(10.0, "Jav on PC")); assertEquals("10.0", quiet)
        b.onEvent(BrainEvent("session", "s1", event = "wake"))   // listening
        assertEquals("listening", b.quietFromPeer(5.0, "Jav on PC"))
        assertEquals("it wasn't silenced", b.unquietFromPeer("Jav on PC"))
    }
}
