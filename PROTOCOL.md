# Brain protocol (v0.1)

All JSON, UTF-8, times in Unix epoch ms. Base `http://{listenHost}:{listenPort}` (default `127.0.0.1:7740`).
If `authToken` is set, every route except `/health` needs `Authorization: Bearer {authToken}`.

| method & path | what | response |
|---|---|---|
| `GET /health` | liveness | `ok` |
| `GET /status` | state | Status |
| `WS /vpu` | the VPU's socket (it connects, keeps it open): BrainEvents in; `{"type":"extend","ms"}` / `{"type":"end"}` out, passed on to voice activation | – |
| `POST /brain/events` | a BrainEvent over HTTP (testing) | 204 |
| `POST /brain/input` | `{"text":"…"}` typed to Jav (testing): handled like a final transcript | 202 |
| `GET /turns` | recent utterances and what was done with them, newest first | `[Turn]` |
| `GET /jobs` | background jobs Jav started (downloads): progress, state; a finished one gets a turn of its own (source `job`, spoken unprompted) | `[BackgroundJob]` |
| `GET /outputs?after=<id>` | say directives with id > `after`, oldest first | `[OutputDirective]` |
| `POST /output/spoke` | `{"start":ms,"end":ms}`: the output played Jav's voice then (echo suppression) | 204 |

## In: BrainEvent (from the VPU's socket)
```json
{"type":"session","sessionId":"4ac808dc50","deviceId":"samsung SM-S911B","timestamp":1798211290100,"event":"wake","keyword":"jav"}
{"type":"live","sessionId":"4ac808dc50","timestamp":…,"text":"Jav, open you","audioStart":…,"audioEnd":…,"revision":12}
{"type":"transcript","sessionId":"4ac808dc50","timestamp":…,"text":"Jav, open YouTube.","audioStart":…,"audioEnd":…,"transcriptId":7}
```
`session` events are voice activation's (`wake`, `speech_end`, `speech_resume`, `extended`, `sleep`), passed on by the VPU.

Realtime: on `speech_end` the brain starts deciding on the latest `live` text. The `transcript` that follows
confirms it (same words, ignoring case and punctuation: nothing is redone) or replaces it (decided again).
Nothing is said or done before that. Transcripts overlapping a time Jav was speaking (`/output/spoke`, or
the built-in voice) by more than half are its own voice and are ignored.

## Out: OutputDirective
POSTed to `outputUrl` (the output module) if set, and kept for `GET /outputs`. The brain itself never speaks.
```json
{"id":4,"sessionId":"4ac808dc50","type":"say","kind":"answer","text":"Opening YouTube.","interrupt":false,"createdAt":1798211291500}
```
`type`: `say` | `stop`. `kind`: `update` (progress while the brain works: "Checking your contacts for Alex.") |
`answer` (the last word of a request). A `say` can come before the decision is complete: it is sent as soon as the model has
written the `say` field (actions are still being generated).

## The decision (what the model writes, constrained by a grammar)
```json
{"addressed":true,"reasoning":"Wants YouTube open. browser.open on codrut-desktop does that.","intent":"open YouTube","possible":true,
 "say":"Opening YouTube.","actions":[{"device":"codrut-desktop","action":"browser.open","args":{"url":"https://youtube.com"}}],"then":"listen"}
```
- `addressed`: meant for Jav? If false, generation stops right there.
- `reasoning`: the model thinks it through first (12–300 chars). `intent`: what's wanted. `possible`: false when
  no listed action does exactly that; then `actions` is always `[]` and `say` explains.
- `actions`: run through the proxy (`POST /clients/<uuid>/control`). Device names and actions are limited by
  the grammar to what the proxy lists (enabled + available actions of connected devices).
- `then`: `listen` (keep the VA session open), `end` (only when the owner closes: `end` over the VPU's socket), or
  `continue`: run the actions, give the model their results, think again (up to `maxSteps`).
While deciding, the VA session is extended by `thinkExtendMs` (`extend` over the VPU's socket).

## Knowledge & personality
On every prompt the brain asks the proxy `GET /knowledge?hash=<the hash it has>` (Jav-CAP/PROTOCOL.md):
304 = unchanged, 200 = new copy (kept in `brain-knowledge.json` / app storage). No proxy, no sync server,
or no answer in `knowledgeTimeoutMs` (800 ms): the last copy, else the built-in personality.
Facts go into the system prompt, so they're only re-read when the hash changes.

Status:
```json
{"module":"jav-brain","version":"0.1.0","deviceId":"…","state":"idle","model":"llama.cpp · Qwen3.5-2B-Q4_K_M.gguf",
 "modelReady":true,"capConnected":true,"devices":2,"knowledge":"synced 3f9a… · ok","sessionId":null,"now":…}
```
`state`: idle | thinking | waiting (for the final transcript) | acting.

## Other brains
Through the proxy (Jav-CAP/PROTOCOL.md, "Brains"): presence every 10 s, an inbox, `jav.tell {text}` towards the
others, and the wake referee. A message from another brain becomes input `Message from Jav on <device>: <text>`
(turn source `peer`). Session events carry `score` (wake word confidence) for the referee.
