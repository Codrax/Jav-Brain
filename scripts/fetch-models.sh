#!/bin/sh
# Downloads the on-device language models (GGUF, Q4_K_M) into models/llm/.
#   default : Qwen3.5-2B (1.3 GB)  — the one the apps use
#   --4b    : also Qwen3.5-4B (2.7 GB): better arguments, about twice as slow
set -e
cd "$(dirname "$0")/../models" 2>/dev/null || { mkdir -p "$(dirname "$0")/../models"; cd "$(dirname "$0")/../models"; }
mkdir -p llm
get() {
    [ -f "llm/$2" ] && { echo "llm/$2 already there"; return; }
    curl -fL --retry 3 -o "llm/$2.part" "https://huggingface.co/unsloth/$1/resolve/main/$2"
    mv "llm/$2.part" "llm/$2"
}
get Qwen3.5-2B-GGUF Qwen3.5-2B-Q4_K_M.gguf
[ "$1" = "--4b" ] && get Qwen3.5-4B-GGUF Qwen3.5-4B-Q4_K_M.gguf
echo done
