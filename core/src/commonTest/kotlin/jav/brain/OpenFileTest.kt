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

// Owner: "refuses to open a file or a folder, instead opening gwenview by itself … and other random apps".
class OpenFileTest {
    private class Gw : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(DeviceInfo("pc", "desktop", "computer", true, listOf("launch", "filesystem"),
            listOf("launch.app", "launch.open", "filesystem.search")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$action $args"
            return if (action == "filesystem.search") ActionOutcome("", action, true, buildJsonObject {
                put("files", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("path", JsonPrimitive("/home/o/Downloads/cat.jpg")) }))) })
            else ActionOutcome("", action, true, buildJsonObject { put("done", JsonPrimitive(true)) })
        }
    }
    private fun run(gw: Gw, say: String, vararg plans: String) {
        var n = 0
        val b = Supervisor(BrainConfig(deviceId = "desktop", speculative = false), FakeLlm { plans.getOrElse(n++) { """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input(say)
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
    }

    @Test fun theFileNotAnApp() {
        val gw = Gw()
        run(gw, "Jav, find the cat picture in my downloads and open the file",
            """{"addressed": true, "say": "Looking.", "actions": [{"device": "desktop", "action": "filesystem.search", "args": {"query": "cat"}}], "then": "continue"}""",
            """{"addressed": true, "say": "Opening it.", "actions": [{"device": "desktop", "action": "launch.app", "args": {"name": "gImageReader"}}], "then": "listen"}""")
        assertEquals("launch.open {\"path\":\"/home/o/Downloads/cat.jpg\"}", gw.calls.last())
    }

    @Test fun aFolderAndFileUrls() {
        val gw = Gw()
        run(gw, "Jav, open my downloads folder", """{"addressed": true, "say": "Opening.", "actions": [{"device": "desktop", "action": "launch.app", "args": {"name": "Kitty"}}], "then": "listen"}""")
        assertEquals("launch.open {\"path\":\"~/Downloads\"}", gw.calls.single())
        val g2 = Gw()
        run(g2, "Jav, open the picture", """{"addressed": true, "say": "Opening.", "actions": [{"device": "desktop", "action": "browser.open", "args": {"url": "file:///home/o/a%20b.jpg"}}], "then": "listen"}""")
        assertEquals("launch.open {\"path\":\"/home/o/a b.jpg\"}", g2.calls.single())
    }

    @Test fun anAppByNameStays() {
        val gw = Gw()
        run(gw, "Jav, open the file in GIMP", """{"addressed": true, "say": "Opening.", "actions": [{"device": "desktop", "action": "launch.app", "args": {"name": "GIMP"}}], "then": "listen"}""")
        assertEquals("launch.app {\"name\":\"GIMP\"}", gw.calls.single())
    }

    // Owner: "I just told it to analyse a picture and it told me it can't, add it the ability to analyse images".
    @Test fun analyseThePicture() {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("pc", "desktop", "computer", true, listOf("filesystem"), listOf("filesystem.search", "filesystem.read")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"
                return if (action == "filesystem.search") ActionOutcome("", action, true, buildJsonObject {
                    put("files", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("path", JsonPrimitive("/home/o/Downloads/cat.jpg")) }))) })
                else ActionOutcome("", action, true, buildJsonObject { put("base64", JsonPrimitive("/9j/4AAQ")) })
            }
        }
        var seen: ByteArray? = null
        var n = 0
        val inner = FakeLlm { listOf(
            """{"addressed": true, "say": "Looking.", "actions": [{"device": "desktop", "action": "filesystem.search", "args": {"query": "cat"}}], "then": "continue"}""",
            """{"addressed": true, "say": "I can't analyse pictures.", "actions": [], "then": "listen"}""").getOrElse(n++) { """{"addressed": true, "say": "It's a cat.", "actions": [], "then": "listen"}""" } }
        val llm = object : Llm by inner {
            override val canSee = true
            override suspend fun see(image: ByteArray, question: String): String { seen = image; return "A grey cat on a sofa." }
        }
        val b = Supervisor(BrainConfig(deviceId = "desktop", speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
        b.start(); b.input("Jav, find the cat picture and analyse it")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        assertEquals(6, seen?.size, calls.toString())
        assertTrue(inner.prompts.any { p -> p.messages.last().content.let { "grey cat" in it } }, "the model got what was seen")
    }
}
