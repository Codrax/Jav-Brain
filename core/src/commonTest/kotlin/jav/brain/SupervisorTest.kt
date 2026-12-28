package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class FakeLlm(val reply: (Prompt) -> String) : Llm {
    override val name = "fake"
    override val ready = true
    val prompts = mutableListOf<Prompt>()
    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
        prompts += prompt
        val r = reply(prompt)
        // stream char by char so early stop works
        for (i in 1..r.length) if (!onText(r.substring(0, i))) return LlmResult(r.substring(0, i), stopped = true)
        return LlmResult(r)
    }
}

private class FakeGateway : DeviceGateway {
    val calls = mutableListOf<String>()
    override suspend fun devices() = listOf(DeviceInfo("u1", "PC", "linux", true, listOf("browser", "info"), listOf("browser.open", "info.get")))
    override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
        calls += "$uuid $action $args"
        return ActionOutcome("", action, true, buildJsonObject { put("battery", JsonPrimitive(81)) })
    }
}

private class FakeOutput : OutputSink {
    val said = mutableListOf<String>()
    override suspend fun emit(d: OutputDirective) { if (d.type == "say") said += d.text }
}

class SupervisorTest {
    private fun brain(llm: Llm, gw: FakeGateway = FakeGateway(), out: FakeOutput = FakeOutput(), config: BrainConfig = BrainConfig()) =
        Supervisor(config, llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
            .also { it.start() }

    private suspend fun Supervisor.waitIdle(turns: Int) = withTimeout(5_000) {
        while (this@waitIdle.turns.value.size < turns || this@waitIdle.turns.value.any { it.status in setOf("thinking", "acting", "waiting for transcript") }) delay(10)
    }

    @Test fun notAddressedStopsEarly() = runBlocking {
        val out = FakeOutput()
        val b = brain(FakeLlm { """{"addressed": false, "say": "", "actions": [], "then": "listen"}""" }, out = out)
        b.onEvent(BrainEvent("transcript", "s1", text = "pass the salt"))
        b.waitIdle(1)
        assertEquals("not for me", b.turns.value[0].status)
        assertTrue(b.turns.value[0].raw.length < 30, "generation stopped right after addressed=false")
        assertTrue(out.said.isEmpty())
    }

    @Test fun actsAndSays() = runBlocking {
        val gw = FakeGateway(); val out = FakeOutput()
        val b = brain(FakeLlm { """{"addressed": true, "say": "Opening YouTube.", "actions": [{"device": "PC", "action": "browser.open", "args": {"url": "https://youtube.com"}}], "then": "end"}""" }, gw, out)
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav open youtube"))
        b.waitIdle(1)
        assertEquals(listOf("Opening YouTube."), out.said)
        assertEquals(1, gw.calls.size)
        assertTrue(gw.calls[0].startsWith("u1 browser.open"))
    }

    @Test fun waitsForResultsThenAnswers() = runBlocking {
        val out = FakeOutput()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed": true, "say": "Your battery is at 81 percent.", "actions": [], "then": "end"}"""
            else """{"addressed": true, "say": "", "actions": [{"device": "PC", "action": "info.get", "args": {}}], "then": "wait_results"}"""
        }
        val b = brain(llm, out = out)
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav what's my battery"))
        b.waitIdle(1)
        assertEquals(listOf("Your battery is at 81 percent."), out.said)
        assertEquals(2, b.turns.value[0].rounds)
        assertTrue(llm.prompts[1].messages.last().content.contains("81"))
    }

    @Test fun speculativeConfirmedByTranscript() = runBlocking {
        val out = FakeOutput()
        val llm = FakeLlm { """{"addressed": true, "say": "Hi!", "actions": [], "then": "listen"}""" }
        val b = brain(llm, out = out)
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("live", "s1", text = "Hey Jav, hello there"))
        b.onEvent(BrainEvent("session", "s1", event = "speech_end"))
        delay(100)
        assertTrue(out.said.isEmpty(), "nothing is said before the transcript confirms")
        b.onEvent(BrainEvent("transcript", "s1", text = "Hey Jav, hello there."))
        b.waitIdle(1)
        assertEquals(listOf("Hi!"), out.said)
        assertEquals(1, llm.prompts.size, "same words: no second model call")
    }

    // Owner's bug: with Interrupt "Add information" the confirming transcript was taken as added words and every request
    // was dropped as "empty transcript".
    @Test fun speculativeConfirmedWithAddInformation() = runBlocking {
        val out = FakeOutput()
        val llm = FakeLlm { """{"addressed": true, "say": "Hi!", "actions": [], "then": "listen"}""" }
        val b = brain(llm, out = out, config = BrainConfig(interrupt = "add"))
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("live", "s1", text = "Hey Jav, hello there"))
        b.onEvent(BrainEvent("session", "s1", event = "speech_end"))
        delay(100)
        b.onEvent(BrainEvent("transcript", "s1", text = "Hey Jav, hello there."))
        withTimeout(8_000) { while (b.turns.value.firstOrNull()?.status?.let { it == "done" || it.startsWith("dropped") } != true) delay(10) }
        assertEquals("done", b.turns.value.first().status)
        assertEquals(listOf("Hi!"), out.said)
    }

    @Test fun speculativeReplacedWhenTranscriptDiffers() = runBlocking {
        val llm = FakeLlm { p -> if (p.messages.last().content.contains("lights")) """{"addressed": true, "say": "Lights.", "actions": [], "then": "end"}"""
                                 else """{"addressed": true, "say": "Lies.", "actions": [], "then": "end"}""" }
        val out = FakeOutput()
        val b = brain(llm, out = out)
        b.onEvent(BrainEvent("live", "s1", text = "Jav turn off the lies"))
        b.onEvent(BrainEvent("session", "s1", event = "speech_end"))
        delay(50)
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav turn off the lights"))
        b.waitIdle(1)
        assertEquals(listOf("Lights."), out.said)
        assertEquals(2, llm.prompts.size)
    }

    // Owner: "Your device next song." went to the model: the live words weren't a fast task, the transcript was.
    @Test fun transcriptThatIsAFastTaskSkipsTheModel() = runBlocking {
        val llm = FakeLlm { """{"addressed": true, "say": "Model.", "actions": [], "then": "end"}""" }
        val out = FakeOutput()
        val b = brain(llm, out = out, config = BrainConfig(fastTasks = mapOf("time" to true)))
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("live", "s1", text = "Your device what time is"))
        b.onEvent(BrainEvent("session", "s1", event = "speech_end"))
        delay(100)
        b.onEvent(BrainEvent("transcript", "s1", text = "Your device, what time is it?"))
        withTimeout(5_000) { while (out.said.isEmpty()) delay(10) }
        delay(100)
        assertTrue(out.said.single() != "Model.", out.said.toString())
        assertEquals("fast simple task: time", b.turns.value.first().decision?.reasoning)
        assertEquals(1, b.turns.value.size)
    }

    @Test fun ownVoiceIsIgnored() = runBlocking {
        val llm = FakeLlm { """{"addressed": true, "say": "x", "actions": [], "then": "listen"}""" }
        val b = brain(llm)
        b.onSpoke(1_000, 3_000)
        b.onEvent(BrainEvent("transcript", "s1", text = "Opening YouTube", audioStart = 1_100, audioEnd = 2_900))
        delay(100)
        assertTrue(b.turns.value.isEmpty())
    }

    @Test fun wakeWordInsideTheWordsIsTheOwner() = runBlocking {
        // Owner: "What is the project about, Jay?" right after an answer: the clip overlapped Jav's voice, but the wake
        // word went off inside it, so it's the owner talking.
        val llm = FakeLlm { """{"addressed": true, "say": "It's about Jav.", "actions": [], "then": "listen"}""" }
        val b = brain(llm)
        val t = System.currentTimeMillis()
        b.onSpoke(t - 7_000, t - 3_000)
        b.onEvent(BrainEvent("session", "s2", event = "wake", timestamp = t - 200))
        b.onEvent(BrainEvent("transcript", "s2", text = "What is the project about Jay?", audioStart = t - 7_100, audioEnd = t))
        b.waitIdle(1)
        assertEquals("What is the project about Jay?", b.turns.value.single().input)
    }

    @Test fun parserIsTolerant() {
        val d = DecisionParser.parse("Sure! ```json\n{\"addressed\": true, \"say\": \"ok\", \"actions\": [], \"then\": \"whatever\"}\n```")
        assertEquals("ok", d.say); assertEquals("listen", d.then)
        assertTrue(DecisionParser.earlyNotAddressed("{\"addressed\": false"))
    }
}

