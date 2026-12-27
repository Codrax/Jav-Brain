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
import kotlin.test.assertTrue

// Owner: "I can tell it I received a 2fa code and to give it to me, so it looks at recent messages and gets them".
class SmsCodeTest {
    @Test fun readsTheRecentTexts() {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("ph", "phone", "phone", true, listOf("android-message"), listOf("android-message.list", "android-message.send")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"
                return ActionOutcome("", action, true, buildJsonObject {
                    put("messages", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                        put("from", "Google (22000)"); put("text", "G-482913 is your Google verification code."); put("ago", "2 min ago"); put("code", "482913") }))) })
            }
        }
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "phone", speculative = false), FakeLlm { listOf(
            """{"addressed": true, "say": "I can't read your codes.", "actions": [], "then": "listen"}""").getOrElse(n++) {
            """{"addressed": true, "say": "Your Google code is 482913.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input("Jav, I just got a 2FA code, give it to me")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        assertEquals("android-message.list {\"minutes\":30,\"limit\":5}", calls.single())
        val done = b.turns.value.first { it.status == "done" }
        assertTrue(done.decision!!.say.contains("482913"))
        // Owner: "when I ask it to read something specific, like a 2FA code, a copy pill should appear".
        val copy = done.suggestions.single { it.kind == "copy" }
        assertEquals("482913", (copy.args!!["text"] as JsonPrimitive).content)
        b.close()
    }

    private fun answer(heard: String, say: String): List<Suggestion> {
        val gw = object : DeviceGateway {
            override suspend fun devices() = emptyList<DeviceInfo>()
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("", action, false, error = "none")
        }
        val b = Supervisor(BrainConfig(deviceId = "pc", speculative = false), FakeLlm { """{"addressed": true, "say": "$say", "actions": [], "then": "listen"}""" },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input(heard)
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        return b.turns.value.first { it.status == "done" }.suggestions.also { b.close() }
    }

    @Test fun specificValuesGetACopyPill() {
        fun copied(heard: String, say: String) = answer(heard, say).firstOrNull { it.kind == "copy" }?.let { (it.args!!["text"] as JsonPrimitive).content }
        assertEquals("1Z999AA10123456784", copied("Jav, what's the tracking number?", "Your tracking number is 1Z999AA10123456784."))
        assertEquals("https://example.org/reset?t=1", copied("Jav, give me the link", "Here's the link: https://example.org/reset?t=1"))
        assertEquals("ana@example.org", copied("Jav, what's Ana's email address?", "It's ana@example.org."))
        assertEquals("+40 722 123 456", copied("Jav, what's Ana's phone number?", "Her phone number is +40 722 123 456."))
        assertEquals("7741", copied("Jav, what's the door code?", "The door code is 7741."))
        assertEquals(null, copied("Jav, how are you?", "I'm fine, thanks."))
        assertEquals(null, copied("Jav, how many planets are there?", "There are 8 planets."))
    }
}
