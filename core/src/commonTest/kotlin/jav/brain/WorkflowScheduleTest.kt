package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "auto run … at times … pick on which AI devices the workflow is auto ran … jav will only run that workflow if
// the device matches".
class WorkflowScheduleTest {
    private class Gw(val list: String) : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(
            DeviceInfo("me", "Jav PC", "linux", true, listOf("ai"), listOf("ai.tell", "ai.ask")),
            DeviceInfo("ph", "Jav phone", "android", true, listOf("ai"), listOf("ai.tell", "ai.ask")),
            DeviceInfo("u1", "PC", "linux", true, listOf("media"), listOf("media.key")),
            DeviceInfo("w1", "workflows", "workflows", true, listOf("workflows"), listOf("workflows.run", "workflows.list", "workflows.schedule", "workflows.devices")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            synchronized(calls) { calls += "$action $args" }
            return when (action) {
                "workflows.list" -> ActionOutcome("workflows", action, true, Json.parseToJsonElement(list) as JsonObject)
                "workflows.run" -> ActionOutcome("workflows", action, true, Json.parseToJsonElement(
                    """{"name": ${args["name"]}, "lines": ["1. Pause"], "steps": [{"type": "action", "action": "media.key", "device": "PC", "args": {"key": "pause"}}], "devices": ["me"]}""") as JsonObject)
                "workflows.schedule", "workflows.devices" -> ActionOutcome("workflows", action, true, buildJsonObject {
                    put("name", JsonPrimitive("Morning")); put("devices", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("me"))))
                    put("auto", buildJsonObject { put("cron", JsonPrimitive("0 8 * * 1-5")); put("enabled", JsonPrimitive(true)) }) })
                else -> ActionOutcome("PC", action, true, buildJsonObject { put("done", JsonPrimitive(true)) })
            }
        }
    }

    /** Monday 28 December 2026, 08:00:10 local time, ticking with the real clock. */
    private val start = java.time.LocalDateTime.of(2026, 12, 28, 8, 0, 10).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun brain(gw: Gw, llm: FakeLlm): Supervisor {
        val real0 = System.currentTimeMillis()
        return Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { start + System.currentTimeMillis() - real0 }, { "now" },
            selfUuid = { "me" })
    }

    private val doneLlm = FakeLlm { """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" }

    @Test fun dueWorkflowsRunOnTheirJavs() = runBlocking {
        val gw = Gw("""{"workflows": [
            {"name": "Morning", "steps": 1, "devices": ["me"], "auto": {"cron": "0 8 * * 1-5", "enabled": true}},
            {"name": "Phone only", "steps": 1, "devices": ["ph"], "auto": {"cron": "0 8 * * *", "enabled": true}},
            {"name": "Switched off", "steps": 1, "devices": ["me"], "auto": {"cron": "0 8 * * *", "enabled": false}},
            {"name": "Not now", "steps": 1, "devices": ["me"], "auto": {"cron": "30 9 * * *", "enabled": true}},
            {"name": "Anywhere", "steps": 1, "auto": {"cron": "0 8 * * *", "enabled": true}}]}""")
        val b = brain(gw, doneLlm)
        b.start()
        withTimeout(8_000) { while (synchronized(gw.calls) { gw.calls.none { it.startsWith("media.key") } }) delay(20) }
        delay(300)
        val runs = synchronized(gw.calls) { gw.calls.filter { it.startsWith("workflows.run") } }
        assertEquals(1, runs.size, runs.toString())
        assertTrue("Morning" in runs.single())
        assertEquals("schedule", b.turns.value.last().source)
    }

    @Test fun startAndReturnTriggers() = runBlocking {
        val gw = Gw("""{"workflows": [
            {"name": "Hello", "steps": 1, "devices": ["me"], "auto": {"cron": "", "enabled": true, "on": "start"}},
            {"name": "Welcome back", "steps": 1, "devices": ["me"], "auto": {"cron": "", "enabled": true, "on": "return"}}]}""")
        val b = brain(gw, doneLlm)
        val real0 = System.currentTimeMillis()
        var lastIn = start - 3_600_000L   // away an hour
        b.lastInput = { lastIn }
        b.start()
        withTimeout(8_000) { while (synchronized(gw.calls) { gw.calls.none { it.startsWith("workflows.run") } }) delay(20) }
        delay(500)
        assertEquals(listOf("Hello"), synchronized(gw.calls) { gw.calls.filter { it.startsWith("workflows.run") }.map { it.substringAfter("\"name\":\"").substringBefore("\"") } })
        lastIn = start + System.currentTimeMillis() - real0   // back now
        withTimeout(25_000) { while (synchronized(gw.calls) { gw.calls.count { it.startsWith("workflows.run") } } < 2) delay(50) }
        assertTrue(synchronized(gw.calls) { gw.calls.filter { it.startsWith("workflows.run") }.last() }.contains("Welcome back"))
    }

    @Test fun notThisJavsWorkflow() = runBlocking {
        val gw = Gw("""{"workflows": [{"name": "Phone only", "steps": 1, "devices": ["ph"]}]}""")
        val b = brain(gw, doneLlm)
        b.start(); b.input("Jav, run the phone only workflow")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(synchronized(gw.calls) { gw.calls.none { it.startsWith("workflows.run") } }, gw.calls.toString())
        val said = b.turns.value.first().let { t -> t.steps.lastOrNull { it.say.isNotBlank() }?.say ?: t.decision?.say.orEmpty() }
        assertTrue("Jav phone" in said, said)
    }

    @Test fun scheduleFromWords() = runBlocking {
        val gw = Gw("""{"workflows": []}""")
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "workflows", "action": "workflows.schedule", "args": {"name": "Morning", "when": "every weekday at 8 am"}}, {"device": "workflows", "action": "workflows.devices", "args": {"name": "Morning", "devices": "this Jav, the phone"}}]}"""
            else """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, run my morning workflow automatically every weekday at 8 am, here and on the phone")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val sch = synchronized(gw.calls) { gw.calls.first { it.startsWith("workflows.schedule") } }
        assertTrue("\"cron\":\"0 8 * * 1-5\"" in sch && "\"enabled\":true" in sch, sch)
        val dv = synchronized(gw.calls) { gw.calls.first { it.startsWith("workflows.devices") } }
        assertTrue("[\"me\",\"ph\"]" in dv, dv)
        // The model reads the schedule in words, not cron.
        assertTrue(llm.prompts.any { p -> p.messages.any { "Every weekday at 08:00" in it.content } })
    }

    @Test fun triggerWords() = runBlocking {
        val gw = Gw("""{"workflows": []}""")
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "workflows", "action": "workflows.schedule", "args": {"name": "Morning", "when": "when I come back to my desk"}}]}"""
            else """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, do my morning workflow when I come back to my desk")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val sch = synchronized(gw.calls) { gw.calls.first { it.startsWith("workflows.schedule") } }
        assertTrue("\"on\":\"return\"" in sch, sch)
    }
}