class EarlySayTest {
    @Test fun sayIsReadyBeforeActions() {
        assertEquals(null, DecisionParser.earlySay("""{"addressed": true, "say": "Open"""))
        assertEquals("Opening \"it\".", DecisionParser.earlySay("""{"addressed": true, "say": "Opening \"it\".", "act"""))
        assertEquals(null, DecisionParser.earlySay("""{"addressed": false, "say": "x", """))
    }
}

class ReadableTest {
    @Test fun humanizes() {
        val o = BrainJson.parseToJsonElement("""{"memoryTotal":67242508288,"memoryFree":7559880704,"battery":null,"uptimeSeconds":102661,"cpus":20}""")
        assertEquals("""{"memoryTotal":"62.6 GB","memoryFree":"7.0 GB","uptimeSeconds":"1 d 4 h","cpus":20}""", Readable.of(o).toString())
    }
}

class ClaimGuardTest {
    @Test fun claimWithoutActionIsReplaced() = runBlocking {
        val out = mutableListOf<String>()
        val sink = object : OutputSink { override suspend fun emit(d: OutputDirective) { out += d.text } }
        val llm = object : Llm {
            override val name = "fake"; override val ready = true
            override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean) =
                LlmResult("""{"addressed":true,"say":"Calling 0767991435.","actions":[],"then":"wait_results"}""")
        }
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null }, sink, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Call 0767991435"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("I can't do that right now: none of your devices offers it, or it's switched off."), out)
        assertEquals("end", b.turns.value.first().decision!!.then)
    }
}

class SessionEndTest {
    private class Ends : SessionControl { var ended = 0; override suspend fun extend(ms: Long) {}; override suspend fun end() { ended++ } }
    private fun brain(session: Ends) = Supervisor(BrainConfig(), object : Llm {
        override val name = "fake"; override val ready = true
        override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean) =
            LlmResult("""{"addressed":true,"say":"Done.","actions":[],"then":"end"}""")
    }, { null }, StaticKnowledge(Knowledge(personality = "p")), { session }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
        { System.currentTimeMillis() }, { "now" }).also { it.start() }

    @Test fun onlyTheOwnerEndsTheConversation() = runBlocking {
        val s = Ends(); val b = brain(s)
        b.onEvent(BrainEvent("transcript", "x", text = "Jav, what is 2 plus 2?"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        delay(200)
        assertEquals(0, s.ended, "a normal answer keeps listening")
        System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
        b.onEvent(BrainEvent("transcript", "x", text = "Thanks Jav, that's all."))
        withTimeout(5_000) { while (b.turns.value.size < 2 || b.turns.value.first().status != "done") delay(10) }
        withTimeout(2_000) { while (s.ended == 0) delay(10) }
        assertEquals(1, s.ended)
    }
}

class FailureIsSaidTest {
    @Test fun failedActionIsReported() = runBlocking {
        val said = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("p", "Phone", "android", true, listOf("launch"), listOf("launch.app")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long) =
                ActionOutcome("", action, false, error = "no app called \"whatsap\" on this phone")
        }
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed":true,"say":"I couldn't open it: there's no app with that name.","actions":[],"then":"listen"}"""
            else """{"addressed":true,"say":"Opening WhatsApp.","actions":[{"device":"Phone","action":"launch.app","args":{"name":"whatsap"}}],"then":"listen"}"""
        }
        val b = Supervisor(BrainConfig(), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { said += d.text } }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, open WhatsApp on my phone"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("Opening WhatsApp.", "I couldn't open it: there's no app with that name."), said)
        assertEquals(1, b.turns.value.first().outcomes.size)
        assertEquals(2, b.turns.value.first().steps.size)
        assertTrue(llm.prompts.last().messages.last().content.contains("FAILED: no app called"))
    }

    @Test fun launchGrammarOnlyAllowsName() {
        val g = PromptBuilder.grammar(listOf(DeviceInfo("p", "Phone", "android", true, listOf("launch"), listOf("launch.app"))))
        assertTrue(g.contains("\"\\\"name\\\"\" \":\" ws string"), g)
    }
}

class ReasonedDecisionTest {
    @Test fun impossibleMeansNoActions() = runBlocking {
        val gw = FakeGateway(); val out = FakeOutput()
        val b = Supervisor(BrainConfig(), FakeLlm {
            """{"addressed": true, "reasoning": "Wants Waterfox closed. No close action exists.", "intent": "close Waterfox", "possible": false, "say": "", "actions": [{"device": "PC", "action": "browser.open", "args": {"url": "x"}}], "then": "wait_results"}"""
        }, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" }).also { it.start() }
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, close Waterfox"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(gw.calls.isEmpty(), "no substitute action")
        assertEquals(listOf("I can't do that: none of your devices can close Waterfox."), out.said)
        assertEquals("Wants Waterfox closed. No close action exists.", b.turns.value.first().decision!!.reasoning)
    }

    @Test fun sayStreamsAfterReasoning() {
        assertEquals(null, DecisionParser.earlySay("""{"addressed": true, "reasoning": "Wants the time.", "intent": "time", "possible": true, "say": "It's fo"""))
        assertEquals("It's four.", DecisionParser.earlySay("""{"addressed": true, "reasoning": "Wants the time.", "intent": "time", "possible": true, "say": "It's four.", "act"""))
        assertTrue(DecisionParser.earlyNotAddressed("""{"addressed": false"""))
    }

    // Owner's log: the 4B wrote "}}]," as a step number. Numbers are digits, step text has no brackets.
    @Test fun workflowEditsAreConstrained() {
        val g = PromptBuilder.grammar(listOf(DeviceInfo("w", "workflows", "workflows", true, listOf("workflows"),
            listOf("workflows.change_step", "workflows.set", "workflows.add_step"))))
        val change = g.lines().first { "workflows.change_step" in it && "::=" in it }
        assertTrue("[0-9]{1,3}" in change && """[^"\\{}\[\]""" in change, change)
        assertTrue(g.lines().any { "workflows.set" in it && "::=" in it }, "set is visible")
    }

    @Test fun grammarHasNoActionsWhenImpossible() {
        val g = PromptBuilder.grammar(listOf(DeviceInfo("p", "Phone", "android", true, listOf("launch"), listOf("launch.app"))))
        val cannot = g.lines().first { it.startsWith("cannot ::=") }
        assertTrue(cannot.contains("\"false\"") && cannot.trimEnd().endsWith("ws \"[\" ws \"]\"") && cannot.contains("final"), cannot)
    }
}

class StepLoopTest {
    @Test fun thinksActsReadsAndUpdates() = runBlocking {
        val gw = object : DeviceGateway {
            val calls = mutableListOf<String>()
            override suspend fun devices() = listOf(DeviceInfo("p", "Phone", "android", true, listOf("contacts", "android-call"),
                listOf("contacts.viewcontacts", "android-call.dial")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action $args"
                return if (action == "contacts.viewcontacts") ActionOutcome("", action, true, BrainJson.parseToJsonElement(
                    """{"contacts":[{"name":"Alex Pop","number":"0723 111 222"}]}""") as JsonObject)
                else ActionOutcome("", action, true, BrainJson.parseToJsonElement("""{"calling":"Alex Pop"}""") as JsonObject)
            }
        }
        val llm = FakeLlm { p ->
            val last = p.messages.last().content
            when {
                last.contains("calling") -> """{"addressed":true,"reasoning":"The call started.","intent":"call Alex","possible":true,"then":"listen","say":"Calling Alex now.","actions":[]}"""
                last.startsWith("Results:") -> """{"addressed":true,"reasoning":"Found Alex Pop, 0723 111 222.","intent":"call Alex","possible":true,"then":"continue","say":"Found him: Alex Pop.","actions":[{"device":"Phone","action":"android-call.dial","args":{"to":"0723 111 222"}}]}"""
                else -> """{"addressed":true,"reasoning":"Need Alex's number first.","intent":"call Alex","possible":true,"then":"continue","say":"Checking your contacts for Alex.","actions":[{"device":"Phone","action":"contacts.viewcontacts","args":{"query":"Alex"}}]}"""
            }
        }
        val out = mutableListOf<OutputDirective>()
        val b = Supervisor(BrainConfig(), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { out += d } }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, call Alex"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("Checking your contacts for Alex." to "update", "Found him: Alex Pop." to "update", "Calling Alex now." to "answer"),
            out.map { it.text to it.kind })
        assertEquals(listOf("contacts.viewcontacts", "android-call.dial"), gw.calls.map { it.substringBefore(' ') })
        assertEquals(3, b.turns.value.first().steps.size)
    }

