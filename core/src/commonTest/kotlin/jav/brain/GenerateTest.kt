package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GenerateTest {
    @Test fun passwordsHaveEveryKindAskedFor() {
        repeat(50) {
            val p = Generate.generate("password", length = "20").single()
            assertEquals(20, p.length)
            assertTrue(p.any { it.isLowerCase() } && p.any { it.isUpperCase() } && p.any { it.isDigit() } && p.any { !it.isLetterOrDigit() }, p)
        }
        val lower = Generate.generate("random string", 5, "12", "lowercase and numbers")
        assertEquals(5, lower.size)
        assertTrue(lower.all { s -> s.length == 12 && s.all { it.isLowerCase() || it.isDigit() } && s.any { it.isDigit() } }, lower.toString())
        assertTrue(Generate.generate("text", 3, "8", "uppercase").all { s -> s.all { it.isUpperCase() } })
        assertTrue(Generate.generate("password", 100).toSet().size == 100, "no repeats")
    }

    @Test fun uuidsNumbersAndWords() {
        val u = Generate.generate("UUIDs", 3)
        assertTrue(u.all { Regex("""^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$""").matches(it) }, u.toString())
        assertTrue(Generate.generate("number", 200, "5-10").all { it.toInt() in 5..10 })
        assertTrue(Generate.generate("number", 200, "between 1 and 3").map { it.toInt() }.toSet() == setOf(1, 2, 3))
        assertEquals(6, Generate.generate("pin", length = "6").single().length)
        assertTrue(Generate.generate("names", 10).all { ' ' in it })
        assertEquals("language", Generate.normalize("random languages"))
        assertEquals("place", Generate.normalize("locations"))
        assertEquals("last name", Generate.normalize("surnames"))
        assertFailsWith<Generate.GenerateException> { Generate.generate("airplane") }
    }

    private class FileGateway : DeviceGateway {
        val files = mutableMapOf<String, String>()
        override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("filesystem"), listOf("filesystem.create", "launch.open")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            val path = (args["path"] as JsonPrimitive).contentOrNull!!
            files[path] = (args["text"] as JsonPrimitive).contentOrNull!!
            return ActionOutcome("PC", action, true, buildJsonObject { put("path", JsonPrimitive(path.replace("~", "/home/me"))) })
        }
    }

    // Owner: "if I ask it to do it 100 times and write each one as a line in a file, it should be able to do that".
    @Test fun aHundredPasswordsInAFile() = runBlocking {
        val gw = FileGateway()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Saved them.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "this Jav", "action": "random.generate", "args": {"kind": "password", "count": "100", "length": "16", "chars": "", "file": "~/passwords.txt"}}]}"""
        }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, make 100 passwords and put them in passwords.txt in my home folder")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val lines = gw.files.getValue("~/passwords.txt").trimEnd().lines()
        assertEquals(100, lines.size); assertTrue(lines.all { it.length == 16 })
        val results = llm.prompts.last().messages.last().content
        assertTrue("100 lines in /home/me/passwords.txt" in results, results)
        assertTrue(b.turns.value.first().suggestions.any { it.kind == "action" && it.text == "passwords.txt" }, b.turns.value.first().suggestions.toString())
    }

    // The 4B made the passwords and a separate empty file: the file goes to random.generate.
    @Test fun aSeparateCreateBecomesTheGeneratorsFile() = runBlocking {
        val gw = FileGateway()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Saved them.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "this Jav", "action": "random.generate", "args": {"kind": "password", "count": "100", "length": "12", "chars": "", "file": ""}}, {"device": "PC", "action": "filesystem.create", "args": {"path": "~/Downloads/pw.txt", "text": ""}}]}"""
        }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, make 100 passwords and write them to pw.txt in Downloads")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(100, gw.files.getValue("~/Downloads/pw.txt").trimEnd().lines().size)
        assertEquals(1, gw.files.size)
    }
}

