package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

// Owner: "it keeps trying to transcribe on the phone … it should not do actions on another device if they are available here
// and I did not mention (or it's not in the context) to use that device".
class PreferHereTest {
    private fun run(heard: String, plan: String): List<String> {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(
                DeviceInfo("pc", "codrut-desktop", "linux", true, listOf("voice"), listOf("voice.transcribe", "voice.status", "media.key")),
                DeviceInfo("ph", "S23", "android", true, listOf("voice"), listOf("voice.transcribe", "voice.status", "media.key")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$uuid $action"
                return ActionOutcome("", action, true, buildJsonObject { put("state", "done"); put("id", "1") })
            }
        }
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "codrut-desktop", speculative = false), FakeLlm { listOf(plan).getOrElse(n++) {
            """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input(heard)
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        b.close()
        return calls.filter { !it.endsWith("status") }
    }

    @Test fun runsWhereTheOwnerIs() {
        val plan = """{"addressed": true, "say": "Transcribing.", "actions": [{"device": "S23", "action": "voice.transcribe", "args": {"path": "~/Music/talk.mp3"}}], "then": "continue"}"""
        assertEquals("pc voice.transcribe", run("Jav, transcribe talk.mp3 in my Music folder", plan).first())
        // Named: stays.
        assertEquals("ph voice.transcribe", run("Jav, transcribe talk.mp3 on my phone", plan).first())
    }

    @Test fun musicFollowsWhatPlays() {
        val plan = """{"addressed": true, "say": "Paused.", "actions": [{"device": "S23", "action": "media.key", "args": {"key": "pause"}}], "then": "listen"}"""
        assertEquals("ph media.key", run("Jav, pause the music", plan).first())
    }

    // Owner: "find my CV, it should be somewhere in the sync folder" searched the whole home.
    @Test fun searchesTheFolderNamed() {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("pc", "codrut-desktop", "linux", true, listOf("filesystem"), listOf("filesystem.search")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"
                return ActionOutcome("", action, true, buildJsonObject { put("found", 0) })
            }
        }
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "codrut-desktop", speculative = false), FakeLlm { listOf(
            """{"addressed": true, "say": "Looking.", "actions": [{"device": "codrut-desktop", "action": "filesystem.search", "args": {"query": "CV", "path": ""}}], "then": "continue"}""").getOrElse(n++) {
            """{"addressed": true, "say": "Nothing there.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input("Hey Jav, please find my CV. It should be somewhere in the sync folder.")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        b.close()
        assertEquals("filesystem.search {\"query\":\"CV\",\"path\":\"~/sync\"}", calls.first())
    }

    // Owner: "I told it to play my latest note and it played music on my phone … playing an audio file or viewing an image means
    // opening the file" (after a restart, no recording known; the model pressed play on the phone, then typed into a terminal).
    @Test fun playingANoteOpensIt() {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(
                DeviceInfo("pc", "codrut-desktop", "linux", true, listOf("voice", "launch", "media"), listOf("voice.status", "launch.open", "media.key", "input.text")),
                DeviceInfo("ph", "S23", "android", true, listOf("media"), listOf("media.key")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$uuid $action $args"
                return ActionOutcome("", action, true, if (action == "voice.status") buildJsonObject { put("recording", "false"); put("last_note", "/home/c/Documents/Voice Notes/Voice note 1.m4a") } else buildJsonObject { })
            }
        }
        val b = Supervisor(BrainConfig(deviceId = "codrut-desktop", speculative = false), FakeLlm {
            """{"addressed": true, "say": "Playing your latest note.", "actions": [{"device": "S23", "action": "media.key", "args": {"key": "play"}}], "then": "listen"}""" },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input("Jav, play my latest note")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        b.close()
        assertEquals("pc voice.status {}", calls.first())
        assertEquals("pc launch.open {\"path\":\"/home/c/Documents/Voice Notes/Voice note 1.m4a\"}", calls[1])
        assertEquals(2, calls.size, calls.toString())
    }
}