    @Test fun stepCapStops() = runBlocking {
        val gw = FakeGateway(); val out = FakeOutput()
        var n = 0
        val llm = FakeLlm { n++; """{"addressed":true,"reasoning":"Again.","intent":"loop","possible":true,"then":"continue","say":"","actions":[{"device":"PC","action":"info.get","args":{"n":"$n"}}]}""" }
        val b = Supervisor(BrainConfig(maxSteps = 3), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, loop forever"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(3, gw.calls.size)
        assertTrue(out.said.last().startsWith("Sorry"))
    }

    /** Owner: "open settings" ran screenshot.save six times. The same action twice in one request runs once. */
    @Test fun sameActionRunsOncePerRequest() = runBlocking {
        val gw = FakeGateway(); val out = FakeOutput()
        val llm = FakeLlm { """{"addressed":true,"reasoning":"Again.","intent":"loop","possible":true,"then":"continue","say":"","actions":[{"device":"PC","action":"info.get","args":{}}]}""" }
        val b = Supervisor(BrainConfig(maxSteps = 6), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, loop forever"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(1, gw.calls.size)
    }
}

class ConversationMemoryTest {
    private fun exchange(i: Int, results: Boolean = false) = buildList {
        add(Msg("user", "Now: Friday.\nDevices now: codrut-desktop (computer): nothing playing; samsung SM-S911B (phone): online.\nTranscript: \"Jav, open app number $i\""))
        add(Msg("assistant", """{"addressed":true,"intent":"open app $i","possible":true,"then":"${if (results) "continue" else "listen"}","say":"Opening app $i.","actions":[{"device":"Phone","action":"launch.app","args":{"name":"App$i"}}]}"""))
        if (results) {
            add(Msg("user", "Results: Phone launch.app: FAILED: no app called \"App$i\" on this phone (similar: " + "x".repeat(600) + ")\nSomething failed."))
            add(Msg("assistant", """{"addressed":true,"intent":"open app $i","possible":true,"then":"listen","say":"There's no app called App$i.","actions":[]}"""))
        }
    }

    @Test fun fitsTheBudgetBySummarizingOldExchanges() {
        val m = ConversationMemory { 8 }
        for (i in 1..8) m.add(*exchange(i, results = i % 2 == 0).toTypedArray())
        val before = m.estimate()
        assertTrue(m.fit(before / 3))
        assertTrue(m.estimate() <= before / 3)
        val first = m.messages().first().content
        assertTrue(first.startsWith("Earlier in this conversation"), first)
        assertTrue(first.contains("""Owner: "Jav, open app number 1" → Jav: "Opening app 1." (did: Phone launch.app App1)"""), first)
        assertTrue(first.contains("1 failed"), first)
        // The newest exchange is still word for word, starting at its transcript.
        assertTrue(m.messages().any { it.content.contains("open app number 8") && it.role == "user" && it.content.startsWith("Now:") })
    }

    @Test fun keepsWholeExchanges() {
        val m = ConversationMemory { 3 }
        for (i in 1..5) m.add(*exchange(i, results = true).toTypedArray())
        val msgs = m.messages()
        // After the summary, the verbatim part starts with a transcript, never with a Results message.
        assertTrue(ConversationMemory.isTranscript(msgs[1].content), msgs[1].content)
    }

    @Test fun overheardIsShort() {
        val line = ConversationMemory.summarize(listOf(Msg("user", "Now: x.\nTranscript: \"pass the salt\""), Msg("assistant", """{"addressed":false}""")))
        assertEquals("Overheard (not for you): \"pass the salt\"", line)
    }
}

class KnowledgeDigestTest {
    @Test fun summarizesOncePerHash() = runBlocking {
        var calls = 0
        val llm = object : Llm {
            override val name = "fake"; override val ready = true
            override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
                calls++; return LlmResult("- The owner has a cat called Star.\n- The owner works from home on Fridays.")
            }
        }
        val saved = mutableListOf<String>()
        val cache = object : DigestCache {
            override fun load(): Pair<String, List<String>>? = null
            override fun save(hash: String, lines: List<String>) { saved += hash }
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val d = KnowledgeDigest({ llm }, { 40 }, cache, scope) { _, _ -> }
        val facts = (1..30).map { "Fact number $it about the owner that takes some room." }
        val k = Knowledge(hash = "h1", facts = facts)
        val first = d.linesFor(k)
        assertTrue(first.size < facts.size && first.last() == facts.last(), "newest facts while the summary is made")
        withTimeout(2_000) { while (saved.isEmpty()) delay(10) }
        assertEquals(listOf("The owner has a cat called Star.", "The owner works from home on Fridays."), d.linesFor(k))
        d.linesFor(k); d.linesFor(k)
        assertEquals(1, calls, "once per hash")
        assertEquals(listOf("a"), d.linesFor(Knowledge(hash = "h2", facts = listOf("a"))), "small knowledge goes in as it is")
    }
}

class BrainNetworkTest {
    private class Net(val lead: Boolean) : BrainNetwork {
        override suspend fun claim(score: Double) = WakeVerdict(lead, if (lead) "Jav on PC" else "Jav on phone", 2)
    }
    private class Ends : SessionControl { var ended = 0; override suspend fun extend(ms: Long) {}; override suspend fun end() { ended++ } }

    private fun brain(net: Net, session: Ends, llm: FakeLlm, out: FakeOutput) = Supervisor(BrainConfig(deviceId = "PC"), llm, { null },
        StaticKnowledge(Knowledge(personality = "p")), { session }, out, { System.currentTimeMillis() }, { "now" }, network = { net }).also { it.start() }

    @Test fun losingTheWakeWordMeansQuiet() = runBlocking {
        val s = Ends(); val out = FakeOutput()
        val llm = FakeLlm { """{"addressed":true,"reasoning":"x","intent":"x","possible":true,"then":"listen","say":"Hi!","actions":[]}""" }
        val b = brain(Net(lead = false), s, llm, out)
        b.onEvent(BrainEvent("session", "s1", event = "wake", score = 0.7, timestamp = System.currentTimeMillis()))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what time is it?"))
        delay(500)
        assertTrue(out.said.isEmpty(), "the other Jav answers")
        assertTrue(llm.prompts.isEmpty(), "no thinking either")
        assertEquals(1, s.ended)
    }

    @Test fun winningAnswersNormally() = runBlocking {
        val s = Ends(); val out = FakeOutput()
        val llm = FakeLlm { """{"addressed":true,"reasoning":"x","intent":"x","possible":true,"then":"listen","say":"Hi!","actions":[]}""" }
        val b = brain(Net(lead = true), s, llm, out)
        b.onEvent(BrainEvent("session", "s1", event = "wake", score = 0.9, timestamp = System.currentTimeMillis()))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, hi"))
        withTimeout(5_000) { while (out.said.isEmpty()) delay(10) }
        assertEquals(listOf("Hi!"), out.said)
        assertEquals(0, s.ended)
    }

    @Test fun messageFromAnotherJavBecomesInput() = runBlocking {
        val net = Net(lead = true); val out = FakeOutput()
        val llm = FakeLlm { p -> """{"addressed":true,"reasoning":"Another Jav asks me to remind the owner.","intent":"relay","possible":true,"then":"listen","say":"Your PC says: call Ana at five.","actions":[]}""" }
        val b = brain(net, Ends(), llm, out)
        b.onPeerMessage("Jav on codrut-desktop", "Remind the owner to call Ana at five.")
        withTimeout(5_000) { while (out.said.isEmpty()) delay(10) }
        // Only the request reaches the model (owner); the sender is a label for the apps.
        val sent = llm.prompts.first().messages.last().content
        assertTrue(sent.contains("Remind the owner to call Ana at five.") && !sent.contains("Message from"), sent)
        assertEquals("peer", b.turns.value.first().source)
        assertEquals("Jav on codrut-desktop", b.turns.value.first().from)
    }
}

class UnansweredReadTest {
    @Test fun aReadWithoutAnAnswerGetsAnotherStep() = runBlocking {
        val gw = FakeGateway(); val out = FakeOutput()
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:"))
                """{"addressed":true,"reasoning":"The result says battery 81.","intent":"battery","possible":true,"then":"listen","say":"Your PC reports 81 percent.","actions":[]}"""
            // Forgets "continue" after a read, and only says a progress line.
            else """{"addressed":true,"reasoning":"Need the info.","intent":"battery","possible":true,"then":"listen","say":"Checking your PC.","actions":[{"device":"PC","action":"info.get","args":{}}]}"""
        }
        val b = Supervisor(BrainConfig(), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, what's my battery?"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("Checking your PC.", "Your PC reports 81 percent."), out.said)
        assertEquals(2, b.turns.value.first().steps.size)
        assertTrue(llm.prompts.last().messages.last().content.contains("haven't told the owner the result yet"))
    }
}

class ForgetGuardTest {

    @Test fun clearingTheChatNeverDeletesFacts() = runBlocking {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("k", "knowledge", "knowledge", true, listOf("knowledge"), listOf("knowledge.remember", "knowledge.forget")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome { calls += "$action $args"; return ActionOutcome("", action, true) }
        }
        val llm = FakeLlm { """{"addressed":true,"reasoning":"x","intent":"x","possible":true,"then":"listen","say":"Done.","actions":[{"device":"knowledge","action":"knowledge.forget","args":{"fact":"The owner's cat is called Star."}}]}""" }
        val b = Supervisor(BrainConfig(), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, FakeOutput(), { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, clear your memory of this chat."))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertTrue(calls.isEmpty(), "blocked")
        assertTrue(b.turns.value.first().outcomes.any { it.action == "conversation.reset" }, "meant the chat: reset instead")
        System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, forget that my cat is called Star."))
        withTimeout(5_000) { while (b.turns.value.size < 2 || b.turns.value.first().status != "done") delay(10) }
        assertEquals(1, calls.size, "explicit: allowed")
    }
}


class AskTest {
    @Test fun askReturnsTheAnswer() = runBlocking {
        val llm = FakeLlm { """{"addressed":true,"reasoning":"x","intent":"x","possible":true,"then":"listen","say":"Shakespeare.","actions":[]}""" }
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null }, FakeOutput(), { System.currentTimeMillis() }, { "now" })
        b.start()
        assertEquals("Shakespeare.", withTimeout(5_000) { b.ask("who wrote Hamlet?") })
    }
}

class QuitGuardTest {

    @Test fun onlyQuitsWhenAskedAboutItself() = runBlocking {
        var quits = 0
        val llm = FakeLlm { """{"addressed":true,"reasoning":"x","intent":"close","possible":true,"then":"listen","say":"Closing.","actions":[{"device":"this Jav","action":"app.quit","args":{}}]}""" }
        val out = FakeOutput()
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.appActions = mapOf("app.quit" to { quits++ })
        b.start()
        suspend fun say(text: String) {
            val n = b.turns.value.size
            System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
            b.onEvent(BrainEvent("transcript", "s", text = text))
            withTimeout(5_000) { while (b.turns.value.size <= n || b.turns.value.first().status != "done") delay(10) }
        }
        say("Jav, close kcalc.")
        assertEquals(0, quits, "another app: blocked")
        assertTrue(out.said.last().startsWith("I can't close that"))
        for ((i, t) in listOf("Jav, close yourself.", "Quit Javy", "Jav, shut down.", "Jav, quit.").withIndex()) {
            say("Jav, close kcalc.")   // a turn in between: these aren't repeats of the last turn
            say(t)
            assertEquals(i + 1, quits, t)
        }
    }
}

class CancelTest {

    @Test fun closingJavStopsTheRequest() = runBlocking {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("p", "PC", "pc", true, listOf("info"), listOf("info.get")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome { calls += action; return ActionOutcome("", action, true) }
        }
        val thinking = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Llm {
            override val name = "slow"
            override val ready = true
            override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
                thinking.complete(Unit)
                delay(10_000)   // cancelled long before this
                return LlmResult("""{"addressed":true,"reasoning":"x","intent":"x","possible":true,"then":"listen","say":"Checking.","actions":[{"device":"PC","action":"info.get","args":{}}]}""")
            }
        }
        val out = FakeOutput()
        val b = Supervisor(BrainConfig(), slow, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, what's my battery?"))
        withTimeout(5_000) { thinking.await() }
        b.cancel()
        withTimeout(2_000) { while (b.turns.value.firstOrNull()?.status != "dropped (cancelled)") delay(10) }
        delay(300)
        assertTrue(calls.isEmpty(), "no actions after cancel")
        assertTrue(out.said.isEmpty(), "nothing said")
        assertEquals("idle", b.state.value)
    }
}

class RepeatTest {

    /** Owner's bug: "call Alex", then "thank you" called Alex again (the model copied the action from the history). */
    @Test fun earlierActionsAreNotRepeated() = runBlocking {
        val calls = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("p", "phone", "phone", true, listOf("android-call", "media"), listOf("android-call.dial", "media.key")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome { calls += "$action $args"; return ActionOutcome("phone", action, true) }
        }
        var reply = ""
        val out = FakeOutput()
        val b = Supervisor(BrainConfig(), FakeLlm { reply }, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        suspend fun say(text: String) {
            val n = b.turns.value.size
            System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
            b.onEvent(BrainEvent("transcript", "s", text = text))
            withTimeout(5_000) { while (b.turns.value.size <= n || b.turns.value.first().status != "done") delay(10) }
        }
        val dial = """{"addressed":true,"reasoning":"x","intent":"call","possible":true,"then":"listen","say":"SAY","actions":[{"device":"phone","action":"android-call.dial","args":{"to":"Alex (Old)"}}]}"""
        val next = """{"addressed":true,"reasoning":"x","intent":"next","possible":true,"then":"listen","say":"Next.","actions":[{"device":"phone","action":"media.key","args":{"key":"next"}}]}"""
        reply = dial.replace("SAY", "Calling Alex.")
        say("Jav, hook up the contact Alex bro.")
        assertEquals(1, calls.size)
        reply = dial.replace("SAY", "You're welcome!")
        say("Thank you.")
        assertEquals(1, calls.size, "thanks: no second call")
        assertEquals("You're welcome!", out.said.last())
        reply = dial.replace("SAY", "Calling Alex.")
        say("Thanks.")   // two turns later: still not a repeat the owner asked for
        assertEquals(1, calls.size, "two turns later: no second call")
        say("Call him again.")
        assertEquals(2, calls.size, "asked again")
        reply = next
        say("Jav, next song.")
        say("Next song.")
        assertEquals(4, calls.size, "the same request twice")
        reply = dial.replace("SAY", "Calling Alex.")
        say("Call Alex.")
        assertEquals(5, calls.size)
        val said = out.said.size
        say("What's the weather like?")
        assertEquals(5, calls.size, "a new question: no repeat")
        assertTrue(out.said.drop(said).none { it == "Calling Alex." }, "the claim goes with the action")
    }
}

class OwnerNotMeTest {
    @Test fun ownersNameIsNotJavs() {
        val b = Supervisor(BrainConfig(), FakeLlm { "" }, { null }, StaticKnowledge(Knowledge(personality = "p")), { null }, FakeOutput(), { 0L }, { "now" })
        assertEquals("Your name is Codrut.", b.ownerNotMe("My name is Codrut."))
        assertEquals("Sure! Your name is Codrut Pop.", b.ownerNotMe("Sure! My name is Codrut Pop."))
        assertEquals("My name is Jav.", b.ownerNotMe("My name is Jav."))
        assertEquals("I'm Jav, your assistant.", b.ownerNotMe("I'm Jav, your assistant."))
        assertEquals("Your name is Codrut.", b.ownerNotMe("Your name is Codrut."))
    }
}

class WhoIsWhoTest {
    /** Owner's bug (2B on the phone): "what's my name?" → "My name is Codrut"; "what's your name?" → "My name is Codrut". */
    @Test fun ownerAndJavAreNotMixedUp() = runBlocking {
        val out = FakeOutput()
        val b = Supervisor(BrainConfig(), FakeLlm { """{"addressed":true,"reasoning":"x","intent":"name","possible":true,"then":"listen","say":"My name is Codrut.","actions":[]}""" },
            { null }, StaticKnowledge(Knowledge(personality = "p", facts = listOf("The owner's name is Codrut."))), { null }, out, { System.currentTimeMillis() }, { "now" })
        b.start()
        suspend fun say(text: String) {
            val n = b.turns.value.size
            System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
            b.onEvent(BrainEvent("transcript", "s", text = text))
            withTimeout(5_000) { while (b.turns.value.size <= n || b.turns.value.first().status != "done") delay(10) }
        }
        say("Jav, what's my name?")
        assertEquals("Your name is Codrut.", out.said.last())
        say("Jav, what's your name?")
        assertEquals("I'm Jav.", out.said.last())
        assertTrue(out.said.none { it.startsWith("My name is Codrut") })
    }
}

class NoModelAndOffloadTest {
    @Test fun noModelSaysSoOncePerConversation() = runBlocking {
        val said = mutableListOf<String>()
        val llm = FakeLlm { error("no model must not be called") }
        val b = Supervisor(BrainConfig(model = ModelConfig(kind = "none")), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") said += d.text } }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what time is it?"))
        withTimeout(5_000) { while (b.turns.value.isEmpty()) delay(10) }
        withTimeout(5_000) { while (said.isEmpty()) delay(10) }
        System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
        b.onEvent(BrainEvent("transcript", "s1", text = "and the date?"))   // after: words sent together become one request
        withTimeout(5_000) { while (b.turns.value.size < 2) delay(10) }
        delay(100)
        assertEquals(1, said.size)
        assertTrue(said[0].startsWith("No model selected"))
    }

    @Test fun offloadSendsThePromptToTheOtherJav() = runBlocking {
        var asked: JsonObject? = null
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("pc-uuid", "Jav on codrut-desktop", "brain", true, listOf("ai"), listOf("ai.complete")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                assertEquals("pc-uuid", uuid); assertEquals("ai.complete", action); asked = args
                return ActionOutcome("", action, true, buildJsonObject { put("text", JsonPrimitive("""{"addressed":true}""")); put("genTokens", JsonPrimitive(5)) })
            }
        }
        val l = OffloadLlm({ gw }, { listOf("pc-uuid") }, null, System::currentTimeMillis)
        var streamed = ""
        val r = l.complete(Prompt("sys", listOf(Msg("user", "hi"))), "root ::= x", 300, 0f) { streamed = it; true }
        assertEquals("""{"addressed":true}""", r.text); assertEquals(r.text, streamed); assertEquals(5, r.genTokens)
        assertEquals("sys", (asked!!["system"] as JsonPrimitive).content)
        assertEquals("root ::= x", (asked!!["grammar"] as JsonPrimitive).content)
        assertEquals("offloaded to codrut-desktop", l.name)
    }

    @Test fun ifAvailableUsesThisModelWhenNoJavIsOnline() = runBlocking {
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("pc-uuid", "Jav on codrut-desktop", "brain", false, listOf("ai"), listOf("ai.complete")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome = error("offline: not called")
        }
        val here = FakeLlm { """{"addressed":true,"say":"here"}""" }
        val r = OffloadLlm({ gw }, { emptyList() }, here, System::currentTimeMillis).complete(Prompt("s", listOf(Msg("user", "hi"))), null, 100, 0f)
        assertTrue("here" in r.text)
        val none = OffloadLlm({ gw }, { emptyList() }, null, System::currentTimeMillis).complete(Prompt("s", listOf(Msg("user", "hi"))), null, 100, 0f)
        assertEquals("no Jav to offload to is online", none.error)
    }
}

class SearchGuardTest {
    @Test fun lookUpWithAGoogleTabBecomesASearch() = runBlocking {
        val asked = mutableListOf<String>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(DeviceInfo("p", "Phone", "android", true, listOf("browser"), listOf("browser.open")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome { asked += action; return ActionOutcome("", action, true) }
        }
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed":true,"say":"They're friendly cats.","actions":[],"then":"listen"}"""
            else """{"addressed":true,"say":"Searching.","actions":[{"device":"Phone","action":"browser.open","args":{"url":"https://www.google.com/search?q=American+Shorthair%20cat"}}],"then":"continue"}"""
        }
        val b = Supervisor(BrainConfig(searchEngine = "off"), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
        assertEquals("American Shorthair cat", b.searchLinkQuery("https://www.google.com/search?q=American+Shorthair%20cat&hl=en"))
        assertEquals(null, b.searchLinkQuery("https://en.wikipedia.org/wiki/Cat"))
        Unit
    }
}

class BargeInTest {
    @Test fun ownerTalkingStopsTheVoiceButJavsOwnEchoDoesNot() = runBlocking {
        val out = mutableListOf<String>()
        val llm = FakeLlm { """{"addressed":true,"say":"The Eiffel Tower is three hundred and thirty metres tall and it opened in eighteen eighty nine.","actions":[],"then":"listen"}""" }
        val b = Supervisor(BrainConfig(interrupt = "anytime"), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { synchronized(out) { out += d.type } } }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("how tall is the Eiffel Tower")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        // Jav's own voice coming back through the mic: not a barge-in.
        b.onEvent(BrainEvent("live", "s", text = "the Eiffel Tower is three hundred metres tall"))
        delay(100)
        assertTrue("stop" !in synchronized(out) { out.toList() })
        // The owner talking over it.
        b.onEvent(BrainEvent("live", "s", text = "okay stop, play some music instead"))
        withTimeout(2_000) { while ("stop" !in synchronized(out) { out.toList() }) delay(10) }
    }
}

class ClipboardShareTest {
    @Test fun clipboardGoesFromThePcToEveryOtherDevice() = runBlocking {
        val sets = mutableListOf<Pair<String, JsonObject>>()
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(
                DeviceInfo("pc", "codrut-desktop", "linux", true, listOf("clipboard"), listOf("clipboard.get", "clipboard.set")),
                DeviceInfo("ph", "S23", "android", true, listOf("clipboard"), listOf("clipboard.set")),
                DeviceInfo("lap", "laptop", "linux", false, listOf("clipboard"), listOf("clipboard.set")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome =
                if (action == "clipboard.get") ActionOutcome("", action, true, buildJsonObject { put("image", JsonPrimitive("iVBOR")); put("mime", JsonPrimitive("image/png")) })
                else { synchronized(sets) { sets += uuid to args }; ActionOutcome("", action, true) }
        }
        val llm = FakeLlm { p ->
            if (p.messages.last().content.startsWith("Results:")) """{"addressed":true,"say":"Copied it to your phone.","actions":[],"then":"listen"}"""
            else """{"addressed":true,"say":"Sharing your clipboard.","actions":[{"device":"this Jav","action":"clipboard.share","args":{}}],"then":"continue"}"""
        }
        val b = Supervisor(BrainConfig(deviceId = "codrut-desktop"), llm, { gw }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("upload my clipboard to all my devices")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        assertEquals(listOf("ph"), sets.map { it.first })   // not the source, not the offline laptop
        assertEquals("iVBOR", (sets[0].second["image"] as JsonPrimitive).content)
    }
}

class EchoLoopTest {
    @Test fun itsOwnWordsHeardBackAreIgnored() = runBlocking {
        var calls = 0
        val llm = FakeLlm { calls++; """{"addressed":true,"say":"The American Shorthair is a friendly, active cat with a round head and a dense coat.","actions":[],"then":"listen"}""" }
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("tell me about the American Shorthair")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val before = calls
        // The speaker's sound picked up by the mic and transcribed.
        b.onEvent(BrainEvent("transcript", "s", text = "The American shorthair is a friendly active cat with a round head"))
        delay(300)
        assertEquals(before, calls)
        // The owner's own new question still goes through.
        System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)   // the voice is done, a short pause
        b.onEvent(BrainEvent("transcript", "s", text = "what about the British one, how big do they get"))
        withTimeout(5_000) { while (calls == before) delay(10) }
    }
}

/** Partly its own words (owner: "it can hear itself when talking … if it repeats words from itself, don't process it"). */
class PartEchoTest {
    @Test fun partlyItsOwnWords() = runBlocking {
        val prompts = mutableListOf<String>()
        val llm = FakeLlm { p -> synchronized(prompts) { prompts += p.messages.last().content }
            """{"addressed":true,"say":"The forecast for Bucharest is sunny with highs of twelve degrees and light wind.","actions":[],"then":"listen"}""" }
        val b = Supervisor(BrainConfig(speculative = false), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("what's the weather")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        // A piece of its answer with one stray word: its own voice, never reaches the model.
        assertTrue(b.partEcho("sunny with highs of twelve okay")!!.drop)
        val n = prompts.size
        b.onEvent(BrainEvent("transcript", "s", text = "sunny with highs of twelve okay"))
        delay(400)
        assertEquals(n, prompts.size)
        // Its words mixed with others: the model decides, told it may be its own voice.
        val mixed = b.partEcho("will it stay sunny with highs of twelve tomorrow as well")!!
        assertFalse(mixed.drop)
        System.currentTimeMillis().let { b.onSpoke(it, it) }; delay(700)
        b.onEvent(BrainEvent("transcript", "s", text = "will it stay sunny with highs of twelve tomorrow as well"))
        withTimeout(5_000) { while (prompts.size == n) delay(10) }
        assertTrue("repeats what you just said aloud" in prompts.last(), prompts.last())
        // Nothing in common: no note.
        assertEquals(null, b.partEcho("call my brother please"))
        assertEquals(null, b.partEcho("what about Paris then"))
    }
}

/** One request at a time (owner: overlapping turns, answers flashing, nonsense spoken). */
class OneAtATimeTest {
    private class SlowLlm(val ms: Long = 400, val answer: String = "Okay.") : Llm {
        override val name = "slow"; override val ready = true
        val seen = mutableListOf<String>()
        override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
            val last = prompt.messages.last().content
            synchronized(seen) { seen += last }
            delay(ms)
            val r = """{"addressed":true,"reasoning":"the owner said something to answer","intent":"chat","possible":true,"then":"listen","say":"$answer","actions":[]}"""
            for (i in 1..r.length) if (!onText(r.substring(0, i))) return LlmResult(r.substring(0, i), stopped = true)
            return LlmResult(r)
        }
    }

