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
        assertTrue(b.turns.value.first { it.status == "done" }.decision!!.say.contains("482913"))
        b.close()
    }
}
