package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

// Owner's log: "read the full text" → "Alex said: 'wanna make andreis old ideea... [full text]'", three times.
class FullTextTest {
    private val said = mutableListOf<String>()
    private fun run(vararg plans: String): Supervisor {
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("m", "matrix", "chats", true, listOf("message"), listOf("message.readchat")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("", action, true, buildJsonObject {
                put("messages", JsonArray(listOf("wanna make andreis old ideea", "we make cool bases with traps").map { t ->
                    buildJsonObject { put("from", JsonPrimitive("Alex")); put("text", JsonPrimitive(t)) } }))
            })
        }
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "desktop", speculative = false), FakeLlm { plans.getOrElse(n++) { """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") said += d.text } },
            { System.currentTimeMillis() }, { "now" })
        b.start()
        return b
    }

    @Test fun theRealWordsNotAPlaceholder() {
        val b = run(
            """{"addressed": true, "say": "Reading.", "actions": [{"device": "matrix", "action": "message.readchat", "args": {"chat": "Alex"}}], "then": "continue"}""",
            """{"addressed": true, "say": "Alex suggested a game.", "actions": [], "then": "listen"}""",
            """{"addressed": true, "say": "Alex said: 'wanna make andreis old ideea... [full text]'.", "actions": [], "then": "listen"}""")
        b.input("Jav, what did Alex write?")
        runBlocking { withTimeout(5_000) { while (b.turns.value.count { it.status == "done" } < 1) delay(10) } }
        b.input("Read the full text")
        runBlocking { withTimeout(5_000) { while (b.turns.value.count { it.status == "done" } < 2) delay(10) } }
        assertEquals("Alex wrote: wanna make andreis old ideea. we make cool bases with traps.", said.last().replace("\n", " ").replace(Regex("\\s+"), " "))
    }

    @Test fun nothingReadSaysSo() {
        val b = run("""{"addressed": true, "say": "Here: [message].", "actions": [], "then": "listen"}""")
        b.input("Jav, read me the message in full")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        assertEquals("I don't have that text any more. Ask me to read it again and I'll fetch it.", said.last())
    }
}