    private fun brain(llm: Llm, said: MutableList<String>, interrupt: String = "keyword") = Supervisor(BrainConfig(speculative = false, interrupt = interrupt), llm, { null },
        StaticKnowledge(Knowledge(personality = "p")), { null },
        object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") synchronized(said) { said += d.text } } },
        { System.currentTimeMillis() }, { "now" })

    @Test fun moreWordsWhileThinkingBecomeOneRequest() = runBlocking {
        val llm = SlowLlm(); val said = mutableListOf<String>()
        val b = brain(llm, said); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(150)
        b.onEvent(BrainEvent("transcript", "s1", text = "in Paris tomorrow"))
        withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) }
        delay(600)
        assertEquals(1, b.turns.value.count { it.status == "done" }, b.turns.value.map { it.input to it.status }.toString())
        assertTrue(b.turns.value.first { it.status == "done" }.input.contains("Paris"))
        assertTrue(b.turns.value.first { it.status == "done" }.input.contains("weather"))
        assertEquals(1, said.size, said.toString())
    }

    @Test fun shortPhraseJavJustSaidIsItsOwnVoice() = runBlocking {
        val llm = SlowLlm(); val said = mutableListOf<String>()
        val b = brain(llm, said); b.start()
        b.input("thanks")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val n = b.turns.value.size
        b.onEvent(BrainEvent("transcript", "s1", text = "Okay."))   // its own "Okay." through the speaker
        delay(800)
        assertEquals(n, b.turns.value.size)
    }

