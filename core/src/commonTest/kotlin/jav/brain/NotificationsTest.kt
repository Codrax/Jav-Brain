package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "Jav will analyze the contents of the bucket … when … the owner is available … on the phone a summary
// notification … You can also just ask … to 'check for notifications' or to 'give you a recap/summary'".
class NotificationsTest {
    private class Net : BrainNetwork {
        val notes = mutableListOf(
            ProxyNote(1, "email", "email", "New email from Ana", "Dinner on Friday?", System.currentTimeMillis() - 600_000),
            ProxyNote(2, "matrix", "message", "New message from Bob", "Are you coming?", System.currentTimeMillis() - 60_000))
        override suspend fun claim(score: Double): WakeVerdict? = null
        override suspend fun notifications() = synchronized(notes) { notes.toList() }
        override suspend fun clearNotifications(upTo: Long): Boolean { synchronized(notes) { notes.removeAll { it.id <= upTo } }; return true }
    }
    private val noDevices = object : DeviceGateway {
        override suspend fun devices() = emptyList<DeviceInfo>()
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("", action, false, error = "none")
    }
    private fun brain(net: Net, llm: FakeLlm, clock: () -> Long = System::currentTimeMillis) =
        Supervisor(BrainConfig(speculative = false), llm, { noDevices }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, clock, { "now" }, network = { net })

    @Test fun checkMyNotifications() = runBlocking {
        val net = Net()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Ana asked about dinner, Bob asked if you're coming.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "Nothing new.", "actions": [], "then": "listen"}"""
        }
        val b = brain(net, llm)
        b.start(); b.input("Jav, check my notifications")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(llm.prompts.any { p -> p.messages.any { "New email from Ana" in it.content && it.content.startsWith("Results:") } }, llm.prompts.last().messages.last().content)
        assertTrue(net.notes.isEmpty(), "cleared once heard")
    }

    @Test fun backOnThePhoneIsASummaryNotification() = runBlocking {
        val net = Net()
        val b = brain(net, FakeLlm { """{"addressed": true, "say": "ok", "actions": [], "then": "listen"}""" })
        var lastIn = System.currentTimeMillis() - 3_600_000
        b.lastInput = { lastIn }
        var shown: Pair<String, String>? = null
        b.recapNotify = { t, x -> shown = t to x }
        b.start()
        delay(2_600)   // the first check: away
        lastIn = System.currentTimeMillis()
        withTimeout(20_000) { while (shown == null) delay(50) }
        assertEquals("2 new while you were away", shown!!.first)
        assertTrue("Dinner on Friday?" in shown!!.second)
        assertTrue(net.notes.isEmpty())
    }

    @Test fun backOnThePcIsSaid() = runBlocking {
        val net = Net()
        val b = brain(net, FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Ana wrote about dinner.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "actions": [], "then": "listen"}""" })
        var lastIn = System.currentTimeMillis() - 3_600_000
        b.lastInput = { lastIn }
        b.start()
        delay(2_600)
        lastIn = System.currentTimeMillis()
        withTimeout(25_000) { while (b.turns.value.none { it.source == "recap" && it.status == "done" }) delay(50) }
        assertTrue(net.notes.isEmpty())
    }
}