class CloseAllWindowsTest {
    private class WinGateway : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("window"), listOf("window.list", "window.close")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$action $args"
            return if (action == "window.list") ActionOutcome("PC", action, true, kotlinx.serialization.json.Json.parseToJsonElement(
                """{"current": 1, "windows": [{"app": "kate", "title": "notes.txt", "desktops": [1], "minimized": false},
                    {"app": "firefox", "title": "News", "desktops": [1], "minimized": false},
                    {"app": "dolphin", "title": "Home", "desktops": [2], "minimized": false}]}""") as JsonObject)
            else ActionOutcome("PC", action, true, buildJsonObject { put("closed", JsonPrimitive(1)) })
        }
    }

    // Owner: "when I say close all my windows it should get all the visible ones then close them".
    @Test fun closeAllListsFirst() = runBlocking {
        val gw = WinGateway()
        val llm = FakeLlm { p ->
            val last = p.messages.last().content
            when {
                last.startsWith("Results:") && "kate" in last -> """{"addressed": true, "say": "Closed them.", "then": "listen", "actions": [{"device": "PC", "action": "window.close", "args": {"match": "kate"}}, {"device": "PC", "action": "window.close", "args": {"match": "firefox"}}]}"""
                last.startsWith("Results:") -> """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
                else -> """{"addressed": true, "say": "", "then": "listen", "actions": [{"device": "PC", "action": "window.close", "args": {"match": "all"}}]}"""
            }
        }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, close all my windows")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.first().startsWith("window.list"), gw.calls.toString())
        assertTrue(gw.calls.none { "\"all\"" in it }, gw.calls.toString())
        val seen = llm.prompts.map { it.messages.last().content }.first { it.startsWith("Results:") }
        assertTrue("Visible: kate: notes.txt; firefox: News. Not visible: dolphin: Home (desktop 2)" in seen, seen)
        assertEquals(listOf("window.close {\"match\":\"kate\"}", "window.close {\"match\":\"firefox\"}"), gw.calls.drop(1))
    }
}

class DestructiveGuardTest {
    private class Gw : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("filesystem", "process"), listOf("filesystem.delete", "filesystem.write", "process.kill")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$action $args"; return ActionOutcome("PC", action, true, buildJsonObject { put("ok", JsonPrimitive(true)) })
        }
    }

    private fun run(heard: String, action: String, args: String): List<String> = runBlocking {
        val gw = Gw()
        val llm = FakeLlm { p -> if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "Okay.", "then": "continue", "actions": [{"device": "PC", "action": "$action", "args": $args}]}""" }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input(heard)
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        gw.calls
    }

    @Test fun deleteNeedsTheWordAndNeverHome() {
        assertEquals(1, run("Jav, delete old.txt in Downloads", "filesystem.delete", """{"path": "~/Downloads/old.txt"}""").size)
        assertTrue(run("Jav, open old.txt", "filesystem.delete", """{"path": "~/Downloads/old.txt"}""").isEmpty())
        assertTrue(run("Jav, delete everything in my home", "filesystem.delete", """{"path": "~", "recursive": true}""").isEmpty())
        assertTrue(run("Jav, delete it all", "filesystem.delete", """{"path": "/home/me/"}""").isEmpty())
    }

    @Test fun severalDeletesBecomeOne() = runBlocking {
        val gw = Gw()
        val llm = FakeLlm { p -> if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "PC", "action": "filesystem.delete", "args": {"path": "~/a.txt"}}, {"device": "PC", "action": "filesystem.delete", "args": {"path": "~/b.txt"}}]}""" }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, delete a.txt and b.txt")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("""filesystem.delete {"paths":["~/a.txt","~/b.txt"]}"""), gw.calls)
    }

    @Test fun writeAndKillNeedTheirWords() {
        assertEquals(1, run("Jav, replace notes.txt with hello", "filesystem.write", """{"path": "~/notes.txt", "text": "hello"}""").size)
        assertTrue(run("Jav, what's in notes.txt", "filesystem.write", """{"path": "~/notes.txt", "text": ""}""").isEmpty())
        assertEquals(1, run("Jav, kill process 4242", "process.kill", """{"pid": 4242}""").size)
        assertTrue(run("Jav, what's running", "process.kill", """{"pid": 4242}""").isEmpty())
    }
}

class ReadFileTest {
    /** Owner: "Show me the full text." read the file with then=listen, and the turn ended before the model saw the text. */
    @Test fun aReadWithListenGetsAnotherStep() = runBlocking {
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("filesystem"), listOf("filesystem.read")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) =
                ActionOutcome("PC", action, true, buildJsonObject { put("path", JsonPrimitive("~/penguins.txt")); put("text", JsonPrimitive("Penguins can't fly.")) })
        }
        var sawText = false
        val llm = FakeLlm { p -> val last = p.messages.last().content
            if (last.startsWith("Results:")) { sawText = "Penguins can't fly." in last; """{"addressed": true, "say": "It says: Penguins can't fly.", "actions": [], "then": "listen"}""" }
            else """{"addressed": true, "say": "Here is the full text.", "then": "listen", "actions": [{"device": "PC", "action": "filesystem.read", "args": {"path": "~/penguins.txt"}}]}""" }
        val b = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, show me the full text of penguins.txt")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(sawText)
        assertEquals("It says: Penguins can't fly.", b.turns.value.first().decision?.say)
    }
}

class ClipboardShareFromTest {
    /** Owner: "tell the phone to copy the contents of the clipboard to the computer" read the PC's (from didn't match). */
    @Test fun fromThePhoneReadsThePhone() = runBlocking {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(
                DeviceInfo("u1", "codrut-desktop", "linux", true, listOf("clipboard"), listOf("clipboard.get", "clipboard.set")),
                DeviceInfo("u2", "samsung SM-S911B", "android", true, listOf("clipboard"), listOf("clipboard.get", "clipboard.set")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$uuid $action"
                return ActionOutcome(uuid, action, true, buildJsonObject { if (action == "clipboard.get") put("text", JsonPrimitive("hi")) })
            }
        }
        val llm = FakeLlm { p -> if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "this Jav", "action": "clipboard.share", "args": {"from": "phone"}}]}""" }
        val b = Supervisor(BrainConfig(speculative = false, deviceId = "codrut-desktop"), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
        b.start(); b.input("Jav, copy the phone's clipboard to the computer")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("u2 clipboard.get", "u1 clipboard.set"), calls)
    }
}

