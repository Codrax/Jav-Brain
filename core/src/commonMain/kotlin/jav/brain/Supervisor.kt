package jav.brain

import kotlin.math.abs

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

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
    digestCache: DigestCache = NoDigestCache,
    /** Rewrites relative dates in a fact before it's saved ("next Tuesday" → "on Tuesday 29 December 2026"). */
    private val absoluteDates: (String) -> String = { it },
    /** The proxy's wake referee (who answers when several Javs heard it). Null = alone. */
    private val network: () -> BrainNetwork? = { null },
    /** This Jav's own device uuid on the proxy (BrainLink), so it doesn't list itself. */
    private val selfUuid: () -> String? = { null },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inbox = Channel<Utterance>(Channel.UNLIMITED)
    /** The facts compressed once per knowledge version when they outgrow their share (1/8) of the context. */
    private val digest = KnowledgeDigest({ llm }, { config.model.contextSize / 8 }, digestCache, scope, ::log)
    private fun withDigest(k: Knowledge) = k.copy(facts = digest.linesFor(k))

    @Volatile private var promptLevel = 0
    /** The last fit, reused while the full prompt is the same (counting tokens takes the model's lock). */
    @Volatile private var lastFit: Pair<String, PromptBuilder.Fitted>? = null
    /** The system prompt, shortened as far as the context window needs (`PromptBuilder.fitted`, counted by the model
     *  when it's loaded: the 3.2 characters a token estimate is cautious); a change is logged once. */
    private suspend fun systemPrompt(k: Knowledge, devices: List<DeviceInfo>): String = fitSystem(k, devices).text

    private suspend fun fitSystem(k: Knowledge, devices: List<DeviceInfo>): PromptBuilder.Fitted {
        val full = PromptBuilder.system(config, k, devices)
        lastFit?.let { (key, f) -> if (key == full) return f }
        // The device Jav runs on and Jav itself keep their hints longest (their actions are what's asked for most).
        val here = config.deviceId
        val keep = { d: DeviceInfo -> d.kind == "self" || (here.isNotBlank() && (d.name.equals(here, true) || d.model.equals(here, true) || d.uuid.equals(here, true))) }
        val tried = mutableListOf<Int>()
        val f = PromptBuilder.fitted(config, k, devices, keep = keep) { t ->
            (llm.countTokens(t).takeIf { it >= 0 } ?: ConversationMemory.estimate(t)).also { tried += it }
        }
        lastFit = full to f
        val level = if (f.fits) f.level else -1
        if (level != promptLevel) {
            promptLevel = level
            when {
                level < 0 -> log(LogLevel.WARN, "the instructions don't fit the context window (${config.model.contextSize} tokens) even with the actions shortened: link fewer devices or use a larger context")
                level > 0 -> log(LogLevel.INFO, "the device list is shortened to fit the context window (${f.tokens} of ${config.model.contextSize} tokens, level $level; " +
                    "levels tried: ${tried.joinToString(" / ")}; kept in full: ${devices.filter(keep).joinToString { it.name }.ifBlank { "none (this device \"$here\")" }})")
            }
        }
        return f
    }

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

    /** What the model sees of the conversation: recent exchanges verbatim, older ones compressed (ConversationMemory). */
    private val memory = ConversationMemory { config.historyTurns }
    /** This brain itself, as a device: "Jav, reset" / "start over" / "forget this conversation" → conversation.reset. */
    private val self get() = DeviceInfo(SELF, "this Jav", "self", true,
        listOf("conversation", "math", "units", "random", "time") + (if (appActions.isEmpty()) emptyList() else listOf("app")) + (if (webOn) listOf("web", "weather", "exchange", "places") else emptyList()),
        listOf("conversation.reset", "devices.capabilities", "clipboard.share", "math.calc", "units.convert", "random.generate", "time.in", "time.wait", "time.wait_until", "jobs.list") + (if (network() != null) listOf("notifications.check") else emptyList()) + (if (webOn) listOf("web.search", "web.read", "weather.get", "exchange.convert", "places.search", "places.info", "osm.add") else emptyList()) +
            (if (llm.canSee) listOf("screen.look", "picture.look") else emptyList()) + (if (localKnowledge != null) listOf("knowledge.remember", "knowledge.forget") else emptyList()) + appActions.keys)
    /** Memory and personality on this device (owner: no proxy set → still remember, locally). Javy's Customize edits it. */
    val localKnowledge: WritableKnowledge? get() = knowledge as? WritableKnowledge
    /** This Jav as a device (its own actions: math.calc, weather.get, time.wait…), for the app's workflow editor. */
    fun selfDevice(): DeviceInfo = self
    /** This Jav's uuid on the proxy (null without a link): workflows list it to run on it. */
    fun ownUuid(): String? = selfUuid()
    private val webOn get() = config.searchEngine != "off"
    private val web = WebSearch { config }
    private val online = Online({ config }, clock)
    private val places = Places(clock)
    val osm = OsmEdit({ config })

    /** Fast simple tasks on by default (owner: phones and low-end devices; the host sets it). */
    @Volatile var fastDefault = false
    /** Unset categories: [fastDefault], except the quick, harmless ones, on everywhere (owner, 2026-12-28: "a lot of scenarios
     *  still go through the ai engine": the PC sent "List my timers." to the model). */
    fun fastOn(category: String) = config.fastTasks[category] ?: (fastDefault || (fastEverywhere && category in FastTasks.EVERYWHERE))
    /** The host turns [FastTasks.EVERYWHERE] on (Javy); off in plain setups and tests. */
    @Volatile var fastEverywhere = false
    internal val fast = FastTasks(fastHost)
    private val fastHost get() = object : FastTasks.Host {
        override val selfName get() = self.name
        override fun clock() = this@Supervisor.clock()
        override fun deviceFor(action: String, kind: String?): String? {
            if (action in self.actions) return self.name
            val devs = _devices.value.filter { it.connected && action in it.actions }
            if (devs.isEmpty()) return null
            if (kind != null) devs.firstOrNull { it.kind == kind }?.let { return it.name }
            return workflowDevice("", action)
        }
        override suspend fun run(a: PlannedAction) = act(a)
        override fun placesAsked(text: String) = if (webOn) this@Supervisor.placesAsked(text) else null
        override suspend fun tellAsked(text: String) = this@Supervisor.tellAsked(text)
    }
    /**
     * The edit popup before anything goes to OpenStreetMap (owner: "a popup with all the typed data so I can edit it one
     * more time before pressing send"): the owner's version, or null = not sent. No screen = never sent.
     */
    @Volatile var confirmOsm: (suspend (OsmEdit.Draft) -> OsmEdit.Draft?)? = null
    /** The last places found (owner: tap a pill → "Tell me more about …"; "is it open?"). */
    @Volatile private var lastPlaces: List<Places.Place> = emptyList()
    /**
     * Files the owner attached with the + button (owner: files, photos, a screenshot, audio, the location), by path. On the
     * phone they sit in Javy's own folder, which device control can't read: [readLocal] (the host's) reads them instead.
     */
    private val attached = java.util.concurrent.ConcurrentHashMap<String, Attachment>()
    @Volatile var readLocal: (String) -> ByteArray? = { null }
    /** Actions the app hosting this brain adds to "this Jav" (the Javy app: app.settings opens its settings); they get the action's args. */
    @Volatile var appActions: Map<String, suspend (JsonObject) -> Unit> = emptyMap()
    /**
     * The owner's OK on this Jav's screen for an action its device asks about (Ask level: "CONFIRM: …"), e.g. a send
     * (the whole draft as text). Null = this host has no screen to ask on: such actions aren't done.
     */
    @Volatile var confirmSend: (suspend (action: String, text: String) -> Boolean)? = null
    @Volatile private var resetAfterTurn = false
    /** The proxy's devices plus this brain's own actions. */
    private fun allDevices() = listOf(self) + _devices.value
    /** Javy's orbs tapped to talk (owner): whatever Jav is still saying stops at once. */
    fun stopSpeaking() { if (talkingNow()) stopTalking("tapped to talk") }

    /** The same, for Javy's developer page. */
    fun devicesWithSelf(): List<DeviceInfo> = allDevices()

    /** Javy's developer page (owner): one action run by hand, the way the model's run (levels and confirmations apply). */
    suspend fun runByHand(a: PlannedAction): ActionOutcome {
        log(LogLevel.INFO, "by hand: ${a.action} on ${a.device} ${a.args}")
        return act(a).also { log(LogLevel.INFO, "by hand: ${a.action} → ${if (it.ok) "ok" else "failed: ${it.error}"}") }
    }
    private var lastActivity = 0L
    private var nextTurnId = 1L
    private val _jobs = MutableStateFlow<List<BackgroundJob>>(emptyList())
    /** Downloads and other background jobs Jav started (newest first, the last 20). */
    val jobs: StateFlow<List<BackgroundJob>> = _jobs.asStateFlow()
    private var nextOutputId = 1L
    /** Utterance waiting for its final transcript (speculative start on the live text). */
    @Volatile private var pending: Utterance? = null
    /** When Jav itself was talking (its own voice comes back through the mic): [start, end] epoch ms. */
    private val speaking = ArrayDeque<LongArray>()
    private var devicesAt = 0L
    private var loop: Job? = null
    @Volatile private var current: Job? = null

    /**
     * The owner closed Jav mid-request (Javy's overlay): stop the turn being worked on (the model call, actions still
     * running), drop what's queued, and ignore anything more from that session. What already ran stays done.
     */
    /** Sessions quiet because the owner cancelled them (not the referee): a new wake word opens them again. */
    private val cancelledSessions = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun cancel() {
        val sid = sessionId ?: pending?.sessionId
        sid?.let { quiet += it; cancelledSessions += it }
        while (inbox.tryReceive().isSuccess) { }
        pending = null
        _live.value = null
        current?.cancel()
        // And the voice goes quiet.
        scope.launch { runCatching { output.emit(OutputDirective(0, sid, type = "stop", interrupt = true, createdAt = clock())) } }
        _turns.value.firstOrNull()?.let { t ->
            if (t.status != "done" && t.status != "error" && t.status != "not for me" && !t.status.startsWith("dropped"))
                update(t.id) { it.copy(status = "dropped (cancelled)") }
        }
        _state.value = "idle"
        log(LogLevel.INFO, "cancelled by the owner")
    }

    /**
     * Javy's overlay was put away while Jav works, without cancelling (owner): nothing more is heard from that
     * conversation (later words are dropped; the request already said still gets its final transcript), and the request
     * being worked on finishes its actions. [speak] = the owner swiped the orbs away to let Jav finish talking; otherwise
     * (the overlay went off screen) Jav says nothing more for it.
     */
    fun detach(speak: Boolean) {
        val sid = sessionId ?: pending?.sessionId ?: currentU?.sessionId
        sid?.let { closed += it; while (closed.size > 50) closed.remove(closed.first()) }
        if (!speak) {
            currentU?.muted = true
            pending?.muted = true
            if (talkingNow()) stopTalking("overlay closed")
        }
        log(LogLevel.INFO, if (speak) "overlay swiped away: finishing out loud, not listening" else "overlay closed: finishing quietly, not listening")
    }

    private class Utterance(val sessionId: String?, val text: String, val source: String, val audioStart: Long?, val audioEnd: Long?,
                            /** The device it was said on (VA's deviceId), or "" for this brain's own device. */
                            val deviceId: String = "", val from: String = "",
                            /** What the owner attached with the + button. */
                            val attachments: List<Attachment> = emptyList()) {
        /** Final text from the transcript (speculative utterances only). */
        val final = CompletableDeferred<String?>()
        /** ai.ask: what this Jav ended up saying. */
        @Volatile var answer: CompletableDeferred<String>? = null
        @Volatile var turnId = 0L
        /** What was heard in the end (the transcript, when it replaced the live text). */
        @Volatile var heard: String = text
        /** Said its answer or ran an action: from here on it's finished, not replaced by newer words. */
        @Volatile var committed = false
        /** The overlay went away without a cancel ([detach]): actions still run, nothing more is said. */
        @Volatile var muted = false
        val voice get() = source == "live" || source == "transcript"
    }

    /** The utterance being worked on ([current]'s). */
    @Volatile private var currentU: Utterance? = null
    /** Conversations Jav itself ended: later transcripts from them are leftovers (its own goodbye, echoes). */
    private val closed = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** Sessions another brain answers (the proxy's referee): this one stays out of them. */
    private val quiet = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    /** Wake claims still waiting for the referee, per session. */
    private val verdicts = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    /** Other Javs online: devices of the proxy with the "ai" capability. */
    val peers: List<String> get() = _devices.value.filter { it.kind == "Jav" && it.connected }.map { it.name }

    /**
     * Runs one action on a device of the proxy for the host app (not the model): the Customize page saves
     * personality and facts with knowledge.set on the knowledge server. Null when there's no proxy.
     */
    suspend fun control(uuid: String, action: String, args: JsonObject): ActionOutcome? = gateway()?.control(uuid, action, args)

    /** A message from another Jav (its ai.tell, through the proxy): becomes input, always for this Jav. */
    fun onPeerMessage(fromName: String, text: String) {
        log(LogLevel.INFO, "message from $fromName: \"$text\"")
        // Just the request, as if said here (owner: with "Message from Jav on …" the receiving Jav ran the actions on the
        // sender's device); who sent it is only a label in the apps (Turn.from).
        inbox.trySend(Utterance(sessionId, text, "peer", null, null, config.deviceId, from = fromName).also { it.final.complete(null) })
    }

    /** A question from a client (ai.ask): thought through like a typed request; returns what this Jav answered. */
    suspend fun ask(text: String): String {
        val u = Utterance(sessionId, text.trim(), "manual", null, null, config.deviceId).also { it.final.complete(null) }
        val answer = CompletableDeferred<String>()
        u.answer = answer
        inbox.send(u)
        return withTimeoutOrNull(120_000) { answer.await() } ?: "(no answer in 2 minutes)"
    }

    private fun merged(a: Utterance, b: Utterance) =
        Utterance(b.sessionId, "${a.heard.trim().trimEnd('.')}. ${b.text.trim()}", "transcript", a.audioStart ?: b.audioStart, b.audioEnd,
            b.deviceId.ifBlank { a.deviceId }).also { it.final.complete(null) }

    /**
     * New words from the owner while Jav still works on the previous ones and hasn't answered or acted yet: that turn
     * is dropped and both are handled as one request (owner: overlapping turns, answers flashing, nonsense spoken).
     */
    private fun submitTranscript(u: Utterance) {
        val cu = currentU; val job = current
        if (cu != null && job != null && job.isActive && cu.voice && !cu.committed && cu.sessionId == u.sessionId) {
            job.cancel()
            _turns.value.firstOrNull { it.id == cu.turnId }?.let { t -> update(t.id) { it.copy(status = "dropped (more was said)") } }
            log(LogLevel.INFO, "more was said: \"${u.text}\", deciding on both")
            inbox.trySend(merged(cu, u))
            return
        }
        inbox.trySend(u)
    }

    fun start() {
        loop = scope.launch {
            var held: Utterance? = null
            while (true) {
                var u = held ?: inbox.receive()
                held = null
                // One request at a time (owner: "a client should not do multiple requests at once"): what the owner said
                // while Jav was busy is one request, not several answered in a row.
                while (true) {
                    val r = inbox.tryReceive().getOrNull() ?: break
                    if (u.source == "transcript" && r.source == "transcript" && r.sessionId == u.sessionId) {
                        log(LogLevel.INFO, "merged with what came before: \"${r.text}\"")
                        u = merged(u, r)
                    } else { held = r; break }
                }
                val turnU = u
                currentU = u   // before the job starts: its first words must already belong to it
                // Each turn in its own job, so the owner can cancel it ([cancel]) without stopping the loop.
                val job = scope.launch {
                    // A request never hangs (owner: "Jav PC is stuck doing something" for minutes): 3 minutes at most.
                    val ok = kotlinx.coroutines.withTimeoutOrNull(TURN_LIMIT_MS) {
                        runCatching { handle(turnU) }.onFailure { e ->
                            if (e is CancellationException) return@onFailure
                            log(LogLevel.ERROR, "turn failed: ${e.message}")
                            // Never left "thinking" (owner: "on PC it's stuck doing something, processes forever"): an error, said once.
                            _turns.value.firstOrNull()?.takeIf { !it.status.let { s -> s == "done" || s == "error" || s == "not for me" || s.startsWith("dropped") } }
                                ?.let { t -> update(t.id) { it.copy(status = "error", error = e.message ?: "failed") } }
                            runCatching { say(turnU.sessionId, "Sorry, something went wrong on my side with that.") }
                            _state.value = "idle"
                        }
                    }
                    if (ok == null) {
                        log(LogLevel.ERROR, "request took over ${TURN_LIMIT_MS / 1000} s: stopped")
                        _turns.value.firstOrNull()?.takeIf { !it.status.let { s -> s == "done" || s == "error" || s == "not for me" || s.startsWith("dropped") } }
                            ?.let { t -> update(t.id) { it.copy(status = "error", error = "took too long") } }
                        _state.value = "idle"
                        say(u.sessionId, "Sorry, that took too long. I stopped it.")
                    }
                }
                currentU = u
                current = job
                val span = longArrayOf(clock(), Long.MAX_VALUE)
                synchronized(busySpans) { busySpans.addLast(span); while (busySpans.size > 20) busySpans.removeFirst() }
                job.join()
                _activeTurn.value = null
                // Busy while it works only: talking over the finished answer is always allowed (owner); a new request's
                // first words stop the old voice (say), and Jav's own voice is still told apart (isEcho / echoText).
                // "Interrupt while speaking" off: busy until the voice is done too (onSpoke moves this to the real end).
                synchronized(busySpans) { span[1] = if (config.interruptSpeaking) clock() else maxOf(clock(), sayingUntil) }
                current = null
                currentU = null
                u.answer?.let { a ->
                    val t = _turns.value.firstOrNull { it.id == u.turnId }
                    a.complete(t?.steps?.lastOrNull { it.say.isNotBlank() }?.say ?: t?.decision?.say.orEmpty())
                }
            }
        }
        // Workflow schedules (owner: "the chatbot checks periodically"): every minute, local time.
        scope.launch {
            delay(2_000)   // the device list first
            while (true) {
                runCatching { scheduleTick(clock()) }.onFailure { if (it is CancellationException) throw it; log(LogLevel.DEBUG, "schedule check: ${it.message}") }
                delay(15_000)
            }
        }
        scope.launch {
            refreshDevices(force = true)
            // Read the system prompt now, so the first utterance doesn't wait for it.
            val t0 = clock()
            runCatching { llm.warm(systemPrompt(withDigest(knowledge.current()), allDevices())) }
            log(LogLevel.DEBUG, "system prompt ready in ${clock() - t0} ms")
        }
        log(LogLevel.INFO, "Brain ready · ${llm.name}")
    }

    fun close() { scope.cancel(); llm.close() }

    // ------------------------------------------------------------------ input

    fun onEvent(e: BrainEvent) {
        when (e.type) {
            "live" -> {
                val adding = config.interrupt == "add" && current?.isActive == true
                if (e.sessionId in quiet || (e.sessionId != null && e.sessionId in closed) || (!adding && !mayHear(e.audioStart, e.audioEnd))) return
                // Talking over Jav's finished answer always works (owner: the setting is for while it works on one).
                if (!adding && (config.interrupt == "anytime" || (config.interruptSpeaking && current?.isActive != true))) bargeIn(e.text)
                if (!isEcho(e.audioStart, e.audioEnd) && !echoText(e.text.orEmpty(), partial = true)) _live.value = e
            }
            "session" -> onSession(e)
            "transcript" -> onTranscript(e)
        }
    }

    /** Text typed in the debug UI / POST /brain/input: treated like a final transcript, always addressed to Jav. */
    fun input(text: String) = input(text, emptyList())

    /**
     * Typed input with files attached (owner: the + button: files, photos and videos, a camera photo, a screenshot, audio,
     * the location). With nothing typed the attachment alone is the request ("Here's a picture": the model asks or looks).
     */
    fun input(text: String, attachments: List<Attachment>) {
        for (a in attachments) if (a.path.isNotBlank()) {
            attached[a.path] = a
            lastPath = a.path; lastPathAt = clock()
            if (a.device.isNotBlank()) synchronized(pathsOn) { pathsOn[a.path] = a.device }
        }
        val t = text.trim().ifEmpty { if (attachments.isNotEmpty()) "(sent you this)" else return }
        inbox.trySend(Utterance(sessionId, t, "manual", null, null, config.deviceId, attachments = attachments).also { it.final.complete(null) })
    }

    /** The model's view of what was attached: kind, name, where it is (read it with picture.look / filesystem.read). */
    internal fun attachmentNote(list: List<Attachment>): String = if (list.isEmpty()) "" else "\n" + list.joinToString("\n") { a ->
        when (a.kind) {
            "location" -> "[The owner's location: ${a.lat}, ${a.lon}${a.name.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}]"
            else -> "[Attached ${a.kind.ifBlank { "file" }}: ${a.name}, path ${a.path}${a.device.takeIf { it.isNotBlank() }?.let { " on $it" } ?: ""}" +
                (if (a.kind == "picture" || a.kind == "screenshot" || a.kind == "photo") ": picture.look reads it]" else if (a.kind == "audio") ": voice.transcribe writes its text]" else ": filesystem.read reads it]")
        }
    }

    /** An attached file's bytes, read here (the host's [readLocal]), or null when [path] wasn't attached. */
    private fun attachedFile(path: String): Pair<Attachment, ByteArray>? {
        val a = attached[path.trim()] ?: return null
        return runCatching { readLocal(a.path) }.getOrNull()?.let { a to it }
    }

    private fun onSession(e: BrainEvent) {
        when (e.event) {
            "wake" -> {
                // A wake word after a cancel is a new request (owner: "Listening", but every word was ignored).
                e.sessionId?.let { if (cancelledSessions.remove(it)) quiet -= it }
                // The wake word while Jav works (Interrupt: on keyword / anytime): the owner interrupts, unless it's Jav
                // saying its own name. "never": Jav finishes first.
                val now = clock()
                val ownName = talkingNow() && OWN_NAME.containsMatchIn(nowSaying)
                if (busySince(now) == null && talkingNow() && !ownName) stopTalking("wake word")   // only speaking (Interrupt while speaking)
                else if (busySince(now) != null && config.interrupt != "never" && config.interrupt != "add" && !ownName) {
                    synchronized(interrupts) { interrupts.addLast(now); while (interrupts.size > 10) interrupts.removeFirst() }
                    if (talkingNow()) stopTalking("wake word")
                    // A request already answered or acted on gives way to the new one (what ran stays done); one not yet
                    // answered is joined with the new words (submitTranscript).
                    val cu = currentU
                    if (cu != null && cu.committed) {
                        current?.cancel()
                        _turns.value.firstOrNull { it.id == cu.turnId }?.let { t ->
                            if (t.status != "done" && t.status != "error" && t.status != "not for me" && !t.status.startsWith("dropped"))
                                update(t.id) { it.copy(status = "dropped (interrupted)") }
                        }
                        log(LogLevel.INFO, "interrupted by the wake word")
                    }
                }
                if (clock() - lastActivity > config.conversationGapMs && !memory.isEmpty()) {
                    memory.clear(); log(LogLevel.DEBUG, "new conversation")
                }
                sessionId = e.sessionId
                // Woken by a wake word (not a tap or the tray): its first words must name Jav (nameCheck).
                // A very sure wake (≥ 0.9) is trusted as it is: Whisper sometimes leaves the name out.
                if (voiceWoken.size > 50) { voiceWoken.clear(); addressedIn.clear() }
                e.sessionId?.let { sid -> if (e.keyword != null && e.keyword != "manual" && (e.score ?: 0.0) < 0.9) voiceWoken[sid] = e.keyword }
                e.timestamp.takeIf { it > 0 }?.let { t -> synchronized(wakes) { wakes.addLast(t); while (wakes.size > 10) wakes.removeFirst() } }
                scope.launch { deviceContext(maxAgeMs = 0) }   // ready by the time the user stops talking
                e.sessionId?.let { sid -> claimWake(sid, e.score ?: 0.0) }
                log(LogLevel.INFO, "session ${e.sessionId?.take(8)} woke (${e.keyword ?: "?"})")
            }
            "speech_end" -> {
                val l = _live.value
                val busy = currentU?.let { it.voice && !it.committed && it.sessionId == e.sessionId && current?.isActive == true } == true
                val adding = config.interrupt == "add" && current?.isActive == true
                if (config.speculative && l != null && l.sessionId == e.sessionId && !l.text.isNullOrBlank() && pending == null && !busy && !adding && e.sessionId !in closed
                    && mayHear(l.audioStart, l.audioEnd) && !echoText(l.text.orEmpty())) {
                    val u = Utterance(e.sessionId, l.text.trim(), "live", l.audioStart, l.audioEnd, l.deviceId.ifBlank { e.deviceId })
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

    /**
     * The claim's "heat" (owner's call: the Jav you talked to last should win a shared wake word). The wake score
     * (0..1) plus up to 1.0 for recency, fading over ~5 minutes since this Jav last answered: a Jav answered a minute
     * ago beats one that heard the word a little better.
     */
    internal fun heat(score: Double, inputAt: Long? = null): Double {
        var h = score
        lastSpokeAt.takeIf { it > 0 }?.let { h += kotlin.math.exp(-(clock() - it) / 300_000.0) }
        // The device the owner is using (owner: the latest mouse, keyboard or touch wins): up to 1.5, fading over ~2 min.
        inputAt?.let { h += 1.5 * kotlin.math.exp(-(clock() - it).coerceAtLeast(0) / 120_000.0) }
        return h
    }

    /** When the owner last touched this device (mouse, keyboard, touch), epoch ms, from the host app; null = unknown. */
    @Volatile var lastInput: (suspend () -> Long?)? = null

    /** Asks the proxy's referee whether this brain answers the wake word, or another one that heard it too. */
    private fun claimWake(sid: String, score: Double) {
        val n = network() ?: return
        val verdict = CompletableDeferred<Boolean>()
        verdicts[sid] = verdict
        scope.launch {
            val inputAt = runCatching { withTimeoutOrNull(1_000) { lastInput?.invoke() } }.getOrNull()
            val h = heat(score, inputAt)
            log(LogLevel.DEBUG, "wake claim: heat ${(h * 100).toInt() / 100.0} (word ${(score * 100).toInt() / 100.0}" +
                (inputAt?.let { ", last input ${(clock() - it) / 1000} s ago" } ?: "") + ")")
            val v = n.claim(h)
            if (v == null || v.lead) {
                if (v != null && v.claims > 1) log(LogLevel.INFO, "${v.claims} Javs heard it: this one answers")
                verdict.complete(true)
            } else {
                quiet += sid
                while (quiet.size > 50) quiet.remove(quiet.first())
                log(LogLevel.INFO, "${v.winnerName} answers this one: staying quiet")
                verdict.complete(false)
                runCatching { session()?.end() }
            }
        }
    }

    private suspend fun isQuiet(sid: String?): Boolean {
        if (sid == null) return false
        verdicts[sid]?.let { withTimeoutOrNull(3_000) { it.await() } }
        return sid in quiet
    }

    private fun onTranscript(e: BrainEvent) {
        val text = e.text?.trim().orEmpty()
        if (_live.value?.sessionId == e.sessionId) _live.value = null
        // Own voice, or words that may not interrupt Jav now: the speculative turn on them is dropped too (an empty
        // final), not answered from the live text (owner: "Opening water fox" heard back opened Waterfox again).
        // The timing check alone isn't enough when the wake word went off inside these words (owner: "What is the
        // project about, Jay?" said right after an answer: the clip, pre-roll and all, overlapped the end of Jav's voice
        // and was dropped as its own). The wake word is the owner's, unless Jav was saying its own name then.
        val ownWake = heardWake(e.audioStart, e.audioEnd) && !namedItself(e.audioStart, e.audioEnd)
        val ownVoice = (isEcho(e.audioStart, e.audioEnd) && !ownWake) || echoText(text)
        // Interrupt "add" (owner: "Add information"): words said while Jav works don't stop it; they go to the request
        // as more information, and the model decides whether they matter or were background talk.
        // Not the final transcript a speculative start is waiting for: that's this request itself, it confirms it below
        // (owner: every request was dropped as "empty transcript" with "Add information" on).
        val confirms = pending?.sessionId == e.sessionId
        if (!ownVoice && !confirms && config.interrupt == "add" && text.isNotBlank() && e.sessionId !in quiet && e.sessionId !in closed && current?.isActive == true) {
            synchronized(addedInfo) { addedInfo += text }
            log(LogLevel.INFO, "more information for the request: \"$text\"")
            return
        }
        // "add" and nothing running any more: there's no request to add to, so the words are a new one. The clip's audio
        // can start long before (VPU segments are back to back: the silence while Jav worked is in it), so the "said while
        // busy" check at its middle dropped follow-ups said after the answer (owner: "…, Jay?" often ignored).
        val addButFree = config.interrupt == "add" && current?.isActive != true && text.isNotBlank()
        if (ownVoice || (!addButFree && !mayHear(e.audioStart, e.audioEnd))) {
            log(LogLevel.DEBUG, if (ownVoice) "ignored own voice: \"$text\"" else "ignored while Jav works (interrupt: ${config.interrupt}): \"$text\"")
            pending?.takeIf { it.sessionId == e.sessionId }?.let { pending = null; it.final.complete("") }
            return
        }
        val p = pending
        if (p != null && p.sessionId == e.sessionId) {
            pending = null
            p.final.complete(text)   // the speculative turn compares and confirms or restarts
            return
        }
        if (text.isEmpty()) return
        if (e.sessionId != null && e.sessionId in closed) { log(LogLevel.DEBUG, "conversation already ended: ignored \"$text\""); return }
        submitTranscript(Utterance(e.sessionId, text, "transcript", e.audioStart, e.audioEnd, e.deviceId).also { it.final.complete(null) })
    }

    // ---- own words (echo by text: the timing check misses speech that's still playing or a late transcript)
    private val saidRecently = ArrayDeque<Pair<Long, String>>()

    /** Most of [text]'s words are in what Jav said in the last 45 s: its own voice heard through the speaker. */
    /** Words that partly repeat what Jav said in the last 45 s (owner: "even on laptop it can hear itself when talking … if the
     *  voice message does not really make sense to the context and it repeats words from itself, don't process it").
     *  [drop]: little else was heard (at most one word of 3+ letters Jav didn't say): its own voice, ignored. Otherwise
     *  [run] (the repeated words) goes to the model, which answers addressed: false unless it's clearly the owner. */
    internal class PartEcho(val drop: Boolean, val run: String)
    internal fun partEcho(text: String): PartEcho? {
        val split = Regex("[^\\p{L}\\p{N}]+")
        val heard = text.lowercase().split(split).filter { it.isNotEmpty() }
        if (heard.size < 3) return null
        val now = clock()
        val said = synchronized(saidRecently) { saidRecently.filter { now - it.first < 45_000 }.map { it.second.lowercase().split(split).filter { w -> w.isNotEmpty() } } }
        if (said.isEmpty()) return null
        val saidSet = said.flatten().filter { it.length >= 3 }.toSet()
        // The longest run of heard words that Jav said in that order.
        var best = 0; var at = 0
        for (sw in said) for (i in heard.indices) for (j in sw.indices) {
            var k = 0
            while (i + k < heard.size && j + k < sw.size && heard[i + k] == sw[j + k]) k++
            if (k > best) { best = k; at = i }
        }
        val content = heard.filter { it.length >= 3 }
        if (content.isEmpty()) return null
        val shared = content.count { it in saidSet }
        val share = shared.toDouble() / content.size
        val runContent = heard.subList(at, at + best).count { it.length >= 3 }
        if (!(best >= 4 || (best >= 3 && runContent >= 2) || share >= 0.35)) return null
        val own = content.size - shared
        return PartEcho(drop = own <= 1 && (best >= 3 || share >= 0.5), run = heard.subList(at, at + best).joinToString(" "))
    }

    private fun echoText(text: String, partial: Boolean = false): Boolean {
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val heard = words.filter { it.length >= 3 }
        val now = clock()
        if (heard.size < 3) {
            if (partial) return false   // live text grows: judged once there are enough words
            // Short: its own only if Jav said exactly these words in the last 15 s (owner: "You're welcome." heard back
            // and answered "You're welcome!"). "yes", "stop it" otherwise stay the owner's.
            if (words.isEmpty()) return false
            val phrase = words.joinToString(" ")
            return synchronized(saidRecently) {
                saidRecently.filter { now - it.first < 15_000 }.any { (_, said) ->
                    " ${said.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.joinToString(" ")} ".contains(" $phrase ")
                }
            }
        }
        val saidWords = synchronized(saidRecently) {
            while (saidRecently.isNotEmpty() && now - saidRecently.first().first > 45_000) saidRecently.removeFirst()
            saidRecently.map { it.second.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { w -> w.isNotEmpty() } }
        }
        if (saidWords.isEmpty()) return false
        val said = saidWords.flatten().filter { it.length >= 3 }.toSet()
        // Written together, heard apart (or the other way): "WaterFox" said, "water fox" heard.
        val joined = saidWords.joinToString(" ") { it.joinToString("") }
        return heard.count { it in said || joined.contains(it) }.toDouble() / heard.size >= 0.6
    }

    // ---- interrupting Jav while it works (BrainConfig.interrupt)
    /** Interrupt "add": words heard while the current request runs, for its next step (or one more turn after it). */
    private val addedInfo = mutableListOf<String>()
    private val _activeTurn = MutableStateFlow<Long?>(null)
    /** The turn being worked on, or waiting for more words ("add"): apps keep showing it across a new wake word. */
    val activeTurn: StateFlow<Long?> = _activeTurn.asStateFlow()
    /** The request being / last worked on, as heard (for "added while you answered …"). */
    @Volatile private var lastRequest = ""

    private fun takeAdded(): List<String> = synchronized(addedInfo) { addedInfo.toList().also { addedInfo.clear() } }

    private fun addedNote(words: List<String>) = "While you worked on this, the owner also said: " + words.joinToString(" ") { "\"$it\"" } +
        ". If it adds to, corrects or follows up on the request, or asks something new, handle it now as this request's next step " +
        "(redo or extend your answer, run what it needs). " +
        "If it's background talk or noise, keep your answer: then \"listen\", say \"\", no actions."

    private fun hasAdded() = synchronized(addedInfo) { addedInfo.isNotEmpty() }

    /**
     * "add": the request's last step is done; the turn shows as done, but words the owner adds while Jav still speaks
     * the answer, or right after, continue it as one more step (owner: "it's supposed to go fluidly", the steps stay).
     */
    private suspend fun awaitAdded(): List<String> {
        val t0 = clock()
        while (clock() - t0 < 60_000) {
            if (hasAdded()) { delay(400); return takeAdded() }   // a moment for the rest of the sentence
            // until Jav's voice is done, then a short while for the owner to go on (their words reach the brain ~1 s late)
            if (!talkingNow() && clock() - maxOf(t0, sayingUntil) > 3_500) break
            delay(100)
        }
        return takeAdded()
    }

    /** When Jav worked on a request: [start, end] epoch ms, end = MAX while it still runs (not while it only speaks the answer). */
    private val busySpans = ArrayDeque<LongArray>()
    /** Wake words heard while Jav worked (not its own name): from each one on, the owner's words count. */
    private val interrupts = ArrayDeque<Long>()

    /** The start of Jav's work at [t] (a request or its voice), or null when it was free. */
    private fun busySince(t: Long): Long? {
        synchronized(busySpans) { busySpans.lastOrNull { t >= it[0] && t <= it[1] }?.let { return it[0] } }
        if (config.interruptSpeaking) return null
        return synchronized(speaking) { speaking.lastOrNull { t >= it[0] && t <= it[1] + 300 }?.get(0) }
            ?: if (talkingNow() && t >= clock() - 1_000) clock() - 1 else null
    }

    /** May words said from [a0] to [a1] reach Jav (and show as live text)? Judged at their middle. */
    private fun mayHear(a0: Long?, a1: Long?): Boolean {
        val end = a1 ?: clock(); val start = a0 ?: end
        val since = busySince((start + end) / 2) ?: return true
        // Started right as Jav began: the owner paused mid-sentence and goes on (joined with the request). Only while
        // that request hasn't answered or acted yet: segments follow each other with no gap, so a new sentence "starts"
        // where the last one ended (owner: "Never mind, cancel that" got through on Never and ran after the search).
        if (start - since < 2_500 && current?.isActive == true && currentU?.committed == false) return true
        return when (config.interrupt) {
            "anytime" -> true
            "never" -> false
            else -> synchronized(interrupts) { interrupts.any { it >= since && it <= end + 1_000 } }
        }
    }

    // ---- barge-in (owner: when I start talking it should stop the voice output)
    @Volatile private var nowSaying = ""
    /** The turn whose words are being said. */
    @Volatile private var sayingTurn: Utterance? = null
    @Volatile private var sayingUntil = 0L
    private fun talkingNow() = clock() < sayingUntil

    /** Live words while Jav speaks that aren't what it's saying (Jav's own voice comes back through the mic): the owner. */
    private fun bargeIn(live: String?) {
        if (!talkingNow() || live.isNullOrBlank()) return
        fun words(t: String) = t.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
        val heard = words(live)
        if (heard.size < 2) return
        val said = words(nowSaying).toSet()
        val share = heard.count { it in said }.toDouble() / heard.size
        if (share < 0.3) stopTalking("owner talking: \"$live\"")
    }

    private fun stopTalking(why: String) {
        sayingUntil = 0
        log(LogLevel.INFO, "stopped speaking ($why)")
        scope.launch { output.emit(OutputDirective(0, sessionId, type = "stop", interrupt = true, createdAt = clock())) }
    }

    /** Called by the output when Jav spoke from [start] to [end]: audio overlapping that is its own voice. */
    fun onSpoke(start: Long, end: Long) {
        val over = lastSpokeAt <= start   // nothing newer queued: the voice is done
        if (over) sayingUntil = minOf(sayingUntil, end + 500)
        // "Interrupt while speaking" off: the request's busy time ends with the real voice, longer or shorter than guessed.
        if (!config.interruptSpeaking) synchronized(busySpans) { busySpans.lastOrNull()?.let {
            if (it[1] != Long.MAX_VALUE && start <= it[1] + 2_000 && (it[1] < end + 300 || over)) it[1] = maxOf(it[0], end + 300)
        } }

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

    /** When the last request ended (owner: "after a long while the context should be cleared"; `forgetAfterMin`). */
    @Volatile private var lastExchangeAt = 0L
    private suspend fun handle(u: Utterance) {
        config.forgetAfterMin.takeIf { it > 0 }?.let { min ->
            if (lastExchangeAt > 0 && clock() - lastExchangeAt > min * 60_000L) {
                memory.clear(); lastExchangeAt = 0
                log(LogLevel.INFO, "conversation cleared: nothing said for over $min min")
            }
        }
        if (isQuiet(u.sessionId)) { log(LogLevel.DEBUG, "another Jav answers session ${u.sessionId?.take(8)}: ignored \"${u.text}\""); return }
        // Jav's own words coming back through the speaker (owner: on speaker it told itself what it had read, in a loop).
        // Also for the live text used when no final transcript comes.
        if ((u.source == "live" || u.source == "transcript") && echoText(u.text)) { log(LogLevel.INFO, "ignored own voice (words): \"${u.text}\""); return }
        // Partly Jav's own words: dropped when nothing else was said, else the model is told (unless the wake word was heard).
        val echo = if ((u.source == "live" || u.source == "transcript") && !heardWake(u.audioStart, u.audioEnd)) partEcho(u.text) else null
        if (echo?.drop == true) { log(LogLevel.INFO, "ignored own voice (repeats \"${echo.run}\"): \"${u.text}\""); return }
        // A wake word heard in other talk (owner: "it seemed to activate when I never called it for random nonsense text and it
        // actually replied … embarrassing"): the first words after a voice wake have Jav's name in them (the wake word is in
        // the audio before them), else they weren't for Jav. Follow-ups in the conversation, typing and taps don't need it.
        if (!nameCheck(u)) return
        // Fast simple tasks (owner): one of the known phrasings, answered without the model (works with none loaded).
        if (fastTask(u)) { u.sessionId?.let { addressedIn += it }; return }
        // No model chosen (owner): one short reply per conversation, nothing else.
        if (config.model.kind == "none") {
            val id = nextTurnId++; u.turnId = id
            record(Turn(id, u.sessionId, u.text, u.source, "done", startedAt = clock()))
            if (u.sessionId == null || u.sessionId != noModelSaid) {
                noModelSaid = u.sessionId
                update(id) { it.copy(steps = listOf(Step(1, say = NO_MODEL)), decision = Decision(addressed = true, say = NO_MODEL)) }
                say(u.sessionId, NO_MODEL)
            }
            return
        }
        val t0 = clock()
        var text = u.text + attachmentNote(u.attachments)
        val turnId = nextTurnId++
        u.turnId = turnId
        record(Turn(turnId, u.sessionId, u.text, u.source, "thinking", startedAt = t0, from = u.from, attachments = u.attachments))
        _activeTurn.value = turnId
        if (u.voice || u.source == "manual") lastRequest = text
        _state.value = "thinking"
        runCatching { session()?.extend(config.thinkExtendMs) }

        // Say it while the actions are still being generated, but only for words that are final.
        var saidEarly: String? = null
        val early: (String, String) -> Unit = early@{ s, kind ->
            // "Calling Alex." on words that ask for nothing ("thanks") may be a copied action that dropRepeats removes:
            // wait for the checked decision instead of saying it early.
            if (CLAIM.containsMatchIn(s) && !COMMAND.containsMatchIn(text) && !AGAIN.containsMatchIn(text)) return@early
            if (YOUR_NAME.containsMatchIn(text)) return@early   // checked first (who-is-who mix-ups)
            if (RUN_WORKFLOW.containsMatchIn(text)) return@early   // run directly (workflowAsked)
            if (MATH_ASK.containsMatchIn(text) || UnitConvert.parseAsk(text) != null || CALC_WORDS.containsMatchIn(text)) return@early   // checked against the calculator first
            if (webOn && SEARCH_ASK.containsMatchIn(text)) return@early   // may become a search (the model answers from memory)
            if (PLACEHOLDER.containsMatchIn(s)) return@early   // the real words go in first (withRealText)
            saidEarly = s; scope.launch { say(u.sessionId, s, kind) }
        }
        val wakeWord = heardWake(u.audioStart, u.audioEnd)
        val forAddressed = u.source == "peer" || u.source == "manual" || u.source == "schedule" || u.source == "recap"
        var attempt = decide(text, emptyList(), early.takeIf { u.source != "live" }, wakeWord, u.deviceId, forAddressed, echoOf = echo?.run)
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
                    // The live words weren't a fast task but the transcript is (owner: "Your device next song." went to the
                    // model): drop the model's turn and answer it the fast way.
                    if (u.attachments.isEmpty() && fast.category(final)?.let(::fastOn) == true) {
                        _turns.update { l -> l.filter { it.id != turnId } }; u.turnId = 0L
                        u.heard = final
                        if (runFast(u, final)) { u.sessionId?.let { addressedIn += it }; return }
                        u.turnId = turnId; record(Turn(turnId, u.sessionId, final, u.source, "thinking", startedAt = t0, from = u.from))
                    }
                    text = final
                    u.heard = final
                    update(turnId) { it.copy(input = final, source = "live → transcript") }
                    _state.value = "thinking"
                    attempt = decide(text, emptyList(), early, wakeWord, u.deviceId, echoOf = partEcho(final)?.takeUnless { wakeWord }?.run)
                }
            }
        }

        val first = attempt.decision
        if (attempt.error != null || first == null) {
            update(turnId) { it.copy(status = "error", error = attempt.error, raw = attempt.raw, totalMs = clock() - t0) }
            _state.value = "idle"
            return
        }
        heardOnNow = u.deviceId
        heardTextNow = text
        placesGuarded = null; callGuarded = null
        var d: Decision = guard(first, heard = text, heardOn = u.deviceId)
        lastActivity = clock()
        // "What should I tell it?" was asked: these words are the message (they need no name).
        pendingTell?.takeIf { clock() - it.second < 60_000 && u.source != "peer" }?.let { (peer, _) ->
            pendingTell = null
            d = tellDecision(peer, text.trim(), ask = false)
        }
        if (d.addressed) u.sessionId?.let { addressedIn += it }
        if (!d.addressed) {
            // Kept in the conversation: context for what comes next, and the prompt stays cached.
            attempt.sent?.let { addHistory(it, Msg("assistant", NOT_ADDRESSED)) }
            update(turnId) { applyStats(it.copy(status = "not for me", decision = d, raw = attempt.raw, totalMs = clock() - t0), attempt) }
            log(LogLevel.INFO, "not for me: \"$text\"")
            _state.value = "idle"
            return
        }

        // "Run the X workflow" (owner: the phone's 2B listed folders and apps instead, and "Wake PC" came out "WakeBC"):
        // the closest workflow name runs directly, whatever the model planned.
        workflowAsked(text, exact = u.from.takeIf { u.source == "schedule" })?.let { d = it }
        tellAsked(text)?.let { d = it }
        quietOthersAsked(text)?.let { d = it }

        // Addressed: work in steps. Each step: say (a progress update, or the answer on the last step), run its
        // actions, and if it said "continue", read the results and think again; up to maxSteps.
        addHistory(attempt.sent ?: Msg("user", "Transcript: \"$text\""), Msg("assistant", compact(d)))
        val outcomes = mutableListOf<ActionOutcome>()
        val steps = mutableListOf<Step>()
        workflowSteps = 0
        var raw = attempt.raw
        var totals = attempt
        var stepStart = t0
        var anyFailed = false
        while (true) {
            val n = steps.size + 1
            val last = d.then != "continue"
            // "add": more words came in while this answer was being worked out and it does nothing: don't say what may be
            // out of date, the next step (with them) answers.
            val hold = config.interrupt == "add" && last && d.actions.isEmpty() && hasAdded()
            if (!hold && d.say.isNotBlank() && d.say.trim() != saidEarly?.trim()) say(u.sessionId, d.say, if (last) "answer" else "update")
            saidEarly = null
            var results = emptyList<ActionOutcome>()
            if (d.actions.isNotEmpty()) {
                _state.value = "acting"
                update(turnId) { it.copy(status = "step $n: acting", decision = d, steps = steps + Step(n, d.reasoning, d.say, d.actions, possible = d.possible, then = d.then)) }
                results = d.actions.map { act(it) }
                outcomes += results
            }
            steps += Step(n, d.reasoning, d.say, d.actions, results, d.possible, d.then, clock() - stepStart)
            // "Run workflow X" (owner): the brain goes through its steps itself, numbered in the output; exact actions run
            // directly, the model only does steps in words / IF and reads the results at the end.
            var workflowReport: String? = null
            pendingWorkflow?.let { wf ->
                pendingWorkflow = null
                val before = steps.size
                val r = runWorkflow(wf, u, turnId, steps, outcomes, text, early)
                workflowSteps += steps.size - before
                anyFailed = anyFailed || r.second
                workflowReport = r.first
            }
            val failed = results.filter { !it.ok }
            anyFailed = anyFailed || failed.isNotEmpty()
            // Another step if the model asked for one, if something failed and it hasn't explained it yet, or if it read
            // something / only said a progress line ("Checking the current song.") and then forgot to answer.
            val unanswered = d.then != "continue" && results.isNotEmpty() &&
                (results.any { it.ok && it.action in ActionHints.reads } || PROGRESS.containsMatchIn(d.say))
            if (unanswered) log(LogLevel.DEBUG, "step $n read something but didn't answer: one more step")
            var added = takeAdded()
            var again = d.then == "continue" || failed.isNotEmpty() || unanswered || added.isNotEmpty() || workflowReport != null
            if (!again && config.interrupt == "add") {
                // Done, unless the owner goes on: the turn shows as done meanwhile.
                update(turnId) { it.copy(status = "done", decision = d, outcomes = outcomes, rounds = steps.size, steps = steps.toList(), suggestions = suggestionsFor(d, outcomes, steps)) }
                _state.value = "idle"
                added = awaitAdded()
                again = added.isNotEmpty()
                if (again) log(LogLevel.INFO, "continuing with what the owner added: ${added.joinToString(" ")}")
            }
            if (!again) break
            // A workflow being run gets a step per line on top (owner: "run workflow X" does all of it).
            if (n >= config.maxSteps + (if (added.isNotEmpty()) 4 else 0) + workflowSteps) {
                say(u.sessionId, if (anyFailed) "Sorry, I couldn't get that done." else "Sorry, that's taking too many steps. Let's try it another way.")
                break
            }
            _state.value = "thinking"
            update(turnId) { it.copy(status = "step ${n + 1}: thinking", steps = steps.toList()) }
            stepStart = clock()
            val res = if (workflowReport != null) Msg("user", "The workflow is done. What happened:\n$workflowReport\n" +
                "Look at the results and tell the owner in one short sentence how it went (what failed, if anything). No more actions unless a step clearly needs one.")
            else Msg("user", (if (results.isEmpty()) "No actions ran." else "Results: " + results.joinToString("; ") { r ->
                "${r.device} ${r.action}: " + if (r.ok) ((if (r.action == "window.list") windowSummary(r.data) else null)
                    ?: Readable.words(r.data?.let { d -> kotlinx.serialization.json.JsonObject(d.filterKeys { k -> k !in UI_ONLY }) })).take(2_500) else "FAILED: ${r.error}"
            }) + (if (added.isEmpty()) "" else "\n" + addedNote(added)) + when {
                failed.isNotEmpty() -> "\nSomething failed. Try another way if there is one, else tell the owner in one short sentence what didn't work and why."
                unanswered -> "\nYou haven't told the owner the result yet: answer now, from these results."
                else -> "\nNext step, or the final answer."
            })
            val next = decide(null, listOf(res), early)
            raw += "\n" + next.raw
            totals = totals.plus(next)
            val nd = next.decision
            if (nd == null) {
                say(u.sessionId, if (failed.isNotEmpty()) "Sorry, that didn't work: ${failed.first().error ?: "the device refused"}." else "Sorry, I lost my train of thought.")
                break
            }
            addHistory(res, Msg("assistant", compact(nd)))
            d = guard(nd.copy(addressed = true), afterResults = true, heard = text, heardOn = u.deviceId)
            d = codeMailRead(d, text, outcomes)
            // The same action with the same arguments twice in one request: already done (owner: "open settings" took
            // ten screenshots, the 4B repeated screenshot.save every step).
            val done = steps.flatMap { it.actions }.map { "${it.device}|${it.action}|${it.args}" }.toSet()
            val fresh = d.actions.filter { "${it.device}|${it.action}|${it.args}" !in done }
            if (fresh.size < d.actions.size) {
                log(LogLevel.WARN, "dropped ${d.actions.size - fresh.size} repeated action(s) in one request")
                d = d.copy(actions = fresh, then = if (fresh.isEmpty() && d.then == "continue") "listen" else d.then)
            }
        }
        // A failure must never end silently.
        if (anyFailed && steps.last().say.isBlank()) say(u.sessionId, "Sorry, that didn't work: ${outcomes.last { !it.ok }.error ?: "the device refused"}.")
        val ran = steps.flatMap { it.actions }
        if (ran.isNotEmpty()) recentActions = (recentActions + ran.map { Done(it, text, clock()) }).takeLast(12)
        lastExchangeAt = clock()
        if (resetAfterTurn) {
            resetAfterTurn = false
            memory.clear()   // the conversation only: "you last spoke" stays, so a follow-up still counts as addressed
            log(LogLevel.INFO, "conversation reset: starting fresh")
        }
        update(turnId) {
            it.copy(status = "done", decision = d, outcomes = outcomes, rounds = steps.size, steps = steps.toList(), raw = raw, totalMs = clock() - t0,
                suggestions = suggestionsFor(d, outcomes, steps))
                .let { t -> applyStats(t, totals) }
        }
        _state.value = "idle"
        // The model says "end" far too often (after any finished command), which cut the owner off: only the
        // owner closes a conversation. Otherwise voice activation keeps listening for its continuation window.
        if (d.then == "end" && !CLOSING.containsMatchIn(text)) log(LogLevel.DEBUG, "model wanted to end the session: kept it open")
        else if (d.then == "end") scope.launch {
            output.awaitIdle(30_000)
            u.sessionId?.let { sid -> closed += sid; while (closed.size > 50) closed.remove(closed.first()) }
            runCatching { session()?.end() }
            log(LogLevel.DEBUG, "conversation done: ended the session")
        }
    }

    /**
     * A fast simple task (FastTasks): the whole request is one of its phrasings and that category is switched on. Only
     * for the owner talking to Jav (typed, a wake word, or an open conversation); the live text waits for the transcript.
     */
    private suspend fun fastTask(u: Utterance): Boolean {
        if (FastTasks.CATEGORIES.none { fastOn(it.id) } || u.attachments.isNotEmpty()) return false
        if (u.source == "schedule" || u.source == "recap" || u.source == "job") return false
        val addressed = u.source == "peer" || u.source == "manual" || u.sessionId != null || heardWake(u.audioStart, u.audioEnd)
        if (!addressed) return false
        var text = u.text
        if (fast.category(text)?.let(::fastOn) != true) return false
        if (u.source == "live") {
            val f = withTimeoutOrNull(15_000) { u.final.await() } ?: return false
            if (f.isBlank() || fast.category(f)?.let(::fastOn) != true) return false
            text = f; u.heard = f
        }
        return runFast(u, text)
    }

    /** Runs [text] as a fast task (already matched and switched on); false = no device for it, the model takes it. */
    private suspend fun runFast(u: Utterance, text: String): Boolean {
        refreshDevices(force = false)
        heardOnNow = u.deviceId; heardTextNow = text
        val t0 = clock()
        val id = nextTurnId++; u.turnId = id
        record(Turn(id, u.sessionId, text, u.source, "acting", startedAt = t0, from = u.from))
        _activeTurn.value = id; _state.value = "acting"
        val ans = try { fast.answer(text, ::fastOn) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log(LogLevel.WARN, "fast task failed: ${e.message}"); null }
        if (ans == null) {   // no device for it after all: the model takes it
            _turns.update { l -> l.filter { it.id != id } }; _state.value = "idle"; u.turnId = 0L
            return false
        }
        val steps = ans.steps + Step(ans.steps.size + 1, "fast: ${ans.category}", ans.say)
        val outcomes = ans.steps.flatMap { it.outcomes }
        val d = Decision(addressed = true, reasoning = "fast simple task: ${ans.category}", intent = ans.category, say = ans.say,
            actions = ans.steps.flatMap { it.actions }, then = "listen")
        update(id) { it.copy(status = "done", decision = d, outcomes = outcomes, rounds = steps.size, steps = steps, totalMs = clock() - t0,
            suggestions = suggestionsFor(d, outcomes, steps)) }
        say(u.sessionId, ans.say)
        addHistory(Msg("user", "Transcript: \"$text\""), Msg("assistant", compact(d)))
        if (d.actions.isNotEmpty()) recentActions = (recentActions + d.actions.map { Done(it, text, clock()) }).takeLast(12)
        lastExchangeAt = clock(); lastActivity = clock()
        _state.value = "idle"
        log(LogLevel.INFO, "fast answer (${ans.category}) in ${clock() - t0} ms: \"${ans.say.lineSequence().first()}\"")
        return true
    }

    private class Attempt(val decision: Decision?, val raw: String, val r: LlmResult?, val error: String?, val sent: Msg? = null) {
        fun plus(o: Attempt) = Attempt(decision, raw, r?.let { a -> o.r?.let { b ->
            a.copy(promptTokens = a.promptTokens + b.promptTokens, promptMs = a.promptMs + b.promptMs, genTokens = a.genTokens + b.genTokens, genMs = a.genMs + b.genMs)
        } ?: a }, error, sent)
    }

    /** One model call. [text] = new transcript (or null when [extra] carries action results). */
    private suspend fun decide(text: String?, extra: List<Msg>, earlySay: ((String, String) -> Unit)? = null, wakeWord: Boolean = false,
                               heardOn: String = "", forAddressed: Boolean = false, echoOf: String? = null): Attempt {
        refreshDevices(force = false)
        val k = knowledge.current()
        knowledgeInfo = knowledge.description
        val devices = allDevices()
        val sent = text?.let {
            val ctx = PromptBuilder.context(nowText(), lastSpokeAt.takeIf { t -> t > 0 }?.let { t -> clock() - t }, deviceContext(maxAgeMs = 5_000), wakeWord, talkingOn(heardOn), echoOf)
            // Nothing before this: say so, or a small model "remembers" its examples ("You asked me to open YouTube").
            val said = memory.ownerSaid()
            val fresh = if (said.isEmpty()) " This conversation just started: nothing was said before this."
                else " Said earlier in this conversation (oldest first): " + said.joinToString("; ") { s -> "\"$s\"" } + "."
            Msg("user", "$ctx$fresh\nTranscript: \"$it\"")
        }
        val newMsgs = listOfNotNull(sent) + extra
        val fit = fitSystem(withDigest(k), devices)
        val system = fit.text
        // Fit the conversation into the context window: system + conversation + new message + the reply.
        val budget = config.model.contextSize - config.model.maxTokens - fit.tokens - ConversationMemory.estimate(newMsgs) - 200
        val before = memory.summaryLines
        if (!memory.fit(budget)) log(LogLevel.WARN, "the current exchange alone is near the context limit")
        if (memory.summaryLines != before) log(LogLevel.INFO, "compressed the conversation: ${memory.summaryLines} earlier exchanges summarized")
        // Typed to Jav, or a message from another Jav: always meant for this one.
        val grammar = PromptBuilder.grammar(devices, forceAddressed = forAddressed, replies = config.suggestions)
        var said = false
        val onText: (String) -> Boolean = { partial ->
            if (earlySay != null && !said) DecisionParser.earlySay(partial)?.let {
                said = true
                if (it.isNotBlank()) earlySay(it, if (DecisionParser.earlyThen(partial) == "continue") "update" else "answer")
            }
            !(text != null && DecisionParser.earlyNotAddressed(partial))
        }
        var r = llm.complete(Prompt(system, memory.messages() + newMsgs), grammar, config.model.maxTokens, config.model.temperature, onText)
        if (r.error?.contains("too long") == true) {
            // Safety net: the estimate was off. Everything before this request becomes the summary; try once more.
            memory.compactAll()
            log(LogLevel.WARN, "prompt too long: compressed the whole conversation and retried")
            val trimmed = newMsgs.map { if (it.content.length > 2_000) it.copy(content = it.content.take(2_000) + " …") else it }
            r = llm.complete(Prompt(system, memory.messages() + trimmed), grammar, config.model.maxTokens, config.model.temperature, onText)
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

    /**
     * "What's on my screen?": a screenshot of that device (its screenshot.take, through the proxy; the image only lives
     * in memory and a temp file the model reads) and the model's answer about it (owner's idea).
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private suspend fun look(args: JsonObject): ActionOutcome {
        fun arg(k: String) = (args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val question = arg("question").ifBlank { "Describe what is on this screen." }
        val g = gateway() ?: return ActionOutcome(self.name, "screen.look", false, error = "no proxy configured")
        val name = arg("device")
        val dev = _devices.value.firstOrNull { it.name.equals(name, true) } ?: _devices.value.firstOrNull { it.uuid == name }
            ?: return ActionOutcome(self.name, "screen.look", false, error = "unknown device \"$name\"")
        if ("screenshot.take" !in dev.actions) return ActionOutcome(self.name, "screen.look", false, error = "${dev.name} can't take screenshots (switched off or not allowed)")
        val shot = g.control(dev.uuid, "screenshot.take", buildJsonObject { put("maxWidth", kotlinx.serialization.json.JsonPrimitive(1600)) }, 30_000)
        val b64 = (shot.data?.get("base64") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (!shot.ok || b64 == null) return ActionOutcome(self.name, "screen.look", false, error = "screenshot failed: ${shot.error ?: "no image"}")
        log(LogLevel.INFO, "looking at ${dev.name}'s screen: $question")
        return try {
            val seen = llm.see(kotlin.io.encoding.Base64.decode(b64), "$question Answer in at most three sentences; quote short visible text exactly.")
            ActionOutcome(self.name, "screen.look", true, buildJsonObject { put("seen on ${dev.name}'s screen", kotlinx.serialization.json.JsonPrimitive(seen)) })
        } catch (e: Exception) { ActionOutcome(self.name, "screen.look", false, error = e.message ?: "failed") }
    }

    /** filesystem.read of a PDF (owner: "read PDFs"): its text instead of the bytes. */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun pdfRead(r: ActionOutcome): ActionOutcome {
        val b64 = jstr(r.data?.get("base64")) ?: return r
        if (!b64.startsWith("JVBERi0")) return r   // "%PDF-"
        val text = runCatching { pdfText(kotlin.io.encoding.Base64.decode(b64)) }.getOrNull()
        log(LogLevel.INFO, "PDF: ${text?.length ?: 0} characters of text")
        return r.copy(data = buildJsonObject {
            r.data?.get("path")?.let { put("path", it) }; r.data?.get("size")?.let { put("size", it) }
            put("pdf text", kotlinx.serialization.json.JsonPrimitive(text?.take(12_000) ?: "(no text in this PDF: scanned pages or pictures only)"))
            if ((text?.length ?: 0) > 12_000) put("note", kotlinx.serialization.json.JsonPrimitive("only the first 12000 of ${text!!.length} characters"))
        })
    }

    /**
     * picture.look {path, question} (owner: "I just told it to analyse a picture and it told me it can't"): a picture file
     * on the device the owner is on, a web link, or the last search's pictures (picture:N), shown to the model's vision
     * part (Llm.see). A PDF given here is read as text.
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private suspend fun lookAtPicture(args: JsonObject): ActionOutcome {
        fun no(e: String) = ActionOutcome(self.name, "picture.look", false, error = e)
        val raw = jstr(args["path"])?.trim()?.trim('"').orEmpty().ifEmpty { jstr(args["url"])?.trim().orEmpty() }
        attachedFile(raw)?.let { (att, bytes) ->
            if (bytes.size > 5 && bytes.decodeToString(0, 5) == "%PDF-")
                return ActionOutcome(self.name, "picture.look", true, buildJsonObject { put("pdf text", JsonPrimitive(pdfText(bytes)?.take(12_000) ?: "(no text in it)")) })
            if (!llm.canSee) return no("this Jav's model can't see pictures: install its Image model (Settings → Brain → Models)")
            val question = jstr(args["question"])?.trim().orEmpty().ifEmpty { "Describe this picture." }
            val seen = llm.see(bytes, "$question Answer in at most four sentences; quote short visible text exactly.")
            return ActionOutcome(self.name, "picture.look", true, buildJsonObject { put("seen in ${att.name}", JsonPrimitive(seen)) })
        }
        val question = jstr(args["question"])?.trim().orEmpty().ifEmpty { "Describe this picture." }
        val pic = Regex("""^pictures?(?::(\d+))?$""", RegexOption.IGNORE_CASE).find(raw)
        val bytes: ByteArray
        val what: String
        try {
            when {
                pic != null -> {
                    val n = pic.groupValues[1].toIntOrNull() ?: 1
                    val hit = lastPictures.getOrNull(n - 1) ?: return no(if (lastPictures.isEmpty()) "no pictures from a search yet" else "there are only ${lastPictures.size} pictures")
                    bytes = fetchBytes(hit.full.ifBlank { hit.thumb }); what = "picture $n of the search"
                }
                raw.startsWith("http://") || raw.startsWith("https://") -> { bytes = fetchBytes(raw); what = raw.substringAfterLast('/').take(60) }
                raw.isNotEmpty() -> {
                    val g = gateway() ?: return no("no devices reachable to read the file from")
                    refreshDevices(force = false)
                    val target = workflowDevice("", "filesystem.read")
                    val dev = _devices.value.firstOrNull { it.name.equals(target, true) && it.connected && "filesystem.read" in it.actions }
                        ?: return no("no device here can read files (filesystem.read)")
                    val r = g.control(dev.uuid, "filesystem.read", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(raw)); put("maxBytes", kotlinx.serialization.json.JsonPrimitive(20 shl 20)) })
                    if (!r.ok) return no("couldn't read $raw on ${dev.name}: ${r.error}")
                    val b64 = jstr(r.data?.get("base64")) ?: return no("$raw is a text file, not a picture: use filesystem.read")
                    bytes = kotlin.io.encoding.Base64.decode(b64); what = raw.substringAfterLast('/')
                }
                else -> return no("which picture? a file's path, a link, or picture:N from a search")
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return no("couldn't get the picture: ${e.message}") }
        if (bytes.size > 5 && String(bytes.copyOfRange(0, 5).map { it.toInt().toChar() }.toCharArray()) == "%PDF-") {
            val text = pdfText(bytes) ?: return no("$what is a PDF with no text in it (scanned pages)")
            return ActionOutcome(self.name, "picture.look", true, buildJsonObject { put("pdf text", kotlinx.serialization.json.JsonPrimitive(text.take(12_000))) })
        }
        if (!llm.canSee) return no("this Jav's model can't see pictures: install its Image model (Settings → Brain → Models)")
        log(LogLevel.INFO, "looking at $what: $question")
        return try {
            val seen = llm.see(bytes, "$question Answer in at most four sentences; quote short visible text exactly.")
            ActionOutcome(self.name, "picture.look", true, buildJsonObject { put("seen in $what", kotlinx.serialization.json.JsonPrimitive(seen)) })
        } catch (e: CancellationException) { throw e } catch (e: Exception) { no(e.message ?: "couldn't look at it (JPEG, PNG, GIF and BMP work)") }
    }

    /** Everything each online device can do, the actions the model may not call included (owner: "a very exposed get capabilities"). */
    /** Fills in what a send needs (a contact's email address, attachments). (fixed action, or why not). Whether it's asked
     *  about is the device's level (owner: "since ask can be defined server side, no need to confirm … on the client"). */
    private suspend fun prepareSend(a: PlannedAction): Pair<PlannedAction, ActionOutcome?> {
        fun s(k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        fun no(e: String) = a to ActionOutcome(a.device, a.action, false, error = e)
        if (s("text").isEmpty()) return no("what should it say?")
        var args = a.args
        if (a.action == "message.send" && s("chat").isEmpty()) return no("which chat? ask the owner")
        if (a.action == "email.send") {
            val to = s("to")
            if (to.isEmpty()) return no("to whom? ask the owner")
            // "Email Ana": her address from the contacts (owner: "it fetches the email from that contact").
            if ('@' !in to) {
                val found = contactEmails(to)
                when {
                    found == null -> return no("\"$to\" isn't an email address and no contacts are reachable to look it up")
                    found.isEmpty() -> return no("no contact called \"$to\" has an email address")
                    found.map { it.first }.distinct().size > 1 -> return no("several contacts match \"$to\": ${found.map { it.first }.distinct().take(6).joinToString()}. Which one?")
                    else -> args = JsonObject(args + ("to" to kotlinx.serialization.json.JsonPrimitive(found.first().second)))
                }
            }
        }
        if (a.action == "email.send" || a.action == "email.reply") s("attach").takeIf { it.isNotEmpty() && it.lowercase() !in setOf("none", "no", "false") }?.let { at ->
            val (files, err) = attachFiles(at)
            if (err != null) return no(err)
            if (files != null) args = JsonObject(args - "attach" + ("files" to files))
        }
        // The footer names the assistant (owner: "Email sent by [assistant name], Get your own Jav Assistant from …"),
        // unless the owner switched it off (Settings → Advanced → Signatures).
        if (a.action == "email.send" || a.action == "email.reply") args = JsonObject(args + ("assistant" to JsonPrimitive(config.name.ifBlank { "Jav" })) +
            ("footer" to JsonPrimitive(config.signEmail)))
        if (a.action == "message.send" && config.signMessages) args = signed(args)
        val fixed = a.copy(args = args)
        return fixed to null
    }

    /**
     * places.search {query, near?, open?} / places.info {name} (owner: OpenStreetMap; "pizza places nearby", "is La Paul
     * open", "the address of the Polytechnic University of Timisoara"). Near the owner = the location of the device talked
     * on (location.get), else another device that has it (the phone), else the home location in the settings.
     */
    private suspend fun placesAction(a: PlannedAction): ActionOutcome {
        fun no(e: String) = ActionOutcome(self.name, a.action, false, error = e)
        fun arg(k: String) = jstr(a.args[k])?.trim().orEmpty()
        return try {
            val found: Places.Found = if (a.action == "places.info") {
                val name = arg("name").ifEmpty { arg("query") }
                if (name.isEmpty()) return no("which place?")
                val known = lastPlaces.firstOrNull { searchKey(it.name) == searchKey(name) }
                    ?: lastPlaces.firstOrNull { searchKey(it.name).contains(searchKey(name)) || searchKey(name).contains(searchKey(it.name)) }
                if (known != null) Places.Found(listOf(known), near = "")
                else { val (lat, lon, near) = ownerPoint(""); places.search(name, lat, lon, near, false, placeScope(arg("within"))).let { f -> f.copy(places = f.places.take(1)) } }
            } else {
                val near = arg("near")
                val (lat, lon, where) = if (near.lowercase() in setOf("anywhere", "everywhere", "world")) Triple(null, null, "") else ownerPoint(near)
                places.search(arg("query"), lat, lon, where, arg("open").lowercase() in setOf("true", "yes", "1"), placeScope(arg("within")))
            }
            if (found.places.isNotEmpty()) lastPlaces = found.places
            log(LogLevel.INFO, "${a.action}: ${found.places.size} places" + (found.near.takeIf { it.isNotBlank() }?.let { " near $it" } ?: ""))
            val detail = a.action == "places.info" || found.places.size == 1
            val text = buildString {
                if (found.note.isNotBlank()) appendLine(found.note)
                if (found.near.isNotBlank()) appendLine("Near: ${found.near}")
                found.places.forEachIndexed { i, p ->
                    append("${i + 1}. ${p.name}")
                    listOfNotNull(p.kind.ifBlank { null }, Places.distanceText(p.distanceM).ifBlank { null }?.let { "$it away" }, p.address.ifBlank { null },
                        p.openText.ifBlank { null } ?: if (p.hours.isBlank()) "hours unknown" else null).joinToString(", ").let { if (it.isNotBlank()) append(" — $it") }
                    if (detail) {
                        if (p.hours.isNotBlank()) append("\n   hours: ${p.hours}")
                        if (p.phone.isNotBlank()) append("\n   phone: ${p.phone}")
                        if (p.email.isNotBlank()) append("\n   email: ${p.email}")
                        if (p.website.isNotBlank()) append("\n   website: ${p.website}")
                        if (p.description.isNotBlank()) append("\n   about: ${p.description}")
                    }
                    append('\n')
                }
            }.trim()
            ActionOutcome(self.name, a.action, found.places.isNotEmpty() || found.note.isNotBlank(), buildJsonObject {
                put("result", JsonPrimitive(text))
                // The map and the place pills in the apps (hidden from the model).
                put("places", BrainJson.encodeToJsonElement(Places.Found.serializer(), found))
            }, error = if (found.places.isEmpty() && found.note.isBlank()) "nothing found" else null)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { no(e.message ?: "OpenStreetMap didn't answer") }
    }

    /**
     * osm.add {name, kind, address, hours, phone, website, cuisine}: a draft (where: the owner's location when a device shares
     * it, they're standing there; else the address found), the owner's edit popup, then one changeset with one node.
     */
    private suspend fun osmAdd(a: PlannedAction): ActionOutcome {
        fun no(e: String) = ActionOutcome(self.name, a.action, false, error = e)
        fun arg(k: String) = jstr(a.args[k])?.trim().orEmpty()
        val ask = confirmOsm ?: return no("adding to OpenStreetMap needs a screen for the owner to check it: use Javy")
        if (config.osmToken.isBlank()) return no("not signed in to OpenStreetMap: the owner signs in at Settings → Advanced → OpenStreetMap")
        val (kindTag, cuisine) = OsmEdit.kindTag(arg("kind"))
        val (street, number, city) = OsmEdit.address(arg("address"))
        val here = runCatching { ownerPoint("") }.getOrNull()?.takeIf { it.third.startsWith("you") }
        val point = here?.let { it.first to it.second } ?: arg("address").takeIf { it.isNotBlank() }?.let { ad ->
            runCatching { places.geocode(ad) }.getOrNull()?.let { it.first to it.second } }
        val draft = OsmEdit.Draft(arg("name"), kindTag, street, number, city, arg("hours"), arg("phone"), arg("website"),
            arg("cuisine").ifEmpty { cuisine }, point?.first, point?.second, "Add ${arg("name")}".trim())
        log(LogLevel.INFO, "osm.add: asking the owner (${draft.name})")
        val final = try { ask(draft) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            ?: return no("the owner didn't send it")
        return try {
            val id = osm.add(final)
            log(LogLevel.INFO, "osm.add: node $id")
            ActionOutcome(self.name, a.action, true, buildJsonObject {
                put("result", JsonPrimitive("Added ${final.name} to OpenStreetMap (node $id). It shows on the map after a few minutes."))
                put("url", JsonPrimitive("https://www.openstreetmap.org/node/$id"))
            })
        } catch (e: CancellationException) { throw e } catch (e: Exception) { no(e.message ?: "OpenStreetMap refused it") }
    }

    /** Where "near me" is: lat, lon and a name, or nulls with [near] geocoded when it names a place. */
    private suspend fun ownerPoint(near: String): Triple<Double?, Double?, String> {
        val n = near.trim()
        if (n.isNotEmpty() && n.lowercase() !in setOf("me", "here", "my location", "nearby", "around me", "near me", "home")) {
            val g = places.geocode(n) ?: throw IllegalStateException("couldn't find a place called \"$n\"")
            return Triple(g.first, g.second, g.third)
        }
        val gw = gateway()
        if (gw != null) {
            refreshDevices(force = false)
            val here = heardOnNow.ifBlank { config.deviceId }
            val devs = _devices.value.filter { it.connected && "location.get" in it.actions }
            val order = devs.sortedBy { if (it.name.equals(here, true) || it.model.equals(here, true) || it.uuid.equals(here, true)) 0 else 1 }
            for (d in order) {
                val r = runCatching { gw.control(d.uuid, "location.get", JsonObject(emptyMap())) }.getOrNull() ?: continue
                val lat = jstr(r.data?.get("lat"))?.toDoubleOrNull(); val lon = jstr(r.data?.get("lon"))?.toDoubleOrNull()
                if (r.ok && lat != null && lon != null) return Triple(lat, lon, "you (${d.name})")
            }
        }
        val home = config.location.trim()
        if (home.isEmpty()) throw IllegalStateException("I don't know where you are: no device shares its location and no home location is set. Ask the owner which town, or to set Settings → Location")
        val g = places.geocode(home) ?: throw IllegalStateException("couldn't find the home location \"$home\"")
        return Triple(g.first, g.second, g.third)
    }

    /** "\n(sent by Jav Assistant)" under the text, once. */
    private fun signed(args: JsonObject): JsonObject {
        val t = jstr(args["text"]) ?: return args
        return if (t.trimEnd().endsWith(SIGNATURE.trim())) args else JsonObject(args + ("text" to JsonPrimitive(t.trimEnd() + SIGNATURE)))
    }

    /** What the confirm popup shows for a send the device asks about (Ask level): the whole draft, not the raw arguments. */
    private fun sendText(a: PlannedAction): String {
        fun f(k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val attached = (a.args["files"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { jstr((it as? JsonObject)?.get("name")) }
        val text = when (a.action) {
            "email.send" -> "Send this email to ${f("to")}?" + (f("from").takeIf { it.isNotEmpty() }?.let { "\nFrom: $it" } ?: "") +
                "\nSubject: ${f("subject").ifEmpty { "(none)" }}\n\n${f("text")}"
            "email.reply" -> "Send this reply" + (if (f("all") == "true") " to everyone" else "") + " (to \"${f("email")}\")?\n\n${f("text")}"
            else -> "Send this message to ${f("chat")}" + (f("account").takeIf { it.isNotEmpty() }?.let { " (from $it)" } ?: "") + "?\n\n${f("text")}"
        }
        return text + if (attached.isEmpty()) "" else "\n\nAttached: " + attached.joinToString()
    }


    private fun jstr(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    /**
     * email.saveattachments (owner: "pill buttons to save all and I can also ask it to save all the attachments"): the email
     * module hands the files over (base64); they're written with filesystem.create on the device the owner is on, in
     * ~/Downloads unless a folder was named, never over a file ("name (2).pdf"). The model only sees the paths.
     */
    private suspend fun saveAttachments(g: DeviceGateway, r: ActionOutcome, a: PlannedAction): ActionOutcome {
        val files = (r.data?.get("files") as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val target = workflowDevice("", "filesystem.create")
        val dev = _devices.value.firstOrNull { it.name.equals(target, true) && it.connected && "filesystem.create" in it.actions }
            ?: return ActionOutcome(r.device, a.action, false, error = "no device to save them on (filesystem.create)")
        val folder = jstr(a.args["to"])?.trim()?.trimEnd('/')?.ifEmpty { null } ?: "~/Downloads"
        val saved = mutableListOf<String>(); val failed = mutableListOf<String>()
        for (f in files) {
            val name = (jstr(f["name"]) ?: "attachment").replace(Regex("""[/\\:*?"<>|\u0000-\u001f]"""), "_").trim().ifEmpty { "attachment" }
            val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
            var done = false
            for (i in 1..20) {
                val path = "$folder/" + if (i == 1) name else "$stem ($i)$ext"
                val o = g.control(dev.uuid, "filesystem.create", buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(path)); put("base64", f["base64"] ?: kotlinx.serialization.json.JsonPrimitive("")) })
                if (o.ok) { saved += jstr(o.data?.get("path")) ?: path; done = true; break }
                if (o.error?.contains("already exists") != true) { failed += "$name: ${o.error}"; done = true; break }
            }
            if (!done) failed += "$name: too many files with that name"
        }
        log(LogLevel.INFO, "attachments: ${saved.size} saved on ${dev.name}" + if (failed.isEmpty()) "" else ", failed: $failed")
        return ActionOutcome(dev.name, a.action, saved.isNotEmpty(), buildJsonObject {
            put("saved", kotlinx.serialization.json.JsonPrimitive(saved.joinToString("\n")))
            put("folder", kotlinx.serialization.json.JsonPrimitive(saved.firstOrNull()?.substringBeforeLast('/') ?: folder))
            if (failed.isNotEmpty()) put("failed", kotlinx.serialization.json.JsonPrimitive(failed.joinToString("; ")))
        }, error = if (saved.isEmpty()) failed.joinToString("; ").ifEmpty { "nothing to save" } else null)
    }

    /**
     * "Attach the report" (owner: attach "file" to the email I am sending): each name or path in [attach] is found on the
     * device the owner is on (a path, else filesystem.search for the name) and read (filesystem.read); the files go to the
     * email module as `files: [{name, base64}]`. Returns them with their names, or an error to tell the owner.
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private suspend fun attachFiles(attach: String): Pair<kotlinx.serialization.json.JsonArray?, String?> {
        val items = attach.split(Regex("""\s*(?:,|;|\band\b)\s*""")).map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }
        if (items.isEmpty()) return null to null
        val g = gateway() ?: return null to "no devices reachable to read the files from"
        refreshDevices(force = false)
        val target = workflowDevice("", "filesystem.read")
        val dev = _devices.value.firstOrNull { it.name.equals(target, true) && it.connected && "filesystem.read" in it.actions }
            ?: return null to "no device here can read files (filesystem.read)"
        val out = mutableListOf<kotlinx.serialization.json.JsonElement>()
        for (item in items) {
            var path = item
            if ('/' !in item && !item.startsWith("~")) {
                if ("filesystem.search" !in dev.actions) return null to "can't look for \"$item\" on ${dev.name}: give its folder"
                val found = g.control(dev.uuid, "filesystem.search", buildJsonObject { put("query", kotlinx.serialization.json.JsonPrimitive(item)) })
                val hits = (found.data?.get("files") as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { jstr((it as? JsonObject)?.get("path")) }
                path = hits.firstOrNull() ?: return null to "no file called \"$item\" on ${dev.name}"
            }
            val r = g.control(dev.uuid, "filesystem.read", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(path)); put("maxBytes", kotlinx.serialization.json.JsonPrimitive(20 shl 20)) })
            if (!r.ok) return null to "couldn't read $path on ${dev.name}: ${r.error}"
            val b64 = jstr(r.data?.get("base64")) ?: kotlin.io.encoding.Base64.encode((jstr(r.data?.get("text")) ?: "").encodeToByteArray())
            out += buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(path.substringAfterLast('/'))); put("path", kotlinx.serialization.json.JsonPrimitive(jstr(r.data?.get("path")) ?: path)); put("base64", kotlinx.serialization.json.JsonPrimitive(b64)) }
        }
        return kotlinx.serialization.json.JsonArray(out) to null
    }

    /** (name, email) of the contacts matching [who] on every device that has contacts; null = none reachable. */
    private suspend fun contactEmails(who: String): List<Pair<String, String>>? {
        refreshDevices(force = false)
        val devs = _devices.value.filter { it.connected && "contacts.viewcontacts" in it.actions }
        if (devs.isEmpty()) return null
        val out = mutableListOf<Pair<String, String>>()
        for (d in devs) {
            val r = runCatching { gateway()?.control(d.uuid, "contacts.viewcontacts", buildJsonObject { put("search", kotlinx.serialization.json.JsonPrimitive(who)) }) }.getOrNull()
            (r?.data?.get("contacts") as? kotlinx.serialization.json.JsonArray)?.forEach { c ->
                val o = c as? JsonObject ?: return@forEach
                val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                // "ana@work.example (work)": the address without its label.
                (o["emails"] as? kotlinx.serialization.json.JsonArray)?.firstOrNull()?.let { e -> out += name to (e as kotlinx.serialization.json.JsonPrimitive).content.substringBefore(" (").trim() }
            }
        }
        // An exact name beats people who only share a word.
        val exact = out.filter { searchKey(it.first) == searchKey(who) || searchKey(who) in searchWords(it.first) }
        return exact.ifEmpty { out }
    }

    private fun capabilityList(): String = allDevices().filter { it.connected || it.uuid == SELF }.joinToString("\n") { d ->
        val (yours, ownerOnly) = d.actions.partition { it !in ActionHints.hidden }
        "${d.name}: " + yours.joinToString("; ") { a -> ActionHints.args[a]?.takeIf { it.isNotBlank() }?.let { "$a ($it)" } ?: a } +
            if (ownerOnly.isEmpty()) "" else ". Only the owner can use (not you): " + ownerOnly.joinToString(", ")
    }

    /**
     * A device with no screen (the CalDAV / email / Matrix servers) answers an "ask" action with "CONFIRM: <what>":
     * the owner is asked on this Jav's screen and, on their OK, it's sent again with `_confirmed`.
     */
    private suspend fun act(a: PlannedAction): ActionOutcome =
        actInner(a).let { r -> if (r.ok && a.action == "filesystem.read") pdfRead(r) else r }.also {
            if (it.ok && (a.action == "web.read" || a.action == "web.search")) noteLinks(it)
            if (it.ok && (a.action.startsWith("filesystem.") || a.action == "email.saveattachments" || a.action == "message.saveattachments" || a.action == "download.start" || a.action == "voice.stop" || a.action == "voice.record")) notePath(it, a.device)
            if (it.ok && a.action in READS_TEXT) noteRead(it)
            // The newest voice note, wherever it was recorded (owner: "play my latest note" pressed play on the phone's music).
            if (it.ok && a.action == "voice.status") jstr(it.data?.get("last_note"))?.takeIf { p -> p.isNotBlank() }?.let { p ->
                lastVoiceNote = a.device to p; lastPath = p; lastPathAt = clock(); synchronized(pathsOn) { pathsOn[p] = a.device } }
            if (it.ok && a.action == "voice.stop") jstr(it.data?.get("path"))?.let { p -> lastVoiceNote = a.device to p }
        }

    // ---- "Read it in full" (owner's log: asked three times for Alex's whole message, the 4B said "Alex said: 'wanna make
    // andreis old ideea... [full text]'": the text was in its context, the spoken-style rule made it write a placeholder) ----

    private val READS_TEXT = setOf("message.readchat", "email.read", "android-message.list", "filesystem.read", "web.read", "notifications.check")
    /** A placeholder where real words belong: "[full text]", "[message]", "[the rest]", "[…]". */
    private val PLACEHOLDER = Regex("""\[(?:(?:the |his |her |their |full |whole |complete |entire )*(?:text|message|messages|content|email|body|rest|note|file|transcript|words)[^\]]{0,20}|\.\.\.|…)\]""", RegexOption.IGNORE_CASE)
    /** The words the last read action gave (messages as "Alex: …" lines, an email's or file's text), for [withRealText]. */
    @Volatile private var lastRead: String? = null
    @Volatile private var lastReadAt = 0L
    private fun noteRead(o: ActionOutcome) {
        val d = o.data ?: return
        val msgs = (d["messages"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject }
        val text = if (msgs != null) msgs.takeLast(30).mapNotNull { m ->
            val t = jstr(m["text"]) ?: jstr(m["body"]) ?: return@mapNotNull null
            (jstr(m["from"])?.let { "$it: " } ?: "") + t.trim()
        }.joinToString("\n")
        else listOf("text", "body", "content").firstNotNullOfOrNull { k -> jstr(d[k])?.takeIf { it.isNotBlank() } }
        if (!text.isNullOrBlank()) { lastRead = text.take(4_000); lastReadAt = clock() }
    }
    /**
     * A say with a placeholder gets the real words of the last thing read (30 min), one line each; with nothing read, Jav says
     * it has to read it again instead of a placeholder.
     */
    private fun withRealText(d: Decision): Decision {
        if (!PLACEHOLDER.containsMatchIn(d.say)) return d
        val read = lastRead?.takeIf { clock() - lastReadAt < 30 * 60_000L }
        log(LogLevel.WARN, "placeholder in \"${d.say}\": " + if (read != null) "the text read last instead" else "nothing read to put there")
        val say = if (read != null) {
            val lines = read.lines().filter { it.isNotBlank() }
            // "Alex: a" / "Alex: b" → "Alex wrote:" then the lines, when one person wrote them all.
            val who = lines.map { it.substringBefore(": ", "") }.distinct().singleOrNull()?.takeIf { it.isNotEmpty() && it.length < 60 }
            if (who != null) "$who wrote:\n" + lines.joinToString("\n") { "• " + it.substringAfter(": ") }
            else "Here it is:\n" + lines.joinToString("\n") { "• $it" }
        } else "I don't have that text any more. Ask me to read it again and I'll fetch it."
        return d.copy(say = say)
    }

    private suspend fun actInner(a0: PlannedAction): ActionOutcome {
        // A send is filled in first (address, attachments), so the same draft is asked about and sent.
        val a1 = if (a0.action in SEND_ACTIONS && CONFIRMED !in a0.args) prepareSend(a0).let { (fixed, refused) -> refused?.let { return it }; fixed } else a0
        val a = if (a1.action == "android-message.send" && config.signSms && CONFIRMED !in a1.args) a1.copy(args = signed(a1.args)) else a1
        val out = actOnce(a)
        val what = out.error?.takeIf { !out.ok && it.startsWith("CONFIRM: ") && CONFIRMED !in a.args }?.removePrefix("CONFIRM: ") ?: return out
        val ask = confirmSend ?: return out.copy(error = "\"${a.action}\" needs the owner's OK on a screen, and this Jav has none")
        log(LogLevel.INFO, "${a.action}: asking the owner ($what)")
        val question = if (a.action in SEND_ACTIONS) sendText(a) else "${a.device}: $what"
        val ok = try { ask(a.action, question) } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
        if (!ok) return out.copy(error = "the owner didn't allow it ($what)")
        return actOnce(a.copy(args = JsonObject(a.args + (CONFIRMED to kotlinx.serialization.json.JsonPrimitive(true)))))
    }

    private suspend fun actOnce(a00: PlannedAction): ActionOutcome {
        currentU?.committed = true
        if (a00.action == "filesystem.read") attachedFile(jstr(a00.args["path"]).orEmpty())?.let { (att, b) ->
            return ActionOutcome(a00.device, a00.action, true, buildJsonObject {
                put("name", JsonPrimitive(att.name))
                when {
                    b.size > 5 && b.decodeToString(0, 5) == "%PDF-" -> put("text", JsonPrimitive(pdfText(b)?.take(12_000) ?: "(a PDF with no text in it)"))
                    b.take(4096).none { it == 0.toByte() } -> put("text", JsonPrimitive(b.decodeToString().take(12_000)))
                    else -> put("size", JsonPrimitive(b.size))
                }
            })
        }
        // Dates added up past the month's end (2026-12-33) roll over (DateFix).
        val a0 = DateFix.args(a00.args).let { if (it == a00.args) a00 else a00.copy(args = it).also { f -> log(LogLevel.INFO, "${a00.action}: dates rolled over ${f.args}") } }
        val a = when (a0.action) {
            "knowledge.remember" -> (a0.args["fact"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                ?.let { fact -> a0.copy(args = JsonObject(a0.args + ("fact" to kotlinx.serialization.json.JsonPrimitive(absoluteDates(fact))))) } ?: a0
            // The receiving Jav learns who wrote.
            "ai.tell" -> a0.copy(args = JsonObject(a0.args + ("from" to kotlinx.serialization.json.JsonPrimitive("Jav on ${config.deviceId}"))))
            // The owner's words for when → cron (the server takes only cron), names of Javs → their uuids.
            "workflows.schedule" -> scheduleArgs(a0) ?: return ActionOutcome(a0.device, a0.action, false,
                error = "I didn't understand when: say it like 'every weekday at 8 am' or 'every 30 minutes'")
            "workflows.devices" -> javUuids(a0.args["devices"]).let { (ids, unknown) ->
                if (unknown.isNotEmpty()) return ActionOutcome(a0.device, a0.action, false, error = "no Jav called ${unknown.joinToString(", ")}" +
                    " (there are: ${(listOf(self.name) + javs().map { it.name }).joinToString(", ")})")
                a0.copy(args = JsonObject(a0.args + ("devices" to kotlinx.serialization.json.JsonArray(ids.map { kotlinx.serialization.json.JsonPrimitive(it) }))))
            }
            else -> a0
        }
        // No typing into a terminal Jav opened itself unless the owner asked for typing: that's running commands, which
        // the model never may (process.run is hidden).
        if ((a.action == "input.text" || a.action == "input.key") && clock() - terminalOpenedAt < 120_000 && !TYPE_WORDS.containsMatchIn(heardTextNow)) {
            log(LogLevel.WARN, "blocked ${a.action} into a terminal Jav opened: \"$heardTextNow\"")
            return ActionOutcome(a.device, a.action, false, error = "not typing into a terminal: commands can't be run that way")
        }
        if (a.action == "launch.app" && TERMINAL_APP.containsMatchIn((a.args["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()))
            terminalOpenedAt = clock()
        if (a.action.startsWith("workflows.")) {
            // Position 0 = the first (the 4B counted from 0); create on a taken name says what to use instead.
            val fixed = listOf("at", "to", "from", "number").fold(a.args) { o, k ->
                if ((o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim() == "0") JsonObject(o + (k to kotlinx.serialization.json.JsonPrimitive("1"))) else o }
            if (fixed != a.args) return act(a.copy(args = fixed))
            // Import (owner: "Jav couldn't import one even when I told it the file"): the file is read on the device the
            // owner talks on, then its text goes to the server.
            if (a.action == "workflows.import" && a.args["text"] == null) {
                val path = (a.args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (path.isEmpty()) return ActionOutcome(a.device, a.action, false, error = "which file?")
                refreshDevices(force = false)
                val here = heardOnNow.ifBlank { config.deviceId }
                val devs = _devices.value.filter { it.connected && "filesystem.read" in it.actions }
                val dev = devs.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) || it.uuid.equals(here, true) }
                    ?: devs.firstOrNull { it.kind == "computer" } ?: devs.firstOrNull()
                    ?: return ActionOutcome(a.device, a.action, false, error = "no device here can read files")
                val read = act(PlannedAction(dev.name, "filesystem.read", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(path)) }))
                val text = (read.data?.get("text") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                if (!read.ok || text == null) return ActionOutcome(dev.name, a.action, false, error = "couldn't read $path on ${dev.name}: ${read.error ?: "not a text file"}")
                return act(a.copy(args = JsonObject(a.args - "path" + ("text" to kotlinx.serialization.json.JsonPrimitive(text)))))
            }
        }
        if (a.device.equals(self.name, true) || a.device == SELF) {
            appActions[a.action]?.let { run ->
                log(LogLevel.INFO, "this Jav: ${a.action}")
                return try { run(a.args); ActionOutcome(self.name, a.action, true, buildJsonObject { put("done", kotlinx.serialization.json.JsonPrimitive(true)) }) }
                catch (e: Exception) { ActionOutcome(self.name, a.action, false, error = e.message ?: "failed") }
            }
            if (a.action == "web.search" || a.action == "web.read") {
                val raw = (a.args[if (a.action == "web.search") "query" else "url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                // "Search Wikipedia for …": that engine for this search; the settings' engine otherwise.
                val (engine, arg) = if (a.action == "web.search") WebSearch.namedEngine(raw, lastRequest, config) else null to raw
                log(LogLevel.INFO, "${a.action}: $arg" + (engine?.let { " (on $it)" } ?: ""))
                return try {
                    if (a.action == "web.read") {
                        // The page's pictures too (owner: "it failed to just read the pictures from the <img> tag").
                        val page = web.readPage(arg, wantPictures = PICTURE_WORD.containsMatchIn(heardTextNow + " " + lastRequest))
                        if (page.pictures.isNotEmpty()) lastPictures = page.pictures
                        ActionOutcome(self.name, a.action, true, buildJsonObject {
                            put("text", kotlinx.serialization.json.JsonPrimitive(page.text))
                            if (page.pictures.isNotEmpty()) {
                                put("pictures", kotlinx.serialization.json.JsonPrimitive("${page.pictures.size} on this page (save with download.start url=pictures or picture:1..${page.pictures.size})"))
                                put("images", BrainJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(WebSearch.ImageHit.serializer()), page.pictures))
                            }
                        })
                    }
                    else kotlinx.coroutines.coroutineScope {
                        // Pictures alongside (owner: a row of images under the answer); the model never sees them.
                        val pics = async { web.images(arg, engine = engine) }
                        val (text, hits) = web.searchWithHits(arg, engine)
                        var imgs = pics.await()
                        // The picture search refused or found few (DuckDuckGo's image API asks for a browser challenge now):
                        // the results' own pages, then Wikipedia's (owner: "why go to other sites").
                        if (imgs.size < 4 && PICTURE_WORD.containsMatchIn(arg + " " + heardTextNow + " " + lastRequest)) {
                            val more = web.picturesFromPages(hits.map { it.url })
                            log(LogLevel.INFO, "pictures: ${imgs.size} from the picture search, ${more.size} from the result pages")
                            imgs = (imgs + more).distinctBy { it.full }.take(12)
                            if (imgs.isEmpty()) imgs = web.images(arg, engine = "wikipedia")
                        }
                        if (imgs.isNotEmpty()) lastPictures = imgs
                        ActionOutcome(self.name, a.action, true, buildJsonObject {
                            put("results", kotlinx.serialization.json.JsonPrimitive(text))
                            // The model sees how many, not the links: filesystem.download url=pictures saves them.
                            if (imgs.isNotEmpty()) put("pictures", kotlinx.serialization.json.JsonPrimitive("${imgs.size} (save with download.start url=pictures or picture:1..${imgs.size})"))
                            // The sites' links, for suggestion pills (hidden from the model like the pictures).
                            if (hits.isNotEmpty()) put("sites", kotlinx.serialization.json.JsonArray(hits.map { h -> buildJsonObject {
                                put("url", kotlinx.serialization.json.JsonPrimitive(h.url)); put("title", kotlinx.serialization.json.JsonPrimitive(h.title)) } }))
                            if (imgs.isNotEmpty()) put("images", BrainJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(WebSearch.ImageHit.serializer()), imgs))
                        })
                    }
                } catch (e: Exception) { ActionOutcome(self.name, a.action, false, error = e.message ?: "failed") }
            }
            if (a.action == "screen.look") return look(a.args)
            if (a.action == "places.search" || a.action == "places.info") return placesAction(a)
            if (a.action == "osm.add") return osmAdd(a)
            if (a.action == "weather.get") {
                return try {
                    val (text, now) = online.weatherWithIcon(jstr(a.args["place"]).orEmpty())
                    log(LogLevel.INFO, "weather.get: ${text.lineSequence().first()}")
                    ActionOutcome(self.name, a.action, true, buildJsonObject {
                        put("result", JsonPrimitive(text))
                        if (now != null) put("weather", BrainJson.encodeToJsonElement(Online.WeatherNow.serializer(), now))
                    })
                } catch (e: CancellationException) { throw e } catch (e: Exception) { ActionOutcome(self.name, a.action, false, error = e.message ?: "failed") }
            }
            if (a.action == "weather.get" || a.action == "exchange.convert") {
                fun arg(k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                return try {
                    val text = if (a.action == "weather.get") online.weather(arg("place"))
                        else online.exchange(arg("amount").replace(",", "").toDoubleOrNull() ?: 1.0, arg("from"), arg("to"))
                    log(LogLevel.INFO, "${a.action}: ${text.lineSequence().first()}")
                    ActionOutcome(self.name, a.action, true, buildJsonObject { put("result", kotlinx.serialization.json.JsonPrimitive(text)) })
                } catch (e: CancellationException) { throw e } catch (e: Exception) { ActionOutcome(self.name, a.action, false, error = e.message ?: "failed") }
            }
            if (a.action == "units.convert") {
                fun arg(k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                return try {
                    val v = arg("value").replace(",", "").toDoubleOrNull() ?: runCatching { MathEval.eval(arg("value")) }.getOrNull()
                        ?: throw UnitConvert.UnitException("no number in \"${arg("value")}\"")
                    val r = UnitConvert.convert(v, arg("from"), arg("to"))
                    log(LogLevel.INFO, "units.convert: ${arg("value")} ${arg("from")} = $r")
                    ActionOutcome(self.name, a.action, true, buildJsonObject { put("result", kotlinx.serialization.json.JsonPrimitive("${arg("value")} ${arg("from")} = $r")) })
                } catch (e: UnitConvert.UnitException) { ActionOutcome(self.name, a.action, false, error = e.message ?: "can't convert") }
            }
            if (a.action == "math.calc") {
                val expr = (a.args["expression"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                return try {
                    val r = MathEval.calc(expr)
                    log(LogLevel.INFO, "math.calc: $expr = $r")
                    ActionOutcome(self.name, a.action, true, buildJsonObject { put("expression", kotlinx.serialization.json.JsonPrimitive(expr)); put("result", kotlinx.serialization.json.JsonPrimitive(r)) })
                } catch (e: MathEval.MathException) { ActionOutcome(self.name, a.action, false, error = "can't calculate \"$expr\": ${e.message}") }
            }
            if (a.action == "clipboard.share") return shareClipboard(a.args)
            if (a.action == "random.generate") return generate(a.args)
            if (a.action == "time.in") {
                val place = (a.args["place"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty().trim()
                val t = placeTime(place, clock()) ?: return ActionOutcome(self.name, a.action, false, error = "I don't know the time zone of \"$place\": name a city or country")
                return ActionOutcome(self.name, a.action, true, buildJsonObject {
                    put("place", kotlinx.serialization.json.JsonPrimitive(t.place)); put("time", kotlinx.serialization.json.JsonPrimitive(t.time))
                    put("day", kotlinx.serialization.json.JsonPrimitive(t.day + when (t.dayShift) { 1 -> " (tomorrow there)"; -1 -> " (yesterday there)"; else -> "" }))
                    put("difference", kotlinx.serialization.json.JsonPrimitive(t.diffText())); put("zone", kotlinx.serialization.json.JsonPrimitive(t.zone))
                })
            }
            if (a.action == "time.wait") return waitFor(a.args)
            if (a.action == "time.wait_until") return waitUntil(a.args)
            if (a.action == "devices.capabilities") return ActionOutcome(self.name, a.action, true, buildJsonObject {
                put("devices", kotlinx.serialization.json.JsonPrimitive(capabilityList()))
            })
            if (a.action == "jobs.list") return jobsList()
            if (a.action == "notifications.check") return checkNotifications()
            if (a.action == "picture.look") return lookAtPicture(a.args)
            if (a.action == "knowledge.remember" || a.action == "knowledge.forget") {
                val k = localKnowledge ?: return ActionOutcome(self.name, a.action, false, error = "no memory on this device")
                val text = (a.args["fact"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                return try {
                    if (a.action == "knowledge.remember") {
                        val added = k.remember(text)
                        log(LogLevel.INFO, "remembered locally: $text")
                        ActionOutcome(self.name, a.action, true, buildJsonObject { put("remembered", kotlinx.serialization.json.JsonPrimitive(added)); put("already", kotlinx.serialization.json.JsonPrimitive(!added)) })
                    } else {
                        val gone = k.forget(text)
                        if (gone.isEmpty()) ActionOutcome(self.name, a.action, false, error = "no fact matches \"$text\"")
                        else ActionOutcome(self.name, a.action, true, buildJsonObject { put("forgot", kotlinx.serialization.json.JsonArray(gone.map { kotlinx.serialization.json.JsonPrimitive(it) })) })
                    }
                } catch (e: IllegalArgumentException) { ActionOutcome(self.name, a.action, false, error = e.message ?: "bad fact") }
            }
            if (a.action != "conversation.reset") return ActionOutcome(self.name, a.action, false, error = "unknown action")
            resetAfterTurn = true   // cleared once this turn is over, the reset exchange included
            return ActionOutcome(self.name, a.action, true, buildJsonObject { put("reset", kotlinx.serialization.json.JsonPrimitive(true)) })
        }
        val g = gateway() ?: return ActionOutcome(a.device, a.action, false, error = "no proxy configured")
        val dev = _devices.value.firstOrNull { it.name.equals(a.device, true) } ?: _devices.value.firstOrNull { it.uuid == a.device }
            ?: return ActionOutcome(a.device, a.action, false, error = "unknown device").also { log(LogLevel.WARN, "unknown device ${a.device}") }
        if (a.args[UNSEEN] != null) return ActionOutcome(dev.name, a.action, false, error = "that address isn't on any page or search result read in this conversation " +
            "(never guess one): web.read the download page and use one of its \"Download links\" exactly")
        if (a.action == "filesystem.download") pictureLinks(a.args)?.let { links -> return savePictures(g, dev, a, links) }
        // "Save those pictures" through download.start (filesystem.download is hidden now): each one saved whole.
        if (a.action == "download.start") pictureLinks(a.args)?.let { links ->
            return savePictures(g, dev, a.copy(action = "filesystem.download"), links).copy(action = a.action)
        }
        // One action never holds the request for more than a minute (a device or the proxy that never answers).
        val r = try {
            kotlinx.coroutines.withTimeoutOrNull(ACTION_LIMIT_MS) { g.control(dev.uuid, a.action, a.args) }
                ?: ActionOutcome(dev.name, a.action, false, error = "${dev.name} didn't answer within ${ACTION_LIMIT_MS / 1000} s")
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ActionOutcome(dev.name, a.action, false, error = e.message)
        }.copy(device = dev.name)
        log(if (r.ok) LogLevel.INFO else LogLevel.WARN, "${dev.name}: ${a.action}(${a.args}) → ${if (r.ok) "ok" else r.error}")
        if (r.ok && (a.action == "email.saveattachments" || a.action == "message.saveattachments")) return saveAttachments(g, r, a)
        if (r.ok && a.action == "download.start") startDownloadJob(dev, r)
        if (r.ok && a.action == "download.status") showJobs(_jobs.value.filter { it.device == dev.name }.map { it.key })
        if (r.ok && a.action.startsWith("voice.")) voiceJobs(dev, a.action, r)
        if (a.action == "workflows.create" && !r.ok && r.error?.contains("already a workflow") == true)
            return r.copy(error = r.error + ": to change it, use workflows.add_step / move_step / remove_step / change_step on it")
        if (r.ok && a.action == "workflows.run") notHere(r.data?.get("devices"))?.let { why ->
            val n = (r.data?.get("name") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: "That workflow"
            return r.copy(ok = false, data = null, error = "\"$n\" isn't run here: $why")
        }
        if (r.ok && a.action.startsWith("workflows.") && a.action != "workflows.export") return afterWorkflow(a, readableWorkflow(r))
        return if (a.action == "workflows.run" || a.action == "workflows.export") afterWorkflow(a, r) else r
    }

    // ---- workflow schedules and devices (owner: "auto run … explained naturally in words", "pick on which AI devices")

    /** The Javs of the proxy (other brains): devices with ai.tell. This Jav itself is [self]. */
    private fun javs() = _devices.value.filter { "ai.tell" in it.actions && it.uuid != selfUuid() }

    private fun javName(uuid: String) = if (uuid == selfUuid()) "${self.name} (${config.deviceId.ifBlank { "here" }})"
        else _devices.value.firstOrNull { it.uuid == uuid }?.name ?: "an unknown Jav"

    /** Names (or uuids) of Javs → uuids; the second list is what matched none. */
    private fun javUuids(e: kotlinx.serialization.json.JsonElement?): Pair<List<String>, List<String>> {
        val names = when (e) {
            is kotlinx.serialization.json.JsonArray -> e.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
            is kotlinx.serialization.json.JsonPrimitive -> e.content.split(',', ';').flatMap { it.split(Regex("""\s+and\s+""")) }
            else -> emptyList()
        }.map { it.trim() }.filter { it.isNotEmpty() && !Regex("""^(any|all|every|none|anywhere|everywhere)\b.*""", RegexOption.IGNORE_CASE).matches(it) }
        val ids = mutableListOf<String>(); val unknown = mutableListOf<String>()
        for (n0 in names) {
            val n = n0.replace(Regex("""^(the\s+|jav\s+on\s+(the\s+)?|javy\s+on\s+(the\s+)?)""", RegexOption.IGNORE_CASE), "").trim()
            val me = selfUuid()
            if (me != null && (Regex("""^(this|here|you|yourself|this jav|this device|me)$""", RegexOption.IGNORE_CASE).matches(n) || n.equals(config.deviceId, true) || n == me)) { ids += me; continue }
            val js = javs()
            fun norm(x: String) = x.lowercase().filter { it.isLetterOrDigit() }
            val hit = js.firstOrNull { it.uuid == n } ?: js.firstOrNull { it.name.equals(n, true) }
                ?: js.filter { norm(it.name).contains(norm(n)) || norm(it.model.orEmpty()).contains(norm(n)) }.singleOrNull()
                ?: when {   // a kind: "the PC", "the phone"
                    Regex("""^(pc|computer|desktop|laptop)$""", RegexOption.IGNORE_CASE).matches(n) -> js.filter { it.kind == "computer" || Regex("(?i)pc|desktop|computer|laptop").containsMatchIn(it.name) }.singleOrNull()
                    Regex("""^(phone|mobile|android|tablet)$""", RegexOption.IGNORE_CASE).matches(n) -> js.filter { it.kind == "phone" || Regex("(?i)phone|android|samsung|pixel").containsMatchIn(it.name + " " + it.model.orEmpty()) }.singleOrNull()
                    else -> null
                }
            if (hit != null) ids += hit.uuid else unknown += n0
        }
        return ids.distinct() to unknown
    }

    /** workflows.schedule {name, when}: words → {name, cron, enabled}. Null = not understood. */
    private fun scheduleArgs(a: PlannedAction): PlannedAction? {
        fun arg(k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val w = arg("when").ifEmpty { arg("cron") }.ifEmpty { arg("schedule") }
        val name = a.args["name"] ?: kotlinx.serialization.json.JsonPrimitive("")
        fun out(cron: String, enabled: Boolean?) = a.copy(args = buildJsonObject {
            put("name", name); put("cron", kotlinx.serialization.json.JsonPrimitive(cron))
            if (enabled != null) put("enabled", kotlinx.serialization.json.JsonPrimitive(enabled))
        })
        fun trigger(on: String) = a.copy(args = buildJsonObject { put("name", name); put("cron", kotlinx.serialization.json.JsonPrimitive("")); put("on", kotlinx.serialization.json.JsonPrimitive(on)); put("enabled", kotlinx.serialization.json.JsonPrimitive(true)) })
        return when {
            START_WORDS.containsMatchIn(w) -> trigger("start")
            RETURN_WORDS.containsMatchIn(w) -> trigger("return")
            Regex("""^(off|stop|pause|disable|disabled|switch off|turn off)$""", RegexOption.IGNORE_CASE).matches(w) -> out("", false)
            Regex("""^(on|enable|enabled|resume|switch on|turn on|start)$""", RegexOption.IGNORE_CASE).matches(w) -> out("", true)
            Regex("""^(never|none|no schedule|remove|delete|clear|manual|manually)$""", RegexOption.IGNORE_CASE).matches(w) -> out("", null)
            else -> Cron.fromWords(w)?.let { out(it, true) }
        }
    }

    private val START_WORDS = Regex("""\b(on start|at start|start ?up|when (you|jav|javy|it|the (pc|computer|phone|device)) (start|starts|boot|boots|turn on|turns on|power on|powers on|wake|wakes)|on boot|at boot|when (i )?(turn|switch|power) on|powered on|launch(es)?)\b""", RegexOption.IGNORE_CASE)
    private val RETURN_WORDS = Regex("""\b(when i('m| am)? (come|get|am|'m) back|when i return|i return|on return|come back|comes back|back at (my|the) (desk|computer|pc)|after (i've been |i was |being )?(away|idle|inactive)|when i'm back)\b""", RegexOption.IGNORE_CASE)

    private fun autoWords(cron: String, on: String) = when (on) {
        "start" -> "When Jav starts (the device turns on or Javy opens)"
        "return" -> "When you come back after ${config.awayMinutes} minutes away"
        else -> Cron.describe(cron)
    }

    /** A workflows.* result for the model and the owner: the schedule in words, the Javs by name. */
    private fun readableWorkflow(r: ActionOutcome): ActionOutcome {
        val data = r.data ?: return r
        fun fix(o: JsonObject): JsonObject {
            val m = o.toMutableMap()
            (o["auto"] as? JsonObject)?.let { au ->
                val cron = (au["cron"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                val on = (au["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true"
                val trig = (au["on"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                m["runs automatically"] = kotlinx.serialization.json.JsonPrimitive(autoWords(cron, trig) + if (on) "" else " (switched off)")
                m.remove("auto")
            }
            (o["devices"] as? kotlinx.serialization.json.JsonArray)?.let { d ->
                val ids = d.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                m["runs on"] = kotlinx.serialization.json.JsonPrimitive(if (ids.isEmpty()) "any Jav (not by schedule)" else ids.joinToString(", ") { javName(it) })
                m.remove("devices")
            }
            return JsonObject(m)
        }
        val m = fix(data).toMutableMap()
        (data["workflows"] as? kotlinx.serialization.json.JsonArray)?.let { l -> m["workflows"] = kotlinx.serialization.json.JsonArray(l.map { (it as? JsonObject)?.let(::fix) ?: it }) }
        return r.copy(data = JsonObject(m))
    }

    /** Null when this Jav may run a workflow with these [devices] (empty = any), else why not. */
    private fun notHere(devices: kotlinx.serialization.json.JsonElement?): String? {
        val ids = (devices as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }.orEmpty()
        if (ids.isEmpty() || selfUuid() == null || selfUuid() in ids) return null
        return "it runs only on " + ids.joinToString(" and ") { javName(it) }
    }

    /** Minutes already checked, so a workflow runs once per due minute. */
    @Volatile private var scheduleChecked = 0L

    /** Every minute: the workflows due now that list this Jav run, each as a request of its own (source "schedule"). */
    // ---- notifications (owner: "notification buckets … Jav will analyse the contents occasionally … when the owner is back")

    /** Set by the host (the phone): the recap on return as a summary notification (title, text) instead of spoken. */
    @Volatile var recapNotify: (suspend (title: String, text: String) -> Unit)? = null

    private fun noteLine(n: ProxyNote): String {
        val ago = ((clock() - n.at) / 60_000).let { m -> when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} days ago" } }
        return "• ${n.title}" + (if (n.text.isNotBlank()) ": ${n.text.take(160)}" else "") + " ($ago)"
    }

    /** notifications.check: what's in the bucket, then cleared (the owner hears it now). */
    private suspend fun checkNotifications(): ActionOutcome {
        val n = network() ?: return ActionOutcome(self.name, "notifications.check", false, error = "no proxy: notifications come through it")
        val list = n.notifications() ?: return ActionOutcome(self.name, "notifications.check", false, error = "the proxy didn't answer")
        if (list.isNotEmpty()) n.clearNotifications(list.maxOf { it.id })
        log(LogLevel.INFO, "notifications: ${list.size}")
        return ActionOutcome(self.name, "notifications.check", true, buildJsonObject {
            put("count", kotlinx.serialization.json.JsonPrimitive(list.size))
            put("notifications", kotlinx.serialization.json.JsonPrimitive(if (list.isEmpty()) "nothing new" else list.takeLast(30).joinToString("\n") { noteLine(it) }))
            if (list.size > 30) put("older", kotlinx.serialization.json.JsonPrimitive("${list.size - 30} older ones not shown"))
        })
    }

    /** The owner is back: notifications waiting → said (a turn of its own) or, with [recapNotify], one summary notification. */
    private suspend fun recapOnReturn() {
        if (!config.recapOnReturn) return
        val n = network() ?: return
        val list = n.notifications()?.takeIf { it.isNotEmpty() } ?: return
        val hook = recapNotify
        if (hook != null) {
            val title = if (list.size == 1) list[0].title else "${list.size} new while you were away"
            val text = list.takeLast(8).joinToString("\n") { it.title + if (it.text.isNotBlank()) ": " + it.text.take(80) else "" }
            runCatching { hook(title, text) }.onSuccess { n.clearNotifications(list.maxOf { it.id }) }
            log(LogLevel.INFO, "recap: ${list.size} notifications as a summary notification")
            return
        }
        log(LogLevel.INFO, "recap: ${list.size} notifications, said")
        inbox.trySend(Utterance(null, "I'm back. Give me a short recap of my notifications.", "recap", null, null, config.deviceId).also { it.final.complete(null) })
    }

    /** "start" workflows ran (once per run of the brain); the owner was away (idle ≥ awayMinutes) at the last check. */
    @Volatile private var startFired = false
    @Volatile private var away = false

    /** True once when the owner is back at this device after [BrainConfig.awayMinutes] or more without input. */
    private suspend fun ownerReturned(now: Long): Boolean {
        val at = runCatching { withTimeoutOrNull(1_000) { lastInput?.invoke() } }.getOrNull() ?: return false
        val idle = now - at
        if (idle >= config.awayMinutes * 60_000L) { away = true; return false }
        if (away && idle < 60_000) { away = false; log(LogLevel.INFO, "the owner is back"); return true }
        return false
    }

    private suspend fun scheduleTick(now: Long) {
        val back = ownerReturned(now)
        if (back) scope.launch { runCatching { recapOnReturn() } }
        val minute = now / 60_000
        val timeDue = minute > scheduleChecked
        if (!timeDue && !back && startFired) return
        if (timeDue) scheduleChecked = minute
        val me = selfUuid() ?: return
        val g = gateway() ?: return
        val dev = _devices.value.firstOrNull { it.connected && "workflows.list" in it.actions } ?: return
        val r = kotlinx.coroutines.withTimeoutOrNull(15_000) { runCatching { g.control(dev.uuid, "workflows.list", JsonObject(emptyMap())) }.getOrNull() } ?: return
        if (!r.ok) return
        val starting = !startFired
        startFired = true
        val fields = cronFields(now)
        for (w in (r.data?.get("workflows") as? kotlinx.serialization.json.JsonArray).orEmpty()) {
            val o = w as? JsonObject ?: continue
            val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: continue
            val au = o["auto"] as? JsonObject ?: continue
            if ((au["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull != "true") continue
            val ids = (o["devices"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }.orEmpty()
            if (me !in ids) continue
            val cron = (au["cron"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            val on = (au["on"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            val due = when (on) { "start" -> starting; "return" -> back; else -> timeDue && Cron.matches(cron, fields) }
            if (!due) continue
            log(LogLevel.INFO, "scheduled workflow \"$name\" (${autoWords(cron, on)})")
            inbox.trySend(Utterance(null, "Run the workflow $name", "schedule", null, null, config.deviceId, from = name).also { it.final.complete(null) })
        }
    }

    /** A bulleted answer out loud (owner wanted lists one per line on screen): the bullets go, each item ends as a phrase. */
    internal fun spokenList(t: String): String {
        if ('\n' !in t) return t
        return t.lines().map { it.trim().replace(Regex("""^([•*\-–]|\d+[.)])\s+"""), "") }.filter { it.isNotEmpty() }
            .joinToString(" ") { if (it.last() in ".!?:;,") it else "$it." }
    }

    // ------------------------------------------------------------------ background jobs

    private fun JsonObject.s(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    /** The progress bars of [keys] go on the current turn (owner: "if I ask about it … show the progress bar again"). */
    private fun showJobs(keys: List<String>) {
        val t = currentU?.turnId ?: return
        if (keys.isNotEmpty()) update(t) { it.copy(jobs = (it.jobs + keys).distinct()) }
    }

    private fun putJob(j: BackgroundJob) = _jobs.update { l -> (listOf(j) + l.filter { it.key != j.key }).sortedByDescending { it.startedAt }.take(20) }

    /** jobs.list on "this Jav": every background job with its progress, for "how's the download going?". */
    private fun jobsList(): ActionOutcome {
        val l = _jobs.value
        // Every download of the last hour (owner: "it will show you all the downloads and all their progress bars").
        showJobs(l.filter { it.state == "running" || clock() - it.endedAt < 3_600_000 }.ifEmpty { l.take(1) }.map { it.key })
        return ActionOutcome(self.name, "jobs.list", true, buildJsonObject {
            put("jobs", kotlinx.serialization.json.JsonPrimitive(if (l.isEmpty()) "nothing running or finished lately" else l.take(8).joinToString("; ") { j ->
                "${j.kind} ${j.title} on ${j.device}: ${j.state}" + (if (j.percent >= 0 && j.state == "running") " ${j.percent} %" else "") +
                    (if (j.detail.isNotBlank()) " (${j.detail})" else "") + (j.error?.let { " ($it)" } ?: "") + (j.path?.takeIf { j.state == "done" }?.let { ", saved as $it" } ?: "")
            }))
        })
    }

    private fun downloadDetail(d: JsonObject): String = if (d.s("state") == "done") d.s("size") ?: d.s("done").orEmpty() else listOfNotNull(
        d.s("done")?.let { done -> d.s("size")?.let { "$done of $it" } ?: done }, d.s("speed"), d.s("left")?.let { "$it left" }).joinToString(", ")

    /** download.start ran: watch it on that device until it ends, then tell the owner (owner: Jav re-activates). */
    private fun startDownloadJob(dev: DeviceInfo, r: ActionOutcome) {
        val id = r.data?.s("id") ?: return
        val name = r.data.s("name") ?: "the file"
        val first = r.data.s("state")
        val job = BackgroundJob("${dev.uuid}/$id", "download", dev.name, id, name, path = r.data.s("path"),
            state = if (first == null || first == "downloading") "running" else first, percent = r.data.s("percent")?.toIntOrNull() ?: -1,
            detail = downloadDetail(r.data), turnId = currentU?.turnId ?: 0, startedAt = clock(), endedAt = if (first == "done") clock() else 0)
        putJob(job); showJobs(listOf(job.key))
        if (job.state != "running") return   // done within the 5 s download.start waits: the answer says so
        log(LogLevel.INFO, "background job: download $name on ${dev.name}")
        scope.launch {
            var j = job; var misses = 0
            while (j.state == "running") {
                delay(1_500)
                val g = gateway() ?: break
                val st = runCatching { g.control(dev.uuid, "download.status", buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive(id)) }, 10_000) }.getOrNull()
                val d = ((st?.data?.get("downloads") as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject)
                if (st?.ok != true || d == null) { if (++misses > 40) { j = j.copy(state = "failed", error = "${dev.name} stopped answering"); putJob(j) }; continue }
                misses = 0
                val state = when (d.s("state")) { "downloading" -> "running"; null -> "running"; else -> d.s("state")!! }
                j = j.copy(state = state, percent = d.s("percent")?.toIntOrNull() ?: -1, detail = downloadDetail(d), path = d.s("path") ?: j.path,
                    title = d.s("name") ?: j.title, error = d.s("error"), endedAt = if (state != "running") clock() else 0)
                putJob(j)
            }
            if (j.state != "running") jobEnded(j, dev)
        }
    }

    /**
     * Voice notes (owner: "like the downloads widget … a blinking red icon and a timestamp"; transcribing "a background
     * process with a progress bar"): voice.record becomes a job of kind "recording" (Javy draws a red dot and the time),
     * voice.transcribe one of kind "transcribe" (a progress bar; said when it ends). Both are watched on their device.
     */
    private fun voiceJobs(dev: DeviceInfo, action: String, r: ActionOutcome) {
        val d = r.data ?: return
        when (action) {
            "voice.record" -> {
                recordTurn = currentU?.turnId ?: -1
                val name = d.s("name") ?: "Voice note"
                val job = BackgroundJob("${dev.uuid}/rec/${d.s("path") ?: name}", "recording", dev.name, d.s("path") ?: name, name,
                    path = d.s("path"), turnId = currentU?.turnId ?: 0, startedAt = clock())
                putJob(job); showJobs(listOf(job.key))
                scope.launch {
                    var j = job; var misses = 0
                    while (j.state == "running") {
                        delay(1_000)
                        val g = gateway() ?: break
                        val st = runCatching { g.control(dev.uuid, "voice.status", JsonObject(emptyMap()), 10_000) }.getOrNull()
                        if (st?.ok != true || st.data == null) { if (++misses > 60) { j = j.copy(state = "failed", error = "${dev.name} stopped answering", endedAt = clock()); putJob(j) }; continue }
                        misses = 0
                        val now = st.data.s("path")
                        if (st.data.s("recording") == "true" && now == j.path) {
                            // The device's own count (no clock skew between devices): the widget's timer runs from here.
                            val secs = st.data.s("seconds")?.toLongOrNull() ?: 0
                            j = j.copy(startedAt = clock() - secs * 1000, detail = st.data.s("for").orEmpty()); putJob(j)
                        } else {
                            // Saved as m4a / mp3 beside the WAV it was recorded in (owner): the same name is the same note.
                            val last = st.data.s("last_note")
                            fun stem(p: String?) = p?.substringBeforeLast('.')
                            val gone = j.path != null && stem(last) != stem(j.path)
                            j = j.copy(state = if (gone) "cancelled" else "done", endedAt = clock(), path = if (gone) j.path else last ?: j.path); putJob(j)
                        }
                    }
                }
            }
            "voice.stop", "voice.discard" -> {
                val jobs = _jobs.value.filter { it.device == dev.name && it.kind == "recording" && it.state == "running" }
                for (j in jobs) putJob(j.copy(state = if (action == "voice.stop") "done" else "cancelled", endedAt = clock(),
                    detail = d.s("length") ?: j.detail, path = (if (action == "voice.stop") d.s("path") else null) ?: j.path))
                showJobs(jobs.map { it.key })
            }
            "voice.status", "voice.transcribestatus" ->
                showJobs(_jobs.value.filter { it.device == dev.name && (it.kind == "recording" || it.kind == "transcribe") &&
                    (it.state == "running" || clock() - it.endedAt < 3_600_000) }.map { it.key })
            "voice.transcribe" -> {
                val id = d.s("id") ?: return
                val first = d.s("state") ?: "running"
                val job = BackgroundJob("${dev.uuid}/tr/$id", "transcribe", dev.name, id, d.s("name") ?: "the recording", path = d.s("transcript"),
                    state = first, percent = d.s("percent")?.toIntOrNull() ?: 0, error = d.s("error"), turnId = currentU?.turnId ?: 0,
                    startedAt = clock(), endedAt = if (first != "running") clock() else 0)
                putJob(job); showJobs(listOf(job.key))
                if (first != "running") return
                scope.launch {
                    var j = job; var misses = 0
                    while (j.state == "running") {
                        delay(1_500)
                        val g = gateway() ?: break
                        val st = runCatching { g.control(dev.uuid, "voice.transcribestatus", buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive(id)) }, 10_000) }.getOrNull()
                        val t = ((st?.data?.get("transcriptions") as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject)
                        if (st?.ok != true || t == null) { if (++misses > 40) { j = j.copy(state = "failed", error = "${dev.name} stopped answering", endedAt = clock()); putJob(j) }; continue }
                        misses = 0
                        val state = t.s("state") ?: "running"
                        j = j.copy(state = state, percent = t.s("percent")?.toIntOrNull() ?: j.percent, error = t.s("error"),
                            endedAt = if (state != "running") clock() else 0)
                        putJob(j)
                    }
                    if (j.state != "running") jobEnded(j, dev)
                }
            }
        }
    }

    /** A job ended: a turn of its own (source "job") and Jav says so, unprompted. */
    private suspend fun jobEnded(j: BackgroundJob, dev: DeviceInfo) {
        val where = j.path?.substringBeforeLast('/')?.substringAfterLast('/')?.ifBlank { null }
        val text = if (j.kind == "transcribe") when (j.state) {
            "done" -> "${j.title} is transcribed" + (where?.let { ": the text is in your $it folder" } ?: "") + if (dev.name.equals(config.deviceId, true)) "." else " on ${dev.name}."
            "cancelled" -> "The transcription of ${j.title} was cancelled."
            else -> "Transcribing ${j.title} failed: ${j.error ?: "unknown error"}."
        } else when (j.state) {
            "done" -> "${j.title} finished downloading" + (where?.let { " to your $it folder" } ?: "") + if (dev.name.equals(config.deviceId, true)) "." else " on ${dev.name}."
            "cancelled" -> "The download of ${j.title} was cancelled."
            else -> "The download of ${j.title} failed: ${j.error ?: "unknown error"}."
        }
        val pills = if (j.state == "done" && j.path != null && "launch.open" in dev.actions) listOf(
            Suggestion("Open", "link", device = dev.name, action = "launch.open", args = buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(j.path)) }),
            Suggestion("Show in folder", "link", device = dev.name, action = "launch.open", args = buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(j.path.substringBeforeLast('/'))) }),
        ) else emptyList()
        val id = nextTurnId++
        record(Turn(id, null, "", "job", "done", decision = Decision(addressed = true, say = text), steps = listOf(Step(1, say = text)),
            startedAt = clock(), suggestions = pills, jobs = listOf(j.key)))
        _activeTurn.value = id
        log(LogLevel.INFO, "background job ended: ${j.title} ${j.state}")
        say(null, text)
    }

    /** Steps this turn's workflow runs added (they don't count towards maxSteps). */
    @Volatile private var workflowSteps = 0

    private class WorkflowStep(val line: String, val raw: JsonObject) {
        private fun s(k: String) = (raw[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val action get() = s("action")
        val device get() = s("device")
        val isAction get() = s("type") == "action" || (s("type").isEmpty() && action.isNotEmpty())
        val args get() = (raw["args"] as? JsonObject) ?: JsonObject(emptyMap())
    }
    private class WorkflowRun(val name: String, val steps: List<WorkflowStep>)
    /** Set by workflows.run's result: the loop runs it right after that step. */
    @Volatile private var pendingWorkflow: WorkflowRun? = null

    /**
     * Runs a workflow's steps in order (owner): each one is a Step labelled "N. …" in the turn (shown in the output). An
     * exact action step runs directly, no model call (on its device; "" = the one the owner talks on, else one that has
     * the action). A step in words or an IF goes to the model (up to 3 rounds, to read first), with what ran so far.
     * Returns the report for the model's final look, and whether something failed.
     */
    private suspend fun runWorkflow(wf: WorkflowRun, u: Utterance, turnId: Long, steps: MutableList<Step>, outcomes: MutableList<ActionOutcome>,
                                    heard: String, early: (String, String) -> Unit): Pair<String, Boolean> {
        val report = mutableListOf<String>()
        var failed = false
        fun words(r: ActionOutcome) = if (r.ok) Readable.words(r.data?.let { JsonObject(it.filterKeys { k -> k !in UI_ONLY }) }).take(600) else "FAILED: ${r.error}"
        for ((i, st) in wf.steps.withIndex()) {
            val label = "${i + 1}. ${st.line}"
            val t = clock()
            _state.value = "acting"
            update(turnId) { it.copy(status = "workflow ${i + 1}/${wf.steps.size}", steps = steps + Step(steps.size + 1, label = label)) }
            if (st.isAction) {
                val pa = PlannedAction(workflowDevice(st.device, st.action), st.action, st.args)
                val r = act(pa)
                outcomes += r
                failed = failed || !r.ok
                steps += Step(steps.size + 1, actions = listOf(pa), outcomes = listOf(r), ms = clock() - t, label = label)
                report += "$label → ${words(r)}"
                continue
            }
            // In words or IF: the model does it (it may read something first: then up to 3 rounds).
            var msg = Msg("user", "Running the workflow \"${wf.name}\", step ${i + 1} of ${wf.steps.size}: ${st.line}\n" +
                (if (report.isEmpty()) "" else "Done so far: " + report.joinToString(" | ").take(1_500) + "\n") +
                (if (st.line.startsWith("IF ")) "Check the condition (read something first if you need to, with then: continue); do the THEN part only if it holds. "
                 else "Do only this step now, with your actions. ") + "then: listen once this step is done.")
            var round = 0
            while (round < 3) {
                val next = decide(null, listOf(msg), early)
                val nd = next.decision ?: run { report += "$label → the model gave no answer"; failed = true; null } ?: break
                addHistory(msg, Msg("assistant", compact(nd)))
                // The step is the owner's own words (owner: "I'd need you to ask me to run a command" on a step that
                // runs a script); commands are fine in a step of their workflow.
                val d = guard(nd.copy(addressed = true), afterResults = true, heard = "$heard\n${st.line}", heardOn = u.deviceId, ownerStep = true)
                val results = d.actions.map { act(it) }
                outcomes += results
                failed = failed || results.any { !it.ok }
                // Shown, not spoken (owner: the steps show in the output); the final answer is said at the end.
                steps += Step(steps.size + 1, d.reasoning, d.say, d.actions, results, d.possible, d.then, clock() - t, label = if (round == 0) label else "")
                update(turnId) { it.copy(status = "workflow ${i + 1}/${wf.steps.size}", steps = steps.toList()) }
                round++
                if (d.then != "continue" || results.isEmpty()) {
                    report += "$label → " + (if (results.isEmpty()) d.say.ifBlank { "nothing to do" } else results.joinToString("; ") { "${it.action}: ${words(it)}" })
                    break
                }
                msg = Msg("user", "Results: " + results.joinToString("; ") { "${it.device} ${it.action}: ${words(it)}" } +
                    "\nFinish step ${i + 1} (${st.line}) now; then: listen.")
                if (round == 3) report += "$label → " + results.joinToString("; ") { "${it.action}: ${words(it)}" }
            }
        }
        return report.joinToString("\n") to failed
    }

    /** A workflow step's device: named, or the one the owner talks on, else this Jav (its own actions), else one that has it. */
    private fun workflowDevice(named: String, action: String): String {
        if (named.isNotBlank()) return named
        if (action in self.actions) return self.name
        val here = heardOnNow.ifBlank { config.deviceId }
        val devs = _devices.value.filter { it.connected && action in it.actions }
        return (devs.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) || it.uuid.equals(here, true) }
            ?: devs.firstOrNull { it.kind == "computer" } ?: devs.firstOrNull())?.name ?: here.ifBlank { self.name }
    }

    /** time.wait {seconds} (owner: "wait 30 seconds"): up to an hour. "2 minutes" / "1m30s" read too. */
    private suspend fun waitFor(args: JsonObject): ActionOutcome {
        val raw = (args["seconds"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val sec = parseSeconds(raw) ?: return ActionOutcome(self.name, "time.wait", false, error = "how long? \"$raw\" isn't a time")
        if (sec > 3600) return ActionOutcome(self.name, "time.wait", false, error = "at most an hour")
        log(LogLevel.INFO, "time.wait ${sec}s")
        delay((sec * 1000).toLong())
        return ActionOutcome(self.name, "time.wait", true, buildJsonObject { put("waited", kotlinx.serialization.json.JsonPrimitive(spoken(sec))) })
    }

    /**
     * time.wait_until {condition, check?, device?, every?, max?} (owner: "wait until the song ends", the AI checks): every
     * [every] seconds (default 10) it reads [check] on [device] (or, with no check, what's playing on each device) and asks
     * the model, apart from the conversation, whether [condition] holds now (yes / no). Up to [max] minutes (default 10, at
     * most 60).
     */
    private suspend fun waitUntil(args: JsonObject): ActionOutcome {
        fun arg(k: String) = (args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val condition = arg("condition").ifEmpty { return ActionOutcome(self.name, "time.wait_until", false, error = "wait until what?") }
        val every = (parseSeconds(arg("every")) ?: 10.0).coerceIn(3.0, 600.0)
        val maxMin = (parseSeconds(arg("max"))?.div(60) ?: arg("max").toDoubleOrNull() ?: 10.0).coerceIn(0.1, 60.0)
        val check = arg("check")
        val started = clock()
        log(LogLevel.INFO, "time.wait_until \"$condition\" (check ${check.ifEmpty { "devices" }} every ${every}s, up to $maxMin min)")
        var checks = 0
        while (clock() - started < maxMin * 60_000) {
            val now = if (check.isEmpty()) { ctxAt = 0; deviceContext(0) ?: "nothing reachable" }
                else act(PlannedAction(workflowDevice(arg("device"), check), check, JsonObject(emptyMap()))).let { r ->
                    if (r.ok) Readable.words(r.data?.let { JsonObject(it.filterKeys { k -> k !in UI_ONLY }) }).take(1_500) else "the check failed: ${r.error}" }
            checks++
            if (conditionHolds(condition, now)) return ActionOutcome(self.name, "time.wait_until", true, buildJsonObject {
                put("happened", kotlinx.serialization.json.JsonPrimitive(condition))
                put("after", kotlinx.serialization.json.JsonPrimitive(spoken((clock() - started) / 1000.0)))
                put("seen", kotlinx.serialization.json.JsonPrimitive(now.take(300)))
            })
            delay((every * 1000).toLong())
        }
        return ActionOutcome(self.name, "time.wait_until", false, error = "still not \"$condition\" after ${spoken(maxMin * 60)} ($checks checks)")
    }

    /** One yes / no question to the model, outside the conversation (grammar-forced). */
    private suspend fun conditionHolds(condition: String, now: String): Boolean = try {
        val r = llm.complete(Prompt("You check whether a condition is true right now from what the devices report. Answer yes or no.",
            listOf(Msg("user", "Condition: $condition\nWhat the devices report now: $now\nIs the condition true now?"))),
            "root ::= \"yes\" | \"no\"", 4, 0f)
        r.text.trim().startsWith("yes", true)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { log(LogLevel.WARN, "wait_until check: ${e.message}"); false }

    private fun spoken(sec: Double): String {
        val s = sec.roundToLongSafe()
        return when { s < 60 -> "$s s"; s % 60 == 0L -> "${s / 60} min"; else -> "${s / 60} min ${s % 60} s" }
    }
    private fun Double.roundToLongSafe() = if (isNaN()) 0L else kotlin.math.round(this).toLong()

    /**
     * After the workflows server answered: workflows.run tells the model to do the lines now (and allows the steps for
     * it); workflows.export saves the file with filesystem.create on the device the owner talks on (else a computer).
     */
    private suspend fun afterWorkflow(a: PlannedAction, r: ActionOutcome): ActionOutcome {
        if (!r.ok) return r
        val data = r.data ?: return r
        fun s(k: String) = (data[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        when (a.action) {
            "workflows.run" -> {
                val lines = (data["lines"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }.orEmpty()
                val typed = (data["steps"] as? kotlinx.serialization.json.JsonArray)?.map { it as? JsonObject ?: JsonObject(emptyMap()) }.orEmpty()
                val steps = lines.mapIndexed { i, line -> WorkflowStep(line.replace(Regex("""^\d+\.\s*"""), ""), typed.getOrNull(i) ?: JsonObject(emptyMap())) }.take(30)
                log(LogLevel.INFO, "running workflow \"${s("name")}\": ${steps.size} steps")
                pendingWorkflow = WorkflowRun(s("name"), steps)
                return r.copy(data = buildJsonObject {
                    put("workflow", kotlinx.serialization.json.JsonPrimitive(s("name")))
                    put("steps", kotlinx.serialization.json.JsonPrimitive("${steps.size}, being run one by one"))
                })
            }
            "workflows.export" -> {
                val text = s("text"); val file = s("file").ifEmpty { "workflow.json" }
                var path = (a.args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifEmpty { "~/Downloads/$file" }
                if (path.endsWith("/")) path += file
                refreshDevices(force = false)
                val here = heardOnNow.ifBlank { config.deviceId }
                val devs = _devices.value.filter { it.connected && "filesystem.create" in it.actions }
                val dev = devs.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) || it.uuid.equals(here, true) }
                    ?: devs.firstOrNull { it.kind == "computer" } ?: devs.firstOrNull()
                    ?: return ActionOutcome(r.device, a.action, false, error = "no device here can save files")
                val saved = act(PlannedAction(dev.name, "filesystem.create", buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(path)); put("text", kotlinx.serialization.json.JsonPrimitive(text))
                }))
                if (!saved.ok) return ActionOutcome(dev.name, a.action, false, error = "couldn't save the file: ${saved.error}")
                val p = (saved.data?.get("path") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: path
                return ActionOutcome(dev.name, a.action, true, buildJsonObject {
                    put("saved", kotlinx.serialization.json.JsonPrimitive("\"${s("name")}\" in $p on ${dev.name}")); put("path", kotlinx.serialization.json.JsonPrimitive(p))
                })
            }
        }
        return r
    }

    /** The device the owner is talking on in this turn (VA's deviceId; "" = this brain's own). */
    @Volatile private var heardOnNow = ""
    /** What the owner said in this turn (the terminal guard). */
    @Volatile private var heardTextNow = ""
    /** When this brain last opened a terminal app (owner's log: the 4B opened kitty and typed "workflows run wake-pc" + Enter). */
    @Volatile private var terminalOpenedAt = 0L

    /**
     * clipboard.share {from?} (owner: "upload my clipboard to all my devices"): reads the clipboard of [from] (default:
     * the device the owner is talking on) and sets it on every other online device. Text or an image.
     */
    /**
     * random.generate {kind, count, length, chars, file} (owner: passwords, UUIDs, random text, names, places, languages;
     * "do it 100 times, one per line in a file"). Made in code ([Generate]); with a file, the lines go straight into it with
     * filesystem.create on the device the owner is talking on (else a computer that can), never through the model.
     */
    private suspend fun generate(args: JsonObject): ActionOutcome {
        fun arg(k: String) = (args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val kind = arg("kind")
        // The owner's number when the model left it out (owner's log: "generate me 10 passwords" made one).
        val said = Regex("""\b(\d{1,4})\s+(?:random\s+|new\s+|strong\s+)*[a-z]+""", RegexOption.IGNORE_CASE).find(heardTextNow)?.groupValues?.get(1)?.toIntOrNull()
        val count = Regex("""\d+""").find(arg("count"))?.value?.toIntOrNull()?.takeIf { it > 1 || said == null } ?: said?.coerceIn(1, 1000) ?: 1
        val values = try { Generate.generate(kind, count, arg("length"), arg("chars")) }
            catch (e: Generate.GenerateException) { return ActionOutcome(self.name, "random.generate", false, error = e.message) }
        val what = Generate.normalize(kind)
        log(LogLevel.INFO, "random.generate: ${values.size} × $what")
        val file = arg("file")
        if (file.isEmpty()) return ActionOutcome(self.name, "random.generate", true, buildJsonObject {
            put("kind", kotlinx.serialization.json.JsonPrimitive(what))
            put("values", kotlinx.serialization.json.JsonPrimitive(values.take(20).joinToString("; ") +
                if (values.size > 20) " … (${values.size} in all: to keep them all, generate them again with a file)" else ""))
            // For the Copy pill (owner), every value, one per line; hidden from the model like "sites".
            put("copy", kotlinx.serialization.json.JsonPrimitive(values.joinToString("\n")))
        })
        refreshDevices(force = false)
        val here = heardOnNow.ifBlank { config.deviceId }
        val devs = _devices.value.filter { it.connected && "filesystem.create" in it.actions }
        val dev = devs.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) || it.uuid.equals(here, true) }
            ?: devs.firstOrNull { it.kind == "computer" } ?: devs.firstOrNull()
            ?: return ActionOutcome(self.name, "random.generate", false, error = "no device here can save files")
        val saved = act(PlannedAction(dev.name, "filesystem.create", buildJsonObject {
            put("path", kotlinx.serialization.json.JsonPrimitive(file))
            put("text", kotlinx.serialization.json.JsonPrimitive(values.joinToString("\n", postfix = "\n")))
        }))
        if (!saved.ok) return ActionOutcome(dev.name, "random.generate", false, error = "made them, but couldn't save the file: ${saved.error}")
        val path = (saved.data?.get("path") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: file
        return ActionOutcome(dev.name, "random.generate", true, buildJsonObject {
            put("kind", kotlinx.serialization.json.JsonPrimitive(what))
            put("saved", kotlinx.serialization.json.JsonPrimitive("${values.size} lines in $path on ${dev.name}"))
            put("path", kotlinx.serialization.json.JsonPrimitive(path))
            put("first", kotlinx.serialization.json.JsonPrimitive(values.take(3).joinToString("; ")))
        })
    }

    private suspend fun shareClipboard(args: JsonObject): ActionOutcome {
        val g = gateway() ?: return ActionOutcome(self.name, "clipboard.share", false, error = "no proxy configured")
        refreshDevices(force = true)
        val devs = _devices.value.filter { it.connected }
        val named = (args["from"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val here = heardOnNow.ifBlank { config.deviceId }
        val n = named.lowercase().removePrefix("my ").removePrefix("the ")
        val asKind = when (n) { "pc", "computer", "laptop", "desktop" -> "computer"; "phone", "mobile", "tablet" -> n.replace("mobile", "phone"); else -> null }
        val src = devs.firstOrNull { named.isNotEmpty() && it.name.equals(named, true) }
            ?: devs.firstOrNull { asKind != null && it.kind == asKind && "clipboard.get" in it.actions }
            ?: devs.firstOrNull { n.length >= 3 && it.name.contains(n, true) && "clipboard.get" in it.actions }
            ?: devs.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) }
            ?: devs.firstOrNull { "clipboard.get" in it.actions && it.kind == "computer" }
            ?: return ActionOutcome(self.name, "clipboard.share", false, error = "no device to read the clipboard from")
        val got = runCatching { g.control(src.uuid, "clipboard.get", JsonObject(emptyMap())) }.getOrElse { return ActionOutcome(src.name, "clipboard.share", false, error = it.message) }
        if (!got.ok) return ActionOutcome(src.name, "clipboard.share", false, error = "${src.name}: ${got.error}")
        val data = got.data ?: JsonObject(emptyMap())
        val image = data["image"] as? kotlinx.serialization.json.JsonPrimitive
        val text = (data["text"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (image == null && text.isNullOrEmpty()) return ActionOutcome(src.name, "clipboard.share", false, error = "the clipboard on ${src.name} is empty")
        val set = buildJsonObject {
            if (image != null) { put("image", image); data["mime"]?.let { put("mime", it) } } else put("text", kotlinx.serialization.json.JsonPrimitive(text!!))
        }
        val targets = devs.filter { it.uuid != src.uuid && "clipboard.set" in it.actions }
        if (targets.isEmpty()) return ActionOutcome(src.name, "clipboard.share", false, error = "no other device with a clipboard is online")
        val results = kotlinx.coroutines.coroutineScope {
            targets.map { t -> async { t to runCatching { g.control(t.uuid, "clipboard.set", set) }.getOrElse { ActionOutcome(t.name, "clipboard.set", false, error = it.message) } } }.awaitAll()
        }
        val ok = results.filter { it.second.ok }.map { it.first.name }
        val bad = results.filter { !it.second.ok }.map { "${it.first.name} (${it.second.error})" }
        log(if (bad.isEmpty()) LogLevel.INFO else LogLevel.WARN, "clipboard of ${src.name} → ${ok.joinToString()}${if (bad.isEmpty()) "" else "; failed: " + bad.joinToString()}")
        if (ok.isEmpty()) return ActionOutcome(src.name, "clipboard.share", false, error = "couldn't set it on " + bad.joinToString())
        return ActionOutcome(self.name, "clipboard.share", true, buildJsonObject {
            put("copied", kotlinx.serialization.json.JsonPrimitive((if (image != null) "an image" else "text") + " from ${src.name} to " + ok.joinToString()))
            if (bad.isNotEmpty()) put("failed", kotlinx.serialization.json.JsonPrimitive(bad.joinToString()))
        })
    }

    @Volatile private var noModelSaid: String? = null
    private val NO_MODEL = "No model selected. Pick one in Settings, Brain, Models."

    /** The pictures of the last web search (the model saves them by "pictures" / "picture:N", never by link). */
    @Volatile private var lastPictures: List<WebSearch.ImageHit> = emptyList()
    /** Every address web.read / web.search showed the model (the download.start check), newest 3000. */
    private val seenLinks = object : LinkedHashSet<String>() {}
    private fun noteLinks(o: ActionOutcome) {
        val found = Regex("""https?://[^\s"'<>;,)\\]+""").findAll(o.data?.toString().orEmpty()).map { it.value.trimEnd('.', '/') }.toList()
        synchronized(seenLinks) { seenLinks.addAll(found); while (seenLinks.size > 3000) seenLinks.remove(seenLinks.first()) }
    }

    /** filesystem.download's url = "pictures" / "images" / "picture:N" → the full-size links; null = an ordinary link. */
    private fun pictureLinks(args: JsonObject): List<String>? {
        val u = (args["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: return null
        if (u.startsWith("http")) return null
        val all = lastPictures.map { it.full.ifBlank { it.thumb } }.filter { it.startsWith("http") }
        if (Regex("^(the )?(pictures|images|photos|all)$").matches(u)) return all
        val n = Regex("^(picture|image|photo)[:# ]?(\\d+)$").find(u)?.groupValues?.get(2)?.toIntOrNull() ?: return null
        return listOfNotNull(all.getOrNull(n - 1)).ifEmpty { listOf("") }
    }

    private suspend fun savePictures(g: DeviceGateway, dev: DeviceInfo, a: PlannedAction, links: List<String>): ActionOutcome {
        if (links.isEmpty() || links.all { it.isEmpty() })
            return ActionOutcome(dev.name, a.action, false, error = if (lastPictures.isEmpty()) "no pictures from a search yet: search first" else "there are only ${lastPictures.size} pictures")
        val saved = mutableListOf<String>(); val failed = mutableListOf<String>()
        for (link in links) {
            val args = JsonObject(a.args + ("url" to kotlinx.serialization.json.JsonPrimitive(link)))
            val r = try {
                kotlinx.coroutines.withTimeoutOrNull(ACTION_LIMIT_MS) { g.control(dev.uuid, a.action, args) }
                    ?: ActionOutcome(dev.name, a.action, false, error = "didn't answer")
            } catch (e: CancellationException) { throw e } catch (e: Exception) { ActionOutcome(dev.name, a.action, false, error = e.message) }
            if (r.ok) (r.data?.get("path") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { saved += it } else failed += (r.error ?: "failed")
        }
        log(if (failed.isEmpty()) LogLevel.INFO else LogLevel.WARN, "${dev.name}: saved ${saved.size} of ${links.size} pictures" + if (failed.isEmpty()) "" else " (${failed.first()})")
        if (saved.isEmpty()) return ActionOutcome(dev.name, a.action, false, error = failed.firstOrNull() ?: "failed")
        return ActionOutcome(dev.name, a.action, true, buildJsonObject {
            put("saved", kotlinx.serialization.json.JsonPrimitive("${saved.size} pictures in ${saved.first().substringBeforeLast('/')}"))
            if (failed.isNotEmpty()) put("failed", kotlinx.serialization.json.JsonPrimitive("${failed.size} (${failed.first()})"))
        })
    }

    @Volatile private var lastSpokeAt = 0L
    /** When voice activation heard the wake word (epoch ms), to tell the model an utterance contains it. */
    private val wakes = ArrayDeque<Long>()

    /** Jav said one of its names in something said while [from]..[to] was heard (its own voice could wake it). */
    /** Sessions opened by a wake word (session → the word), and the ones where Jav was already talked to. */
    private val voiceWoken = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val addressedIn: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** False = dropped: the first words after a voice wake don't sound like Jav's name or the wake word. */
    private suspend fun nameCheck(u: Utterance): Boolean {
        val sid = u.sessionId ?: return true
        if (u.source != "transcript" && u.source != "live") return true
        val word = voiceWoken[sid] ?: return true
        if (sid in addressedIn) return true
        if (nameLike(u.text, word)) return true
        val heard = if (u.source == "live") withTimeoutOrNull(15_000) { u.final.await() } ?: u.text else u.text
        if (heard != u.text && nameLike(heard, word)) return true
        log(LogLevel.INFO, "ignored: no name in the words after the wake word \"$word\": \"${heard.take(120)}\"")
        return false
    }

    internal fun nameLike(text: String, wakeWord: String = ""): Boolean {
        val t = text.lowercase()
        if (NAME_LIKE.containsMatchIn(t)) return true
        val own = config.name.trim().lowercase()
        if (own.length >= 2 && Regex("""\b${Regex.escape(own)}\b""").containsMatchIn(t)) return true
        // The wake word as written ("youdevice" said as "you device"): its letters run together somewhere.
        val w = wakeWord.lowercase().filter { it.isLetter() }
        return w.length >= 4 && w in t.filter { it.isLetter() }
    }

    private fun namedItself(from: Long?, to: Long?): Boolean {
        if (from == null || to == null) return true
        return synchronized(saidRecently) { saidRecently.any { (at, said) -> at in (from - 30_000)..to && OWN_NAME.containsMatchIn(said) } }
    }

    /** The wake event comes when the word ends; allow for the word itself and timing slack. */
    private fun heardWake(from: Long?, to: Long?): Boolean {
        if (from == null || to == null) return false
        return synchronized(wakes) { wakes.any { it in (from - 500)..(to + 1_500) } }
    }

    private suspend fun say(sessionId: String?, text0: String, kind: String = "answer") {
        if (kind == "answer") currentU?.committed = true
        if (currentU?.muted == true) { log(LogLevel.INFO, "not said (the overlay was closed): \"${text0.take(80)}\""); return }
        // Never two requests at once out loud (owner: it said the old answer while doing the new one): a new request's
        // first words stop what's left of an older one's.
        val turn = currentU
        if (talkingNow() && turn != null && sayingTurn != null && sayingTurn !== turn) {
            sayingUntil = 0
            log(LogLevel.INFO, "stopped speaking (a newer request)")
            output.emit(OutputDirective(0, sessionId, type = "stop", interrupt = true, createdAt = clock()))   // before the new words
        }
        if (turn != null) sayingTurn = turn
        val text = spokenList(ownerNotMe(text0))
        lastSpokeAt = clock()
        // Until the output reports the end (onSpoke): roughly how long this takes to say, ~2.6 words a second.
        nowSaying = if (talkingNow()) "$nowSaying $text" else text
        synchronized(saidRecently) { saidRecently.addLast(clock() to text); while (saidRecently.size > 30) saidRecently.removeFirst() }
        sayingUntil = maxOf(sayingUntil, clock()) + 1_500 + text.split(' ').size * 400L
        val d = OutputDirective(nextOutputId++, sessionId, "say", kind, text.trim(), interrupt = false, createdAt = clock())
        _outputs.update { (listOf(d) + it).take(100) }
        log(LogLevel.INFO, (if (kind == "update") "UPDATE" else "SAY") + " \"${d.text}\"")
        output.emit(d)
    }

    // ------------------------------------------------------------------ helpers

    suspend fun refreshDevices(force: Boolean) {
        if (!force && clock() - devicesAt < 30_000) return
        devicesAt = clock()
        val g = gateway() ?: run { _devices.value = emptyList(); return }
        try {
            val list = g.devices().filter { it.uuid != selfUuid() }   // this Jav itself is a device of the proxy too
            if (list.map { it.name to it.actions } != _devices.value.map { it.name to it.actions })
                log(LogLevel.INFO, "devices: " + list.joinToString { "${it.name}${if (it.connected) "" else " (offline)"} ${it.actions.size} actions" })
            _devices.value = list
        } catch (e: Exception) {
            log(LogLevel.WARN, "proxy: ${e.message}")
        }
    }

    /**
     * The proxy device the owner is talking on: voice activation's deviceId ("samsung SM-S911B", "codrut-desktop")
     * matched against the devices' names, hardware names and uuids. "" = this brain's own device.
     */
    private fun talkingOn(deviceId: String): String? {
        val id = deviceId.ifBlank { config.deviceId }.trim()
        if (id.isEmpty()) return null
        val d = _devices.value.firstOrNull { it.name.equals(id, true) || it.model.equals(id, true) || it.uuid.equals(id, true) }
            ?: return null
        return "${d.name} (${d.kind})"
    }

    private var ctxText: String? = null
    private var ctxAt = 0L

    /**
     * One line about the devices for the prompt: which are online and what each one is playing (media.info).
     * Asked in parallel with a short timeout; cached for [maxAgeMs].
     */
    private suspend fun deviceContext(maxAgeMs: Long): String? {
        if (clock() - ctxAt < maxAgeMs) return ctxText
        val g = gateway() ?: return null
        refreshDevices(force = false)
        val online = _devices.value.filter { it.connected && it.kind != "memory" && it.kind != "long-term knowledge" && it.kind != "the owner's workflows" && it.kind != "Jav" && it.kind != "self" }
        val text = if (online.isEmpty()) "none reachable." else coroutineScope {
            online.map { d ->
                async {
                    val r = if ("media.info" in d.actions) withTimeoutOrNull(1_500) {
                        runCatching { g.control(d.uuid, "media.info", JsonObject(emptyMap()), 3_000) }.getOrNull()
                    } else null
                    "${d.name} (${d.kind}): " + describeMedia(r)
                }
            }.awaitAll().joinToString("; ") + "."
        }
        ctxText = text; ctxAt = clock()
        return text
    }

    private fun describeMedia(r: ActionOutcome?): String {
        if (r == null || !r.ok) return "online"
        val players = (r.data?.get("players") as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        if (players.isEmpty()) return "nothing playing"
        fun str(o: JsonObject, k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
        val p = players.firstOrNull { str(it, "state") == "playing" } ?: players.first()
        val what = listOfNotNull(str(p, "title")?.let { "\"$it\"" }, str(p, "artist")?.let { "by $it" }).joinToString(" ").ifEmpty { "something" }
        val state = if (str(p, "state") == "playing") "playing" else "paused"
        return "$state $what" + (str(p, "app")?.let { " in $it" } ?: "")
    }

    private fun addHistory(vararg m: Msg) = memory.add(*m)

    /**
     * Small models mix up who is who when they read a fact about the owner aloud: asked "what's my name?" the 2B said
     * "My name is Codrut". "My name is X" / "I'm called X" with X not Jav's own name becomes "Your name is X".
     */
    internal fun ownerNotMe(say: String): String {
        val m = MY_NAME.find(say) ?: return say
        val name = m.groupValues[2].trim()
        if (name.equals(config.name.ifBlank { "Jav" }, true) || name.lowercase() in setOf("jav", "javy", "jarvis", "janette", "jane", "janet", "jeanette", "you device", "youdevy", "you devvy", "jamey", "jamy", "jamie", "jay")) return say
        log(LogLevel.WARN, "said the owner's name as its own (\"${m.value}\"): fixed")
        return say.replaceRange(m.range, "Your name is $name")
    }

    /** The actions the last answered turn ran: a small model copies them into the next answer (owner's bug: "thank
     *  you" after "call Alex" called Alex again). */
    private class Done(val action: PlannedAction, val heard: String, val at: Long)
    /** Actions run in the last minutes, with the words that asked for them. */
    @Volatile private var recentActions: List<Done> = emptyList()

    /**
     * Drops actions that repeat one from the last 10 minutes when the new words ask for nothing to be done (thanks,
     * chat, a question), unless the new words ask for it: "again / one more time / redo", a
     * word from the action or its arguments ("call Alex" names Alex, "quit Javy" says quit), or a word of the last
     * request (saying "next song" twice). Only the first step of a turn (later steps repeat on purpose: retries).
     */
    internal fun dropRepeats(d: Decision, heard: String): Decision {
        val recent = recentActions.filter { clock() - it.at < 600_000 }
        if (recent.isEmpty() || d.actions.isEmpty()) return d
        // A new request in its own words ("shut down" after "quit Javy") is fine: the copies come on thanks, chat, questions.
        if (AGAIN.containsMatchIn(heard) || COMMAND.containsMatchIn(heard)) return d
        fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in STOP && it !in NAMES }.toSet()
        val words = words(heard)
        val kept = d.actions.filter { a ->
            val prior = recent.lastOrNull { it.action.device.equals(a.device, true) && it.action.action == a.action && it.action.args == a.args }
                ?: return@filter true
            val before = words(prior.heard)
            val argWords = a.args.values.joinToString(" ") { (it as? kotlinx.serialization.json.JsonPrimitive)?.content ?: it.toString() }
                .lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in STOP }
            (argWords.any { it in words } || words(a.action.replace('.', ' ')).any { it in words } || before.any { it in words }).also { ok -> if (!ok) log(LogLevel.WARN, "dropped ${a.action}(${a.args}): repeats an earlier turn, not asked again") }
        }
        if (kept.size == d.actions.size) return d
        val claimed = kept.isEmpty() && CLAIM.containsMatchIn(d.say)
        return d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
            say = if (claimed) "" else d.say)
    }

    /**
     * Small models sometimes say "Calling 0712…" with no action at all. Catch claims of doing something that
     * aren't backed by an action, and say the truth instead. Also: nothing to wait for without actions.
     */
    private val RECAP_ASK = Regex("""\b(notifications?|recap|what did i miss|what have i missed|what i missed|catch me up|anything new for me|give me (a |the )?(quick |short )?(summary|rundown)(?! of (this|that|the (page|article|video|file|text)))|summary of (my )?(day|notifications|messages|emails))\b""", RegexOption.IGNORE_CASE)

    /** "Check my notifications" / "give me a recap" with no notifications.check planned: it's checked (the bucket is where they are). */
    private fun recapAsked(d: Decision, heard: String): Decision {
        if (network() == null || !RECAP_ASK.containsMatchIn(heard) || d.actions.any { it.action == "notifications.check" }) return d
        if (d.actions.any { it.action !in setOf("email.viewemails", "message.viewchats", "android-message.list") } && d.actions.isNotEmpty()) return d
        log(LogLevel.INFO, "recap asked: notifications.check")
        return d.copy(actions = listOf(PlannedAction(self.name, "notifications.check")), then = "continue", possible = true,
            say = d.say.takeIf { it.isNotBlank() && !CLAIM.containsMatchIn(it) } ?: "Checking your notifications.")
    }

    /**
     * "I got a 2FA code, give it to me" (owner): the phone's recent SMS (android-message.list, last 30 min), whose results
     * name the code (`code`), when the model didn't plan a messages read itself.
     */
    private val CODE_ASK = Regex("""\b(2fa|two[ -]factor|otp|one[ -]time (pass)?code|verification code|login code|sign[ -]?in code|security code|confirmation code|auth(entication)? code|(the|that|a|my) code (i|that) (just )?(got|received|was sent)|(got|received) (a|the) code)\b""", RegexOption.IGNORE_CASE)
    private fun codeAsked(d: Decision, heard: String): Decision {
        if (!CODE_ASK.containsMatchIn(heard) || d.actions.any { it.action == "android-message.list" || it.action == "email.viewemails" || it.action == "email.read" }) return d
        if (d.actions.any { it.action.endsWith(".send") || it.action == "android-call.dial" }) return d
        // "…in my emails / chats": that list (mailOrChat plans it), not the texts.
        if (MAIL_WORD.containsMatchIn(heard) || CHAT_WORD.containsMatchIn(heard)) return d
        val phone = _devices.value.filter { it.connected && "android-message.list" in it.actions }
            .sortedByDescending { it.name.equals(workflowDevice("", "android-message.list"), true) }.firstOrNull() ?: return d
        log(LogLevel.INFO, "code asked: android-message.list on ${phone.name}")
        return d.copy(actions = listOf(PlannedAction(phone.name, "android-message.list", buildJsonObject {
            put("minutes", kotlinx.serialization.json.JsonPrimitive(30)); put("limit", kotlinx.serialization.json.JsonPrimitive(5)) })),
            then = "continue", possible = true, say = d.say.takeIf { it.isNotBlank() && !CLAIM.containsMatchIn(it) && !Regex("(?i)can't|cannot|unable|don't have").containsMatchIn(it) } ?: "Checking your messages.")
    }

    /**
     * "Check my latest emails (for a login code)" (owner: "it literally performs a search for 'login code' … latest emails does not
     * mean search all of them"): the newest few, no word search, unless the owner asked for one ("search / about / containing / from …").
     * A code expression ("login code", "2FA code") is never searched for: no email says that; the subjects tell which one has it.
     */
    private val LATEST = Regex("""\b(latest|newest|recent|last|new)( (few|couple( of)?|\d+|two|three|five|ten))?( (e-?mails?|mails?|messages|texts|sms|chats|inbox|notifications))\b|\b(my|the) inbox\b""", RegexOption.IGNORE_CASE)
    private val SEARCH_WORDS = Regex("""\b(search|look(ing)? for (an? |the )?(e-?mail|mail|message)s? (about|with|from|containing)|about|containing|mentioning|with the words?|subject|titled|called)\b""", RegexOption.IGNORE_CASE)
    /** Lists of messages (owner: "generally true when asking for codes, sms, message, anything really"). */
    private val LIST_READS = setOf("email.viewemails", "message.viewchats", "android-message.list")
    private fun latestAsked(d: Decision, heard: String): Decision {
        val code = CODE_ASK.containsMatchIn(heard)
        val latest = LATEST.containsMatchIn(heard)
        if (!code && !latest) return d
        var changed = false
        val acts = d.actions.map { a ->
            if (a.action !in LIST_READS) return@map a
            val search = (a.args["search"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val drop = search.isNotEmpty() && (CODE_ASK.containsMatchIn(search) || Regex("(?i)^(codes?|2fa|otp|pin|verification|login|sign ?in)$").matches(search) ||
                (latest && !SEARCH_WORDS.containsMatchIn(heard)))
            if (!drop && (a.args["limit"] != null || !latest)) return@map a
            changed = true
            PlannedAction(a.device, a.action, JsonObject(a.args.filterKeys { !(drop && it == "search") } +
                (if (a.args["limit"] == null) mapOf("limit" to JsonPrimitive(if (code) 10 else 5)) else emptyMap())))
        }
        if (!changed) return d
        log(LogLevel.INFO, "latest asked: no word search (${d.actions.mapNotNull { (it.args["search"] as? JsonPrimitive)?.content }})")
        return d.copy(actions = acts)
    }

    /** Subjects / senders that carry a one-time code. */
    private val CODE_SUBJECT = Regex("""\b(codes?|verif\w*|sign[ -]?in|log[ -]?in|logon|2fa|two[ -]factor|one[ -]time|otp|passcode|security|confirm\w*|authenticat\w*|pin|access|magic link|password reset)\b""", RegexOption.IGNORE_CASE)
    /** After the newest emails were listed for a code (owner: "decide based on title which has a login code"): the newest one whose subject or sender says so is read. */
    private fun codeMailRead(d: Decision, heard: String, outcomes: List<ActionOutcome>): Decision {
        if (!CODE_ASK.containsMatchIn(heard) || outcomes.any { it.action == "email.read" } || d.actions.any { it.action == "email.read" }) return d
        if (d.actions.any { it.action !in setOf("email.viewemails") }) return d
        val list = outcomes.lastOrNull { it.ok && it.action == "email.viewemails" } ?: return d
        val mails = (list.data?.get("emails") as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        fun f(m: JsonObject, k: String) = (m[k] as? JsonPrimitive)?.content.orEmpty()
        val pick = mails.firstOrNull { CODE_SUBJECT.containsMatchIn(f(it, "subject")) } ?: mails.firstOrNull { CODE_SUBJECT.containsMatchIn(f(it, "from")) } ?: return d
        val id = f(pick, "id").ifBlank { return d }
        log(LogLevel.INFO, "code asked: reading \"${f(pick, "subject")}\"")
        return d.copy(actions = listOf(PlannedAction(list.device, "email.read", buildJsonObject {
            put("email", JsonPrimitive(id)); f(pick, "account").takeIf { it.isNotBlank() }?.let { put("account", JsonPrimitive(it)) } })),
            then = "continue", possible = true, say = "")
    }

    /**
     * Voice notes by the owner's words (owner: "it starts the record then immediately stops it"; "on my phone" was answered
     * "Recording started" after an SMS read): "start recording / record a voice note" is voice.record on the device named
     * (phone / computer) or the one talked on, and the turn ends there; voice.stop / discard only on stop / discard words.
     */
    private val REC_START = Regex("""\b((start|begin)( a)?( new)? (voice )?(recording|voice ?note|memo)|record (me )?(a |an )?(voice ?note|memo|audio|note|this)|(take|make) (a )?voice ?(note|memo))\b""", RegexOption.IGNORE_CASE)
    private val REC_STOP = Regex("""\b((stop|end|finish|pause)( the)?( voice)? (recording|note|memo)|(stop|end) it|(done|finished) recording|that's (it|all)|save (it|the (recording|note)))\b""", RegexOption.IGNORE_CASE)
    private val REC_DISCARD = Regex("""\b(discard|delete|throw (it )?away|scrap|bin|trash|cancel|remove)\b""", RegexOption.IGNORE_CASE)
    /** The turn that started the last recording (so a later step of it doesn't start or stop another). */
    @Volatile private var recordTurn = -1L
    private fun recordedThisTurn() = currentU?.turnId?.let { it == recordTurn } == true
    private fun voiceAsked(d: Decision, heard: String): Decision {
        var out = d
        // Never stop or discard a note on words that don't say so (the model added a stop step after starting one).
        val dropped = out.actions.filter { (it.action == "voice.stop" && !REC_STOP.containsMatchIn(heard) && !REC_DISCARD.containsMatchIn(heard)) ||
            (it.action == "voice.discard" && !REC_DISCARD.containsMatchIn(heard)) }
        if (dropped.isNotEmpty()) {
            log(LogLevel.WARN, "voice: dropped ${dropped.map { it.action }} for \"$heard\"")
            out = out.copy(actions = out.actions - dropped.toSet())
            if (out.actions.isEmpty() && recordedThisTurn()) out = out.copy(say = "Recording. Say stop recording when you're done.", then = "listen")
        }
        if (!REC_START.containsMatchIn(heard) || REC_STOP.containsMatchIn(heard)) return out
        if (out.actions.any { it.action == "voice.record" }) return out.copy(then = "listen")
        if (recordedThisTurn()) return out
        val word = DEVICE_WORD.find(heard)?.value?.lowercase()
        val want = when (word) { null -> null; "phone", "mobile", "tablet" -> "phone"; else -> "computer" }
        val withVoice = _devices.value.filter { it.connected && "voice.record" in it.actions }
        val dev = if (want != null) withVoice.firstOrNull { it.kind == want }
            else withVoice.firstOrNull { it.name.equals(workflowDevice("", "voice.record"), true) } ?: withVoice.singleOrNull()
        if (dev == null) {
            val where = if (want == "phone") "your phone" else if (want != null) "the computer" else "this device"
            log(LogLevel.WARN, "voice: no device with voice.record for \"$heard\"")
            return out.copy(actions = emptyList(), then = "listen", possible = false,
                say = "I can't record voice notes on $where right now: Javy's voice notes aren't available there.")
        }
        log(LogLevel.INFO, "voice: record on ${dev.name}")
        return out.copy(actions = listOf(PlannedAction(dev.name, "voice.record", buildJsonObject { put("folder", kotlinx.serialization.json.JsonPrimitive("")) })),
            then = "listen", possible = true, say = "Recording" + (if (want != null) " on ${if (want == "phone") "your phone" else "the computer"}" else "") + ".")
    }

    private fun mailOrChat(d: Decision, heard: String): Decision {
        val mail = MAIL_WORD.containsMatchIn(heard)
        // "Send a message / chat to …" is a chat message, never an email (owner); only mail words make it an email.
        if (!mail && SEND_CHAT.containsMatchIn(heard) && d.actions.any { it.action == "email.send" }) {
            val dv = _devices.value.firstOrNull { it.connected && "message.send" in it.actions }
            if (dv != null) {
                fun str(a: PlannedAction, k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val swapped = d.actions.map { a -> if (a.action != "email.send") a else PlannedAction(dv.name, "message.send", buildJsonObject {
                    put("chat", kotlinx.serialization.json.JsonPrimitive(str(a, "to"))); put("text", kotlinx.serialization.json.JsonPrimitive(str(a, "text")))
                }).also { log(LogLevel.WARN, "email.send for \"$heard\" → message.send") } }
                return d.copy(actions = swapped)
            }
        }
        if (mail && d.actions.any { it.action == "message.send" }) {
            val dv = _devices.value.firstOrNull { it.connected && "email.send" in it.actions }
            if (dv != null) {
                fun str(a: PlannedAction, k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                return d.copy(actions = d.actions.map { a -> if (a.action != "message.send") a else PlannedAction(dv.name, "email.send", buildJsonObject {
                    put("to", kotlinx.serialization.json.JsonPrimitive(str(a, "chat"))); put("text", kotlinx.serialization.json.JsonPrimitive(str(a, "text")))
                }).also { log(LogLevel.WARN, "message.send for \"$heard\" → email.send") } })
            }
        }
        val chat = CHAT_WORD.containsMatchIn(heard) || SEND_CHAT.containsMatchIn(heard)
        if (mail == chat) return d   // both or neither: the model's call
        val want = if (mail) "email." else "message."
        fun dev(action: String) = _devices.value.firstOrNull { it.connected && action in it.actions }
        fun str(a: PlannedAction, k: String) = (a.args[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        fun build(action: String, vararg kv: Pair<String, String>): PlannedAction? = dev(action)?.let { dv ->
            PlannedAction(dv.name, action, buildJsonObject { kv.forEach { (k, v) -> if (v.isNotEmpty()) put(k, kotlinx.serialization.json.JsonPrimitive(v)) } })
        }
        val swapped = d.actions.map { a ->
            val other = if (mail) when (a.action) {
                "message.viewchats" -> build("email.viewemails", "search" to str(a, "search"), "account" to str(a, "account"), "unread" to str(a, "unread"))
                "message.readchat" -> build("email.read", "email" to str(a, "chat"), "account" to str(a, "account"))
                "message.markallasread" -> build("email.markallasread", "account" to str(a, "account"))
                "message.viewaccounts" -> build("email.viewaccounts")
                else -> null
            } else when (a.action) {
                "email.viewemails" -> build("message.viewchats", "search" to str(a, "search"), "account" to str(a, "account"), "unread" to str(a, "unread"))
                "email.read" -> build("message.readchat", "chat" to str(a, "email"), "account" to str(a, "account"))
                "email.markallasread" -> build("message.markallasread", "account" to str(a, "account"))
                "email.viewaccounts" -> build("message.viewaccounts")
                else -> null
            }
            other?.also { log(LogLevel.WARN, "${a.action} for \"$heard\" → ${it.action}") } ?: a
        }
        var out = if (swapped != d.actions) d.copy(actions = swapped) else d
        // "Check my chats" / "any new emails?" with no action of that kind (nothing, or the phone's SMS list): the list.
        // Only on asking words ("check my chats", "any new emails"): "can we chat a bit?" stays a chat with Jav.
        if ((if (mail) MAIL_ASK else CHAT_ASK).containsMatchIn(heard) &&
            out.actions.none { it.action.startsWith(want) } && out.actions.none { it.action in MUTATING_GUESS }) {
            val list = if (mail) build("email.viewemails", "unread" to if (UNREAD_WORD.containsMatchIn(heard)) "true" else "")
                else build("message.viewchats", "unread" to if (UNREAD_WORD.containsMatchIn(heard)) "true" else "")
            if (list != null && (out.actions.isEmpty() || out.actions.all { it.action == "android-message.list" || it.action.startsWith(if (mail) "message." else "email.") })) {
                log(LogLevel.WARN, "\"$heard\": ${out.actions.joinToString { it.action }.ifEmpty { "no action" }} → ${list.action}")
                out = out.copy(actions = listOf(list), then = "continue", possible = true, say = if (mail) "Checking your email." else "Checking your chats.")
            }
        }
        return out
    }

    private fun guard(d0: Decision, afterResults: Boolean = false, heard: String? = null, heardOn: String = "", ownerStep: Boolean = false): Decision {
        var d = withRealText(d0)
        // "Be quiet for 10 minutes" is app.quiet, not app.mute (owner: the countdown never showed; a small model muted
        // instead): a time said with a mute becomes the quiet timer.
        if (heard != null && d.actions.any { it.action == "app.mute" }) quietMinutes(heard)?.let { min ->
            log(LogLevel.INFO, "app.mute with a time (\"$heard\") → app.quiet $min min")
            d = d.copy(actions = d.actions.map {
                if (it.action == "app.mute") it.copy(action = "app.quiet", args = buildJsonObject { put("minutes", kotlinx.serialization.json.JsonPrimitive(min)) }) else it
            })
        }
        // Muting / quieting Jav needs words about Jav or listening (owner: "pause" means the music; "Javy, pause" made
        // the 4B mute Jav). "pause" / "stop" / "resume" alone become media.key on the device they're talking on.
        if (heard != null && d.actions.any { it.action == "app.mute" || it.action == "app.quiet" } && !MUTE_SELF.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked app.mute/app.quiet: \"$heard\" isn't about Jav or listening")
            val kept = d.actions.filter { it.action != "app.mute" && it.action != "app.quiet" }
            val key = MEDIA_WORD.find(heard)?.groupValues?.get(1)?.lowercase()?.let { if (it == "resume" || it == "unpause") "play" else if (it == "stop") "pause" else it }
            val dev = _devices.value.firstOrNull { it.connected && "media" in it.capabilities && (it.name.equals(heardOn.ifBlank { config.deviceId }, true) ||
                it.model.equals(heardOn.ifBlank { config.deviceId }, true)) }
            d = if (key != null && dev != null && kept.isEmpty())
                d.copy(actions = listOf(PlannedAction(dev.name, "media.key", buildJsonObject { put("key", kotlinx.serialization.json.JsonPrimitive(key)) })),
                    then = "listen", possible = true, say = if (key == "pause") "Paused." else "Playing.")
            else d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "Okay." else d.say)
        }
        // "Look up X" is a web search, not a browser tab on a search site (the phone's 2B opened Google), unless the
        // owner asked for the browser.
        if (heard != null && webOn && SEARCH_ASK.containsMatchIn(heard) && !BROWSER_WORD.containsMatchIn(heard)) {
            val swapped = d.actions.map { a ->
                val q = if (a.action == "browser.open") searchLinkQuery((a.args["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()) else null
                if (q == null) a else PlannedAction(self.name, "web.search", buildJsonObject { put("query", kotlinx.serialization.json.JsonPrimitive(q)) })
                    .also { log(LogLevel.WARN, "browser.open on a search site → web.search \"$q\"") }
            }
            if (swapped != d.actions) d = d.copy(actions = swapped)
        }
        // Reading a page is Jav's own web.read (its headless browser), not a tab in the owner's browser (owner: "it keeps
        // using browser.open instead of its own headless browser": "find the Fabric loader jar and download it" opened
        // the page, then said "Reading the page…" and stopped). The browser only when the owner asks to see it.
        if (heard != null && webOn && !BROWSER_WORD.containsMatchIn(heard) && d.actions.any { it.action == "browser.open" }) {
            val swapped = d.actions.map { a ->
                val url = (a.args["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (a.action != "browser.open" || !url.startsWith("http")) a
                else PlannedAction(self.name, "web.read", buildJsonObject { put("url", kotlinx.serialization.json.JsonPrimitive(url)) })
                    .also { log(LogLevel.WARN, "browser.open $url without asking for the browser → web.read") }
            }
            if (swapped != d.actions) d = d.copy(actions = swapped, then = "continue")
        }
        // Open a file / folder (owner: "refuses to open a file or a folder, instead opening gwenview by itself … and other
        // random apps"): the 4B launched gImageReader, Kitty, tried browser.open file://… → launch.open on the path itself.
        if (heard != null && OPEN_FILE.containsMatchIn(heard) && !OPEN_WITH.containsMatchIn(heard)) {
            val folder = KNOWN_FOLDER.find(heard)?.groupValues?.get(1)?.let { "~/" + it.replaceFirstChar(Char::uppercase) }
            val fixed = d.actions.map { a ->
                val url = jstr(a.args["url"]).orEmpty()
                val path = when {
                    a.action == "browser.open" && url.startsWith("file://") -> url.removePrefix("file://").replace("%20", " ")
                    a.action == "launch.app" || a.action == "media.key" || a.action.startsWith("input.") -> {
                        val recent = lastPath.takeIf { clock() - lastPathAt < (if (OPEN_NOUN.containsMatchIn(heard)) 15 else 3) * 60_000 }
                            // A play key becomes a file only when that file is audio, video or a picture ("play the video" on a site stays).
                            ?.takeIf { a.action != "media.key" || MEDIA_FILE.containsMatchIn(it) }
                        if (a.action == "media.key" && recent == null) return@map a
                        // "open the file / picture" = the one just found; "open my downloads (folder)" = that folder.
                        if (recent != null && Regex("(?i)\\b(file|picture|photo|image|pdf|document|recording|note|memo|transcript|it|that|this)\\b").containsMatchIn(heard)) recent else folder ?: recent
                    }
                    else -> null
                } ?: return@map a
                val dev = _devices.value.firstOrNull { it.name.equals(a.device, true) && "launch.open" in it.actions }
                    ?: _devices.value.firstOrNull { it.connected && "launch.open" in it.actions && it.name.equals(workflowDevice("", "launch.open"), true) } ?: return@map a
                log(LogLevel.WARN, "${a.action}(${a.args}) for \"$heard\" → launch.open $path")
                PlannedAction(dev.name, "launch.open", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(path)) })
            }
            // Never typing into a terminal or pressing play for a file (owner: it typed "pavucontrol &"); what's left of it is dropped.
            val kept = fixed.filter { !(it.action.startsWith("input.") || (it.action == "media.key" && OPEN_NOUN.containsMatchIn(heard))) }
            if (kept != d.actions) d = d.copy(actions = kept.distinct())
        }
        // "Play the voice note" (owner: "just open it as a normal file, in the default app"): launch.open on the last note
        // recorded on its device, whatever the model planned for it (media keys, an app, a file search).
        if (heard != null && PLAY_NOTE.containsMatchIn(heard) && d.actions.none { it.action == "launch.open" }) {
            val job = _jobs.value.firstOrNull { it.kind == "recording" && it.state == "done" && it.path != null }
            val note = job?.let { it.device to it.path!! } ?: lastVoiceNote
            val dev = note?.let { n -> _devices.value.firstOrNull { it.name == n.first && "launch.open" in it.actions } }
            if (note != null && dev != null) {
                log(LogLevel.WARN, "play the voice note: launch.open ${note.second}")
                d = d.copy(actions = listOf(PlannedAction(dev.name, "launch.open", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(note.second)) })),
                    possible = true, say = d.say.takeIf { it.isNotBlank() && !Regex("(?i)can't|cannot|unable").containsMatchIn(it) } ?: "Playing it.")
            } else if (note == null && !afterResults) {
                // None known yet (Javy restarted): ask the device talked on (else one with voice notes) for its newest note first.
                val here = heardOn.ifBlank { config.deviceId }
                val withVoice = _devices.value.filter { it.connected && "voice.status" in it.actions && "launch.open" in it.actions }
                val v = withVoice.firstOrNull { it.name.equals(here, true) || it.model.equals(here, true) } ?: withVoice.firstOrNull()
                if (v != null) {
                    log(LogLevel.WARN, "play the voice note: voice.status on ${v.name} first")
                    d = d.copy(actions = listOf(PlannedAction(v.name, "voice.status")), then = "continue", possible = true, say = "")
                }
            }
        }
        // "Analyse / describe this picture" (owner: it kept saying it can't): picture.look on the file just found or saved,
        // else the search's first picture, when nothing that looks was planned.
        if (heard != null && llm.canSee && LOOK_ASK.containsMatchIn(heard) && d.actions.none { it.action == "picture.look" || it.action == "screen.look" } &&
            !Regex("(?i)\\bscreen\\b").containsMatchIn(heard)) {
            val file = lastPath?.takeIf { clock() - lastPathAt < 15 * 60_000 && Regex("(?i)\\.(jpe?g|png|gif|bmp|webp)$").containsMatchIn(it) }
            val target = file ?: if (lastPictures.isNotEmpty()) "picture:1" else null
            if (target != null) {
                log(LogLevel.WARN, "asked to look at a picture: picture.look $target")
                d = d.copy(actions = d.actions.filter { it.action !in setOf("launch.app", "launch.open", "browser.open") } +
                    PlannedAction(self.name, "picture.look", buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(target)); put("question", kotlinx.serialization.json.JsonPrimitive(heard)) }),
                    then = "continue", possible = true, say = d.say.takeIf { it.isNotBlank() && !Regex("(?i)can't|cannot|unable").containsMatchIn(it) } ?: "Looking at it.")
            }
        }
        // Made-up file addresses (owner: "it embarrassingly failed … downloading a minecraft server jar": the 4B guessed
        // purpurmc.org paths, 404 twice): a download.start address must come from a page or search it read, or the owner.
        run {
            val said = (heard.orEmpty() + " " + lastRequest).lowercase()
            val fixed = d.actions.map { a ->
                val url = (a.args["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (a.action == "download.start" && url.startsWith("http") && url.trimEnd('/') !in seenLinks && url.lowercase().trimEnd('/') !in said &&
                    lastPictures.none { it.full == url || it.thumb == url })
                    a.copy(args = JsonObject(a.args + (UNSEEN to kotlinx.serialization.json.JsonPrimitive(true)))).also { log(LogLevel.WARN, "download.start $url: not on any page read") }
                else a
            }
            if (fixed != d.actions) d = d.copy(actions = fixed)
        }
        // "Save those pictures": the last search's pictures, not whatever link the model copied (it saved Google's page).
        // With no search yet, savePictures says so (the 2B made up an unsplash link).
        if (heard != null && PICTURE_WORD.containsMatchIn(heard)) {
            val fixed = d.actions.map { a ->
                val url = (a.args["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                if ((a.action == "filesystem.download" || a.action == "download.start") && url.startsWith("http") && lastPictures.none { it.full == url || it.thumb == url })
                    a.copy(args = JsonObject(a.args + ("url" to kotlinx.serialization.json.JsonPrimitive("pictures")))).also { log(LogLevel.WARN, "download of $url → the search's pictures") }
                else a
            }
            if (fixed != d.actions) d = d.copy(actions = fixed)
        }
        // A made-up placeholder address (owner's log: asked to import a workflow, the 2B "read" https://example.com/wake-pc.json).
        if (heard != null && !heard.contains("example", true) && d.actions.any { it.isPlaceholderWeb() }) {
            log(LogLevel.WARN, "blocked a placeholder address: " + d.actions.filter { it.isPlaceholderWeb() }.joinToString { "${it.action} ${it.args}" })
            d = d.copy(actions = d.actions.filterNot { it.isPlaceholderWeb() })
        }
        // Renaming a workflow needs the owner's words for it (owner's log: asked to add a step, the 4B renamed the workflow
        // to "Wake PC temp" to get around a name clash).
        if (heard != null && d.actions.any { it.action == "workflows.rename" } && !RENAME_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked workflows.rename: no rename words in \"$heard\"")
            d = d.copy(actions = d.actions.filter { it.action != "workflows.rename" })
        }
        // Deleting a workflow needs the owner's delete words (owner: the AI may delete workflows, when asked).
        if (heard != null && d.actions.any { it.action == "workflows.delete" } && !DELETE_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked workflows.delete: no delete words in \"$heard\"")
            d = d.copy(actions = d.actions.filter { it.action != "workflows.delete" }, say = "I didn't delete anything. Tell me which workflow to delete.")
        }
        // Deleting long-term knowledge needs the owner's explicit words: "forget/remove/delete" and something from
        // that fact. "Clear your memory of this chat" made a 2B delete "The owner's cat is called Star."
        if (heard != null && d.actions.any { it.action == "knowledge.forget" }) {
            val words = heard.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.toSet()
            val asked = FORGET.containsMatchIn(heard)
            val kept = d.actions.filter { a ->
                if (a.action != "knowledge.forget") return@filter true
                val fact = (a.args["fact"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty().lowercase()
                val overlap = fact.split(Regex("[^\\p{L}\\p{N}]+")).any { it.length >= 3 && it !in STOP && it in words }
                (asked && overlap).also { ok -> if (!ok) log(LogLevel.WARN, "blocked knowledge.forget(\"$fact\"): not explicitly asked") }
            }
            if (kept.size != d.actions.size) {
                // "Clear your memory of this chat" meant the conversation: reset it instead. Otherwise say nothing was deleted.
                d = if (CONVERSATION.containsMatchIn(heard))
                    d.copy(actions = kept + PlannedAction(self.name, "conversation.reset", JsonObject(emptyMap())), say = "Okay, fresh start.")
                else d.copy(actions = kept, say = "I didn't delete anything. Tell me which fact to forget.")
            }
        }
        // Emails and chats are different things (owner: "Jav should differentiate messages / emails; check my chats
        // should work too"): the owner's words name one, the model picked the other's action → swapped; chat or mail words
        // and no action of that kind at all → its list.
        if (heard != null && d.addressed && !afterResults) d = mailOrChat(codeAsked(recapAsked(d, heard), heard), heard)
        if (heard != null && d.addressed) d = latestAsked(d, heard.substringBefore('\n'))
        if (heard != null && d.addressed && !ownerStep) d = preferHere(d, heard.substringBefore('\n'), heardOn)
        if (heard != null && d.addressed) d = folderAsked(d, heard.substringBefore('\n'))
        if (heard != null && d.addressed) d = voiceAsked(d, heard.substringBefore('\n'))
        if (heard != null && !afterResults) d = dropRepeats(d, heard)
        // "What's your name?" is about Jav: an answer without Jav's name gave the owner's name (2B).
        if (heard != null && d.addressed && YOUR_NAME.containsMatchIn(heard)) {
            val me = config.name.ifBlank { "Jav" }
            if (!d.say.contains(me, true)) { log(LogLevel.WARN, "asked its own name, said \"${d.say}\": fixed"); d = d.copy(say = "I'm $me.") }
        }
        // "Look it up / search the web / google it": the 2B and 4B answered from memory anyway. Search for them.
        // ...and the same when it picked something else (the phone's 2B searched the contacts for "look up the American
        // Shorthair cat"), unless the owner named contacts, messages, files, apps or the browser.
        if (heard != null && webOn && d.addressed && !afterResults && d.actions.none { it.action == "web.search" } &&
            SEARCH_ASK.containsMatchIn(heard) && !NOT_WEB.containsMatchIn(heard)) {
            val q = searchQuery(heard)
            if (q.isNotBlank()) {
                log(LogLevel.WARN, "asked to look it up, answered without searching: searching \"$q\"")
                d = d.copy(actions = listOf(PlannedAction(self.name, "web.search", buildJsonObject { put("query", kotlinx.serialization.json.JsonPrimitive(q)) })),
                    then = "continue", say = "Looking it up.", possible = true)
            }
        }
        // A calculation answered without the calculator (owner: Jav should solve math; small models get numbers wrong):
        // worked out here, and said unless the model already said that number.
        // The same for unit conversions ("26.2 miles in km").
        if (heard != null && d.addressed && !afterResults && d.actions.isEmpty()) {
            val calc = if (MATH_ASK.containsMatchIn(heard)) mathSpan(heard) else null
            val conv = if (calc == null) UnitConvert.fromSpeech(heard) else null
            (calc ?: conv)?.let { (what, r) ->
                val target = r.substringBefore(' ').toDoubleOrNull()
                val said = Regex("-?[\\d,]*\\.?\\d+").findAll(d.say).mapNotNull { it.value.replace(",", "").toDoubleOrNull() }.toList()
                // Close enough counts (the model rounding 3.333333333 to 3.33 is fine).
                if (target == null || said.none { abs(it - target) <= abs(target) * 0.005 + 1e-9 }) {
                    log(LogLevel.WARN, "\"$what\" = $r, the model said \"${d.say}\": fixed")
                    d = d.copy(say = "That's $r.", possible = true, intent = "chat")
                }
            }
        }
        // The weather is weather.get, not a web search (the models searched for it; snippets are vague).
        if (heard != null && webOn && d.addressed && WEATHER_ASK.containsMatchIn(heard) && d.actions.any { it.action == "web.search" } &&
            d.actions.none { it.action == "weather.get" }) {
            val place = PLACE.find(heard)?.groupValues?.get(1)?.trim().orEmpty()
            log(LogLevel.WARN, "weather by web search → weather.get \"$place\"")
            d = d.copy(actions = d.actions.map { if (it.action == "web.search") PlannedAction(self.name, "weather.get", buildJsonObject { put("place", kotlinx.serialization.json.JsonPrimitive(place)) }) else it })
        }
        // "Call X" (owner: "it sometimes fails when I say call, but dial works": the PC's 4B said "I can't make calls" with the
        // phone online): a call to whoever was named on a device that can, whatever was planned. Once per request.
        // The model already on it (a contact lookup, the call itself): not again on its later steps either.
        if (heard != null && d.actions.any { "call" in it.action || "contact" in it.action }) callGuarded = heard
        if (heard != null && d.addressed && heard != callGuarded &&
            d.actions.none { "call" in it.action || "contact" in it.action })   // a contact lookup first is fine
            FastTasks.callTarget(heard)?.let { to ->
                val dev = fastHost.deviceFor("android-call.dial", "phone") ?: return@let
                callGuarded = heard
                log(LogLevel.WARN, "call asked (planned: ${d.actions.joinToString { it.action }.ifEmpty { "nothing" }}) → $dev android-call.dial $to")
                d = d.copy(possible = true, then = "continue", say = "",
                    actions = listOf(PlannedAction(dev, "android-call.dial", buildJsonObject { put("to", JsonPrimitive(to)) })))
            }
        // Places (owner): "pizza places nearby" searched the web; a tapped place pill ("Tell me more about X") is that place.
        if (heard != null && webOn && d.addressed && d.actions.none { it.action.startsWith("places.") }) {
            val more = MORE_ABOUT.find(heard)?.groupValues?.get(1)?.trim()?.trimEnd('.', '?', '!')
            val known = more?.let { m -> lastPlaces.firstOrNull { searchKey(it.name) == searchKey(m) || searchKey(m).startsWith(searchKey(it.name)) } }
            if (known != null) {
                log(LogLevel.WARN, "about the place \"${known.name}\" → places.info")
                d = d.copy(actions = listOf(PlannedAction(self.name, "places.info", buildJsonObject { put("name", JsonPrimitive(known.name)) })), then = "continue", possible = true)
            } else if (heard != placesGuarded) placesAsked(heard)?.let { a ->
                placesGuarded = heard   // once per request: the next steps answer from what it found
                // Whatever was planned (owner: "it fails to do lookups or anything map related": the 4B planned a
                // screenshot or a web search, and said "Found a few places near you" with nothing found).
                log(LogLevel.WARN, "places asked (planned: ${d.actions.joinToString { it.action }.ifEmpty { "nothing" }}) → ${a.action} ${a.args}")
                d = d.copy(actions = listOf(a), then = "continue", possible = true, say = "")
            }
        }
        // "Close all my windows" (owner: list the visible ones, then close them): window.close takes an app or title, and
        // "all" would match any title with "all" in it. A close-everything match lists the windows first instead.
        val closeAll = d.actions.firstOrNull { it.action == "window.close" &&
            (it.args["match"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.let { m -> m.isEmpty() || m in ALL_WINDOWS } == true }
        if (closeAll != null && allDevices().any { it.name == closeAll.device && "window.list" in it.actions }) {
            log(LogLevel.WARN, "window.close \"all\" → window.list first")
            d = d.copy(then = "continue", actions = d.actions.map { if (it === closeAll) PlannedAction(it.device, "window.list", JsonObject(emptyMap())) else it })
        }
        // Generated values for a file (owner: 100 passwords, one per line): the model made them and a separate empty
        // filesystem.create; the file belongs to random.generate, which writes every line itself.
        val gen = d.actions.firstOrNull { it.action == "random.generate" }
        val create = d.actions.firstOrNull { it.action == "filesystem.create" }
        if (gen != null && create != null && (gen.args["file"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.isNullOrBlank()) {
            val path = (create.args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
            if (path.isNotBlank()) {
                log(LogLevel.WARN, "random.generate + filesystem.create → random.generate file=$path")
                d = d.copy(actions = d.actions.filter { it !== create }.map {
                    if (it === gen) it.copy(args = JsonObject(it.args + ("file" to kotlinx.serialization.json.JsonPrimitive(path)))) else it })
            }
        }
        // Calculations are instant: no progress update on their step (the 2B said its own guess of the result as one).
        if (d.then == "continue" && d.actions.isNotEmpty() && d.actions.all { it.action == "math.calc" || it.action == "units.convert" || it.action == "random.generate" } && d.say.isNotBlank())
            d = d.copy(say = "")
        // The command line only when the owner asks to run a command (a 4B once improvised a shell command for a call), and
        // ending a program only with a word for it.
        if (heard != null && !ownerStep && d.actions.any { it.action == "terminal.run" || it.action == "process.run" } && !TERMINAL_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked terminal.run: \"$heard\" doesn't ask to run a command")
            val kept = d.actions.filter { it.action != "terminal.run" && it.action != "process.run" }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "I'd need you to ask me to run a command for that." else d.say)
        }
        // Done / not done is completetask (owner: "it kept trying to use edittask"): an edittask on those words becomes one.
        if (heard != null && DONE_WORDS.containsMatchIn(heard) && d.actions.any { it.action == "android.edittask" || it.action == "tasks.edittask" }) {
            val undo = UNDONE_WORDS.containsMatchIn(heard)
            d = d.copy(actions = d.actions.map { pa ->
                if (pa.action != "android.edittask" && pa.action != "tasks.edittask") pa else {
                    val cap = pa.action.substringBefore('.')
                    log(LogLevel.WARN, "${pa.action} on \"$heard\" → $cap.completetask")
                    pa.copy(action = "$cap.completetask", args = buildJsonObject {
                        put("task", pa.args["task"] ?: kotlinx.serialization.json.JsonPrimitive(""))
                        put("done", kotlinx.serialization.json.JsonPrimitive((!undo).toString()))
                        pa.args["list"]?.let { put("list", it) }
                    })
                }
            })
        }
        if (heard != null && d.actions.any { it.action == "process.end" } && !END_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked process.end: \"$heard\" doesn't ask to end a program")
            val kept = d.actions.filter { it.action != "process.end" }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "Sorry, I'm not sure what to do there." else d.say)
        }
        // Destructive actions the model sees (owner: "what's the point of having them") only run on the owner's words for them.
        for ((action, words, why) in listOf(
            Triple("process.kill", END_WORDS, "to end a program"),
            Triple("filesystem.delete", DELETE_WORDS, "to delete something"),
            Triple("android.deletetask", DELETE_WORDS, "to delete a task"),
            Triple("calendar.deleteevent", DELETE_WORDS, "to delete an event"),
            Triple("tasks.deletetask", DELETE_WORDS, "to delete a task"),
            Triple("email.delete", DELETE_WORDS, "to delete an email"),
            Triple("message.delete", DELETE_WORDS, "to delete a message"),
            Triple("contacts.deletecontact", DELETE_WORDS, "to delete a contact"),
            Triple("filesystem.write", WRITE_WORDS, "to change or overwrite a file"),
        )) if (heard != null && d.actions.any { it.action == action } && !words.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked $action: \"$heard\" doesn't ask $why")
            val kept = d.actions.filter { it.action != action }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "I'd need you to ask me $why for that." else d.say)
        }
        // Several deletes on one device: one request with every path (owner: one popup "Delete these 3 files?").
        d.actions.filter { it.action == "filesystem.delete" }.groupBy { it.device }.filterValues { it.size > 1 }.forEach { (dev, dels) ->
            val paths = dels.flatMap { del -> (del.args["paths"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                ?: listOfNotNull((del.args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull) }.distinct()
            val recursive = dels.any { (it.args["recursive"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true" }
            val one = PlannedAction(dev, "filesystem.delete", buildJsonObject {
                put("paths", kotlinx.serialization.json.JsonArray(paths.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                if (recursive) put("recursive", kotlinx.serialization.json.JsonPrimitive(true))
            })
            d = d.copy(actions = d.actions.filter { it !in dels } + one)
        }
        // Never the whole home folder, a top-level folder or the root, whatever was said.
        d.actions.filter { it.action == "filesystem.delete" }.forEach { del ->
            val all = (del.args["paths"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                ?: listOf((del.args["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty())
            if (all.isEmpty() || all.any { raw -> val p = raw.trim().trimEnd('/')
                p.isEmpty() || p == "~" || p == "/" || p == "." || p == ".." || Regex("""^/[^/]+$|^/home/[^/]+$|^~/\.\.?$|^[A-Za-z]:\\?$""").matches(p) }) {
                val p = all.joinToString()
                log(LogLevel.WARN, "blocked filesystem.delete of \"$p\"")
                val kept = d.actions.filter { it !== del }
                d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                    say = if (kept.isEmpty()) "I won't delete that whole folder." else d.say)
            }
        }
        // A screenshot needs the word (owner: "open Javy settings" ran screenshot.save six times, copied from earlier turns).
        if (heard != null && d.actions.any { it.action.startsWith("screenshot.") } && !SCREENSHOT_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked screenshot: \"$heard\" doesn't ask for one")
            val kept = d.actions.filter { !it.action.startsWith("screenshot.") }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "Sorry, I'm not sure what to do there." else d.say)
        }
        // Opening the settings needs the word: "take a screenshot" opened them twice (2B and 4B grabbed the nearest action).
        if (heard != null && d.actions.any { it.action == "app.settings" } && !SETTINGS_WORDS.containsMatchIn(heard)) {
            log(LogLevel.WARN, "blocked app.settings: \"$heard\" doesn't ask for the settings")
            val kept = d.actions.filter { it.action != "app.settings" }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "I can't do that: none of your devices here offers it." else d.say)
        }
        // Quitting this app needs words about Jav itself: "Jav, close kcalc" made the 4B quit Javy.
        if (heard != null && d.actions.any { it.action == "app.quit" } && !QUIT_SELF.containsMatchIn(heard.trim())) {
            log(LogLevel.WARN, "blocked app.quit: \"$heard\" isn't about Jav itself")
            val kept = d.actions.filter { it.action != "app.quit" }
            d = d.copy(actions = kept, then = if (kept.isEmpty() && d.then == "continue") "listen" else d.then,
                say = if (kept.isEmpty()) "I can't close that: none of your devices here can close it." else d.say)
        }
        // Not possible = no actions, whatever the model wrote (online models have no grammar), and a plain reason.
        if (d.addressed && !d.possible) {
            if (d.actions.isNotEmpty()) log(LogLevel.WARN, "model said impossible but planned actions: dropped")
            d = d.copy(actions = emptyList(), then = if (d.then == "continue") "listen" else d.then,
                say = d.say.ifBlank { "I can't do that: none of your devices can ${d.intent.ifBlank { "do it" }}." })
            log(LogLevel.INFO, "not possible: ${d.intent.ifBlank { "?" }}")
            return d
        }
        // Asked to close / quit something, the model must not open it instead (it did, with no close action).
        if (heard != null && CLOSE_WORDS.containsMatchIn(heard) && d.actions.any { it.action == "launch.app" || it.action == "browser.open" }) {
            log(LogLevel.WARN, "asked to close, the model wanted to open: dropped")
            val canClose = _devices.value.any { dev -> dev.actions.any { it == "launch.close" || it == "window.close" } }
            return d.copy(actions = emptyList(), then = "listen",
                say = if (canClose) "Sorry, I got that wrong. Which app should I close, and on which device?" else "I can't close apps on that device.")
        }
        if (!d.addressed || d.actions.isNotEmpty()) return d
        var out = d
        if (d.then == "continue" && d.actions.isEmpty() && afterResults.not()) out = out
        if (!afterResults && CLAIM.containsMatchIn(d.say)) {
            log(LogLevel.WARN, "model claimed \"${d.say}\" without an action: replaced")
            out = out.copy(say = "I can't do that right now: none of your devices offers it, or it's switched off.", then = "end")
        }
        return out
    }

    /** Words that ask for something to be done (not "thanks", not a question). */
    private val COMMAND = Regex("""\b(call|dial|ring|phone|text|message|send|tell|play|pause|resume|stop|skip|next|previous|open|launch|start|close|quit|exit|kill|shut|turn|switch|set|mute|unmute|lock|unlock|volume|louder|quieter|remind|remember|forget|search|find|show|take|install|uninstall|restart|reboot|sleep|suspend|copy|type|press|hook|connect)\b""", RegexOption.IGNORE_CASE)
    private val YOUR_NAME = Regex("""\b(what'?s|what is|tell me) your name\b|\bwho are you\b|\bwhat are you called\b""", RegexOption.IGNORE_CASE)
    private val MY_NAME = Regex("""\b(my name is|my name's|i'?m called|i am called)\s+([\p{Lu}][\p{L}'-]*(?:\s+[\p{Lu}][\p{L}'-]*)?)""", RegexOption.IGNORE_CASE)
    /** filesystem actions whose result "path" is worth a pill (what was made, saved or listed). */
    private val UNSEEN = "_unseen"
    private val LOOK_ASK = Regex("""\b(analy[sz]e|describe|look at|what'?s (in|on)|what is (in|on)|tell me (about|what'?s in)|explain|check out)\b.{0,40}\b(picture|image|photo|pic|it|this|that)\b""", RegexOption.IGNORE_CASE)
    /** Opening a file, in the owner's words (owner: "playing an audio file or viewing an image means opening the file"). */
    private val OPEN_FILE = Regex("""\b(open|show|play|view|watch|listen to|hear)\b.{0,40}\b(file|folder|directory|picture|photo|image|screenshot|pdf|document|recording|voice ?note|note|memo|audio|video|clip|transcript|wav|mp3|m4a|it|that|this|downloads|documents|pictures|desktop)\b""", RegexOption.IGNORE_CASE)
    /** The device and path of the newest voice note seen (voice.status / voice.stop). */
    @Volatile private var lastVoiceNote: Pair<String, String>? = null
    private val PLAY_NOTE = Regex("""\b(play|listen to|open)\b.{0,30}\b(voice ?note|recording|memo|note)\b""", RegexOption.IGNORE_CASE)
    private val OPEN_NOUN = Regex("""\b(file|folder|directory|picture|photo|image|screenshot|pdf|document|recording|voice ?note|note|memo|audio|transcript|wav|mp3|m4a)\b""", RegexOption.IGNORE_CASE)
    private val MEDIA_FILE = Regex("""(?i)\.(wav|mp3|m4a|ogg|opus|flac|aac|mp4|mkv|webm|mov|avi|jpe?g|png|gif|webp|bmp|heic)$""")
    private val OPEN_WITH = Regex("""\b(with|using|in) (?!(the |my |your )?(folder|file manager|downloads|documents|pictures|desktop|it|there|here)\b)[A-Za-z]""", RegexOption.IGNORE_CASE)
    private val KNOWN_FOLDER = Regex("""\b(?:my |the )?(downloads|documents|pictures|music|videos|desktop)\b(?: folder)?""", RegexOption.IGNORE_CASE)
    /** The last file or folder a file action returned (filesystem.search / list / create, saved attachments…). */
    @Volatile private var lastPath: String? = null
    @Volatile private var lastPathAt = 0L
    private fun notePath(o: ActionOutcome, device: String = o.device) {
        val d = o.data ?: return
        val p = jstr(((d["files"] as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject)?.get("path"))
            ?: jstr(d["path"]) ?: jstr(d["saved"])?.lineSequence()?.firstOrNull()
        if (!p.isNullOrBlank()) { lastPath = p; lastPathAt = clock(); if (device.isNotBlank()) synchronized(pathsOn) { pathsOn[p] = device; while (pathsOn.size > 40) pathsOn.remove(pathsOn.keys.first()) } }
    }
    /**
     * "Find my CV, it should be somewhere in the sync folder" (owner: the 4B searched the whole home, then guessed /home/…/sync):
     * a folder named in the words is where filesystem.search looks when the model gave none (or home). Device control matches
     * the name loosely and finds a folder of that name elsewhere in home.
     */
    private val IN_FOLDER = Regex("""\b(?:in|inside|under|within|from|through)\s+(?:the\s+|my\s+|a\s+)?(?:folder\s+(?:called|named)\s+)?["“]?([\p{L}\p{N}][\p{L}\p{N} ._&-]{0,40}?)["”]?\s+(?:folder|directory|dir)\b""", RegexOption.IGNORE_CASE)
    private val IN_FOLDER_NAMED = Regex("""\b(?:in|inside|under|within|from)\s+(?:the\s+|my\s+|a\s+)?(?:folder|directory)\s+(?:called\s+|named\s+)?["“]?([\p{L}\p{N}][\p{L}\p{N}._&-]{0,40})""", RegexOption.IGNORE_CASE)
    private fun folderAsked(d: Decision, heard: String): Decision {
        if (d.actions.none { it.action == "filesystem.search" }) return d
        val name = (IN_FOLDER.find(heard)?.groupValues?.get(1) ?: IN_FOLDER_NAMED.find(heard)?.groupValues?.get(1))
            ?.trim()?.removePrefix("the ")?.removePrefix("my ")?.takeIf { it.isNotBlank() && it.lowercase() !in setOf("home", "this", "that", "same", "right", "whole", "entire") } ?: return d
        val want = searchKey(name)
        var changed = false
        val acts = d.actions.map { a ->
            if (a.action != "filesystem.search") return@map a
            val path = (a.args["path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            // Already inside a folder of that name: the model's path stands.
            if (path.split('/', '\\').any { searchKey(it).removeSuffix("s") == want.removeSuffix("s") }) return@map a
            if (path.isNotEmpty() && path !in setOf("~", "~/", "/") && !Regex("^/home/[^/]+/?$|^/Users/[^/]+/?$|^/storage/emulated/0/?$|^/sdcard/?$").matches(path)) return@map a
            changed = true
            PlannedAction(a.device, a.action, JsonObject(a.args + ("path" to JsonPrimitive("~/$name"))))
        }
        if (!changed) return d
        log(LogLevel.INFO, "folder named: filesystem.search in ~/$name")
        return d.copy(actions = acts)
    }

    /** Files and folders an action returned, and the device they are on. */
    private val pathsOn = LinkedHashMap<String, String>()

    /**
     * Here first (owner: "it keeps trying to transcribe on the phone … it should not do actions on another device if they are
     * available here and I did not mention (or it's not in the context) to use that device"): an action planned on another
     * device that the device the owner talks on also has moves here, unless the words name a device (or that device), or its
     * arguments hold a file that device returned (a note recorded there, a file found there).
     */
    private fun preferHere(d: Decision, heard: String, heardOn: String): Decision {
        if (d.actions.isEmpty() || DEVICE_WORD.containsMatchIn(heard)) return d
        val id = heardOn.ifBlank { config.deviceId }.trim()
        val devs = _devices.value
        val here = devs.firstOrNull { it.connected && (it.name.equals(id, true) || it.model.equals(id, true) || it.uuid.equals(id, true)) } ?: return d
        val words = searchKey(heard)
        fun named(dv: DeviceInfo) = searchKey(dv.name).let { it.length >= 3 && it in words }
        fun theirFile(a: PlannedAction, dev: String): Boolean {
            val vals = a.args.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { v -> v.isNotBlank() } }
            if (vals.isEmpty()) return false
            val files = synchronized(pathsOn) { pathsOn.filterValues { it == dev }.keys.toList() } +
                _jobs.value.filter { it.device == dev }.mapNotNull { it.path }
            return files.any { f -> vals.any { v -> v == f || f.endsWith(v) || v.endsWith(f.substringAfterLast('/')) } }
        }
        var moved = false
        val acts = d.actions.map { a ->
            if (a.device.equals(here.name, true) || a.device == self.name) return@map a
            val dev = devs.firstOrNull { it.name.equals(a.device, true) } ?: return@map a
            // Music and volume follow what's playing ("Devices now" says where), not the device talked on.
            if (a.action.startsWith("media.") || a.action.startsWith("volume.")) return@map a
            if (a.action !in here.actions || named(dev) || theirFile(a, dev.name)) return@map a
            moved = true
            log(LogLevel.WARN, "${a.action} planned on ${dev.name}, the owner is on ${here.name}: run here")
            a.copy(device = here.name)
        }
        return if (moved) d.copy(actions = acts) else d
    }
    private val OPENS_PATH = setOf("filesystem.create", "filesystem.append", "filesystem.download", "filesystem.list", "filesystem.mkdir", "filesystem.move", "filesystem.stat")
    private val OWN_NAME = Regex("""\b(jav|javy|jarvis|jane|janet|janette|jeanette|you ?device|you ?dev+y|jamey|jamy|jamie|jay)\b""", RegexOption.IGNORE_CASE)
    private val NAMES = setOf("jav", "javy", "jarvis", "janette", "jane", "janet", "jeanette", "youdevy", "devvy", "jamey", "jamy", "jamie", "jay", "hey", "yo")
    private val AGAIN = Regex("""\b(again|one more time|once more|another one|redo|repeat( that| it)?|same thing|do it)\b""", RegexOption.IGNORE_CASE)
    private fun PlannedAction.isPlaceholderWeb() = (action.startsWith("web.") || action == "browser.open" || action == "url.open") &&
        args.values.any { v -> PLACEHOLDER_URL.containsMatchIn((v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()) }
    private val PLACEHOLDER_URL = Regex("""\bexample\.(com|org|net)\b|\byour-?(site|domain|server)\.""", RegexOption.IGNORE_CASE)
    private val JAV_NAMES = """(?:jav|javy|jay|jamey|jamie|jamy|janette|jane|jarvis|you\s?device)"""
    private val TELL = Regex("""\b(?<verb>tell|ask|message|text|send\s+(?:a\s+)?message\s+to)\s+(?:$JAV_NAMES\s+)?(?:on|at)\s+(?:the\s+|my\s+)?(?<dev>computer|pc|desktop|laptop|phone|mobile|tablet)\b[\s,:]*(?:to\s+|that\s+|saying\s+)?(?<msg>.*)$""", RegexOption.IGNORE_CASE)
    private val TELL_DEVICE = Regex("""\b(?<verb>tell|ask)\s+(?:my|the)\s+(?<dev>computer|pc|desktop|laptop|phone|mobile|tablet)\s+(?:to|that)\s+(?<msg>.+)$""", RegexOption.IGNORE_CASE)
    /** "What should I tell it?" was asked: the Jav to tell, and when. */
    @Volatile private var pendingTell: Pair<DeviceInfo, Long>? = null

    /** The other Jav on a computer / phone (owner: "tell Jay on the computer …" never worked on the phone's 2B). */
    private fun peerOn(word: String): DeviceInfo? {
        val peers = _devices.value.filter { it.kind == "Jav" && it.connected && it.uuid != config.deviceId }
        val want = if (word.lowercase() in setOf("phone", "mobile", "tablet")) "phone" else "computer"
        val hosted = peers.filter { p -> _devices.value.any { d -> d.kind == want && (p.name.endsWith(d.name, true) || (d.model != null && p.name.endsWith(d.model, true))) } }
        return hosted.singleOrNull() ?: peers.singleOrNull()?.takeIf { hosted.isEmpty() && peers.size == 1 && it.name.contains(want, true) }
    }

    private fun tellDecision(peer: DeviceInfo, msg: String, ask: Boolean): Decision {
        val action = if (ask && "ai.ask" in peer.actions) "ai.ask" else "ai.tell"
        log(LogLevel.INFO, "$action → ${peer.name}: \"$msg\" (direct)")
        return Decision(addressed = true, reasoning = "message ${peer.name}", intent = "message ${peer.name}",
            say = if (action == "ai.ask") "" else "Sent to ${peer.name}.", then = if (action == "ai.ask") "continue" else "listen",
            actions = listOf(PlannedAction(peer.name, action, buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(msg)) })))
    }

    // ---- "Silence the other Javs for 15 minutes" (owner: "they silence for that time only if the current state was not
    // listening") ----

    /**
     * ai.quiet from another Jav: this Jav's quiet timer for [minutes], only when nothing is going on here. Null = done;
     * else why not ("listening", "busy with a request", "speaking").
     */
    suspend fun quietFromPeer(minutes: Double, from: String): String? {
        val busy = when {
            sessionId != null -> "listening"
            current?.isActive == true || _state.value != "idle" -> "busy with a request"
            talkingNow() -> "speaking"
            else -> null
        }
        if (busy != null) { log(LogLevel.INFO, "quiet for $minutes min from $from: not done, $busy"); return busy }
        val run = appActions["app.quiet"] ?: return "it has no quiet timer"
        run(buildJsonObject { put("minutes", kotlinx.serialization.json.JsonPrimitive(minutes)) })
        log(LogLevel.INFO, "quiet for $minutes min (asked by $from)")
        return null
    }

    /** ai.unquiet from another Jav: the quiet timer ends early. Null = done; else why not ("it wasn't silenced"). */
    suspend fun unquietFromPeer(from: String): String? {
        val run = appActions["app.unquiet"] ?: return "it has no quiet timer"
        return try { run(JsonObject(emptyMap())); log(LogLevel.INFO, "quiet ended (asked by $from)"); null }
        catch (e: Exception) { e.message ?: "it wasn't silenced" }
    }

    private val UNQUIET_OTHERS = Regex("""\b(un-?mute|un-?silence|un-?quiet|wake\s+up|turn\s+(back\s+)?on|bring\s+back|stop\s+silencing)\b.{0,40}?\b(the\s+)?(other|all(\s+the)?(\s+other)?|every|rest\s+of\s+the)\s+(javs?|javies?|jays?|jamies?|assistants?)\b|\b(let|tell)\s+(the\s+)?(other|all(\s+the)?(\s+other)?)\s+(javs?|javies?|jays?|assistants?)\s+(listen|talk|speak|hear)""", RegexOption.IGNORE_CASE)
    private val QUIET_OTHERS = Regex("""\b(silence|quiet|mute|shush|hush|shut\s+up|turn\s+off|make\s+quiet)\b.{0,40}?\b(the\s+)?(other|all(\s+the)?(\s+other)?|every|rest\s+of\s+the)\s+(javs?|javies?|jays?|jamies?|assistants?)\b|\b(tell|ask|make)\s+(the\s+)?(other|all(\s+the)?(\s+other)?)\s+(javs?|javies?|jays?|assistants?)\s+to\s+(be\s+quiet|be\s+silent|shut\s+up|stop\s+listening|hush|go\s+quiet)""", RegexOption.IGNORE_CASE)
    private val DEVICE_WORD = Regex("""\b(phone|mobile|tablet|computer|pc|desktop|laptop)\b""", RegexOption.IGNORE_CASE)
    /** Asked to silence the others without a time: "For how long?" and the next words within 60 s give it. */
    @Volatile private var pendingQuiet: Long = 0

    /** "Silence / quiet / mute the other Javs for N minutes": ai.quiet on each other online Jav (or the ones named), reported. */
    private suspend fun quietOthersAsked(text: String): Decision? {
        if (UNQUIET_OTHERS.containsMatchIn(text)) return unquietOthers(text)
        val asked = QUIET_OTHERS.containsMatchIn(text)
        val minutes = quietMinutes(text)
        if (!asked && !(clock() - pendingQuiet < 60_000 && minutes != null)) return null
        pendingQuiet = 0
        refreshDevices(force = false)
        val others = _devices.value.filter { it.kind == "Jav" && it.connected && it.uuid != config.deviceId && "ai.quiet" in it.actions }
        val named = DEVICE_WORD.findAll(text).mapNotNull { peerOn(it.value) }.distinctBy { it.uuid }.toList()
        val targets = named.ifEmpty { others }.filter { t -> others.any { it.uuid == t.uuid } }
        fun done(say: String) = Decision(addressed = true, reasoning = "silence the other Javs", intent = "silence other Javs", say = say, then = "listen")
        if (targets.isEmpty()) return done(if (_devices.value.none { it.kind == "Jav" && it.connected && it.uuid != config.deviceId }) "There are no other Javs online right now."
            else "The other Javs can't be silenced from here yet: they need the new version.")
        if (minutes == null) { pendingQuiet = clock(); return done("For how long?") }
        val min = minutes.coerceIn(0.25, 1440.0)
        val g = gateway() ?: return done("I can't reach the other Javs right now.")
        val (quiet, not) = targets.map { t ->
            val r = runCatching { g.control(t.uuid, "ai.quiet", buildJsonObject {
                put("minutes", kotlinx.serialization.json.JsonPrimitive(min)); put("from", kotlinx.serialization.json.JsonPrimitive(self.name)) }) }.getOrNull()
            val why = when {
                r == null || !r.ok -> r?.error ?: "unreachable"
                (r.data?.get("quiet") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true" -> null
                else -> jstr(r.data?.get("reason")) ?: "busy"
            }
            log(LogLevel.INFO, "ai.quiet → ${t.name}: " + (why ?: "quiet for $min min"))
            t to why
        }.partition { it.second == null }
        val time = when { min < 1 -> "${(min * 60).toInt()} seconds"; min == 1.0 -> "a minute"; min < 60 || min % 60 != 0.0 -> "${min.let { if (it % 1 == 0.0) it.toInt().toString() else it.toString() }} minutes"
            min == 60.0 -> "an hour"; else -> "${(min / 60).toInt()} hours" }
        val parts = mutableListOf<String>()
        if (quiet.isNotEmpty()) parts += "Silenced ${quiet.joinToString(" and ") { who(it.first) }} for $time."
        not.forEach { (d, why) -> parts += when (why) {
            "listening" -> "${who(d)} was listening, so I left it on."
            "busy with a request", "speaking" -> "${who(d)} was ${if (why == "speaking") "speaking" else "busy with a request"}, so I left it on."
            else -> "I couldn't reach ${who(d)}."
        } }
        return done(parts.joinToString(" "))
    }

    /** "Jav on the phone" → "the phone"-ish: the name without the leading Jav's name, for what's said. */
    private fun who(d: DeviceInfo) = d.name.replace(Regex("""^(Jav|Javy|${Regex.escape(config.name.ifBlank { "Jav" })})\s+on\s+""", RegexOption.IGNORE_CASE), "")

    /** "Unmute / unsilence the other Javs": ai.unquiet on each (or the ones named), reported. */
    private suspend fun unquietOthers(text: String): Decision {
        pendingQuiet = 0
        refreshDevices(force = false)
        fun done(say: String) = Decision(addressed = true, reasoning = "unmute the other Javs", intent = "unmute other Javs", say = say, then = "listen")
        val others = _devices.value.filter { it.kind == "Jav" && it.connected && it.uuid != config.deviceId && "ai.unquiet" in it.actions }
        val named = DEVICE_WORD.findAll(text).mapNotNull { peerOn(it.value) }.distinctBy { it.uuid }.toList()
        val targets = named.ifEmpty { others }.filter { t -> others.any { it.uuid == t.uuid } }
        if (targets.isEmpty()) return done(if (_devices.value.none { it.kind == "Jav" && it.connected && it.uuid != config.deviceId }) "There are no other Javs online right now."
            else "The other Javs can't be unmuted from here yet: they need the new version.")
        val g = gateway() ?: return done("I can't reach the other Javs right now.")
        val res = targets.map { t ->
            val r = runCatching { g.control(t.uuid, "ai.unquiet", buildJsonObject { put("from", kotlinx.serialization.json.JsonPrimitive(self.name)) }) }.getOrNull()
            val why = when {
                r == null || !r.ok -> "unreachable"
                (r.data?.get("unquiet") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true" -> null
                else -> jstr(r.data?.get("reason")) ?: "it wasn't silenced"
            }
            log(LogLevel.INFO, "ai.unquiet → ${t.name}: " + (why ?: "listening again"))
            t to why
        }
        val back = res.filter { it.second == null }.map { who(it.first) }
        val wasnt = res.filter { it.second != null && it.second != "unreachable" }.map { who(it.first) }
        val lost = res.filter { it.second == "unreachable" }.map { who(it.first) }
        val parts = mutableListOf<String>()
        if (back.isNotEmpty()) parts += "${back.joinToString(" and ")} ${if (back.size == 1) "is" else "are"} listening again."
        if (wasnt.isNotEmpty()) parts += "${wasnt.joinToString(" and ")} ${if (wasnt.size == 1) "wasn't" else "weren't"} silenced."
        if (lost.isNotEmpty()) parts += "I couldn't reach ${lost.joinToString(" and ")}."
        return done(parts.joinToString(" "))
    }

    /** "Tell / ask / send a message to Jav on the computer (to) …": straight to that Jav; no words yet → ask for them. */
    private suspend fun tellAsked(text: String): Decision? {
        val m = TELL.find(text) ?: TELL_DEVICE.find(text) ?: return null
        refreshDevices(force = false)
        val word = m.groups["dev"]!!.value
        val peer = peerOn(word) ?: return Decision(addressed = true, reasoning = "no Jav on the $word", intent = "message Jav on the $word",
            possible = false, say = "I can't reach Jav on the $word right now.", then = "listen")
        val msg = m.groups["msg"]?.value.orEmpty().trim().trimEnd('.', '!', ' ').replace(Regex("""^(please\s+)""", RegexOption.IGNORE_CASE), "")
        if (msg.isBlank()) {
            pendingTell = peer to clock()
            return Decision(addressed = true, reasoning = "ask what to tell ${peer.name}", intent = "message ${peer.name}",
                say = "What should I tell it?", then = "listen")
        }
        return tellDecision(peer, msg, ask = m.groups["verb"]!!.value.equals("ask", true))
    }

    private val DONE_WORDS = Regex("""\b(done|complete|completed|finished|finish|check(ed)? off|tick(ed)? off|uncheck|untick|not done|undone|incomplete|reopen)\b""", RegexOption.IGNORE_CASE)
    private val UNDONE_WORDS = Regex("""\b(not done|undone|uncheck|untick|incomplete|not (complete|completed|finished)|reopen|unmark|open again)\b""", RegexOption.IGNORE_CASE)
    private val COMPOSE = Regex("""\b(write|compose|draft|make|create|come up with|give me|prepare|rewrite|reword|translate)\b.{0,40}\b(message|text|sms|email|e-mail|mail|reply|answer|post|tweet|caption|letter|poem|note|bio|description|status|toast|speech|invitation|invite|greeting|wish|wishes|story|joke|slogan)s?\b""", RegexOption.IGNORE_CASE)

    /** The written part of an answer: after a lead-in ("Here's your message:"), quotes trimmed; null when too short. */
    internal fun composedText(say: String): String? {
        var t = say.trim()
        Regex("""^[^:\n]{0,80}:\s*""").find(t)?.let { m -> if (Regex("""(?i)here|sure|okay|ok|how about|try|draft|version|message|text""").containsMatchIn(m.value)) t = t.substring(m.range.last + 1) }
        t = t.trim().trim('"', '“', '”', '\'').trim()
        return t.takeIf { it.length >= 8 }
    }

    private val TERMINAL_APP = Regex("""\b(kitty|konsole|terminal|xterm|alacritty|wezterm|foot|gnome-terminal|ptyxis|tilix|terminator|yakuake|cmd|powershell|termux)\b""", RegexOption.IGNORE_CASE)
    private val TYPE_WORDS = Regex("""\b(type|typing|write|enter|press|paste)\b""", RegexOption.IGNORE_CASE)
    private val SCHEDULE_WORDS = Regex("""\b(automatically|by itself|on its own|on a schedule|schedule[ds]?|every\s+(day|morning|evening|night|week|weekday|weekend|month|hour|minute|\d+|monday|tuesday|wednesday|thursday|friday|saturday|sunday)s?|each\s+(day|morning|evening|week|weekday|hour)|daily|hourly|weekly|monthly|on weekdays|on weekends)\b""", RegexOption.IGNORE_CASE)
    private val RUN_WORKFLOW = Regex("""\b(?:run|start|do|play|execute|launch)\s+(?:the\s+|my\s+)?(?:(?:work\s?flow|routine)\s+(?:called\s+|named\s+)?(?<a>[\w' -]{1,40}?)|(?<b>[\w' -]{1,40}?)\s+(?:work\s?flow|routine))\b""", RegexOption.IGNORE_CASE)

    /** The owner asked to run a workflow by name: workflows.run on the closest name (spelling or hearing slips allowed). */
    private suspend fun workflowAsked(text: String, exact: String? = null): Decision? {
        val said = exact ?: run {
            // "Run X automatically every weekday at 8" sets its schedule (the model: workflows.schedule), it doesn't run it now.
            if (SCHEDULE_WORDS.containsMatchIn(text) || START_WORDS.containsMatchIn(text) || RETURN_WORDS.containsMatchIn(text)) return null
            val m = RUN_WORKFLOW.find(text) ?: return null
            (m.groups["a"]?.value ?: m.groups["b"]?.value).orEmpty()
                .replace(Regex("""\b(please|now|again|for me|jav|javy|jamey|jamie|jay)\b""", RegexOption.IGNORE_CASE), " ").trim()
        }
        if (said.isBlank()) return null
        refreshDevices(force = false)
        // Not there / no such name: said plainly (owner's log: offline, the 4B "ran" it by typing into a terminal).
        fun cant(say: String) = Decision(addressed = true, reasoning = "can't run the workflow $said", intent = "run workflow $said",
            possible = false, say = say, then = "listen")
        val dev = _devices.value.firstOrNull { it.connected && "workflows.run" in it.actions && "workflows.list" in it.actions }
            ?: return cant("I can't reach your workflows right now.")
        // Straight from the server (not act: its result is made readable, without the uuids checked below).
        val listed = gateway()?.let { g -> runCatching { g.control(dev.uuid, "workflows.list", JsonObject(emptyMap())) }.getOrNull() }
            ?: ActionOutcome(dev.name, "workflows.list", false, error = "the proxy didn't answer")
        if (!listed.ok) return cant("I couldn't read your workflows: ${listed.error}")
        val names = (listed.data?.get("workflows") as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull {
            ((it as? JsonObject)?.get("name") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        val best = (if (exact != null) names.firstOrNull { it == exact } else closestName(said, names)) ?: return cant(if (names.isEmpty()) "You don't have any workflows yet."
            else "I don't have a workflow called $said. You have: ${names.joinToString(", ")}.")
        val entry = (listed.data?.get("workflows") as? kotlinx.serialization.json.JsonArray)?.firstOrNull {
            ((it as? JsonObject)?.get("name") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == best } as? JsonObject
        notHere(entry?.get("devices"))?.let { why -> return cant("I don't run $best here: ${why.replaceFirst("it runs", "it's set to run")}.") }
        log(LogLevel.INFO, "run workflow \"$said\" → \"$best\" (direct)")
        return Decision(addressed = true, reasoning = "run the workflow $best", intent = "run workflow $best",
            say = "Running $best.", then = "listen",
            actions = listOf(PlannedAction(dev.name, "workflows.run", buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(best)) })))
    }

    private val RENAME_WORDS = Regex("""\b(rename|re-name|call it|name it|change (its|the) name|new name)\b""", RegexOption.IGNORE_CASE)
    private val FORGET = Regex("""\b(forget|remove|delete|erase)\b""", RegexOption.IGNORE_CASE)
    private val CONVERSATION = Regex("""\b(chat|conversation|context|talk|start over|reset)\b""", RegexOption.IGNORE_CASE)
    private val STOP = setOf("the", "owner", "owner's", "owners", "and", "that", "this", "with", "has", "have", "is", "was", "are", "for")
    private val PROGRESS = Regex("""^\W*(checking|looking|getting|fetching|searching|finding|reading|let me|one sec|hold on|give me a sec)\b""", RegexOption.IGNORE_CASE)
    private val SEND_ACTIONS = setOf("email.send", "email.reply", "message.send")
    /** "Tell me more about La Paul Pizza" (the place pills send it). */
    private val MORE_ABOUT = Regex("""^\W*(?:jav\W+)?(?:tell me (?:more )?about|more about|what about|info(?:rmation)? (?:about|on)|details (?:about|of|on))\s+(.+)$""", RegexOption.IGNORE_CASE)
    /**
     * A question about places, as the map search to run: "pizza places nearby", "which pharmacies are open near me",
     * "restaurants near this location", "find me the address of the Polytechnic University", "is La Pronto open?".
     */
    @Volatile private var placesGuarded: String? = null
    @Volatile private var callGuarded: String? = null
    /** How far a search may go (Places.search within): what the model or the guard set, else the owner's words. */
    private fun placeScope(given: String): String = given.lowercase().takeIf { it in setOf("nearby", "nearest", "any") }?.let { if (it == "any") "" else it }
        ?: given.toIntOrNull()?.toString() ?: Places.rangeOf(given)?.toString()   // "100 km" from the model
        ?: Places.rangeOf(heardTextNow)?.toString()                             // a range the owner named wins over "nearby"
        ?: when { NEAREST_WORDS.containsMatchIn(heardTextNow) -> "nearest"; NEARBY_ASK.containsMatchIn(heardTextNow) -> "nearby"; else -> "" }
    private val NEAREST_WORDS = Regex("""\b(nearest|closest)\b""", RegexOption.IGNORE_CASE)
    // "Tell me if the nearby Lidl is open", "check whether La Pronto is still open".
    private val IF_OPEN = Regex("""^(?:tell me|let me know|check|see|find out|do you know)?\s*(?:if|whether)\s+(?:the\s+)?(.{2,60}?)\s+(?:is|are)\s+(?:still\s+|currently\s+)?open\b.*$""", RegexOption.IGNORE_CASE)
    internal fun placesAsked(heard: String): PlannedAction? {
        var t = heard.trim().trimEnd('.', '?', '!')
        if (NOT_PLACES.containsMatchIn(t)) return null
        val range = Places.rangeOf(t)
        if (range != null) t = t.replace(Places.RANGE, " ").replace(Regex("\\s+"), " ").trim()
        fun search(q: String, near: String = "") = PlannedAction(self.name, "places.search", buildJsonObject {
            put("query", JsonPrimitive(q)); put("near", JsonPrimitive(near))
            if (range != null) put("within", JsonPrimitive(range.toString())) else when { NEAREST_WORDS.containsMatchIn(t) -> put("within", JsonPrimitive("nearest")); NEARBY_ASK.containsMatchIn(t) || near.isNotEmpty() -> put("within", JsonPrimitive("nearby")) }
            if (OPEN_NOW.containsMatchIn(t)) put("open", JsonPrimitive("true")) })
        ADDRESS_OF.find(t)?.let { m -> return search(m.groupValues[1].trim()) }
        // "Is the nearby X open" / "tell me if the nearest X is open": the closest X around, with its hours (not only open ones).
        (IF_OPEN.find(t) ?: IS_OPEN.find(t))?.let { m ->
            val n = m.groupValues[1].trim()
            if (NEARBY_ASK.containsMatchIn(n) || NEAREST_WORDS.containsMatchIn(n)) {
                val q = Places.term(n.replace(NEARBY_ASK, " "))
                if (q.isNotBlank()) return PlannedAction(self.name, "places.search", buildJsonObject {
                    put("query", JsonPrimitive(q)); put("near", JsonPrimitive("")); put("within", JsonPrimitive(if (NEAREST_WORDS.containsMatchIn(n)) "nearest" else "nearby")) })
            }
        }
        (IF_OPEN.find(t) ?: IS_OPEN.find(t))?.let { m -> val n = m.groupValues[1].trim().removePrefix("the ").trim()
            // A place's name (names are written with capitals: "Is La Pronto open?"), not "is the door / it open".
            if (n.split(' ').size <= 6 && n.any { it.isUpperCase() || it.isDigit() } && !Regex("""\b(it|that|this|the (door|window|file|app|browser)|my)\b""", RegexOption.IGNORE_CASE).matches(n))
                return PlannedAction(self.name, "places.info", buildJsonObject { put("name", JsonPrimitive(n)) }) }
        val near = NEAR_PLACE.find(t)?.groupValues?.get(1)?.trim()?.takeUnless { NEAR_SELF.matches(it) }.orEmpty()
        if (NEARBY_ASK.containsMatchIn(t) || near.isNotEmpty() || PLACE_KINDS.containsMatchIn(t) && (FIND_WORDS.containsMatchIn(t) || range != null) ||
            range != null && FIND_WORDS.containsMatchIn(t)) {   // "find an IKEA within 100 km": a range = the map
            val q = Places.term(t.replace(NEARBY_ASK, " ").let { if (near.isNotEmpty()) it.replace(near, " ") else it }
                .replace(FIND_WORDS, " ").replace(Regex("""\b(jav|javy|you device|yo|hey|please|now|for|this location|my location|locations?)\b""", RegexOption.IGNORE_CASE), " "))
            if (q.isNotBlank()) return search(q, near)
        }
        return null
    }
    // Not about places on a map: recipes, files, pictures, the web, email addresses…
    private val NOT_PLACES = Regex("""\b(recipes?|files?|folders?|pictures?|images?|photos?|videos?|wallpapers?|web|online|wikipedia|google|youtube|history of|how (to|do|does|did)|why|email address|ip address|mac address|web ?site|url|link|song|music|playlist|app|apps|workflows?|voice notes?|recordings?|tasks?|events?|contacts?)\b""", RegexOption.IGNORE_CASE)
    private val ADDRESS_OF = Regex("""\b(?:the )?(?:address|location|directions?|way) (?:of|for|to)\s+(?:the\s+)?(.{3,80})$""", RegexOption.IGNORE_CASE)
    private val IS_OPEN = Regex("""^\W*(?:jav\W+)?(?:is|are)\s+(.{2,60}?)\s+(?:still\s+|currently\s+)?open(?:\s+(?:now|today|right now|at the moment))?$""", RegexOption.IGNORE_CASE)
    private val NEAR_PLACE = Regex("""\bnear\s+(?:the\s+)?([^,]{3,60}?)$""", RegexOption.IGNORE_CASE)
    private val NEAR_SELF = Regex("""(?i)(me|here|us|by|this (location|place)|my (location|place|house|home)|where i am)""")
    private val FIND_WORDS = Regex("""\b(find( me)?|look(ing)? for|search( for)?|show me|what are( the)?|which|where are( the)?|where can i (find|get|eat)|any|list)\b""", RegexOption.IGNORE_CASE)
    private val PLACE_KINDS = Regex("""\b(places?|restaurants?|caf(e|é)s?|coffee shops?|bars?|pubs?|shops?|stores?|pharmac(y|ies)|hotels?|pizzerias?|pizza|supermarkets?|groceries|banks?|atms?|parks?|museums?|(gas|petrol|fuel) stations?|hospitals?|clinics?|dentists?|bakery|bakeries|gyms?|cinemas?|parking|bus stops?|train stations?|libraries|library|post offices?|schools?|universit(y|ies)|kebab|burgers?|sushi|food)\b""", RegexOption.IGNORE_CASE)
    private val NEARBY_ASK = Regex("""\b(near\s*(by|me|here|us)|near (this|my) (location|place)|around (me|here)|close to me|close by|closest|nearest|in (my|the|this) (area|neighbou?rhood)|around the area|walking distance)\b""", RegexOption.IGNORE_CASE)
    private val OPEN_NOW = Regex("""\b(open now|(that|which) are open|are open|currently open|still open|open right now|open (near|around|nearby|close))\b""", RegexOption.IGNORE_CASE)
    /** Outcome keys for the apps only (pictures, sites, values to copy, the weather icon, the map), never the model's. */
    private val UI_ONLY = setOf("images", "sites", "copy", "weather", "places")
    /** Under texts and chat messages Jav sends (owner; Settings → Advanced → Signatures). */
    internal val SIGNATURE = "\n(sent by Jav Assistant)"
    private val MAIL_WORD = Regex("""\b(e-?mails?|mail|mails|inbox|gmail|outlook|hotmail)\b""", RegexOption.IGNORE_CASE)
    private val CHAT_WORD = Regex("""\b(chats?|matrix|element|dms?|direct messages?|group chats?|chat rooms?)\b""", RegexOption.IGNORE_CASE)
    private val MAIL_ASK = Regex("""\b((my|the|new|unread|any|check|read|open|latest|last)\s+(\w+\s+)?(e-?mails?|mails?|inbox)|e-?mails|inbox|gmail)\b""", RegexOption.IGNORE_CASE)
    private val CHAT_ASK = Regex("""\b((my|the|new|unread|any|check|read|open|latest|last)\s+(\w+\s+)?(chats?|dms?|direct messages|group chats?)|chats|matrix|element)\b""", RegexOption.IGNORE_CASE)
    private val SEND_CHAT = Regex("""\b(send|write|reply)\s+(?:\w+\s+){0,3}?(a\s+|an\s+)?(message|chat|dm|matrix message)\b|\bmessage\s+\w+\s+(saying|that|to)\b""", RegexOption.IGNORE_CASE)
    private val UNREAD_WORD = Regex("""\b(new|unread|unseen|anything new)\b""", RegexOption.IGNORE_CASE)
    /** Actions the mail / chat fallback never replaces (the owner asked for something else that changes things). */
    private val MUTATING_GUESS = setOf("email.send", "email.reply", "message.send", "email.archive", "knowledge.remember", "workflows.run")
    /** Set on a send the owner allowed; the brain strips it from what the model sees, the module ignores it. */
    private val CONFIRMED = "_confirmed"
    private val BROWSER_WORD = Regex("""\b(browser|open|show me|tab|chrome|firefox|waterfox|visit|go to|navigate to|take me to|bring up|pull up)\b""", RegexOption.IGNORE_CASE)
    private val NOT_WEB = Regex("""\b(contacts?|numbers?|messages?|texts?|sms|files?|folders?|apps?|settings|browser|chrome|firefox|tab)\b""", RegexOption.IGNORE_CASE)
    private val PICTURE_WORD = Regex("""\b(pictures?|images?|photos?|pics?)\b""", RegexOption.IGNORE_CASE)

    /** The query of a search-site link (Google, Bing, DuckDuckGo, Yahoo…), or null. */
    internal fun searchLinkQuery(url: String): String? {
        val m = Regex("""^https?://(www\.)?(google\.[a-z.]+/search|bing\.com/search|duckduckgo\.com/|html\.duckduckgo\.com/html|search\.yahoo\.com/search|search\.brave\.com/search)[^?]*\?(.*)$""", RegexOption.IGNORE_CASE).find(url) ?: return null
        val q = m.groupValues[3].split('&').firstOrNull { it.startsWith("q=") || it.startsWith("p=") }?.substringAfter('=') ?: return null
        val bytes = mutableListOf<Byte>(); var i = 0
        while (i < q.length) {
            val c = q[i]
            when {
                c == '+' -> { bytes += ' '.code.toByte(); i++ }
                c == '%' && i + 2 < q.length + 0 && q.substring(i + 1, minOf(i + 3, q.length)).toIntOrNull(16) != null && i + 2 < q.length -> { bytes += q.substring(i + 1, i + 3).toInt(16).toByte(); i += 3 }
                else -> { bytes += c.toString().encodeToByteArray().toList(); i++ }
            }
        }
        return bytes.toByteArray().decodeToString().trim().takeIf { it.isNotEmpty() }
    }

    /** Numbers with an operator between them, or a math function with a number: a calculation. */
    private val MATH_ASK = Regex("""\d\s*([-+*/×÷^x]|\b(plus|minus|times|multiplied by|divided by|over|to the power|mod|modulo)\b)\s*\(?-?\d|\b(square root|cube root|sqrt|factorial|squared|cubed|percent of|sine|cosine|tangent)\b[^.?!]*\d|\d[^.?!]*\b(factorial|squared|cubed)\b|\d\s*(%|percent) of""", RegexOption.IGNORE_CASE)

    /** The calculation in [heard] ("Jav, what's 17 times 23 for me?" → "17 times 23" = 391), or null. */
    internal fun mathSpan(heard: String): Pair<String, String>? {
        val words = heard.trim().split(Regex("\\s+"))
        for (from in words.indices) for (to in words.size downTo from + 1) {
            val span = words.subList(from, to).joinToString(" ")
            if (!MATH_ASK.containsMatchIn(span)) continue
            runCatching { MathEval.calc(span) }.getOrNull()?.let { return span.trim().trimEnd('?', '.', '!') to it }
        }
        return null
    }

    private val CALC_WORDS = Regex("""\b(calculate|compute|convert|how many|times|plus|minus|divided|squared|square root|percent)\b""", RegexOption.IGNORE_CASE)
    private val TERMINAL_WORDS = Regex("""\b(command|commands|terminal|shell|console|bash|zsh|fish|powershell|cmd|script|run (the |a )?(program |tool )?\S+ (with|in|on)|execute)\b""", RegexOption.IGNORE_CASE)
    private val DELETE_WORDS = Regex("""\b(delete|remove|erase|trash|bin|get rid of|wipe|clear out|clean up|destroy|unsend|take back)\b""", RegexOption.IGNORE_CASE)
    private val WRITE_WORDS = Regex("""\b(write|overwrite|replace|edit|change|modify|update|rewrite|fix|correct|rename|put|set|save|empty|clear|add|remove|delete)\b""", RegexOption.IGNORE_CASE)
    private val END_WORDS = Regex("""\b(kill|terminate|force|end|stop|stuck|frozen|freezing|hung|not responding|quit|close|shut)\b""", RegexOption.IGNORE_CASE)
    private val WEATHER_ASK = Regex("""\b(weather|forecast|temperature (outside|today|tomorrow)|how (hot|cold|warm) (is it|will it be)|(will|is) it (rain|snow)|raining|snowing)\b""", RegexOption.IGNORE_CASE)
    private val PLACE = Regex("""\b(?:in|for|at)\s+([A-Z][\p{L}.'-]*(?:[ -][A-Z][\p{L}.'-]*)*)""")

    private val SEARCH_ASK = Regex("""\b(look (it |that |this )?up|search (the web|online|the internet|for)|google|check online|on the (web|internet))\b""", RegexOption.IGNORE_CASE)
    /** "Jav, look up how tall the Eiffel Tower is." → "how tall the Eiffel Tower is" */
    private fun searchQuery(heard: String): String = heard
        .replace(Regex("""^\W*(hey\s+|ok\s+)?(jav|javy|jarvis|jav jav|janette|jeanette|janet|jane|you\s*device|you\s*devv?y|jamey|jamy|jamie|jay)\b\W*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\b(can you |could you |please |)(look (it |that |this )?up|search (the web|online|the internet)( for)?|search for|google|check online)( for)?\b""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\b(on the (web|internet)|online)\b""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+"""), " ").trim().trim('.', '?', '!', ',', ' ')
    private val MUTE_SELF = Regex("""\b(mute|unmute|quiet|shut up|silence|hush|stop listening|don'?t listen|stop hearing|go to sleep|leave me alone|be still)\b""", RegexOption.IGNORE_CASE)
    private val MEDIA_WORD = Regex("""\b(pause|stop|resume|unpause|play)\b""", RegexOption.IGNORE_CASE)
    private val TURN_LIMIT_MS = 180_000L
    private val ACTION_LIMIT_MS = 60_000L
    private val SCREENSHOT_WORDS = Regex("""\b(screen\s*shot|screen\s*cap(ture)?|capture|snap(shot)?|print\s*screen|grab (the|my) screen)s?\b""", RegexOption.IGNORE_CASE)
    private val SETTINGS_WORDS = Regex("""\b(settings?|preferences|options|config(uration)?|setup)\b""", RegexOption.IGNORE_CASE)
    /** "close yourself", "quit Javy", "Jav, shut down", "Jav, quit." */
    private val QUIT_SELF = Regex(
        """\b(yourself|itself|javy)\b|\b(close|quit|exit|shut\s*down|turn\s*off|stop)\s+(jav|jarvis|the assistant)\b|^\W*(jav|jarvis)?\W*(please\s+)?(close|quit|exit|shut\s*down|turn\s*off)\W*(now|please)?\W*$""",
        RegexOption.IGNORE_CASE)
    private val ALL_WINDOWS = setOf("all", "*", "everything", "windows", "all windows", "all my windows", "every window", "all of them", "everything open")
    private val CLOSE_WORDS = Regex("""\b(close|quit|exit|kill|shut|stop)\b""", RegexOption.IGNORE_CASE)
    private val CLOSING = Regex("""\b(that'?s (all|it)|thanks?\b.*\b(all|it)|thank you\b.*\b(all|it)|bye|goodbye|good night|never ?mind|forget it|stop listening|go to sleep|we'?re done|i'?m done|nothing else|that will be all)\b""", RegexOption.IGNORE_CASE)
    private val CLAIM = Regex("""^\W*(ok(ay)?|sure|alright|got it)?\W*(i'?m |i am |i'll |i will )?(calling|dialing|checking|looking|searching|finding|getting|fetching|reading|showing|trying|try|retrying|opening|turning|sending|texting|locking|playing|starting|launching|setting|switching|closing|muting|unmuting|skipping|pausing|lowering|raising|moving|typing|taking|shutting|rebooting|restarting|installing|copying|writing|creating|deleting)\b""", RegexOption.IGNORE_CASE)

    private val NOT_ADDRESSED = """{"addressed":false}"""
    /** How Whisper writes Jav's names and the wake words: Jav, Javy, Jaev, Jeff, Java, Jay, Jarvis, You Device, Your device, Yo device, U device. */
    private val NAME_LIKE = Regex("""\b(?:j[aeiy]{1,2}[vwbfy]\w*|jay|jai|jarv\w*|j\.?\s?a\.?\s?v|(?:you|your|yo|u|ya|yu)\s*-?\s*devi[cs]e?s?\w*|devi[cs]e|j(?:e?a|e)n+[aeiy]\w*|jam[eiy]\w*|jaim\w*)\b""")
    /** For the history: without the reasoning (prompt size), the rest as decided. */
    /**
     * The pills under a finished answer (owner): links to what the actions found (files and folders: open them on their
     * device; sites searched or read: open them here), then the model's short replies. None when the owner ended it.
     */
    internal fun suggestionsFor(d: Decision, outcomes: List<ActionOutcome>, steps: List<Step> = emptyList()): List<Suggestion> {
        if (!config.suggestions || d.then == "end") return emptyList()
        val links = mutableListOf<Suggestion>()
        val canOpen = { dev: String -> allDevices().any { it.name == dev && "launch.open" in it.actions } }
        fun str(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        fun file(dev: String, path: String) {
            if (path.isBlank() || links.any { it.args?.get("path")?.let(::str) == path }) return
            links += Suggestion(path.trimEnd('/').substringAfterLast('/').ifBlank { path }.take(32), "action", device = dev, action = "launch.open",
                args = buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(path)) })
        }
        // Named by the site's address (owner: "I like it like that, the url"), one pill per site.
        fun site(url: String) {
            val host = Regex("""^https?://(?:www\.|m\.)?([^/:?#]+)""").find(url)?.groupValues?.get(1) ?: return
            if (links.any { it.kind == "link" && it.text == host }) return
            links += Suggestion(host, "link", url = url)
        }
        for (o in outcomes.filter { it.ok }) {
            val data = o.data ?: continue
            // One place found or asked about (owner: "a suggestion pill when looking at a location to navigate there in your
            // default map app"): the app opens geo: (phone) or OpenStreetMap's directions (PC).
            if (o.action == "places.info" || o.action == "places.search") {
                val f = data["places"]?.let { runCatching { BrainJson.decodeFromJsonElement(Places.Found.serializer(), it) }.getOrNull() }
                f?.places?.singleOrNull()?.let { p -> links += Suggestion("Navigate to ${p.name}".take(40), "navigate", args = buildJsonObject {
                    put("lat", JsonPrimitive(p.lat)); put("lon", JsonPrimitive(p.lon)); put("name", JsonPrimitive(p.name)) }) }
                continue
            }
            if (o.action == "osm.add") { str(data["url"])?.let { site(it) }; continue }
            when {
                o.action == "filesystem.search" && canOpen(o.device) -> (data["files"] as? kotlinx.serialization.json.JsonArray)?.take(3)?.forEach { f ->
                    str((f as? JsonObject)?.get("path"))?.let { file(o.device, it) } }
                o.action.startsWith("filesystem.") && o.action in OPENS_PATH && canOpen(o.device) -> str(data["path"])?.let { file(o.device, it) }
                o.action == "random.generate" && canOpen(o.device) -> str(data["path"])?.let { file(o.device, it) }
                (o.action == "email.saveattachments" || o.action == "message.saveattachments") && canOpen(o.device) -> str(data["saved"])?.lineSequence()?.firstOrNull()
                    ?.takeIf { str(data["saved"])?.contains('\n') == false }?.let { file(o.device, it) } ?: str(data["folder"])?.let { file(o.device, it) }
                // "Save" (owner: "can I download files from matrix?"): under a chat's file list.
                o.action == "message.attachments" && (str(data["count"])?.toIntOrNull() ?: 0) > 0 -> {
                    val n = str(data["count"])?.toIntOrNull() ?: 0
                    val chat = str(data["chat"])
                    if (chat != null && links.none { it.action == "message.saveattachments" }) {
                        links += Suggestion("Save the newest", "action", device = o.device, action = "message.saveattachments",
                            args = buildJsonObject { put("chat", kotlinx.serialization.json.JsonPrimitive(chat)) })
                        if (n > 1) links += Suggestion("Save all ${minOf(n, 10)}", "action", device = o.device, action = "message.saveattachments",
                            args = buildJsonObject { put("chat", kotlinx.serialization.json.JsonPrimitive(chat)); put("name", kotlinx.serialization.json.JsonPrimitive("all")) })
                    }
                }
                // "Save all" (owner: pill buttons to save the attachments of the email it read).
                (o.action == "email.read" || o.action == "email.attachments") && ((str(data["attachmentCount"]) ?: str(data["count"]))?.toIntOrNull() ?: 0) > 0 -> {
                    val id = str((data["email"] as? JsonObject)?.get("id")) ?: str(data["id"])
                    val n = (str(data["attachmentCount"]) ?: str(data["count"]))?.toIntOrNull() ?: 0
                    if (id != null && links.none { it.action == "email.saveattachments" })
                        links += Suggestion(if (n > 1) "Save all $n" else "Save attachment", "action", device = o.device, action = "email.saveattachments",
                            args = buildJsonObject { put("email", kotlinx.serialization.json.JsonPrimitive(id)) })
                }
                o.action == "web.search" -> (data["sites"] as? kotlinx.serialization.json.JsonArray)?.forEach { e ->
                    ((e as? JsonObject)?.let { str(it["url"]) } ?: str(e))?.let(::site) }
            }
        }
        // Copy pills (owner): what a generator made (password, uuid, name …), copied as is.
        val copies = outcomes.filter { it.ok && it.action == "random.generate" }.mapNotNull { o ->
            val text = str(o.data?.get("copy"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val many = '\n' in text
            val copy = Suggestion(if (many) "Copy all" else "Copy", "copy", args = buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(text)) })
            // Save as file (owner: "when needed"): several values, or a long one.
            val kind = str(o.data?.get("kind"))?.replace(Regex("[^A-Za-z0-9]+"), "-")?.trim('-')?.ifBlank { null } ?: "generated"
            if (many || text.length > 64) listOf(copy, Suggestion("Save as file", "save", args = buildJsonObject {
                put("text", kotlinx.serialization.json.JsonPrimitive(text + "\n")); put("name", kotlinx.serialization.json.JsonPrimitive("$kind.txt")) }))
            else listOf(copy)
        }.firstOrNull().orEmpty()
        // web.read: the page itself (its url is the action's argument).
        steps.flatMap { it.actions }.filter { it.action == "web.read" }.forEach { a -> str(a.args["url"])?.takeIf { it.startsWith("http") }?.let(::site) }
        val replies = d.replies.map { it.trim() }.filter { it.isNotEmpty() && it.length <= 40 }.distinctBy { it.lowercase() }.take(4)
            .map { Suggestion(it, "reply") }
        // Text Jav wrote for the owner (owner: "compose a message …" should get a Copy pill): the answer without its lead-in.
        val composed = if (copies.isEmpty() && COMPOSE.containsMatchIn(heardTextNow)) composedText(d.say)?.let { text ->
            listOf(Suggestion("Copy", "copy", args = buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(text)) }))
        }.orEmpty() else emptyList()
        val specific = if (copies.isEmpty() && composed.isEmpty()) specificValue(heardTextNow, d.say, outcomes)?.let { v ->
            listOf(Suggestion("Copy", "copy", args = buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(v)) }))
        }.orEmpty() else emptyList()
        val top = links.take(3) + copies + composed + specific
        return top + replies.take(6 - top.size)
    }

    /**
     * Something specific read out (owner: "when I ask it to read something specific, like a 2FA code, a copy pill should
     * appear"): a one-time code a result named (SMS `code`) that the answer says, else, when the owner asked for a code,
     * link, email address or phone number, the one value of that kind in the answer.
     */
    private fun specificValue(heard: String, say: String, outcomes: List<ActionOutcome>): String? {
        fun codes(e: kotlinx.serialization.json.JsonElement?): List<String> = when (e) {
            is JsonObject -> listOfNotNull(jstr(e["code"])) + e.values.flatMap(::codes)
            is kotlinx.serialization.json.JsonArray -> e.flatMap(::codes)
            else -> emptyList()
        }
        val digits = say.replace(Regex("(?<=\\d)[ -](?=\\d)"), "")
        outcomes.filter { it.ok }.flatMap { codes(it.data) }.distinct().firstOrNull { it in digits }?.let { return it }
        // A code read out of a message the owner asked to read (owner: "check the first few, read as they are" → a 2FA code, no
        // Copy pill): the answer naming a code after a mail / chat / SMS read counts as asking for it.
        val readMessage = outcomes.any { it.ok && it.action in setOf("email.read", "message.readchat", "android-message.list", "email.viewemails", "message.viewchats") }
        val kind = SPECIFIC_ASK.find(heard)?.value?.lowercase()
            ?: (if (readMessage && SAY_CODE.containsMatchIn(say)) "code" else null) ?: return null
        val isCode = !Regex("link|url|mail|phone").containsMatchIn(kind) && (kind != "number")
        val pattern = when {
            kind.contains("link") || kind.contains("url") -> Regex("""https?://[^\s)\]]+""")
            kind.contains("mail") -> Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
            !isCode -> Regex("""\+?\d[\d ()-]{5,}\d""")
            else -> Regex("""(?<![\w-])(?=[A-Za-z0-9]*\d)[A-Za-z0-9]{4,30}(?![\w-])""")
        }
        val src = if (isCode) digits else say
        val found = pattern.findAll(src).map { it.value.trimEnd('.', ',', '!', '?') }.distinct().toList()
        return found.singleOrNull()
    }
    private val SAY_CODE = Regex("""\b(2fa|otp|pin|passcode|(verification|login|log-in|sign[ -]?in|access|security|confirmation|auth\w*|one[ -]time|acces) code|code)\b""", RegexOption.IGNORE_CASE)
    private val SPECIFIC_ASK = Regex("""\b(2fa|otp|(verification|login|sign[ -]?in|security|confirmation|auth\w*|one[ -]time|tracking|order|booking|reference|promo|discount|coupon) (code|number)|code|pin|link|url|e-?mail address|phone number|number)\b""", RegexOption.IGNORE_CASE)

    /** Runs an "action" suggestion pill (open a found file on its device). */
    suspend fun runSuggestion(s: Suggestion): ActionOutcome? {
        val dev = s.device ?: return null; val action = s.action ?: return null
        log(LogLevel.INFO, "suggestion: $action on $dev")
        return act(PlannedAction(dev, action, s.args ?: JsonObject(emptyMap())))
    }

    /** window.list for the model: one short line per window, visible ones first (owner: "close all my windows"). */
    private fun windowSummary(data: JsonObject?): String? {
        val wins = (data?.get("windows") as? kotlinx.serialization.json.JsonArray) ?: return null
        val current = (data["current"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
        fun JsonObject.s(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        val rows = wins.mapNotNull { it as? JsonObject }.map { w ->
            val desks = (w["desktops"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull() }.orEmpty()
            val min = w.s("minimized") == "true"
            val here = current == null || desks.isEmpty() || current in desks
            Triple(!min && here, w.s("app"), w.s("title").take(60) + (if (min) " (minimized)" else "") + (if (!here) " (desktop ${desks.joinToString()})" else ""))
        }
        if (rows.isEmpty()) return "no windows open"
        val visible = rows.filter { it.first }; val other = rows.filter { !it.first }
        return "${rows.size} windows. Visible: " + visible.joinToString("; ") { "${it.second}: ${it.third}" }.ifEmpty { "none" } +
            (if (other.isEmpty()) "" else ". Not visible: " + other.joinToString("; ") { "${it.second}: ${it.third}" })
    }

    private fun compact(d: Decision): String {
        // Without the "reasoning" key at all: an empty one in the history taught the model to leave it empty.
        val o = BrainJson.encodeToJsonElement(Decision.serializer(), d) as JsonObject
        // Replies are for the app's pills only: not kept in the history.
        return JsonObject(o - "reasoning" - "replies").toString()
    }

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

/** The device name a brain uses for its own actions (conversation.reset). */
private const val SELF = "self"

/** "for 10 minutes", "an hour", "half an hour", "2 hours", "a day" → minutes; null = no time said. */
internal fun quietMinutes(text: String): Double? {
    val m = QUIET_TIME.find(text) ?: return null
    val n = m.groupValues[1].lowercase().replace(',', '.').let { w ->
        w.toDoubleOrNull() ?: when (w.trim()) {
            "a", "an", "one" -> 1.0; "two" -> 2.0; "three" -> 3.0; "four" -> 4.0; "five" -> 5.0; "ten" -> 10.0
            "fifteen" -> 15.0; "twenty" -> 20.0; "thirty" -> 30.0; "forty-five", "forty five" -> 45.0
            "half a", "half an" -> 0.5; else -> return null
        }
    }
    val unit = m.groupValues[2].lowercase()
    return n * when { unit.startsWith("s") -> 1.0 / 60; unit.startsWith("h") -> 60.0; unit.startsWith("d") -> 1440.0; else -> 1.0 }
}
private val QUIET_TIME = Regex("""\b(\d+(?:[.,]\d+)?|an?|one|two|three|four|five|ten|fifteen|twenty|thirty|forty[- ]five|half an?)\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?)\b""", RegexOption.IGNORE_CASE)

/** "30", "30s", "2 minutes", "1m30s", "1.5 h" → seconds; null if it isn't a time. A bare number is seconds. */
internal fun parseSeconds(text: String): Double? {
    val t = text.trim().lowercase()
    if (t.isEmpty()) return null
    t.replace(',', '.').toDoubleOrNull()?.let { return it.takeIf { v -> v >= 0 } }
    val parts = Regex("""(\d+(?:[.,]\d+)?)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)(?![a-z])""").findAll(t).toList()
    if (parts.isEmpty()) return quietMinutes(t)?.times(60)
    return parts.sumOf { p ->
        val v = p.groupValues[1].replace(',', '.').toDouble()
        when (p.groupValues[2].first()) { 'h' -> v * 3600; 'm' -> v * 60; else -> v }
    }
}

/** The workflow name closest to what was heard: the same letters, one holding the other, else a few letters off. */
internal fun closestName(said: String, names: List<String>): String? {
    fun norm(s: String) = searchKey(s)   // case, spaces, symbols, accents, "&" / "and" don't matter (owner)
    val q = norm(said).ifEmpty { return null }
    names.firstOrNull { norm(it) == q }?.let { return it }
    names.filter { norm(it).contains(q) || q.contains(norm(it)) }.singleOrNull()?.let { return it }
    fun dist(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
    val scored = names.map { it to dist(q, norm(it)) }.sortedBy { it.second }
    val top = scored.firstOrNull() ?: return null
    if (top.second > maxOf(2, q.length / 3)) return null
    if (scored.getOrNull(1)?.second == top.second) return null   // two as close: ask
    return top.first
}