    // ---- Interrupt (owner: not while Jav works, unless the wake word; a setting: anytime / on keyword / never)
    private suspend fun doneInput(b: Supervisor): String {
        withTimeout(15_000) { while (b.turns.value.none { it.status == "done" }) delay(20) }
        return b.turns.value.first { it.status == "done" }.input
    }

    @Test fun onKeywordWordsWhileWorkingAreIgnored() = runBlocking {
        val said = mutableListOf<String>(); val b = brain(SlowLlm(ms = 4_000), said); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(2_800)   // past the mid-sentence grace
        b.onEvent(BrainEvent("live", "s1", text = "something else entirely"))
        assertEquals(null, b.live.value, "live text while Jav works isn't shown")
        b.onEvent(BrainEvent("transcript", "s1", text = "something else entirely"))
        val input = doneInput(b)
        assertTrue("else" !in input, input)
        assertEquals(1, b.turns.value.size, b.turns.value.map { it.input to it.status }.toString())
    }

    @Test fun onKeywordTheWakeWordInterrupts() = runBlocking {
        val said = mutableListOf<String>(); val b = brain(SlowLlm(ms = 4_000), said); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(2_800)
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("live", "s1", text = "Jav, what time is it"))
        assertTrue(b.live.value != null, "after the wake word the words show")
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what time is it"))
        val input = doneInput(b)
        assertTrue("time" in input, input)
    }

