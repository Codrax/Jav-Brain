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
| S23 (SD 8 Gen 2, 4 threads) 2B | ~70 tok/s | ~10 tok/s | 3–5 s (speech starts earlier) | ~1.3 s |

Both models got all 10 bench intents right (addressed or not, device, action). 3–6 threads made no
difference on the S23. The system prompt (~1000 tokens) is read once at start (7–10 s on the phone).
