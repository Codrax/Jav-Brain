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

// Owner: "tell it to start recording … a small voice record widget … transcribe the note … play a voice note = open it".
class VoiceNotesTest {
    private val note = "/home/o/Documents/Voice Notes/Voice note 2026-12-27 14-05.wav"

    private class Gw(val note: String) : DeviceGateway {
        val calls = mutableListOf<String>()
        @Volatile var recording = false
        @Volatile var polls = 0
        override suspend fun devices() = listOf(DeviceInfo("pc", "desktop", "computer", true, listOf("launch", "voice"),
            listOf("launch.app", "launch.open", "voice.record", "voice.stop", "voice.status", "voice.transcribe", "voice.transcribestatus", "media.key")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            if (action != "voice.status" && action != "voice.transcribestatus") calls += "$action $args"
            val d = when (action) {
                "voice.record" -> { recording = true; buildJsonObject { put("recording", true); put("name", note.substringAfterLast('/')); put("path", note) } }
                "voice.stop" -> { recording = false; buildJsonObject { put("saved", note); put("path", note); put("seconds", 12); put("length", "12 seconds") } }
                "voice.status" -> buildJsonObject { put("recording", recording); if (recording) { put("path", note); put("seconds", 3); put("for", "3 seconds") } else put("last_note", note) }
                "voice.transcribe" -> buildJsonObject { put("id", "t1"); put("name", note.substringAfterLast('/')); put("transcript", note.replace(".wav", ".txt")); put("state", "running"); put("percent", 10) }
                "voice.transcribestatus" -> { polls++; buildJsonObject { put("transcriptions", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                    put("id", "t1"); put("state", if (polls >= 2) "done" else "running"); put("percent", if (polls >= 2) 100 else 50) }))) } }
                else -> buildJsonObject { put("done", true) }
            }
            return ActionOutcome("", action, true, d)
        }
    }

    private fun brain(gw: Gw, plans: List<String>): Supervisor {
        var n = 0
        return Supervisor(BrainConfig(deviceId = "desktop", speculative = false), FakeLlm { plans.getOrElse(n++) { """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" }).also { it.start() }
    }

    private fun Supervisor.waitDone(count: Int) = runBlocking { withTimeout(8_000) { while (turns.value.count { it.status == "done" } < count) delay(10) } }

    @Test fun recordStopTranscribePlay() {
        val gw = Gw(note)
        val b = brain(gw, listOf(
            """{"addressed": true, "say": "Recording.", "actions": [{"device": "desktop", "action": "voice.record", "args": {"folder": ""}}], "then": "listen"}""",
            """{"addressed": true, "say": "Saved.", "actions": [{"device": "desktop", "action": "voice.stop", "args": {}}], "then": "listen"}""",
            """{"addressed": true, "say": "Transcribing it.", "actions": [{"device": "desktop", "action": "voice.transcribe", "args": {"path": "", "to": ""}}], "then": "listen"}""",
            """{"addressed": true, "say": "Playing.", "actions": [{"device": "desktop", "action": "media.key", "args": {"key": "play"}}], "then": "listen"}""",
        ))
        b.input("Jav, start recording"); b.waitDone(1)
        val rec = b.jobs.value.single { it.kind == "recording" }
        assertEquals("running", rec.state); assertEquals(note, rec.path)
        assertTrue(rec.key in b.turns.value.first { it.status == "done" }.jobs, "the widget is on the turn")
        runBlocking { withTimeout(5_000) { while (b.jobs.value.single { it.kind == "recording" }.detail.isEmpty()) delay(20) } }   // polled: the timer runs from the device's count
        b.input("Jav, stop recording"); b.waitDone(2)
        assertEquals("done", b.jobs.value.single { it.kind == "recording" }.state)
        b.input("Jav, transcribe it"); b.waitDone(3)
        runBlocking { withTimeout(8_000) { while (b.jobs.value.single { it.kind == "transcribe" }.state != "done") delay(20) } }
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.source == "job" }) delay(20) } }
        assertTrue(b.turns.value.first { it.source == "job" }.decision!!.say.contains("transcribed"))
        b.input("Jav, play the voice note"); runBlocking { withTimeout(8_000) { while (gw.calls.none { it.startsWith("launch.open") }) delay(20) } }
        assertEquals("launch.open {\"path\":\"$note\"}", gw.calls.last())
        b.close()
    }
}
