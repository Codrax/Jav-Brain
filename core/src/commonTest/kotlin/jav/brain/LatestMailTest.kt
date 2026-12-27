package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "check my latest emails for a login code … it literally performs a search for 'login code' … it should decide based
// on title which has a login code"; "latest emails does not mean search all of them".
class LatestMailTest {
    private fun run(heard: String, first: String): List<String> {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("em", "email", "email", true, listOf("email"), listOf("email.viewemails", "email.read")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"
                return when (action) {
                    "email.viewemails" -> ActionOutcome("", action, true, buildJsonObject { put("emails", JsonArray(listOf(
                        buildJsonObject { put("id", "w-1"); put("from", "Shop"); put("subject", "Your order shipped") },
                        buildJsonObject { put("id", "w-2"); put("from", "GitHub"); put("subject", "[GitHub] Please verify your device"); put("account", "work") },
                        buildJsonObject { put("id", "w-3"); put("from", "Ana"); put("subject", "Lunch?") }))) })
                    else -> ActionOutcome("", action, true, buildJsonObject { put("email", buildJsonObject { put("text", "Verification code: 551204") }) })
                }
            }
        }
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "pc", speculative = false), FakeLlm { listOf(first).getOrElse(n++) {
            """{"addressed": true, "say": "Your code is 551204.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input(heard)
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        b.close()
        return calls
    }

    @Test fun codeInTheLatestMail() {
        val calls = run("Jav, check my latest emails for a login code",
            """{"addressed": true, "say": "Checking.", "actions": [{"device": "email", "action": "email.viewemails", "args": {"search": "login code"}}], "then": "continue"}""")
        assertEquals("email.viewemails {\"limit\":10}", calls.first())
        assertEquals("email.read {\"email\":\"w-2\",\"account\":\"work\"}", calls[1])
    }

    @Test fun latestIsNotASearch() {
        val calls = run("Jav, read me my latest emails",
            """{"addressed": true, "say": "Checking.", "actions": [{"device": "email", "action": "email.viewemails", "args": {"search": "latest"}}], "then": "continue"}""")
        assertEquals("email.viewemails {\"limit\":5}", calls.single())
        // Asked for words: still searched.
        val asked = run("Jav, search my emails about the invoice",
            """{"addressed": true, "say": "Checking.", "actions": [{"device": "email", "action": "email.viewemails", "args": {"search": "invoice"}}], "then": "continue"}""")
        assertTrue(asked.single().contains("invoice"))
    }
}