    /** Step 1 acts at once and continues; step 2 (the answer) takes [ms]. */
    private class WorkingLlm(val ms: Long) : Llm {
        override val name = "working"; override val ready = true
        var calls = 0
        override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
            val first = synchronized(this) { calls++ % 2 == 0 }
            val r = if (first) """{"addressed":true,"reasoning":"work it out first","intent":"math","possible":true,"then":"continue","say":"","actions":[{"device":"this Jav","action":"math.calc","args":{"expression":"2+2"}}]}"""
                    else { delay(ms); """{"addressed":true,"reasoning":"answer now","intent":"math","possible":true,"then":"listen","say":"It's four.","actions":[]}""" }
            onText(r)
            return LlmResult(r)
        }
    }

    @Test fun neverBackToBackSentenceWhileItWorks() = runBlocking {
        // The owner's log: segments follow each other with no gap, so "never mind" seemed to start as the request did.
        val said = mutableListOf<String>(); val b = brain(WorkingLlm(3_000), said, interrupt = "never"); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        val t0 = System.currentTimeMillis()
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's two plus two", audioStart = t0 - 4_000, audioEnd = t0))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.outcomes.isNullOrEmpty() && b.turns.value.firstOrNull()?.steps.isNullOrEmpty()) delay(10) }
        delay(600)   // acted, still working on the answer
        b.onEvent(BrainEvent("transcript", "s1", text = "never mind cancel that", audioStart = t0, audioEnd = System.currentTimeMillis()))
        withTimeout(8_000) { while (said.isEmpty()) delay(10) }
        delay(800)
        assertEquals(1, b.turns.value.size, b.turns.value.map { it.input to it.status }.toString())
        assertEquals(listOf("It's four."), said)
    }

    @Test fun talkingOverTheFinishedAnswerAlwaysWorks() = runBlocking {
        val said = mutableListOf<String>(); val b = brain(SlowLlm(ms = 200, answer = "Here is a long answer about many different things."), said, interrupt = "never"); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, tell me something"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        // still speaking (no onSpoke yet): the owner talks over it
        val t = System.currentTimeMillis()
        b.onEvent(BrainEvent("transcript", "s1", text = "what about the weather today", audioStart = t - 1_500, audioEnd = t))
        withTimeout(5_000) { while (b.turns.value.count { it.status == "done" } < 2) delay(10) }
    }

    @Test fun aNewRequestStopsTheOldVoiceFirst() = runBlocking {
        val out = mutableListOf<String>()
        val b = Supervisor(BrainConfig(speculative = false, interrupt = "anytime"), SlowLlm(ms = 200, answer = "Here is a long answer about many different things."), { null },
            StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { synchronized(out) { out += d.type } } },
            { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("tell me something")
        withTimeout(5_000) { while (synchronized(out) { out.count { it == "say" } } < 1) delay(10) }
        b.input("and something else")
        withTimeout(5_000) { while (synchronized(out) { out.count { it == "say" } } < 2) delay(10) }
        val o = synchronized(out) { out.toList() }
        assertEquals(listOf("say", "stop", "say"), o.filter { it == "say" || it == "stop" }, o.toString())
    }

    @Test fun theOverlayClosedMutesTheRequest() = runBlocking {
        for (speak in listOf(false, true)) {
            val out = mutableListOf<String>()
            val b = Supervisor(BrainConfig(speculative = false), SlowLlm(ms = 600, answer = "Here you go."), { null },
                StaticKnowledge(Knowledge(personality = "p")), { null },
                object : OutputSink { override suspend fun emit(d: OutputDirective) { synchronized(out) { out += d.type } } },
                { System.currentTimeMillis() }, { "now" })
            b.start()
            b.input("tell me something")
            delay(200)
            b.detach(speak)
            withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(20) }
            delay(100)
            assertEquals(speak, synchronized(out) { "say" in out }, "speak=$speak: $out")
        }
    }