class QuietMinutesTest {
    @Test fun timesSaid() {
        assertEquals(10.0, quietMinutes("Jav, be quiet for 10 minutes"))
        assertEquals(60.0, quietMinutes("mute yourself for an hour"))
        assertEquals(30.0, quietMinutes("stop listening for half an hour"))
        assertEquals(1440.0, quietMinutes("don't listen for a day"))
        assertEquals(120.0, quietMinutes("shut up for 2 hours"))
        assertEquals(null, quietMinutes("Jav, mute yourself"))
    }
}


class WorkflowsTest {
    private class WfGateway : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(
            DeviceInfo("u1", "PC", "linux", true, listOf("media", "filesystem"), listOf("media.key", "filesystem.create", "filesystem.read")),
            DeviceInfo("w1", "workflows", "workflows", true, listOf("workflows"), listOf("workflows.run", "workflows.export", "workflows.delete", "workflows.import", "workflows.list")),
        )
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$action $args"
            return when (action) {
                "workflows.run" -> ActionOutcome("workflows", action, true, kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"name": "Morning", "lines": ["1. Pause the music", "2. a", "3. b", "4. c", "5. d", "6. e", "7. Play the music"],
                       "steps": [{"type": "action", "action": "media.key", "device": "PC", "args": {"key": "pause"}}, {"text": "a"}, {"text": "b"}, {"text": "c"},
                                 {"text": "d"}, {"text": "e"}, {"type": "action", "action": "media.key", "args": {"key": "play"}}]}""") as JsonObject)
                "workflows.export" -> ActionOutcome("workflows", action, true, buildJsonObject {
                    put("name", JsonPrimitive("Morning")); put("file", JsonPrimitive("morning.json")); put("text", JsonPrimitive("{\"name\":\"Morning\"}\n")) })
                "workflows.list" -> ActionOutcome("workflows", action, true, kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"workflows": [{"name": "Wake PC", "steps": 2}, {"name": "Morning", "steps": 7}]}""") as JsonObject)
                "filesystem.read" -> ActionOutcome("PC", action, true, buildJsonObject { put("text", JsonPrimitive("{\"name\":\"Night\",\"steps\":[]}")) })
                "filesystem.create" -> ActionOutcome("PC", action, true, buildJsonObject { put("path", JsonPrimitive("/home/me/Downloads/morning.json")) })
                else -> ActionOutcome("PC", action, true, buildJsonObject { put("done", JsonPrimitive(true)) })
            }
        }
    }

    private fun brain(gw: DeviceGateway, llm: FakeLlm) = Supervisor(BrainConfig(speculative = false), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
        object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })

    // Owner: "run workflow morning" goes through every step, numbered; exact actions run without the model, steps in
    // words go to the model, and the model looks at the results at the end.
    @Test fun runDoesEveryStep() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { p ->
            val last = p.messages.last().content
            when {
                last.startsWith("Running the workflow") -> """{"addressed": true, "say": "Next song.", "then": "listen", "actions": [{"device": "PC", "action": "media.key", "args": {"key": "next"}}]}"""
                last.startsWith("The workflow is done") -> """{"addressed": true, "say": "Done.", "then": "listen", "actions": []}"""
                else -> """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "workflows", "action": "workflows.run", "args": {"name": "morning"}}]}"""
            }
        }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, run workflow morning")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val keys = gw.calls.filter { it.startsWith("media.key") }
        // 7 steps: 1 and 7 are actions (pause, play), 2–6 in words (each "next").
        assertEquals(listOf("pause", "next", "next", "next", "next", "next", "play"), keys.map { it.substringAfter("\"key\":\"").substringBefore("\"") }, gw.calls.toString())
        assertEquals(5, llm.prompts.count { it.messages.last().content.startsWith("Running the workflow") }, "only the steps in words ask the model")
        val labels = b.turns.value.first().steps.map { it.label }.filter { it.isNotEmpty() }
        assertEquals("1. Pause the music", labels.first()); assertEquals(7, labels.size)
        assertTrue("7. Play the music → " in llm.prompts.last().messages.last().content)
    }

    // Owner: "wait until something happens, with the AI checking": each check reads the device, the model says yes / no.
    @Test fun waitUntilAsksTheModel() = runBlocking {
        val gw = WfGateway()
        var checks = 0
        val llm = FakeLlm { p ->
            val last = p.messages.last().content
            when {
                last.startsWith("Condition:") -> if (++checks < 2) "no" else "yes"
                last.startsWith("Results:") -> """{"addressed": true, "say": "It stopped.", "then": "listen", "actions": []}"""
                else -> """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "this Jav", "action": "time.wait_until", "args": {"condition": "the music stopped", "check": "media.key", "device": "PC", "every": "3", "max": ""}}]}"""
            }
        }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, wait until the music stops")
        withTimeout(15_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(2, checks)
        assertTrue(b.turns.value.first().outcomes.any { it.action == "time.wait_until" && it.ok }, b.turns.value.first().outcomes.toString())
    }

    @Test fun parseSecondsReadsTimes() {
        assertEquals(30.0, parseSeconds("30")); assertEquals(120.0, parseSeconds("2 minutes")); assertEquals(90.0, parseSeconds("1m30s"))
        assertEquals(5400.0, parseSeconds("1.5 h")); assertEquals(null, parseSeconds("soon"))
    }

    @Test fun exportSavesAFile() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Saved.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "workflows", "action": "workflows.export", "args": {"name": "Morning", "path": ""}}]}"""
        }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, export my morning workflow to a file")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.any { it.startsWith("filesystem.create") && "~/Downloads/morning.json" in it }, gw.calls.toString())
        assertTrue("/home/me/Downloads/morning.json" in llm.prompts.last().messages.last().content)
    }

    // Owner: Jav couldn't import a workflow from a file it was told about.
    @Test fun importReadsTheFile() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Imported.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "workflows", "action": "workflows.import", "args": {"path": "~/Downloads/night.json", "name": ""}}]}"""
        }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, import the workflow in Downloads night.json")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.any { it.startsWith("filesystem.read") && "night.json" in it }, gw.calls.toString())
        assertTrue(gw.calls.any { it.startsWith("workflows.import") && "Night" in it && "path" !in it }, gw.calls.toString())
    }

    // Owner's log: with no import action, the 2B "read" https://example.com/wake-pc.json.
    @Test fun placeholderAddressesAreBlocked() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "", "action": "web.read", "args": {"url": "https://example.com/wake-pc.json"}}]}"""
        }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, import the workflow wake-pc.json")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(llm.prompts.none { p -> p.messages.any { it.content.contains("example.com") && it.content.startsWith("Results:") } },
            llm.prompts.last().messages.last().content)
    }

    // Owner's phone log: the 2B listed folders and apps for "run my Wake PC workflow", heard as "WakeBC".
    @Test fun runWorkflowGoesDirect() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { p ->
            val last = p.messages.last().content
            if (last.startsWith("The workflow is done")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else if (last.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "Opening your workflows.", "then": "continue", "actions": [{"device": "PC", "action": "filesystem.create", "args": {"path": "~", "text": ""}}]}"""
        }
        val b = brain(gw, llm)
        b.start(); b.input("Hey Jamie, please run my WakeBC workflow.")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.any { it.startsWith("workflows.run") && "Wake PC" in it }, gw.calls.toString())
        // Straight to the run: nothing the model planned ran before it (the fake run's text steps come after).
        assertEquals(listOf("workflows.list", "workflows.run"), gw.calls.take(2).map { it.substringBefore(" ") }, gw.calls.toString())
    }

    // Owner's log: offline, the 4B "ran" the workflow by opening kitty and typing into it.
    @Test fun noWorkflowsServerSaysSo() = runBlocking {
        val gw = object : DeviceGateway {
            val calls = mutableListOf<String>()
            override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("launch", "input"), listOf("launch.app", "input.text", "input.key")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"; return ActionOutcome("PC", action, true, buildJsonObject { put("done", JsonPrimitive(true)) })
            }
        }
        val llm = FakeLlm { """{"addressed": true, "say": "Running it.", "then": "listen", "actions": [{"device": "PC", "action": "launch.app", "args": {"name": "kitty"}}, {"device": "PC", "action": "input.text", "args": {"text": "workflows run wake-pc"}}]}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, run my Wake PC workflow")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.isEmpty(), gw.calls.toString())
        assertEquals("I can't reach your workflows right now.", b.turns.value.first().steps.first().say)
        // And typing into a terminal it just opened is refused.
        val llm2 = FakeLlm { p -> if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}"""
            else """{"addressed": true, "say": "", "then": "continue", "actions": [{"device": "PC", "action": "launch.app", "args": {"name": "kitty"}}, {"device": "PC", "action": "input.text", "args": {"text": "rm -rf x"}}]}""" }
        val b2 = brain(gw, llm2)
        b2.start(); b2.input("Jav, clean up my temp folder")
        withTimeout(5_000) { while (b2.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.none { it.startsWith("input.text") }, gw.calls.toString())
    }

    // Owner: "send a message to Jay on the computer" / "tell Jay on the PC …" never worked on the phone's 2B.
    @Test fun tellGoesToTheOtherJav() = runBlocking {
        val gw = object : DeviceGateway {
            val calls = mutableListOf<String>()
            override suspend fun devices() = listOf(
                DeviceInfo("p1", "samsung SM-S911B", "android", true, listOf("media"), listOf("media.key")),
                DeviceInfo("d1", "codrut-desktop", "linux", true, listOf("media"), listOf("media.key")),
                DeviceInfo("j1", "Jav on codrut-desktop", "brain", true, listOf("ai"), listOf("ai.tell", "ai.ask")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"; return ActionOutcome("Jav on codrut-desktop", action, true, buildJsonObject { put("done", JsonPrimitive(true)) })
            }
        }
        val llm = FakeLlm { """{"addressed": true, "say": "Okay.", "then": "listen", "actions": [{"device": "samsung SM-S911B", "action": "media.key", "args": {"key": "pause"}}]}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jay, tell Jay on the computer to pause the music")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(1, gw.calls.size, gw.calls.toString())
        assertTrue(gw.calls[0].startsWith("""ai.tell {"text":"pause the music""""), gw.calls.toString())
        b.input("Jay, send a message to Jay on the computer")
        withTimeout(5_000) { while (b.turns.value.size < 2 || b.turns.value.first().status != "done") delay(10) }
        assertEquals("What should I tell it?", b.turns.value.first().steps.first().say)
        b.input("dinner is ready")
        withTimeout(5_000) { while (b.turns.value.size < 3 || b.turns.value.first().status != "done") delay(10) }
        assertTrue(gw.calls.last().startsWith("""ai.tell {"text":"dinner is ready""""), gw.calls.toString())
    }

    // Owner: a copy pill for what a generator made; the model doesn't see the copy field.
    @Test fun generatedValuesGetACopyPill() = runBlocking {
        val gw = object : DeviceGateway {
            override suspend fun devices() = emptyList<DeviceInfo>()
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("x", action, false, error = "no")
        }
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "continue", "say": "", "actions": [{"device": "this Jav", "action": "random.generate", "args": {"kind": "uuid"}}]}"""
            else """{"addressed": true, "then": "listen", "say": "Here it is.", "actions": []}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, generate a uuid")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val pill = b.turns.value.first().suggestions.single { it.kind == "copy" }
        assertEquals("Copy", pill.text)
        assertTrue(Regex("^[0-9a-f-]{36}$").matches((pill.args!!["text"] as JsonPrimitive).content), pill.toString())
        assertTrue(llm.prompts.none { p -> p.messages.any { "\"copy\"" in it.content || "copy:" in it.content } })
        assertTrue(b.turns.value.first().suggestions.none { it.kind == "save" })
        // Owner's log: "generate me 10 passwords" and the model left the count out.
        n = 0
        val llm2 = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "continue", "say": "", "actions": [{"device": "this Jav", "action": "random.generate", "args": {"kind": "password"}}]}"""
            else """{"addressed": true, "then": "listen", "say": "Here are your 10 passwords.", "actions": []}""" }
        val b2 = brain(gw, llm2)
        b2.start(); b2.input("Jav, generate me 10 passwords")
        withTimeout(5_000) { while (b2.turns.value.firstOrNull()?.status != "done") delay(10) }
        val all = b2.turns.value.first().suggestions
        assertEquals(10, (all.single { it.kind == "copy" }.args!!["text"] as JsonPrimitive).content.lines().size)
        assertTrue(all.any { it.kind == "save" })
    }

    // Owner: "compose a message for me" → a Copy pill with the text itself.
    @Test fun composedTextGetsACopyPill() = runBlocking {
        val gw = object : DeviceGateway {
            override suspend fun devices() = emptyList<DeviceInfo>()
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("x", action, false, error = "no")
        }
        val llm = FakeLlm { """{"addressed": true, "then": "listen", "say": "Here's your message: \"Happy birthday, Ana! Have a great day.\"", "actions": []}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, write a birthday message for Ana")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val pill = b.turns.value.first().suggestions.single { it.kind == "copy" }
        assertEquals("Happy birthday, Ana! Have a great day.", (pill.args!!["text"] as JsonPrimitive).content)
    }

    // Owner: "it kept trying to use edittask" to mark a task done.
    @Test fun doneGoesToCompletetask() = runBlocking {
        val gw = object : DeviceGateway {
            val calls = mutableListOf<String>()
            override suspend fun devices() = listOf(DeviceInfo("p1", "samsung SM-S911B", "android", true, listOf("android"),
                listOf("android.edittask", "android.completetask", "android.viewtasks")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"; return ActionOutcome("samsung SM-S911B", action, true, buildJsonObject { put("task", JsonPrimitive("Feed the cat")) })
            }
        }
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "listen", "say": "Done.", "actions": [{"device": "samsung SM-S911B", "action": "android.edittask", "args": {"task": "feed the cat", "list": "", "title": "", "due": "", "reminder": "", "notes": "", "priority": "", "move_to": ""}}]}"""
            else """{"addressed": true, "then": "listen", "say": "Done.", "actions": []}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, mark feed the cat as done")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.first().startsWith("""android.completetask {"task":"feed the cat","done":"true""""), gw.calls.toString())
    }

    @Test fun bulletsAreNotSpoken() {
        val b = brain(object : DeviceGateway {
            override suspend fun devices() = emptyList<DeviceInfo>()
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) = ActionOutcome("x", action, false)
        }, FakeLlm { "" })
        assertEquals("You have 2 tasks: Feed the cat. Fix the house.", b.spokenList("You have 2 tasks:\n• Feed the cat\n• Fix the house"))
        assertEquals("Hi.", b.spokenList("Hi."))
    }

    // Owner: a download runs in the background; when it's done Jav speaks up again on its own, with a progress bar on the way.
    @Test fun downloadJobReactivatesJav() = runBlocking {
        var polls = 0
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("pc1", "codrut-desktop", "linux", true, listOf("download", "launch"),
                listOf("download.start", "download.status", "launch.open")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome = when (action) {
                "download.start" -> ActionOutcome("codrut-desktop", action, true, buildJsonObject { put("id", JsonPrimitive("d1")); put("name", JsonPrimitive("cachyos.iso")); put("path", JsonPrimitive("/home/c/Downloads/cachyos.iso")); put("size", JsonPrimitive("2.6 GB")) })
                else -> { polls++; val done = polls >= 2
                    ActionOutcome("codrut-desktop", action, true, buildJsonObject { put("downloads", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                        put("id", JsonPrimitive("d1")); put("name", JsonPrimitive("cachyos.iso")); put("path", JsonPrimitive("/home/c/Downloads/cachyos.iso"))
                        put("state", JsonPrimitive(if (done) "done" else "downloading")); put("percent", JsonPrimitive(if (done) 100 else 40)) }))) }) }
            }
        }
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "continue", "say": "", "actions": [{"device": "codrut-desktop", "action": "download.start", "args": {"url": "https://x.org/cachyos.iso", "to": ""}}]}"""
            else """{"addressed": true, "then": "listen", "say": "Downloading it now.", "actions": []}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, download https://x.org/cachyos.iso")
        withTimeout(5_000) { while (b.turns.value.lastOrNull()?.status != "done") delay(10) }
        assertEquals(1, b.turns.value.last().jobs.size)
        withTimeout(10_000) { while (b.turns.value.none { it.source == "job" }) delay(20) }
        val job = b.turns.value.first { it.source == "job" }
        assertTrue(job.decision!!.say.startsWith("cachyos.iso finished downloading to your Downloads folder"), job.decision!!.say)
        assertEquals(listOf("Open", "Show in folder"), job.suggestions.map { it.text })
        assertEquals("done", b.jobs.value.single().state)
    }

    // Owner: "since ask can be defined server side, no need to confirm actions for send on the client anymore": the email
    // server's level decides (Ask → "CONFIRM: …" → the popup with the whole draft; Enable → sent at once). A contact's name
    // becomes their email address either way.
    @Test fun emailToAContactFollowsTheServersLevel() = runBlocking {
        for (mode in listOf("ask-no", "ask-yes", "enable")) {
            val gw = object : DeviceGateway {
                val calls = mutableListOf<String>()
                override suspend fun devices() = listOf(
                    DeviceInfo("ph", "Phone", "android", true, listOf("contacts"), listOf("contacts.viewcontacts")),
                    DeviceInfo("em", "Email", "email", true, listOf("email"), listOf("email.send")))
                override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                    if (action == "contacts.viewcontacts") return ActionOutcome("Phone", action, true,
                        BrainJson.parseToJsonElement("""{"contacts":[{"name":"Ana Pop","emails":["ana@example.org"]}]}""") as JsonObject)
                    if (mode != "enable" && args["_confirmed"] != JsonPrimitive(true)) return ActionOutcome("Email", action, false, error = "CONFIRM: send an email")
                    calls += "$action ${args["to"]}"
                    return ActionOutcome("Email", action, true)
                }
            }
            var n = 0
            val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "listen", "say": "Sending it.", "actions": [{"device": "Email", "action": "email.send", "args": {"to": "Ana", "subject": "Hi", "text": "See you at 5.", "from": ""}}]}"""
                else """{"addressed": true, "then": "listen", "say": "Done.", "actions": []}""" }
            val b = brain(gw, llm)
            var asked = ""
            b.confirmSend = { _, text -> asked = text; mode == "ask-yes" }
            b.start(); b.input("Jav, email Ana that I'll see her at 5")
            withTimeout(10_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
            if (mode == "enable") assertEquals("", asked, "no popup at Enable")
            else assertTrue("ana@example.org" in asked && "See you at 5." in asked, asked)
            assertEquals(mode != "ask-no", gw.calls.any { it.startsWith("email.send") && "ana@example.org" in it }, "$mode ${gw.calls}")
        }
    }

    // A screenless device (the CalDAV server) answers an "ask" action with "CONFIRM: …": asked here, then sent again.
    @Test fun screenlessDeviceAsksThroughThisScreen() = runBlocking {
        for (allow in listOf(false, true)) {
            val gw = object : DeviceGateway {
                val calls = mutableListOf<String>()
                override suspend fun devices() = listOf(DeviceInfo("cd", "CalDAV", "caldav", true, listOf("calendar"), listOf("calendar.deleteevent")))
                override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                    calls += "$action ${args["_confirmed"]}"
                    return if (args["_confirmed"] == null) ActionOutcome("CalDAV", action, false, error = "CONFIRM: delete the event \"Dentist\"")
                    else ActionOutcome("CalDAV", action, true)
                }
            }
            var n = 0
            val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "listen", "say": "Deleting it.", "actions": [{"device": "CalDAV", "action": "calendar.deleteevent", "args": {"event": "Dentist", "calendar": ""}}]}"""
                else """{"addressed": true, "then": "listen", "say": "Done.", "actions": []}""" }
            val b = brain(gw, llm)
            var asked = ""
            b.confirmSend = { _, text -> asked = text; allow }
            b.start(); b.input("Jav, delete the dentist event")
            withTimeout(10_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
            assertTrue("Dentist" in asked, asked)
            assertEquals(if (allow) listOf("calendar.deleteevent null", "calendar.deleteevent true") else listOf("calendar.deleteevent null"), gw.calls)
        }
    }

    // Owner: "it keeps using browser.open instead of its own headless browser".
    @Test fun readingAPageIsWebReadNotTheBrowser() = runBlocking {
        val gw = object : DeviceGateway {
            val calls = mutableListOf<String>()
            override suspend fun devices() = listOf(DeviceInfo("pc1", "codrut-desktop", "linux", true, listOf("browser"), listOf("browser.open")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome { calls += action; return ActionOutcome("codrut-desktop", action, true) }
        }
        var n = 0
        val llm = FakeLlm { if (n++ == 0) """{"addressed": true, "then": "listen", "say": "Reading the page.", "actions": [{"device": "codrut-desktop", "action": "browser.open", "args": {"url": "https://fabricmc.net/use/installer/"}}]}"""
            else """{"addressed": true, "then": "listen", "say": "Done.", "actions": []}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, find the latest Fabric loader jar and download it")
        withTimeout(10_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val acts = b.turns.value.first().steps.flatMap { it.actions }.map { it.action }
        assertEquals("web.read", acts.first(), acts.toString())
        assertTrue("browser.open" !in gw.calls)
        assertTrue(b.turns.value.first().steps.size >= 2)   // it reads the result in another step
    }

    @Test fun closestWorkflowName() {
        val names = listOf("Wake PC", "Morning routine", "Night")
        assertEquals("Wake PC", closestName("WakeBC", names))
        assertEquals("Morning routine", closestName("morning", names))
        assertEquals("Night", closestName("nights", names))
        assertEquals(null, closestName("shopping list", names))
    }

    @Test fun deleteNeedsDeleteWords() = runBlocking {
        val gw = WfGateway()
        val llm = FakeLlm { """{"addressed": true, "say": "Done.", "then": "listen", "actions": [{"device": "workflows", "action": "workflows.delete", "args": {"name": "Morning"}}]}""" }
        val b = brain(gw, llm)
        b.start(); b.input("Jav, I'm done with the morning workflow for today")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.none { it.startsWith("workflows.delete") }, gw.calls.toString())
    }
}
