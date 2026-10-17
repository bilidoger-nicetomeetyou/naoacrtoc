#!/usr/bin/env bash
# 模型与运行时资产获取（多源分层，见 ADR-005）
# 用法: tools/fetch-models.sh [分组]
#   llm | asr | tts | runtime | all(默认)
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
GROUP="${1:-all}"

MS="https://www.modelscope.cn/api/v1/models"
GH_REL="https://github.com/k2-fsa/sherpa-onnx/releases/download"

ms_get() { # repo filepath dest
  local repo="$1" fp="$2" dest="$3"
  if [ -s "$dest.done" ]; then echo "[SKIP] $dest"; return 0; fi
  mkdir -p "$(dirname "$dest")"
  if curl -sSL --retry 3 --max-time 1800 -o "$dest" \
      "$MS/$repo/repo?Revision=master&FilePath=$fp"; then
    touch "$dest.done"; echo "[OK]   $dest ($(( $(stat -c%s "$dest") / 1048576 ))MB)"
  else
    rm -f "$dest"; echo "[FAIL] $dest"
  fi
}

case "$GROUP" in
runtime)
  bash tools/fetch.sh third_party/sherpa/sherpa-onnx-1.13.8.aar 8 \
    "$GH_REL/v1.13.8/sherpa-onnx-1.13.8.aar" \
    "https://ghfast.top/$GH_REL/v1.13.8/sherpa-onnx-1.13.8.aar" \
    "https://gh-proxy.com/$GH_REL/v1.13.8/sherpa-onnx-1.13.8.aar"
  ;;
tts)
  bash tools/fetch.sh models/tts/kokoro-multi-lang-v1_0.tar.bz2 8 \
    "$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2" \
    "https://ghfast.top/$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2" \
    "https://gh-proxy.com/$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2"
  ;;
asr)
  R=csukuangfj/sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16
  ms_get "$R" model.int8.onnx models/asr/zh/model.int8.onnx
  ms_get "$R" tokens.txt        models/asr/zh/tokens.txt
  ms_get "$R" bbpe.model        models/asr/zh/bbpe.model
  ;;
llm)
  ms_get Qwen/Qwen2.5-0.5B-Instruct-GGUF qwen2.5-0.5b-instruct-q4_k_m.gguf \
         models/llm/qwen2.5-0.5b-instruct-q4_k_m.gguf
  ;;
all) for g in runtime asr llm tts; do echo "===== $g ====="; bash tools/fetch-models.sh "$g"; done ;;
esac