    @Test fun neverEvenWithTheWakeWord() = runBlocking {
        val said = mutableListOf<String>(); val b = brain(SlowLlm(ms = 4_000), said, interrupt = "never"); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(2_800)
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what time is it"))
        val input = doneInput(b)
        assertTrue("time" !in input, input)
    }

    @Test fun anytimeJoinsTheRequest() = runBlocking {
        val said = mutableListOf<String>(); val b = brain(SlowLlm(ms = 4_000), said, interrupt = "anytime"); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(2_800)
        b.onEvent(BrainEvent("transcript", "s1", text = "in Paris tomorrow"))
        val input = doneInput(b)
        assertTrue("Paris" in input && "weather" in input, input)
    }

    @Test fun addInformationGoesToTheRequest() = runBlocking {
        val said = mutableListOf<String>(); val llm = SlowLlm(ms = 4_000); val b = brain(llm, said, interrupt = "add"); b.start()
        b.onEvent(BrainEvent("session", "s1", event = "wake"))
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        delay(2_800)
        b.onEvent(BrainEvent("session", "s1", event = "wake"))   // a wake word doesn't stop it either
        b.onEvent(BrainEvent("transcript", "s1", text = "in Paris"))
        // The same request goes on: one more step with the added words, no new turn, nothing dropped.
        withTimeout(15_000) { while (synchronized(llm.seen) { llm.seen.none { "the owner also said" in it } }) delay(20) }
        val added = synchronized(llm.seen) { llm.seen.first { "the owner also said" in it } }
        assertTrue("in Paris" in added, added)
        withTimeout(15_000) { while (b.turns.value.first().steps.size < 2) delay(20) }
        assertEquals(1, b.turns.value.size, b.turns.value.map { it.input }.toString())
        assertEquals(0, b.turns.value.count { it.status.startsWith("dropped") }, "nothing was dropped")
    }

    @Test fun addInformationAfterTheAnswerContinuesIt() = runBlocking {
        val said = mutableListOf<String>(); val llm = SlowLlm(ms = 300); val b = brain(llm, said, interrupt = "add"); b.start()
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather"))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        System.currentTimeMillis().let { b.onSpoke(it, it) }
        b.onEvent(BrainEvent("transcript", "s1", text = "and tomorrow?"))
        withTimeout(10_000) { while ((b.turns.value.firstOrNull()?.steps?.size ?: 0) < 2) delay(20) }
        assertEquals(1, b.turns.value.size, b.turns.value.map { it.input }.toString())
    }

    // Owner: "So what are my next events in calendar, Jay?" after an answer was ignored: the clip's audio began while Jav
    // still worked (segments are back to back), so it counted as said while busy, though nothing ran any more.
    @Test fun addInformationAfterTheRequestEndedIsANewRequest() = runBlocking {
        val said = mutableListOf<String>(); val llm = SlowLlm(ms = 300); val b = brain(llm, said, interrupt = "add"); b.start()
        val t0 = System.currentTimeMillis()
        b.onEvent(BrainEvent("transcript", "s1", text = "Jav, what's the weather", audioStart = t0 - 2_000, audioEnd = t0))
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        delay(7_000)   // the answer's "more words" window is over
        b.onEvent(BrainEvent("transcript", "s1", text = "So what are my next events in calendar, Jay?", audioStart = t0 + 100, audioEnd = System.currentTimeMillis()))
        runCatching { withTimeout(10_000) { while (b.turns.value.size < 2) delay(20) } }
            .onFailure { error(b.log.value.joinToString("\n") { it.message } + "\nTURNS " + b.turns.value.map { it.input + "/" + it.status }) }
        assertTrue("calendar" in b.turns.value.first().input, b.turns.value.map { it.input }.toString())
    }

    @Test fun wordsWrittenTogetherHeardApartAreItsOwnVoice() = runBlocking {
        val said = mutableListOf<String>()
        val b = brain(SlowLlm(answer = "Opening WaterFox on your computer."), said, interrupt = "anytime"); b.start()
        b.input("open waterfox")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        val n = b.turns.value.size
        b.onEvent(BrainEvent("transcript", "s1", text = "Opening water fox"))
        delay(800)
        assertEquals(n, b.turns.value.size, b.turns.value.map { it.input }.toString())
    }
}

class InputHeatTest {
    @Test fun theDeviceJustUsedWins() {
        var now = 1_000_000L
        val b = Supervisor(BrainConfig(), FakeLlm { "" }, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { now }, { "now" })
        val usedNow = b.heat(0.6, inputAt = now - 2_000)
        val heardBetter = b.heat(0.9, inputAt = null)
        val usedLongAgo = b.heat(0.9, inputAt = now - 30 * 60_000)
        assertTrue(usedNow > heardBetter, "$usedNow vs $heardBetter")
        assertTrue(usedNow > usedLongAgo, "$usedNow vs $usedLongAgo")
    }
}

class SuggestionTest {
    private fun brain(on: Boolean, reply: String) = Supervisor(BrainConfig(speculative = false, suggestions = on), FakeLlm { reply }, { null },
        StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
        System::currentTimeMillis, { "now" })

    @Test fun repliesBecomePills() = kotlinx.coroutines.runBlocking {
        val b = brain(true, """{"addressed":true,"reasoning":"a weather question","intent":"chat","possible":true,"then":"listen","say":"Sunny.","actions":[],"replies":["And tomorrow?","Thanks"]}""")
        b.start(); b.input("Jav, weather?")
        kotlinx.coroutines.withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") kotlinx.coroutines.delay(10) }
        assertEquals(listOf("And tomorrow?", "Thanks"), b.turns.value.first().suggestions.map { it.text })
        assertTrue(b.turns.value.first().suggestions.all { it.kind == "reply" })
    }

    @Test fun sitesFirstThenReplies() {
        val b = brain(true, "")
        val o = ActionOutcome("this Jav", "web.search", true, kotlinx.serialization.json.buildJsonObject {
            put("sites", kotlinx.serialization.json.JsonArray(listOf("https://en.wikipedia.org/wiki/Cat" to "Cat", "https://www.example.com/a" to "A page", "https://en.wikipedia.org/wiki/Dog" to "Dog")
                .map { (u, t) -> kotlinx.serialization.json.buildJsonObject { put("url", kotlinx.serialization.json.JsonPrimitive(u)); put("title", kotlinx.serialization.json.JsonPrimitive(t)) } }))
        })
        val s = b.suggestionsFor(Decision(addressed = true, replies = listOf("Show more", "show more", "Thanks")), listOf(o))
        assertEquals(listOf("en.wikipedia.org", "example.com", "Show more", "Thanks"), s.map { it.text })
        assertEquals("https://en.wikipedia.org/wiki/Cat", s.first().url)
        assertTrue(b.suggestionsFor(Decision(addressed = true, then = "end", replies = listOf("Bye")), listOf(o)).isEmpty())
    }

    @Test fun offMeansNoPillsAndNoRepliesInTheGrammar() {
        assertTrue(brain(false, "").suggestionsFor(Decision(addressed = true, replies = listOf("Thanks")), emptyList()).isEmpty())
        assertTrue("replies ::=" !in PromptBuilder.grammar(emptyList()))
        assertTrue("replies ::=" in PromptBuilder.grammar(emptyList(), replies = true))
    }
}

class MailOrChatTest {
    private class Gw : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(
            DeviceInfo("m", "email", "email", true, listOf("email"), listOf("email.viewemails", "email.read")),
            DeviceInfo("c", "matrix", "matrix", true, listOf("message"), listOf("message.viewchats", "message.readchat")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += action; return ActionOutcome("", action, true, buildJsonObject { put("items", JsonPrimitive(0)) })
        }
    }

