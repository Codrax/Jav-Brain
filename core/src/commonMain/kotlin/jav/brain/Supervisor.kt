package jav.brain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

enum class LogLevel { DEBUG, INFO, WARN, ERROR }
data class LogEntry(val time: Long, val level: LogLevel, val message: String)

/**
 * The brain. Reads what the VPU hears (live words, final transcripts, session events), decides for each utterance
 * whether it was meant for Jav, and if so what to do (device actions through the proxy) and what to say
 * (directives for the output). One utterance at a time.
 *
 * Realtime: when the user stops talking, the decision starts on the live text right away; the final transcript
 * confirms it (same words → nothing is redone) or replaces it. Nothing is said or done before that confirmation.
 */
class Supervisor(
    @Volatile var config: BrainConfig,
    @Volatile var llm: Llm,
    private val gateway: () -> DeviceGateway?,
    private val knowledge: KnowledgeSource,
    private val session: () -> SessionControl?,
    private val output: OutputSink,
    private val clock: () -> Long,
    /** "Thursday 25 December 2026, 19:40" in the device's time zone. */
    private val nowText: () -> String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inbox = Channel<Utterance>(Channel.UNLIMITED)

    private val _turns = MutableStateFlow<List<Turn>>(emptyList())
    /** Newest first. */
    val turns: StateFlow<List<Turn>> = _turns.asStateFlow()
    private val _outputs = MutableStateFlow<List<OutputDirective>>(emptyList())
    val outputs: StateFlow<List<OutputDirective>> = _outputs.asStateFlow()
    private val _live = MutableStateFlow<BrainEvent?>(null)
    val live: StateFlow<BrainEvent?> = _live.asStateFlow()
    private val _state = MutableStateFlow("idle")
    /** idle | thinking | acting | waiting (for the final transcript) */
    val state: StateFlow<String> = _state.asStateFlow()
    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    val devices: StateFlow<List<DeviceInfo>> = _devices.asStateFlow()
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()
    private val _logEvents = MutableSharedFlow<LogEntry>(extraBufferCapacity = 256)
    val logEvents: SharedFlow<LogEntry> = _logEvents.asSharedFlow()
    @Volatile var sessionId: String? = null
        private set
    @Volatile var knowledgeInfo: String = knowledge.description
        private set

    private val history = ArrayList<Msg>()
    private var lastActivity = 0L
    private var nextTurnId = 1L
    private var nextOutputId = 1L
    /** Utterance waiting for its final transcript (speculative start on the live text). */
    @Volatile private var pending: Utterance? = null
    /** When Jav itself was talking (its own voice comes back through the mic): [start, end] epoch ms. */
    private val speaking = ArrayDeque<LongArray>()
    private var devicesAt = 0L
    private var loop: Job? = null

    private class Utterance(val sessionId: String?, val text: String, val source: String, val audioStart: Long?, val audioEnd: Long?) {
        /** Final text from the transcript (speculative utterances only). */
        val final = CompletableDeferred<String?>()
        @Volatile var turnId = 0L
    }

    fun start() {
        loop = scope.launch { for (u in inbox) runCatching { handle(u) }.onFailure { if (it is CancellationException) throw it; log(LogLevel.ERROR, "turn failed: ${it.message}") } }
        scope.launch {
            refreshDevices(force = true)
            // Read the system prompt now, so the first utterance doesn't wait for it.
            val t0 = clock()
            runCatching { llm.warm(PromptBuilder.system(config, knowledge.current(), _devices.value)) }
            log(LogLevel.DEBUG, "system prompt ready in ${clock() - t0} ms")
        }
        log(LogLevel.INFO, "Brain ready · ${llm.name}")
    }

    fun close() { scope.cancel(); llm.close() }

    // ------------------------------------------------------------------ input

    fun onEvent(e: BrainEvent) {
        when (e.type) {
            "live" -> if (!isEcho(e.audioStart, e.audioEnd)) _live.value = e
            "session" -> onSession(e)
            "transcript" -> onTranscript(e)
        }
    }

    /** Text typed in the debug UI / POST /brain/input: treated like a final transcript, always addressed to Jav. */
    fun input(text: String) {
        inbox.trySend(Utterance(sessionId, text.trim(), "manual", null, null).also { it.final.complete(null) })
    }

    private fun onSession(e: BrainEvent) {
        when (e.event) {
            "wake" -> {
                if (clock() - lastActivity > config.conversationGapMs && history.isNotEmpty()) {
                    history.clear(); log(LogLevel.DEBUG, "new conversation")
                }
                sessionId = e.sessionId
                log(LogLevel.INFO, "session ${e.sessionId?.take(8)} woke (${e.keyword ?: "?"})")
            }
            "speech_end" -> {
                val l = _live.value
                if (config.speculative && l != null && l.sessionId == e.sessionId && !l.text.isNullOrBlank() && pending == null) {
                    val u = Utterance(e.sessionId, l.text.trim(), "live", l.audioStart, l.audioEnd)
                    pending = u
                    inbox.trySend(u)
                }
            }
            "sleep" -> {
                if (sessionId == e.sessionId) sessionId = null
                _live.value = null
                log(LogLevel.INFO, "session ${e.sessionId?.take(8)} ended (${e.event})")
            }
        }
    }

    private fun onTranscript(e: BrainEvent) {
        val text = e.text?.trim().orEmpty()
        if (_live.value?.sessionId == e.sessionId) _live.value = null
        if (isEcho(e.audioStart, e.audioEnd)) { log(LogLevel.DEBUG, "ignored own voice: \"$text\""); return }
        val p = pending
        if (p != null && p.sessionId == e.sessionId) {
            pending = null
            p.final.complete(text)   // the speculative turn compares and confirms or restarts
            return
        }
        if (text.isEmpty()) return
        inbox.trySend(Utterance(e.sessionId, text, "transcript", e.audioStart, e.audioEnd).also { it.final.complete(null) })
    }

    /** Called by the output when Jav spoke from [start] to [end]: audio overlapping that is its own voice. */
    fun onSpoke(start: Long, end: Long) {
        synchronized(speaking) { speaking.addLast(longArrayOf(start, end)); while (speaking.size > 20) speaking.removeFirst() }
    }

    private fun isEcho(audioStart: Long?, audioEnd: Long?): Boolean {
        if (audioStart == null || audioEnd == null) return false
        return synchronized(speaking) {
            speaking.any { (s, en) -> audioStart < en + 300 && audioEnd > s && overlapShare(audioStart, audioEnd, s, en + 300) > 0.5 }
        }
    }

    private fun overlapShare(a0: Long, a1: Long, b0: Long, b1: Long): Double {
        val o = (minOf(a1, b1) - maxOf(a0, b0)).coerceAtLeast(0)
        return o.toDouble() / (a1 - a0).coerceAtLeast(1)
    }

    // ------------------------------------------------------------------ one utterance

    private suspend fun handle(u: Utterance) {
        val t0 = clock()
        var text = u.text
        val turnId = nextTurnId++
        u.turnId = turnId
        record(Turn(turnId, u.sessionId, text, u.source, "thinking", startedAt = t0))
        _state.value = "thinking"
        runCatching { session()?.extend(config.thinkExtendMs) }

        // Say it while the actions are still being generated, but only for words that are final.
        var saidEarly: String? = null
        val early: (String) -> Unit = { s -> saidEarly = s; scope.launch { say(u.sessionId, s) } }
        var attempt = decide(text, emptyList(), early.takeIf { u.source != "live" })
        if (u.source == "live") {
            update(turnId) { it.copy(status = "waiting for transcript", decision = attempt.decision, raw = attempt.raw) }
            _state.value = "waiting"
            val final = withTimeoutOrNull(15_000) { u.final.await() }
            when {
                final == null -> log(LogLevel.WARN, "no final transcript in 15 s: going with the live text")
                same(final, text) -> log(LogLevel.DEBUG, "transcript confirmed the live text")
                final.isBlank() -> { update(turnId) { it.copy(status = "dropped (empty transcript)") }; _state.value = "idle"; return }
                else -> {
                    log(LogLevel.INFO, "transcript differs, deciding again: \"$final\"")
                    text = final
                    update(turnId) { it.copy(input = final, source = "live → transcript") }
                    _state.value = "thinking"
                    attempt = decide(text, emptyList(), early)
                }
            }
        }

        val first = attempt.decision
        if (attempt.error != null || first == null) {
            update(turnId) { it.copy(status = "error", error = attempt.error, raw = attempt.raw, totalMs = clock() - t0) }
            _state.value = "idle"
            return
        }
        var d: Decision = first
        lastActivity = clock()
        if (!d.addressed) {
            // Kept in the conversation: context for what comes next, and the prompt stays cached.
            attempt.sent?.let { addHistory(it, Msg("assistant", NOT_ADDRESSED)) }
            update(turnId) { applyStats(it.copy(status = "not for me", decision = d, raw = attempt.raw, totalMs = clock() - t0), attempt) }
            log(LogLevel.INFO, "not for me: \"$text\"")
            _state.value = "idle"
            return
        }

        // Addressed: remember the exchange, speak, act, maybe look at results and decide again.
        addHistory(attempt.sent ?: Msg("user", "Transcript: \"$text\""), Msg("assistant", compact(d)))
        val outcomes = mutableListOf<ActionOutcome>()
        var rounds = 1
        var raw = attempt.raw
        var totals = attempt
        while (true) {
            if (d.say.isNotBlank() && d.say.trim() != saidEarly?.trim()) say(u.sessionId, d.say)
            saidEarly = null
            if (d.actions.isNotEmpty()) {
                _state.value = "acting"
                update(turnId) { it.copy(status = "acting", decision = d) }
                val results = d.actions.map { act(it) }
                outcomes += results
                if (d.then == "wait_results" && rounds < config.maxActionRounds) {
                    rounds++
                    _state.value = "thinking"
                    val res = Msg("user", "Results: " + results.joinToString("; ") { r ->
                        "${r.device} ${r.action}: " + if (r.ok) Readable.words(r.data).take(700) else "error: ${r.error}"
                    } + "\nNow answer out loud.")
                    val next = decide(null, listOf(res), early)
                    raw += "\n" + next.raw
                    totals = totals.plus(next)
                    val nd = next.decision ?: break
                    addHistory(res, Msg("assistant", compact(nd)))
                    d = nd.copy(addressed = true)
                    continue
                }
            }
            break
        }
        update(turnId) {
            it.copy(status = "done", decision = d, outcomes = outcomes, rounds = rounds, raw = raw, totalMs = clock() - t0).let { t -> applyStats(t, totals) }
        }
        _state.value = "idle"
        if (d.then == "end") scope.launch {
            output.awaitIdle(30_000)
            runCatching { session()?.end() }
            log(LogLevel.DEBUG, "conversation done: ended the session")
        }
    }

    private class Attempt(val decision: Decision?, val raw: String, val r: LlmResult?, val error: String?, val sent: Msg? = null) {
        fun plus(o: Attempt) = Attempt(decision, raw, r?.let { a -> o.r?.let { b ->
            a.copy(promptTokens = a.promptTokens + b.promptTokens, promptMs = a.promptMs + b.promptMs, genTokens = a.genTokens + b.genTokens, genMs = a.genMs + b.genMs)
        } ?: a }, error, sent)
    }

    /** One model call. [text] = new transcript (or null when [extra] carries action results). */
    private suspend fun decide(text: String?, extra: List<Msg>, earlySay: ((String) -> Unit)? = null): Attempt {
        refreshDevices(force = false)
        val k = knowledge.current()
        knowledgeInfo = knowledge.description
        val devices = _devices.value
        val messages = ArrayList<Msg>(history)
        val sent = text?.let { Msg("user", "${PromptBuilder.context(nowText())}\nTranscript: \"$it\"") }
        if (sent != null) messages += sent
        messages += extra
        val prompt = Prompt(PromptBuilder.system(config, k, devices), messages)
        val grammar = PromptBuilder.grammar(devices)
        var said = false
        val r = llm.complete(prompt, grammar, config.model.maxTokens, config.model.temperature) { partial ->
            if (earlySay != null && !said) DecisionParser.earlySay(partial)?.let { said = true; if (it.isNotBlank()) earlySay(it) }
            !(text != null && DecisionParser.earlyNotAddressed(partial))
        }
        if (r.error != null) { log(LogLevel.ERROR, "model: ${r.error}"); return Attempt(null, r.text, r, r.error, sent) }
        if (r.stopped) return Attempt(Decision(addressed = false), r.text, r, null, sent)
        return try {
            Attempt(DecisionParser.parse(r.text), r.text, r, null, sent)
        } catch (e: Exception) {
            log(LogLevel.ERROR, "bad model output: ${e.message}")
            Attempt(null, r.text, r, "bad model output: ${e.message}")
        }
    }

    private suspend fun act(a: PlannedAction): ActionOutcome {
        val g = gateway() ?: return ActionOutcome(a.device, a.action, false, error = "no proxy configured")
        val dev = _devices.value.firstOrNull { it.name.equals(a.device, true) } ?: _devices.value.firstOrNull { it.uuid == a.device }
            ?: return ActionOutcome(a.device, a.action, false, error = "unknown device").also { log(LogLevel.WARN, "unknown device ${a.device}") }
        val r = try { g.control(dev.uuid, a.action, a.args) } catch (e: Exception) {
            ActionOutcome(dev.name, a.action, false, error = e.message)
        }.copy(device = dev.name)
        log(if (r.ok) LogLevel.INFO else LogLevel.WARN, "${dev.name}: ${a.action}(${a.args}) → ${if (r.ok) "ok" else r.error}")
        return r
    }

    private suspend fun say(sessionId: String?, text: String) {
        val d = OutputDirective(nextOutputId++, sessionId, "say", text.trim(), interrupt = false, createdAt = clock())
        _outputs.update { (listOf(d) + it).take(100) }
        log(LogLevel.INFO, "SAY \"${d.text}\"")
        output.emit(d)
    }

    // ------------------------------------------------------------------ helpers

    suspend fun refreshDevices(force: Boolean) {
        if (!force && clock() - devicesAt < 30_000) return
        devicesAt = clock()
        val g = gateway() ?: run { _devices.value = emptyList(); return }
        try {
            val list = g.devices()
            if (list.map { it.name to it.actions } != _devices.value.map { it.name to it.actions })
                log(LogLevel.INFO, "devices: " + list.joinToString { "${it.name}${if (it.connected) "" else " (offline)"} ${it.actions.size} actions" })
            _devices.value = list
        } catch (e: Exception) {
            log(LogLevel.WARN, "proxy: ${e.message}")
        }
    }

    private fun addHistory(vararg m: Msg) {
        history.addAll(m)
        // Drop the older half at once: the conversation stays cached (natively) between trims.
        val max = config.historyTurns * 2
        if (history.size > max) repeat(history.size - max / 2) { history.removeAt(0) }
    }

    private val NOT_ADDRESSED = """{"addressed":false,"say":"","actions":[],"then":"listen"}"""
    private fun compact(d: Decision) = BrainJson.encodeToString(Decision.serializer(), d)

    private fun same(a: String, b: String): Boolean {
        fun n(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").replace(Regex("\\s+"), " ").trim()
        return n(a) == n(b)
    }

    private fun applyStats(t: Turn, a: Attempt): Turn {
        val r = a.r ?: return t
        return t.copy(promptTokens = r.promptTokens, promptMs = r.promptMs, genTokens = r.genTokens, genMs = r.genMs, cache = r.cache ?: t.cache)
    }

    private fun record(t: Turn) = _turns.update { (listOf(t) + it).take(100) }
    private fun update(id: Long, f: (Turn) -> Turn) = _turns.update { l -> l.map { if (it.id == id) f(it) else it } }

    fun log(level: LogLevel, message: String) {
        val e = LogEntry(clock(), level, message)
        _log.update { (it + e).takeLast(400) }
        _logEvents.tryEmit(e)
    }

    fun status(deviceId: String) = BrainStatus(
        deviceId = deviceId, state = _state.value, model = llm.name, modelReady = llm.ready,
        capConnected = _devices.value.isNotEmpty(), devices = _devices.value.count { it.connected },
        knowledge = knowledgeInfo, sessionId = sessionId, now = clock(),
    )
}
