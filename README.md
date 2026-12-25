# Jav-Brain

The supervisor of **Jav**, a local-first voice assistant. It reads what the VPU hears in realtime, decides
whether it was meant for Jav, what to do on the owner's devices (through the proxy, Jav-CAP), and what to say
(directives for the output). Runs a small language model on the device itself (llama.cpp, Qwen3.5-2B), or uses
any OpenAI-compatible server (Ollama on a PC, an online API).

```
VA (wake word) ─► VPU (Whisper: live words + transcripts) ─► BRAIN ─► output (say)
                                                               └─► proxy (CAP) ─► devices (DCM)
                                                                       └─► knowledge & personality sync
```

## Run (PC)
```bash
git submodule update --init           # llama.cpp
./scripts/fetch-models.sh             # 1.3 GB
./gradlew :app-desktop:runDebug       # with the debug window (GPU via Vulkan if vulkan-headers + glslc are installed) (type to Jav in the Dashboard)
./gradlew :app-desktop:run --args="--cap https://127.0.0.1:7720 --cap-password …"
```
One-off: `--say "Jav, open YouTube"` (actions run!), `--bench bench/utterances.txt --fake-devices` (nothing runs).
Ollama instead of the local model: `--openai http://127.0.0.1:11434/v1 --name qwen3-vl:8b`.

## Run (Android)
```bash
./gradlew :app-android:installDebug :app-android:pushModel   # the model goes to the app's external files dir
```
Set the proxy URL and password in the debug UI's Settings tab. Release builds have no UI: start/stop only.

API: [PROTOCOL.md](PROTOCOL.md). Models and speed: [models/README.md](models/README.md).
