# Models

Not committed (`*.gguf` is gitignored). `scripts/fetch-models.sh` downloads them.

| file | size | notes |
|---|---|---|
| `llm/Qwen3.5-2B-Q4_K_M.gguf` | 1.3 GB | default. Apache-2.0. Hybrid (linear + full attention), thinking off. |
| `llm/Qwen3.5-4B-Q4_K_M.gguf` | 2.7 GB | `--4b`. Cleaner action arguments, ~2× slower. |

Measured (bench/utterances.txt, one conversation, prompt cached):

| | prompt | generation | per addressed turn | per "not for me" |
|---|---|---|---|---|
| PC (13th Gen Intel(R) Core(TM) i5-13600KF, 8 threads) 2B | ~300 tok/s | ~20 tok/s | 1–2.5 s | ~0.5 s |
| PC 4B | ~130 tok/s | ~11 tok/s | 2–5 s | ~1.4 s |
| PC GPU (RX 6650 XT, Vulkan) 4B | ~1 s for the system prompt | — | 1–2 s | ~1 s |
| S23 (SD 8 Gen 2, 4 threads) 2B | ~70 tok/s | ~10 tok/s | 3–5 s (speech starts earlier) | ~1.3 s |

Both models got all 10 bench intents right (addressed or not, device, action). 3–6 threads made no
difference on the S23. The system prompt (~1000 tokens) is read once at start (7–10 s on the phone).

Conversation bench (`bench/conversation.txt`: the owner's real session, follow-ups without the name, recall,
general knowledge, real device reads): 2B refuses device actions and loses context; 4B gets 9 of 11 right
(misses: letter counting, opened firefox.com instead of the app). Use the 4B wherever it's fast enough.

Ollama: `ollama create jav-qwen3.5-4b -f models/ollama/Modelfile.qwen3.5-4b` imports the 4B (needs
`"think": false` per request). On the RX 6650 XT it runs fully on the GPU at ~34 tok/s, about half of the brain's
own llama.cpp (~75 tok/s, which only checks the best token against the grammar).
