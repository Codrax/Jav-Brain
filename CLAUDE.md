# Jav-Brain

Part of **Jav** ("YOU-DEVICE"). The supervisor: reads the VPU's realtime text, decides if it was meant for
Jav, acts on devices through the proxy, tells the output what to say. Architecture: `../CLAUDE.md`. API: **PROTOCOL.md**.

## Layout
```
core/            KMP (jvm + android). No UI.
  src/commonMain   BrainConfig, Protocol, Supervisor (the loop), PromptBuilder (prompt + GBNF grammar + parser),
                   Llm (interface, ChatML), OpenAiLlm, Ports (DeviceGateway / SessionControl / OutputSink),
                   Knowledge, Tools (DeviceInfo, action arg hints), Readable (results for the model), BrainServer
  src/jvmShared    plain folder compiled into jvmMain AND androidMain: LlamaNative + LocalLlm (JNI), CapClient + ProxyKnowledge,
                   BrainLink (this Jav as a proxy device), BrainRuntime (the wiring every host uses: proxy, link, knowledge, server)
native/          CMakeLists.txt + jni/jav_llama.cpp; llama.cpp is a submodule pinned to b13709
debug-ui/        BrainDebugScreen (Dashboard / Settings / Logs via DebugTabs), config editor
app-desktop/     CLI + --debug-ui, --say, --bench, --fake-devices, --render-png
android-host/    Android library: BrainHolder, the native build (NDK, NPU), used by app-android and the Javy app
app-android/     BrainService (FGS) on top of android-host; debug = DebugActivity, release = LauncherActivity
models/          GGUF, not committed (scripts/fetch-models.sh). bench/ test utterances.
```

## Commands
```bash
./gradlew :core:jvmTest
./gradlew :app-desktop:runDebug
java -Djava.library.path=app-desktop/build/native -cp "$(./gradlew -q :app-desktop:printClasspath)" jav.brain.desktop.MainKt --models models --fake-devices --bench bench/utterances.txt
./gradlew :app-android:installDebug :app-android:pushModel
adb forward tcp:17740 tcp:7740   # then the phone's API is on localhost:17740
```