    private fun run(heard: String, reply: String): Gw {
        val gw = Gw()
        var n = 0
        val b = Supervisor(BrainConfig(), FakeLlm { if (n++ == 0) reply else """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" }).also { it.start() }
        b.onEvent(BrainEvent("transcript", "s", text = heard))
        runBlocking { withTimeout(5_000) { while (b.turns.value.isEmpty() || b.turns.value.any { it.status in setOf("thinking", "acting") }) delay(10) } }
        return gw
    }

    @Test fun chatsAreNotEmail() {
        val gw = run("Jav, check my chats", """{"addressed": true, "say": "Checking.", "actions": [{"device": "email", "action": "email.viewemails", "args": {}}], "then": "continue"}""")
        assertEquals(listOf("message.viewchats"), gw.calls)
    }

    @Test fun checkMyChatsWithNoAction() {
        val gw = run("Jav, check my chats", """{"addressed": true, "say": "Sure.", "actions": [], "then": "listen"}""")
        assertEquals(listOf("message.viewchats"), gw.calls)
    }

    @Test fun emailIsNotChats() {
        val gw = run("Jav, any new emails?", """{"addressed": true, "say": "Checking.", "actions": [{"device": "matrix", "action": "message.viewchats", "args": {}}], "then": "continue"}""")
        assertEquals(listOf("email.viewemails"), gw.calls)
    }

    @Test fun talkingIsNotChats() {
        val gw = run("Jav, can we chat a bit?", """{"addressed": true, "say": "Sure, what about?", "actions": [], "then": "listen"}""")
        assertTrue(gw.calls.isEmpty())
    }
}

class SendChatTest {
    private class Gw : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(
            DeviceInfo("m", "email", "email", true, listOf("email"), listOf("email.send")),
            DeviceInfo("c", "matrix", "matrix", true, listOf("message"), listOf("message.send")))
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            calls += "$action $args"; return ActionOutcome("", action, true, buildJsonObject { put("sent", JsonPrimitive(true)) })
        }
    }

    @Test fun sendAMessageIsAChat() {
        val gw = Gw()
        var n = 0
        val b = Supervisor(BrainConfig(), FakeLlm { if (n++ == 0) """{"addressed": true, "say": "Sending.", "actions": [{"device": "email", "action": "email.send", "args": {"to": "Ana", "subject": "Hi", "text": "See you at 6"}}], "then": "continue"}"""
            else """{"addressed": true, "say": "Sent.", "actions": [], "then": "listen"}""" },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" }).also { it.confirmSend = { _, _ -> true }; it.start() }
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, send a message to Ana saying see you at 6"))
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        assertTrue(gw.calls.single().startsWith("message.send"), gw.calls.toString())
        assertTrue("Ana" in gw.calls.single() && "see you at 6" in gw.calls.single().lowercase())
    }

    // Owner: "if an email has attachments it should tell me … pill buttons to save all … attach 'file' to the email".
    private class MailGw : DeviceGateway {
        val calls = mutableListOf<String>()
        override suspend fun devices() = listOf(
            DeviceInfo("m", "email", "email", true, listOf("email"), listOf("email.read", "email.send", "email.saveattachments")),
            DeviceInfo("pc", "desktop", "computer", true, listOf("filesystem", "launch"), listOf("filesystem.create", "filesystem.read", "filesystem.search", "launch.open")))
        val made = mutableSetOf("~/Downloads/a.pdf")
        override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
            // email.send at Ask (the server's level): "CONFIRM: …" until the owner's OK comes back as _confirmed.
            if (action == "email.send" && args["_confirmed"] != JsonPrimitive(true)) return ActionOutcome("", action, false, error = "CONFIRM: send an email")
            calls += "$action $args"
            fun s(k: String) = (args[k] as? JsonPrimitive)?.content.orEmpty()
            return when (action) {
                "email.read" -> ActionOutcome("", action, true, buildJsonObject {
                    put("email", buildJsonObject { put("id", JsonPrimitive("work:7")); put("subject", JsonPrimitive("Report")) })
                    put("attachmentCount", JsonPrimitive(2)) })
                "email.saveattachments" -> ActionOutcome("", action, true, buildJsonObject {
                    put("files", kotlinx.serialization.json.JsonArray(listOf("a.pdf", "b.png").map { n -> buildJsonObject { put("name", JsonPrimitive(n)); put("base64", JsonPrimitive("AAEC")) } })) })
                "filesystem.create" -> if (made.add(s("path"))) ActionOutcome("", action, true, buildJsonObject { put("path", JsonPrimitive(s("path"))) })
                    else ActionOutcome("", action, false, error = "already exists: ${s("path")}")
                "filesystem.search" -> ActionOutcome("", action, true, buildJsonObject { put("files", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("path", JsonPrimitive("/home/o/Documents/cv.pdf")) }))) })
                "filesystem.read" -> ActionOutcome("", action, true, buildJsonObject { put("path", JsonPrimitive(s("path"))); put("base64", JsonPrimitive("JVBE")) })
                else -> ActionOutcome("", action, true, buildJsonObject { put("sent", JsonPrimitive(true)) })
            }
        }
    }
    private fun mailBrain(gw: MailGw, first: String, asked: MutableList<String> = mutableListOf()): Supervisor {
        var n = 0
        return Supervisor(BrainConfig(deviceId = "desktop"), FakeLlm { if (n++ == 0) first else """{"addressed": true, "say": "Done.", "actions": [], "then": "listen"}""" },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" }).also { b -> b.confirmSend = { _, t -> asked += t; true }; b.start() }
    }
    private fun Supervisor.waitDone() = runBlocking { withTimeout(5_000) { while (turns.value.none { it.status == "done" }) delay(10) } }

    @Test fun saveAllAttachments() {
        val gw = MailGw()
        val b = mailBrain(gw, """{"addressed": true, "say": "Reading it.", "actions": [{"device": "email", "action": "email.read", "args": {"email": "report"}}], "then": "continue"}""")
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, read the report email"))
        b.waitDone()
        val pill = b.turns.value.first().suggestions.first { it.action == "email.saveattachments" }
        assertEquals("Save all 2", pill.text)
        val r = runBlocking { b.runSuggestion(pill) }!!
        assertTrue(r.ok, r.error)
        val saved = (r.data!!["saved"] as JsonPrimitive).content
        assertEquals("~/Downloads/a (2).pdf\n~/Downloads/b.png", saved, "never over a file")
        assertTrue(gw.calls.none { "base64" in it && it.startsWith("filesystem.create") && "a.pdf\"" in it && "(2)" !in it && it.indexOf("a.pdf") < 0 })
    }

    @Test fun attachAFile() {
        val gw = MailGw(); val asked = mutableListOf<String>()
        val b = mailBrain(gw, """{"addressed": true, "say": "Sending.", "actions": [{"device": "email", "action": "email.send", "args": {"to": "ana@example.org", "subject": "CV", "text": "Here's my CV", "attach": "cv.pdf"}}], "then": "continue"}""", asked)
        b.onEvent(BrainEvent("transcript", "s", text = "Jav, email my CV to ana@example.org, attach cv.pdf"))
        b.waitDone()
        val sent = gw.calls.single { it.startsWith("email.send") }
        assertTrue("\"files\"" in sent && "cv.pdf" in sent && "JVBE" in sent && "attach\"" !in sent, sent)
        assertTrue("Attached: cv.pdf" in asked.single(), asked.toString())
    }
}

/** Owner: "it seemed to activate when I never called it for random nonsense text and it actually replied". */
class NameCheckTest {
    @Test fun wordsAfterAVoiceWakeNameJav() {
        val b = Supervisor(BrainConfig(name = "Jay"), FakeLlm { "" }, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, { 0L }, { "now" })
        for (t in listOf("Hey you device, find my CV file.", "Your device, sleep.", "Yo, yo device. Find me pizza places nearby.", "Jaev, the other... yeah.",
                "Hey, hey, Jay. You device.", "Jarvis, what time is it", "Hey Jav", "Javi what's up", "Okay, find your device."))
            assertTrue(b.nameLike(t, "youdevice"), t)
        for (t in listOf("I'm gonna go to the store and see what happens.", "Hello, and welcome to the last episode of the Microsoft Office.",
                "Say you add one over here, let's align it to the right", "What should I ask Claude to just help debug? Oh.", "Too long to type."))
            assertFalse(b.nameLike(t, "jamey"), t)
        assertTrue(b.nameLike("you device", "youdevice"))
    }
}