## Decisions
- **Works in steps, like an agent** (owner's call: "think, run stuff, wait, query, run more, talk to itself, only
  then talk, with occasional updates"). Each step is one model call; `then: continue` runs the step's actions
  and feeds the results back ("Results: …") for another step, up to `maxSteps` (6). A continue step's `say` is a
  progress update (OutputDirective kind `update`), the last step's is the `answer`. Failed actions come back as
  FAILED: the model may try another way, and a failure never ends silently. Turn.steps holds every step (the
  debug UI shows them in a collapsed "Thinking · n steps" panel). `then` comes before `say` so an early-spoken
  say is already known to be an update or the answer.
- One model call per step writes `{addressed, reasoning, intent, possible, then, say, actions}`, constrained
  by a GBNF grammar whose device/action names are the ones the proxy lists right now. Generation stops at
  `"addressed": false`. **Reason first, then answer** (owner's call): `reasoning` (12–300 chars) says what's
  asked, what the context says and which action fits or that none does. `possible: false` → the grammar only
  allows `actions: []` (no substitute action, e.g. opening an app when asked to close it); the say explains.
  Reasoning is shown in the debug UI and kept out of the history (an empty one in the history got copied).
- Greedy grammar sampling checks only the best token against the grammar (full vocabulary pass only when it's
  rejected): 17 → 75 tok/s on the GPU with Qwen's 248k vocabulary. Turns with reasoning: 0.8–1.6 s (4B, GPU).
- `say` is spoken as soon as it's complete in the stream (actions still generating), but only for final text.
- Speculative start on the live text at `speech_end`; the final transcript confirms or restarts. Nothing is
  said or done on unconfirmed words.
- Prompt caching (native): state after the system prompt + state after the whole last prompt. History is kept
  exactly as sent (with "Now: …"), past assistant turns rendered with the same empty think block, overheard
  (not addressed) turns stay in the history, and the history is trimmed by half at once: all so the next
  prompt starts with the cached text. Facts live in the system prompt. Snapshots (not KV trimming) because
  Qwen3.5 is hybrid/recurrent.
- **Conversation compression** (ConversationMemory): before every model call the conversation is fitted to
  contextSize − maxTokens − system − new message. Older exchanges become one line each in a summary message
  ("Owner: … → Jav: … (did: …)", overheard ones shorter), half the exchanges at a time (cache-friendly), the
  oldest summary lines go last. Whole exchanges only (a transcript and its steps/results). Safety net: "prompt
  too long" from the model → everything into the summary and one retry. Defaults 8192 context / 400 tokens a
  step; configs with the old 4096 / 256 are upgraded on load (`BrainConfig.upgraded`). 28 turns in a 3072
  context: no errors.
- Small-model lessons: examples are copied closely (word for word, even), so only show examples for devices
  that exist and no "I can't…" examples (the 2B then refused what it could do); results go back as words with
  units ("memory free: 7.0 GB"), not raw JSON bytes; "Java" must be listed as NOT the name; arguments with
  fixed values (media.key) are enum-constrained in the grammar.
- Model choice (owner's session, bench/conversation.txt): the **2B** is fine for addressed/not and simple
  commands but loses the thread with context, refuses or invents. The **4B** handles follow-ups, recall,
  general questions and device results (3–4 s a turn on the PC CPU). PC default = 4B when present; the phone
  stays on 2B for speed. Ollama's qwen3-vl:8b always "thinks" (think:false ignored in Ollama 0.33.3): unusable.
  Letter counting fails on all of them.
- A failed action is always said out loud: one short extra model round with the error (no retries allowed),
  else "Sorry, that didn't work: <error>". `launch.app` args are grammar-constrained to `{name}`.
- The grammar always allows `actions: []`, so a missing capability can be said; the 4B still reached for the
  nearest action (opened an app when told to close it). Guard: close/quit/kill words + an open action → dropped.
- **Reset**: the brain lists itself as a device "this Jav" with `conversation.reset` (any phrasing: reset, start
  over, forget/clear this chat); the conversation is cleared after that turn, long-term knowledge stays.
  `knowledge.forget` is guarded: only with "forget/remove/delete" + a word of that fact; a blocked one that mentions
  the chat/conversation becomes a reset ("clear your memory of this chat" deleted a real fact once).
- Recall: each turn carries "Said earlier in this conversation: …" (or "just started"); no recall examples (the 2B
  repeated their answers). The 2B still sometimes ignores follow-ups without the name right after a reset.
- Claims without actions ("Calling…", "Checking…", "I'll try again") are replaced in code (Supervisor.guard).
- The model never sees shell, file write/delete, package or service changes (ActionHints.hidden): a 4B
  improvised `process.run "dial …"`. Clients calling the proxy directly still can.
- Per-turn context: "The owner is talking to you on <device>": VA's deviceId on the event ("samsung SM-S911B",
  "codrut-desktop"; typed input = this brain's deviceId) matched to a proxy device by name, hardware name or uuid.
  Rule: the named device, else the one they're talking on (examples name their device so they don't teach a
  default). `bench/device.txt` uses "@device: …" lines. "The wake word was heard in this" when a VA wake event falls inside the utterance's audio
  (the name is often garbled: JV, Jeff, Javi), time, "you last spoke N s ago" (follow-ups without the name count), and "Devices now"
  (online + what's playing via media.info, fetched in parallel at wake, cached 5 s).
- Proxy certificate: pin `capFingerprint`; empty = trust the first one seen this run (logged with the value to pin).
- Knowledge: hash check on every prompt via the proxy (`GET /knowledge?hash=`), last copy persisted. The
  knowledge server (Jav-Knowledge) shows up as a device of kind "memory": the model calls knowledge.remember on
  its own when the owner shares something worth keeping (rule + example), knowledge.forget on "forget …";
  get/list are hidden. Relative dates in saved facts are rewritten in code (RelativeDates: the 4B ignored the
  rule). Facts beyond 1/8 of the context are compressed by the model once per knowledge hash (KnowledgeDigest,
  persisted in brain-knowledge-digest.json / app storage); until it's ready, the newest facts that fit.
- **Other brains** are devices of the proxy (owner's call): each Jav links as a device (`BrainLink`: the device
  module's engine, identity in ~/.config/jav-brain or app storage/link, block for cap.conf in the debug UI) with
  capability `ai`: `ai.tell {text, from}` (becomes input "Message from Jav on …", grammar-forced addressed),
  `ai.ask {text}` (returns the answer), `ai.info`. Other Javs appear as devices of kind "Jav" (its own uuid is
  filtered out); the model messages them with `ai.tell`.
- **Who answers a shared wake word:** on a VA wake event the brain claims it at the proxy with the wake score
  (VPU passes it). Losing → the session is quiet: no thinking, no output, the VA session is ended. Proxy
  unreachable or alone → this brain answers.
- Context: `contextSize` 0 = auto: 16384 on the PC, 8192 on the phone (old saved 4096 → auto; the auto value is saved as 0). 12288 on the phone, so every action hint fits, got Javy killed by the low-memory killer (bigger cached prompt states): the prompt is shortened instead (`PromptBuilder.fitted`).
- Android: the model is NOT in the APK (1.3 GB); `pushModel` puts it in `/sdcard/Android/data/com.codrutsoft.jav.brain/files/models/`.
  App ID `com.codrutsoft.jav.brain` for debug and release. 4 threads (3–6 measured the same on the S23).
- Desktop GPU: `buildNative` builds llama.cpp with Vulkan when `/usr/include/vulkan/vulkan.h` and `glslc` exist
  (`-Pjav.cpu=true` forces CPU). `ModelConfig.gpuLayers` -1 = all layers on the GPU. On the owner's RX 6650 XT
  the 4B answers in ~1–2 s a turn (CPU: 3–4 s) and the system prompt is read in ~1 s (CPU: ~10 s).
  Android: see the NPU below.
- **Phone NPU** (S23 = Snapdragon 8 Gen 2, Hexagon v73): llama.cpp's Hexagon backend. Needs the Hexagon SDK 6.7.0.0
  (public GitHub release, unpacked to ~/.local/share/hexagon/6.7.0.0 or HEXAGON_SDK_ROOT), NDK 29 and the system
  CMake (≥ 3.22.2; the SDK's 3.22.1 is too old). Without the SDK the APK builds CPU-only. The DSP half
  (libggml-htp-v73.so) ships in the APK, extracted (useLegacyPackaging) and found through ADSP_LIBRARY_PATH; the
  manifest declares `uses-native-library libcdsprpc.so`. The NPU runs **Q4_0** (Qwen3.5-2B-Q4_0.gguf, pushModel).
  S23, 2B: CPU 112 / 17 tok/s (prompt / gen) → NPU 1810 / 35; in the app a turn takes ~2.4 s (CPU ~5 s), the system
  prompt ~1.9 s (CPU 7–10 s). `ModelConfig.processor`: auto | npu | gpu | cpu, a dropdown in Settings.
- **No system voice** (owner's call: speech-dispatcher / Android TTS were removed). The brain only emits
  directives (`outputUrl`, `/outputs`); speaking is the output module's job, built later.
- Ports: brain 7740 (HTTP API + `/vpu` WebSocket: the VPU connects, sends its events, gets extend / end back).
  VPU 7710, proxy 7720. The brain has no voice activation URL: session commands go back through the VPU.

- `gender` ("", male, female, neutral) adds one line to the prompt (how Jav refers to itself). Javy's Customize page sets it and `name`.
- `Supervisor.appActions`: actions the host app adds to "this Jav" (Javy: `app.settings`, `app.quit`; hints in
  Tools.kt). app.quit is guarded (QUIT_SELF): only for words about Jav itself ("close kcalc" made the 4B quit).
- `Supervisor.cancel()`: the owner closed Jav mid-request (Javy): each turn runs in its own job, cancelling it stops
  the model at the next token and any action calls still running; queued input is dropped and the session ignored.
- `CapClient.askTrust` / `BrainRuntime.start(askTrust)` / `BrainHolder.askTrust`: ask-first certificate mode for apps
  with a screen (Javy): unknown or changed proxy certificates are refused and reported. Null = trust on first use.
- `Supervisor.control()` lets the host app run a proxy action (Javy saves personality/facts with knowledge.set, hidden from the model).

- Wake referee **heat** (owner: the Jav talked to last wins): the claim sent to the proxy is wake score (0..1) + up to
  1.0 for recency, exp(−since last answer / 5 min) (`Supervisor.heat`). The proxy picks the highest.
- App actions take args (`appActions: Map<String, suspend (JsonObject) -> Unit>`): Javy adds app.quiet {minutes} and
  app.mute.

- **No repeated actions** (owner's bug: "call Alex", then "thank you" called Alex again: the 2B copied the action from
  the history). Prompt rule: actions in earlier messages are already done. Guard (`dropRepeats`): an action identical
  to one run in the last 10 minutes is dropped when the new words ask for nothing (no command verb: thanks, chat,
  questions), unless they say "again / one more time", or share a word with the action, its args or the request that
  ran it. A "Calling…" say on such words isn't spoken early. Bench: 2B and 4B, call → thanks → question → thanks: no repeats.

- **Who is who** (owner: the 2B said "My name is Codrut" when asked "what's my name?", and "Codrut" for "what's your
  name?"). Prompt: in transcripts I/my = the owner, you/your = Jav; in Jav's words the reverse; facts are about the
  owner. Code: "My name is X" (X not Jav) → "Your name is X" (`ownerNotMe`); "what's your name / who are you" answered
  without Jav's name → "I'm Jav." (and not spoken early). Bench with test facts: 4B right on all 7; 2B still wrote
  "My name is Codrut" for "what's your name?" (the code fixes it).

- **Models page** (owner): `ModelCatalog.forDevice("android-npu" | "android" | "desktop")`, first = recommended (phone NPU:
  2B Q4_0; PC: 4B Q4_K_M; 9B Q4_K_M among the PC's alternatives). `ModelStore` (jvmShared): resumable downloads from
  Hugging Face (`.part` + Range), delete, custom GGUF URLs (`custom-models.json`; deleting one forgets it). Javy shows it
  (Settings → Brain → Models); the standalone brain app doesn't have it yet. 4B on the S23's NPU doesn't fit: v73 gets one
  NPU session in llama.cpp, the whole 4B crashes it; 24 of 32 layers on the NPU = 127 / 11 tok/s (~8 s a turn) vs the
  2B's 3246 / 33.
- **Nearest-action grabbing** (owner: "take a screenshot" opened Jav's settings, twice; it "moved" a file by making an
  empty folder and named a screenshot that doesn't exist). `screenshot.save` and `filesystem.move` are visible now;
  `devices.capabilities` on "this Jav" lists everything each device can do (owner-only actions named as such); prompt
  rules: no unrelated substitute action, name only files/paths an action returned. Guard: app.settings needs a
  settings word (SETTINGS_WORDS).

- **Web search** (owner: every Jav looks things up, GET-based, engine picked in Settings): `WebSearch` — DuckDuckGo html
  (bot-blocks after ~6 quick queries → Wikipedia instead, said so), Wikipedia API (needs a named UA, "Jav/0.1 (local voice
  assistant)"), SearXNG (JSON), custom URL with %s, off. Mojeek (captcha) and Brave (429) refuse. "this Jav" gets
  `web.search` / `web.read`; "look up / search for / google …" with no action forces a search (SEARCH_ASK).
  `web.search` also fetches pictures (`WebSearch.images`: DuckDuckGo i.js with a vqd token, SearXNG images, else Wikipedia
  page images) into the outcome's `images`; Readable leaves them out of the model's prompt, Javy shows them.
- **Vision** (`screen.look {device, question}` on "this Jav", only when the model has a vision file): the target device's
  `screenshot.take` through the proxy → temp file → `Llm.see` (mtmd, a separate llama_context on the same model; the
  mmproj loads lazily, found next to the model as `<family>-mmproj*.gguf`; image tokens PC 1536, phone 768, phone on CPU).
  The Models page lists the vision file per installed model under "Image model". Untested end to end so far.
- **Unload when idle** (owner, for RAM/battery): `IdleLlm` frees the model after `unloadAfterMin` idle minutes (0 = never)
  and reloads it on the next request; the VPU has the same (`IdleSpeechToText`). Javy: Settings → Free memory when idle.
- Never rebuild `:app-desktop:jar` / jvmJar / buildNative while the owner's PC Javy runs: it loads
  `core/build/libs/core-jvm.jar` and `app-desktop/build/native/libjavllama.so` from here (a rebuild broke it once).
  Build into a scratch folder instead. Not even `:core:compileKotlinJvm` (it rewrote the class files under the owner's Javy:
  NoClassDefFoundError `Supervisor$cancel$2` on a tap, 2026-12-26); Android builds are fine; `:core:jvmTest` is NOT
  (it rewrote core-jvm.jar under a running Javy on 2026-12-26), nor is Jav-DCM's `:core:jvmTest` (Javy loads its jar too).
- **No model / Proxy Offload** (owner): `model.kind` "none" → Jav says "No model selected…" once per conversation, loads
  nothing. `model.offload`: "none" | "on" (Enabled: every model call goes to another Jav's `ai.complete` through the proxy;
  this device's model isn't loaded) | "available" (offload while a chosen Jav is online, else this device's model; also
  when the other Jav fails). `offloadJavs`: the chosen Javs (uuids, pills in Javy's Settings → Proxy Offload; empty = any
  online Jav; the first online one wins, looked up every 10 s). `OffloadLlm`; hearing, actions and the voice stay local.
  `ai.complete` always runs the receiving Jav's own model (no chains). The other Jav's prompt cache is evicted.
- **Files** (owner: "save the pictures in my Downloads", "create a text file" failed): `filesystem.create {path, text}` and
  `filesystem.download {url, to}` are visible (inside home, never overwrite). `url: pictures | picture:N` saves the last
  search's pictures (the model never sees the links). Guards: "look up …" without web.search becomes one (unless contacts /
  files / apps / browser are named: the 2B opened Google, or searched the contacts); "save the pictures" always means
  the search's pictures (the 2B saved Google's page, or made up a link).
- `clipboard.share {from}` (only that key: its hint once said "For: upload…" and the model wrote `for`); `from` matches a
  name, a kind (phone / PC / computer) or part of a name. `filesystem.read`, `ai.ask`, `ai.info` count as reads (always one more step).
- `clipboard.share {from?}` on "this Jav": the clipboard (text or image) of the device the owner is on → every other online
  device's clipboard.set. Android can't read images (Shizuku's command is text only).
- **Own words by text** (owner: on speaker Jav told itself what it had read, in a loop): a transcript or live text with ≥ 3
  words of which ≥ 60 % are in what Jav said in the last 45 s is its own voice and ignored (`echoText`), on top of the
  timing check (`isEcho`, which misses speech still playing). The phone's mic also cancels echo now (voice activation).
- **Offline** (owner: "even with no proxy, Javy should simulate the local device as a connected device"): hosts with
  device control in the same app (Javy) pass `BrainRuntime.start(localDevice = { engine })`; `WithLocalDevice` wraps the
  proxy: no proxy, or devices() fails (5 s) → the device list is this device alone and its actions run in-process
  (`DcmEngine.run`); online, everything goes through the proxy as before. Other devices need the proxy. LocalDeviceTest.
- **One request at a time** (owner: "a client should not do multiple requests at once": answers flashed, nonsense spoken).
  New words while a voice turn hasn't answered or acted yet (`Utterance.committed`) cancel it and both become one request
  (`submitTranscript`); transcripts already queued are merged; no speculative start while such a turn runs. Transcripts
  from a conversation Jav ended itself are ignored (`closed`). Short phrases Jav said in the last 15 s are its own voice.
- **Barge-in** (owner: stop the voice when I talk): a wake word while Jav speaks (unless its sentence has its name), or live
  words that share < 30 % of their words with what Jav is saying, send `stop`.

## Next
- Output module (port 7750?): Jav's own voice, done the owner's way. It should POST `/output/spoke` for echo suppression.
- Knowledge & personality sync server (links to the proxy as a peer with a `knowledge` capability, `knowledge.get {hash}`).
- Speaker ID from the VPU (owner vs guest) as an input to `addressed`.
- Faster generation on the phone (~10 tok/s): try a smaller model just for the addressed check, or ORT/QNN NPU later.
- `llama_batch_get_one`/`llama_decode` are deprecated in b13709: move to `llama_batch_ext` + `llama_process`.
- **Pairing** (owner: the password only once, never stored): `ProxyPairing.pair` logs in with the password and registers
  this Jav's link identity (`linkIdentity`, linkDir/brain.conf) + the app's device control (proxy ≥ 0.1.2). With no
  `capPassword`, CapClient logs in as that device (`deviceKey`, `/auth/device`, proxy ≥ 0.1.3). Configs that still have a
  password log in with it and re-register in the background as before. Javy: Save & connect → password popup.
- **Interrupt** (owner: no interrupting Jav while it works unless you say the wake word; `BrainConfig.interrupt`):
  "keyword" (default) | "anytime" | "never". While a request runs or Jav speaks (`busySpans`, judged at the middle of
  the words' audio), words are ignored and never shown as live text unless the setting allows them: "keyword" = a wake
  word heard while busy (not Jav saying its own name) opens it, stops the voice and drops an already answered turn
  (an unanswered one is joined); "anytime" = the old barge-in + joining; "never" = Jav finishes first. Words starting
  within 2.5 s of Jav starting work still join (a pause mid-sentence). Javy: Settings → Interrupt.
- Own voice: words written together but heard apart count ("WaterFox" said, "water fox" heard: it reopened Waterfox),
  live text is checked too, and an ignored transcript drops the speculative turn instead of answering its live text.
- **Built-in tools on "this Jav"** (owner: math, units, exchange rates, weather): `math.calc {expression}` (MathEval: symbols or
  spoken words, trig in degrees), `units.convert {value, from, to}` (UnitConvert, no money), `exchange.convert {amount, from, to}`
  (ECB rates via api.frankfurter.dev, cached 1 h) and `weather.get {place}` (Open-Meteo; empty place = `BrainConfig.location`,
  Javy: Settings → Location) in Online.kt; the last two only when web search isn't off. Guards: a calculation or a
  conversion answered without the tool is worked out in code and said ("That's 391.") unless the model's number is within
  0.5 %; no early or progress say for calculations; weather by web.search becomes weather.get; terminal.run needs command
  words, process.end needs kill/end/stop words. On the S23's 2B all five kinds picked the right action.
- **Reading pages** (owner: "it fails to read a lot of sites"): browser page-load headers, the article's text (JSON-LD
  articleBody, else the biggest article/main, menu lines dropped), Wikipedia and Stack Exchange through their APIs; a site
  that refuses gives its meta description, else an error telling the model to read another result or use the snippets.
  Still refused: AccuWeather (Ktor sends no Accept-Encoding), NYT, IMDb, Reddit.

- Interrupt **"add"** (owner: "Add information", "it's supposed to go fluidly"): words heard while a request runs never
  cancel or restart it, and a wake word doesn't either; they become one more step of the same turn ("the owner also said …:
  continue with it, or keep your answer if it's noise"). After the last step the turn shows as done but stays open while
  Jav speaks and ~3.5 s after (`awaitAdded`): words then continue it too. A final answer worked out while more words came
  in isn't spoken (the next step answers). `activeTurn` lets Javy keep that turn on screen across a new wake. Named search engine: "search Wikipedia / DuckDuckGo / SearXNG for …"
  uses that engine for that search (`WebSearch.namedEngine`). Wake referee: + up to 1.5 for the device used last (mouse,
  keyboard, touch), fading over ~2 min (`lastInput` from the host: PC = ext_idle_notifier_v1 Wayland client, phone =
  Shizuku `dumpsys power` lastUserActivityTime, else screen on and unlocked).
- **Interrupt fix** (owner: "Never" still got interrupted, and it said the old answer while doing the new one): the 2.5 s
  "pause mid-sentence" grace only holds while the request hasn't answered or acted (VPU segments are back to back, so a new
  sentence "started" when the request did). `interrupt` covers thinking and acting only; `interruptSpeaking` (default on)
  lets the owner talk over a finished answer (off = busy until the voice ends, as before). A new request's first words
  send `stop` for an older request's voice first. `IdleLlm.unloadNow()` (never under a running call).
- **Suggestion pills** (owner; `BrainConfig.suggestions`, default on): `Turn.suggestions` under a finished answer. Links built in
  code from what ran (filesystem.search files / a created, saved or listed path → `launch.open` on that device, when it has it;
  web.search sites (outcome `sites`, hidden from the model like `images`) and web.read pages → the link, named by the site's
  address (owner's pick), one per site), at most 3; then up to 4 replies the model writes as an optional last `"replies"`
  field (grammar-constrained, 1–32 chars, kept out of the history). Not a separate model call: that would break the
  conversation cache. 4B on 9 new questions: 2–3 fitting replies, none after a goodbye or a plain command. `runSuggestion`.
- **Generators** (owner: like math.calc): `random.generate {kind, count, length, chars, file}` on "this Jav" (`Generate.kt`, the OS's
  SecureRandom via expect/actual): password, uuid, text, number / pin, name / first / last name, city / country / place,
  language, color, word, coin, dice; `chars` any of lowercase / uppercase / both / numbers / symbols (a password has at
  least one of each kind asked for). `count` up to 1000; with `file` the lines go straight into a new file with
  filesystem.create on the device the owner talks on (else a computer), never through the model (100 passwords would
  never fit its output). "5-10" is a range, not 5 and −10.
- `filesystem.append {path, text}` (owner: "I asked it to add something to the file"): a line at the end of an existing text
  file inside home (DCM). Changing or removing lines in a file isn't possible yet (filesystem.read / write stay hidden).
- **Permissions** (owner: Disable / Ask / Enable, "they will not be visible if not toggled"): every device action is visible
  unless its device disables it (DCM `levels`, a disabled action isn't announced). Hidden only: screenshot.take (raw image),
  the knowledge file, ai.complete. Several filesystem.delete on one device become one `{paths: […]}` (one confirm popup).
- **Hidden actions, before the levels** (owner: "stop hiding so much stuff from the brain"): everything that reads is visible (window.list with a
  compact visible / not-visible summary, process.list, launch.list, services.list, filesystem.read, ai.ask / ai.info), and
  process.kill, filesystem.delete, filesystem.write too, each only on the owner's words for it (END / DELETE / WRITE_WORDS);
  never deleting home, a top-level folder or the root. Still hidden: process.run, packages, services.control, installing
  APKs, screenshot.take (raw image), the knowledge file, ai.complete. Results reach the model up to 2 500 characters.
  "Close all my windows": a window.close with match "all" becomes window.list first, then the model closes each visible app.

- **Workflows** (owner: named step-by-step routines; run, create, change, rename, duplicate, delete and export them by voice):
  the Jav-Workflows server is a proxy device (platform `workflows`, kind "the owner's workflows") whose `workflows.*` actions
  the model calls directly (hints in Tools.kt; `workflows.set` is the editor's and hidden). `workflows.run` hands the steps to
  `runWorkflow` (owner): each is a Step labelled "N. …" (`Step.label`, shown numbered in Javy's output, not spoken); exact
  action steps run directly without the model (device "" = the one the owner talks on / this Jav for its own actions); steps
  in words and IF go to the model (≤ 3 rounds each, with what ran so far); at the end the model reads the whole report and
  answers. Workflow steps don't count towards maxSteps. `workflows.export {name, path}` saves the file with filesystem.create on
  the device the owner talks on (else a computer; default ~/Downloads/<name>.json). `workflows.delete` needs delete words.
- **Waiting** (owner, with the calculators): `time.wait {seconds}` (≤ 1 h; "2 minutes", "1m30s" read) and
  `time.wait_until {condition, check?, device?, every?, max?}` on "this Jav": every `every` s (default 10) it reads `check`
  (or what's playing everywhere) and asks the model apart from the conversation, grammar-forced yes / no; up to `max` min.
- **Workflow edits** (owner's log: asked to add a first step, the 4B tried create on the taken name, renamed the workflow to
  "Wake PC temp", wrote "}}]," as a step number, moved to 0): `workflows.set` is visible (get, then set it whole); step
  numbers are digits and step text has no brackets in the grammar (`workflowGrammar`; whole saves may hold braces);
  position 0 = 1; a create on a taken name points to the step edits; `workflows.rename` needs rename words (RENAME_WORDS).
  One change = add_step / move_step / remove_step / change_step (owner: whole rewrites with set turned device actions into
  words; the server now keeps lines sent back unchanged). Import: the brain reads the file (filesystem.read on the
  device the owner talks on) and sends its text to workflows.import.
- **Run workflow directly** (owner's logs: the phone's 2B listed folders and apps, the PC's 4B opened kitty and typed
  "workflows run wake-pc"; "Wake PC" was heard as "WakeBC"): "run (my / the) X workflow" / "run workflow X" (RUN_WORKFLOW)
  becomes workflows.run on the closest name (`closestName`: same letters, one inside the other, else edit distance ≤ max(2,
  len/3), a tie asks) whatever the model planned; no server / no such name → said plainly, nothing done. Typing
  (input.text / input.key) into a terminal Jav opened in the last 2 min needs typing words (TYPE_WORDS).
- **Messages between Javs** (owner): a received ai.tell reaches the model as the plain request, as if said on this device
  (with "Message from Jav on …" the model acted on the sender's device); the sender is only `Turn.from`, a label in Javy.
  "Tell / ask / send a message to Jav on the computer / PC / phone (to) …" (TELL, TELL_DEVICE) goes straight to that Jav's
  ai.tell (ai.ask for "ask") without the model (the phone's 2B never managed it); no words → "What should I tell it?" and
  the next words within 60 s are the message (`pendingTell`).
- **Copy / Save as file pills** (owner): random.generate puts every value in the outcome's `copy` (hidden from the model like
  `sites`); its pills: "Copy" (one value) / "Copy all", plus "Save as file" (`save`, args text + name "<kind>.txt") when there
  are several values or one is over 64 characters. The app copies / opens its own save dialog. Text Jav wrote on request
  ("write / compose / draft a message, email, post, poem …", COMPOSE) gets a Copy pill with the answer minus its lead-in.
- **Background jobs** (owner: "a new type of process event": Jav starts it, answers, and speaks up again when it ends):
  a `download.start` that ran (the device answers within 5 s; done by then = no job turn; filesystem.download and
  download.download wait for the whole file and are hidden, pictures go through download.start) becomes a `BackgroundJob` (Protocol.kt, `Supervisor.jobs`, `GET /jobs`), polled with
  download.status every 1.5 s; `Turn.jobs` = the jobs a turn started or asked about (Javy draws their progress bars).
  When it ends: a turn of its own (source `job`, the active turn, Open / Show in folder pills) and it's said unprompted;
  Javy comes back on screen for it. "How's the download going?" → `jobs.list` on "this Jav": the bars of every download
  of the last hour show again (several at once). Another subject: a new turn, no bars.
  web.read lists a page's "Download links" (files only) so the model can find the file's address.
- **Lists** (owner: tasks / contacts / files were one long comma line): prompt rule, one item per line starting with "• ";
  spoken without the bullets (`spokenList`).
- **Reading pages, part 2** (owner: "it failed to read the CachyOS website"): pages are fetched with Java's own client
  (`fetchPage`, gzip, the page's charset): Ktor's CIO engine has no TLS 1.3 (cachyos.org failed the handshake). File links
  are found in the page's code too (CachyOS keeps its ISO links in JSON for a script). A page the plain fetch can't read
  goes through a headless browser (`WebSearch.renderer`): PC = the bundled chrome-headless-shell (`HeadlessBrowser`,
  `scripts/fetch-chromium.sh` into chromium/, not committed; `--dump-dom`, a plain Chrome user agent), phone = an
  off-screen WebView (`WebViewPage`, the rendered outerHTML). No renderer when the shell isn't there.
- **browser.open is for showing, web.read for reading** (owner: "it keeps using browser.open instead of its own headless
  browser": asked to find and download the Fabric loader jar, the 4B opened the page in the owner's browser, said "Reading the
  page…" and stopped). Guard: browser.open with no words for the browser (open, show me, go to, visit, browser…) becomes
  "this Jav" web.read and the turn continues; hint + prompt rule say so. A page with text but no file links that talks about
  downloads also goes through the headless browser (Fabric's button is built by script: fabric-installer-2.0.1.jar).
- **Memory without a proxy** (owner: "if no proxy server is defined, Javy should still be able to use memory, just local
  only. Same for personality"): no `capUrl` → `LocalKnowledge` (jvmShared): `personality.txt` + `facts.txt` in
  `<dataDir>/knowledge/`, the knowledge server's format; "this Jav" gets knowledge.remember / forget (`WritableKnowledge`,
  `Supervisor.localKnowledge`, which Javy's Customize page edits). With a proxy, the knowledge server as before.
- **Sending follows the level** (owner, 2026-12-27: "since ask can be defined server side, no need to confirm actions for
  send on the client anymore"; it used to be always confirmed): `prepareSend` only fills a send in; at Ask the server answers
  "CONFIRM: …" and `confirmSend` shows the whole draft (`sendText`, Javy: Send / Don't send), at Enable it goes at once. email.send to a name looks the address up with
  contacts.viewcontacts on every device that has contacts (several people → asks which). Hints for the new modules'
  actions (contacts.*, calendar.*event*, tasks.* = the CalDAV server's, email.*, message.*) are in Tools.kt.
- **"CONFIRM: …" from a screenless device** (Jav-Caldav, Jav-Email, Jav-Matrix run with `askThroughClient`): `act()` asks
  the owner with `confirmSend` (the same popup) and sends the action again with `_confirmed`; no screen / no = not done.
- **Workflow auto-run** (owner: "auto run … at times, explained naturally in words … the chatbot checks periodically", "pick
  on which AI devices"): the server keeps `auto {cron, enabled}` + `devices` (Javs' uuids). `workflows.schedule {name, when}`
  takes the owner's words (`Cron.fromWords`: "every weekday at 8 am", "every 15 minutes between 9 and 5", on / off / never);
  `workflows.devices {name, devices}` takes Jav names ("this Jav", "the phone") → uuids. Results reach the model as "runs
  automatically: Every weekday at 08:00" / "runs on: …" (`Cron.describe`). Every 15 s the brain checks the current minute
  (local time, once per minute) and queues the due workflows listing its own uuid as a turn of source "schedule"
  (`scheduleTick`). A workflow with devices runs by hand only on those Javs (else "I don't run X here…"). "Run X
  automatically every …" (SCHEDULE_WORDS) is never the direct run.
  Triggers instead of a time (owner): `on: "start"` (once, the first check after the brain starts: device on / Javy opened)
  and `on: "return"` (the owner back after `awayMinutes`, default 30, without input on this device: `lastInput`).
- **Pictures from pages** (owner: "it failed to just read the pictures from the <img> tag", "why go to other sites"): DuckDuckGo's
  image API now answers with a JS challenge (also refused headless, like Bing), so when a picture search gives < 4, the
  top result pages' pictures are used (`picturesFromPages`), then Wikipedia's. `web.read` gives a page's pictures too
  (`WebSearch.pagePictures`: <img> src / data-src / largest srcset, og:image, picture links in the page's code such as
  Pinterest's JSON; icons and logos dropped; size variants folded to the largest); with picture words a page with < 3
  goes through the headless browser (Cloudflare walls, script-built galleries). They become `lastPictures` (save with
  url=pictures) and the row of circles in Javy.
- **Notifications and recaps** (owner: "Jav will analyze the contents of the bucket … when … the owner is available … on the
  phone a summary notification … 'check for notifications' or 'give you a recap/summary'"): the proxy's bucket (Jav-CAP:
  what the email / Matrix modules push) through `BrainNetwork.notifications` / `clearNotifications` (CapClient).
  `notifications.check` on "this Jav" lists them as lines and clears them (the owner hears them now); RECAP_ASK words
  ("check my notifications", "recap", "what did I miss", "give me a summary") force it (`recapAsked`). Back after
  `awayMinutes` (`ownerReturned`, from `lastInput`) with some waiting: the PC gets a turn of source "recap" (said, Javy on
  screen); a host with `recapNotify` (Javy's phone: BrainHolder.recapNotify) gets one summary notification instead.
  `recapOnReturn` switches it off. NotificationsTest.
- **Email attachments** (owner: "tell me how many attached files it has … ask what the attachments are … save them … attach
  'file' to the email I am sending"): email.read gives attachmentCount + name / type / size (the hint: say the count);
  `email.attachments` lists them; `email.saveattachments {email, name?, to?}` gets the files (base64) and `saveAttachments`
  writes them with filesystem.create (base64) on the device the owner is on, ~/Downloads by default, never over a file
  ("a (2).pdf"); the model sees the paths only. A "Save all N" / "Save attachment" pill under an email with files.
  email.send / reply `attach`: names or paths, found (filesystem.search) and read (filesystem.read) on the owner's device,
  sent as `files`; the confirm popup lists them ("Attached: …").
- **Download addresses** (owner: "failed … downloading a minecraft server jar": mcjars.com's button had no file name, so no
  "Download links", and the 4B guessed purpurmc.org paths, 404 twice): `fileLinks` also takes /download paths, `download`
  attributes and "Download" buttons; download.start to an address no web.read / web.search showed (`seenLinks`) and the owner
  didn't say fails with "never guess one: web.read the download page" (`UNSEEN`).
- **Opening files and folders** (owner: "refuses to open a file or a folder, instead opening gwenview by itself … and other
  random apps"; the 4B launched gImageReader / Kitty, tried browser.open file://…, said "I can't open local files"):
  `launch.open {path}` has a real hint and launch.app says it's never for files. Guard: "open / show the file, folder,
  picture, my Downloads…" (OPEN_FILE, not "with / in <app>") turns launch.app into launch.open on the file the last file
  action returned (`lastPath`, 15 min; "open it / that" 3 min) or the folder named (~/Downloads…), and browser.open
  file://… into launch.open on that path. OpenFileTest.
- **PDFs and pictures** (owner: "read PDFs alongside images", "I told it to analyse a picture and it told me it can't"):
  `filesystem.read` of a PDF gives its text (`pdfRead` → `PdfText`, jvmShared, JDK only: objects + object streams,
  FlateDecode, Tj / TJ / ' / ", ToUnicode bfchar / bfrange; scanned pages have none), up to 12 000 characters.
  `picture.look {path, question}` on "this Jav" (with a vision file, like screen.look): a file on the device the owner is on
  (filesystem.read), a web link (`fetchBytes`) or picture:N of the last search → `Llm.see`; a PDF there is read as text.
  Guard: "analyse / describe / look at / what's in the picture / it" with no look planned → picture.look on the picture a
  file action just returned (`lastPath`), else the search's first. PdfTextTest, OpenFileTest.analyseThePicture.
- **Forgiving names** (owner: "and and & are the same thing, spaces don't matter …"): `searchKey` / `searchWords` (SearchKey.kt,
  the same rule as jav.dcm.SearchText in the modules) for workflow names (`closestName`) and the contact lookup behind
  "email Ana" (`contactEmails`).
- **Silencing the other Javs** (owner, 2026-12-27: "silence the other Javs for a certain time … only if the current state was not
  listening"; "you should be able to unmute"): `ai.quiet {minutes, from}` / `ai.unquiet {from}` on every Jav (BrainLink, hidden
  from the model). "Silence / quiet / mute the other Javs for N minutes" (QUIET_OTHERS; "the phone" etc. picks some) calls it on
  each other online Jav directly, no model; one that is listening (a session open), thinking or speaking refuses
  (`quietFromPeer`), and Jav says which went quiet and which were left on. No time → "For how long?" (the next words in 60 s).
  "Unmute / unsilence the other Javs" (UNQUIET_OTHERS) ends their timers (`unquietFromPeer` → the host's `app.unquiet`; Javy:
  endQuiet). QuietOthersTest.
- **Voice notes** (owner, 2026-12-27; recorded by Javy's `voice` capability): voice.record → a `BackgroundJob` of kind "recording"
  (voice.status every 1 s; `startedAt` follows the device's own seconds, so Javy's timer has no clock skew), voice.stop / discard end
  it, voice.transcribe → kind "transcribe" (voice.transcribestatus every 1.5 s; said when it ends with an Open pill on the .txt).
  "Play / open the voice note / recording" (PLAY_NOTE) → launch.open on the last saved note on its device (owner: "just open it as a
  normal file"). VoiceNotesTest.
- **Matrix files** (owner: "can I download files from matrix?"): `message.saveattachments` goes through `saveAttachments` like
  email's (filesystem.create on the owner's device, ~/Downloads, never over a file); "Save the newest" / "Save all N" pills under
  message.attachments; one saved file gets an Open pill, several the folder.
- **SMS codes** (owner: "I received a 2fa code … give it to me"): android-message.list has a real hint (from, search, minutes,
  limit; results say "3 min ago" and `code`). "2FA / verification / login code / the code I just got" (CODE_ASK) with no message
  read planned → android-message.list {minutes 30, limit 5} on the phone (`codeAsked`), then the model reads out the code. SmsCodeTest.
- **Copy what was asked for** (owner: "when I ask it to read something specific, like a 2FA code, a copy pill should appear"):
  `specificValue` → a "Copy" pill: a result's one-time `code` the answer says, else, when the owner asked for a code / PIN /
  tracking or order number, link, email address or phone number, the one value of that kind in the answer (none if several).
  Also without code words in the request: after a mail / chat / SMS read, an answer that names a code (SAY_CODE) gets the pill
  (owner: "check the first few, read as they are" read out a 2FA code with no Copy button).
- **Voice notes by words** (owner: "it starts the record then immediately stops it"; "on my phone" got "Recording started" after
  an SMS read): `voiceAsked` on every step: voice.stop only on stop words (REC_STOP), voice.discard only on discard words;
  "start recording / record a voice note" (REC_START) = voice.record on the device named (phone / computer) or the one talked on,
  and the turn ends there; no device with voice.record → said plainly, nothing run.
- **Latest = the newest few** (owner: "check my latest emails for a login code" searched for "login code"; "latest emails does not
  mean search all of them"; "generally true when asking for codes, sms, message, anything really"): `latestAsked` on every step for
  the message lists (`LIST_READS`: email.viewemails, message.viewchats, android-message.list): "latest / newest / recent / last …
  emails / messages / texts / chats" drops the model's word search unless the owner asked for one (SEARCH_WORDS: search, about,
  containing, subject …) and sets a limit (5, 10 for a code); a code expression ("login code", "2FA", "verification") is never a
  search. `codeMailRead`: after the list, a code ask reads the newest email whose subject (else sender) looks like a code mail
  (CODE_SUBJECT). viewemails already logs in and reads the server every time (no cache). LatestMailTest.
- **Clear the conversation after** (owner: "after a long while the context should be cleared … 10m, 30m, 1h, 2h, 5h, …"):
  `BrainConfig.forgetAfterMin` (0 = never, the default); a request coming more than that after the last one ended starts with
  `memory.clear()` (knowledge stays). Javy: Settings → Clear the conversation after.
- Voice notes are saved as m4a / mp3 (Javy): a recording job follows `last_note` / voice.stop's `path` by name without extension.
- **Here first** (owner: "it keeps trying to transcribe on the phone … it should not do actions on another device if they are
  available here and I did not mention (or it's not in the context) to use that device"): `preferHere` on every step (not
  workflow steps): an action planned on another device that the device talked on also has moves here, unless the words name a
  device kind or that device, its arguments hold a file that device returned (`pathsOn`, recording jobs), or it's media / volume
  (they follow what's playing). PreferHereTest.
- email.send / reply carry `assistant` = `config.name` (else "Jav") for the email module's footer (owner: "Email sent by [assistant
  name], Get your own Jav Assistant from https://go.codrutsoft.com/jav").
- **Playing / viewing = opening the file** (owner: "play my latest note" pressed play on the phone's music, then it typed
  "pavucontrol &" in a terminal; "playing an audio file or viewing an image means opening the file"): OPEN_FILE also takes play /
  view / watch / listen to + note / audio / video / picture …; launch.app, media.key (only for an audio / video / picture file) and
  input.* become launch.open on the file just named, input.* is dropped. PLAY_NOTE with no recording this run asks voice.status on
  the device talked on first (`lastVoiceNote`, the newest note in its folder) and opens that. PreferHereTest.playingANoteOpensIt.
- **Partly its own words** (owner: "even on laptop it can hear itself when talking … if the voice message does not really make
  sense to the context and it repeats words from itself, don't process it"): `partEcho` on transcripts and live text without a
  wake word: a run of 4 words (or 3 with two of 3+ letters) that Jav said in the last 45 s, or ≥ 35 % of the words, flags it.
  At most one other word → ignored; else the turn's context says "Part of this repeats what you just said aloud (…): it may be
  your own voice … unless it clearly is the owner talking to you and fits the conversation, addressed is false". PartEchoTest.
- **Signatures** (owner, 2026-12-27: toggles, not editable, all on by default): `signSms` / `signMessages` add "\n(sent by Jav
  Assistant)" to android-message.send / message.send (`signed`); `signEmail` false sends `footer: false` to the email module.
- **Places** (owner: "pizza places that are open nearby", "is La Pronto open", "the address of the Polytechnic University"):
  `places.search {query, near?, open?}` / `places.info {name}` on "this Jav" (`Places.kt`): Overpass around the owner (location.get
  on the device talked on, then other devices, else `config.location` geocoded) at 1.5 / 5 / 15 km on name, cuisine and the KINDS
  synonyms; named places by Nominatim, then Photon (English names). `OpeningHours` reads the common opening_hours forms (open now,
  until when). The outcome's `places` (hidden from the model) is drawn by Javy as a map + pills; one place → a "Navigate to" pill.
  Guards: "tell me more about X" with X just listed → places.info; nearby asks the model sent to web.search / browser → places.search.
- **OpenStreetMap edits** (owner: a photo of the hours + name and address typed → "add it to OSM", "a popup … edit it … before
  pressing send"): `osm.add` (`OsmEdit.kt`, API 0.6: changeset, node, close) only after `confirmOsm` (Javy's editable popup) says
  Send. Sign-in is OAuth2 PKCE with Jav's own OSM app (`OsmEdit.CLIENT_ID`, hard-coded for every Jav, owner), redirect http://127.0.0.1:7740/osm = the brain's `GET /osm`, which finishes it (`osmToken`). Not tried live.
- **Attachments** (owner: the + button): `input(text, attachments)`; the model reads "Attached: …" with paths (`Turn.attachments`);
  filesystem.read / picture.look of an attachment are served from this device (`readLocal`).
- email.delete / message.delete (owner: "make it no by default"): off in Jav-DCM's levels, need delete words (DELETE_WORDS).
- weather.get puts `weather` (WMO code, day / night, temperature) in the outcome: Javy draws the sky icon.
- **Places, any plan** (owner: "it fails to do lookups or anything map related": the 4B planned screenshot.save and said "Found a
  few places near you" with nothing found): `placesAsked` turns any places question (nearby / near X / address of / "is X open" /
  find + a kind of place; not recipes, files, the web…) into places.search / places.info whatever was planned, once per request.
- **Fast simple tasks** (owner, 2026-12-27: "super-fast question map … work without a model loaded … template answers … a few
  variations … run actions and save the result of each … then do something with that"): `FastTasks.kt`. A request that is
  *entirely* one of the English phrasings (after the name, "please", "on the phone" which picks the device) of a switched-on
  category is answered before the model (`fastTask` in handle, also with no model): its actions go through `act` (levels, Ask
  popups, jobs), the answer is a random template filled from the results; chains like check email = viewemails unread → email.read
  for each (title + text in numbered step labels, the count said). Only typed, after a wake word or in an open conversation; live
  text waits for the transcript. Categories (`FastTasks.CATEGORIES`): time, places, calc, weather, filesearch, fileopen, sendemail,
  checkemail, sendmessage, checksms, sendsms, call, recordstart / status / stop, transcribe, tell, lock, sleep, poweroff, usage, url,
  clipboard, music, openapp, screenshot. `BrainConfig.fastTasks` (id → on); missing = `Supervisor.fastDefault` (the host: Javy on
  phones and low-end PCs). No device for it → the model. FastTasksTest.
- **Search range** (owner: "it keeps finding things like 300 km away … nearby and in the area should limit the search radius … find the
  nearest = a few, not too far, sorted by closest"): places.search `within`: "nearby" (nearby / in the area / near X: at most 5 km,
  the name search bounded to that box, anything further dropped), "nearest" (nearest / closest: 1.5 → 30 km, the closest 5), "" (a
  named place anywhere, nearest first). Set by the guard, the model, or read from the owner's words (`placeScope`). "Tell me if the
  nearby X is open" = the nearby X's with their hours. Overpass 429 / 5xx → the same query on overpass.private.coffee.
- A named range ("within 100 km", "in a region of 20 km", "up to 5 miles away": `Places.rangeOf`, at most 200 km) becomes `within`
  in meters: circles up to it, nothing beyond. "Find an IKEA within 100 km" is a map search even though IKEA isn't a kind.
- Fast tasks match loosely (owner: "remove symbols, please, spaces, capitalization, 'Hey X', ', X' or any name calls"): `clean`
  drops Jav's names (and the owner's own name for it), "hey / ok + any name," at the start, ", Name" at the end (not in a message
  being sent), please / pls anywhere; a second try (`plain`) is lowercase with no symbols ("whats" = "what's").
- **"Call X" guard** (owner: "it sometimes fails when I say call, but dial works": the PC's 4B answered "I can't make calls" with the
  phone online): `FastTasks.callTarget` (call / phone / ring / dial X, give X a call; not "call it a day", "call me…") + no call or
  contact action planned → android-call.dial {to} on the phone, once per request. Fast calc takes a bare expression ("9+10/2",
  "(2+3)*4 ="), not phone numbers or dates.
- BrainRuntime: callbacks that may run before the Supervisor exists (the voice socket's "voice connected", knowledge, the
  certificate warning) log through `blog`, which keeps the lines until it's there (owner: "Javy keeps stopping" on Android:
  `lateinit property brain has not been initialized` from OutputLink, a few seconds after every start).
- Fast tasks ignore ways of calling Jav (owner: "Hey", "Yo", "Yo you X", "Hey you X", "Hey X"… "there are plenty more"):
  `addressed` tries the request as written, then without greetings (hey, yo, ok, hi there, good morning, um, so…), "you" and a
  one- or two-word name after them, and without "…, buddy / mate / dude" at the end (not in a message being sent).
- `Supervisor.detach(speak)` (Javy's overlay put away, owner): the session joins `closed` (later words dropped; a pending final
  transcript still confirms), the request runs on; `speak = false` mutes it (`Utterance.muted`, `say` skips).
- Javy's developer page: `Supervisor.runByHand(PlannedAction)` (an action run by hand, through `act`) and `devicesWithSelf()`.
- The prompt fits the context window (`PromptBuilder.fitted`, `Supervisor.systemPrompt`): with every module linked the device
  list alone was ~10k tokens and the phone's 8k window failed ("prefix decode failed"). Only when it doesn't fit (1,200 tokens
  left for the talk and the reply): an action already described on another device by name only, then hints without "For:",
  then without "-> result", then names only (`ActionHints.describe(a, detail)`). A change of level is logged. The native side
  checks the prefix's size first ("the instructions are too long for the context window (N tokens of M)").
  Sizes are counted by the model (`Llm.countTokens`, native `countTokens`; the IdleLlm only while loaded, never loading it),
  else the cautious 3.2 characters a token; the fit is reused while the full prompt is unchanged.
- Alarm fast tasks (owner, 2026-12-28: "what upcoming alarms do I have" went to the calendar): FastTasks categories alarmview /
  alarmset / alarmedit / alarmdelete (the phone's `alarm.*`). Answers say when it rings and in how long. A bare "7" is whichever
  of 07:00 / 19:00 comes first ("move my 7 am alarm to 8" keeps the old one's half of the day); "in the evening" / "tonight"
  / "am" / "pm" decide; "cancel my alarm" = the next one. Prompt fitting levels 4–5 keep the hints of the device Jav runs on
  (`config.deviceId`) and Jav itself while every other device is names only (the phone's model guessed calendar without them).
- Alarm dates (owner, 2026-12-28): `alarmSpec` takes a request apart in any order (time, part of day, a day once, repeats only
  when said: "every monday", "on mondays", "weekdays"; "on monday" = once; a label); anything left = the model's. A bare hour
  with a later day = the morning. Args `date` / `repeat` (createalarm), `newDate` / `repeat` (editalarm).
- Why the PC's first alarm try failed (2026-12-28): its installed brain predated the alarm argument keys, so the grammar let the
  model send `{}`. An action with arguments belongs in `ActionHints.stringArgs`.
- **Timers, stopwatch, world clock** (owner, 2026-12-28): fast tasks timerset / timerview / timerstop / stopwatch on the device
  talked on (Jav-DCM `timer.*`, `stopwatch.*`), and `time.in {place}` on "this Jav" (owner: "a timezone feature, separate of the
  clock app"): `placeTime` (WorldTime.kt, jvmShared WorldTimeJvm.kt): every city in the tz database, a table of countries, US
  states, big cities and abbreviations (PST, CET, UTC+3), offline; fast task "timezone" ("what time is it in Tokyo", "the time
  difference with London"), an unknown place goes to the model. WorldTimeTest.
- **Nonsense after a false wake** (owner, 2026-12-28: "it seemed to activate when I never called it for random nonsense text and it
  actually replied"): after a wake word (not a tap) with a score under 0.9, the session's words count only once one names Jav
  (`nameCheck` / `nameLike`: Whisper's spellings of Jav, Jay, Jarvis, Janette, Jamey, "you / your / yo device", the config
  name, the wake word's letters run together); until then they're dropped before fast tasks and the model. NameCheckTest.
- **"You Device" and fast tasks** (owner: "the quick commands don't seem to always work when saying you device"): NAMES has
  your / yo / u device, youdevice, Jaev, Javi; greetings repeat ("Hey, hey, Jay. You device."); a request said in several
  sentences ("Your device, sleep. Your device, put computer to sleep.") matches when every sentence is a filler or the same
  category (the last one runs). The PC's "List my timers." went to the model because unset categories were off on the PC:
  `FastTasks.EVERYWHERE` (time, calc, timezone, timers, stopwatch, alarm view / set, music, volume, now playing, weather,
  lock) is on by default on every device. New categories volume (`media.volume`: up / down / to N % / mute) and nowplaying
  (`media.info`); music also does like / shuffle / repeat (`media.like` / `shuffle` / `repeat`).
- **A transcript that turns out to be a fast task** (owner, 2026-12-28: "Your device next song." went to the model): the live words
  start the model; when the final transcript differs and is a switched-on fast task, the model's turn is dropped and it runs the
  fast way (`runFast`). NAMES takes every "you / your / you're / yo / u device(s)" spelling (also "devise").
