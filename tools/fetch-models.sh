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
  # 主选：Kokoro multi-lang（中英，53 音色）。
  # GitHub Releases 在本机会限速/断流，需靠 tools/fetch-retry.sh 长期重试。
  bash tools/fetch.sh models/tts/kokoro-multi-lang-v1_0.tar.bz2 8 \
    "$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2" \
    "https://ghfast.top/$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2" \
    "https://gh-proxy.com/$GH_REL/tts-models/kokoro-multi-lang-v1_0.tar.bz2"
  ;;
tts-int8)
  # Kokoro int8（中文/多语种，质量最好的引擎的量化版）
  # fp32 310MB 在骁龙835 上 RTF 7.0 不可用；int8 约 90MB 预期降到 1/4
  bash tools/fetch.sh models/tts/kokoro-int8-multi-lang-v1_1.tar.bz2 8 \
    "$GH_REL/tts-models/kokoro-int8-multi-lang-v1_1.tar.bz2" \
    "https://ghfast.top/$GH_REL/tts-models/kokoro-int8-multi-lang-v1_1.tar.bz2"
  [ -s models/tts/kokoro-int8-multi-lang-v1_1.tar.bz2 ] && \
    tar xjf models/tts/kokoro-int8-multi-lang-v1_1.tar.bz2 -C models/tts/ && echo "[OK] 已解包"
  ;;
tts-vits)
  # 备选中文 TTS：VITS aishell3（纯中文，模型仅 29MB）。
  # 走 ModelScope 可靠源（14MB/s），GitHub 断流时的保底方案。
  R=csukuangfj/icefall-tts-aishell3-vits-low-2024-04-06
  ms_get "$R" exp/vits-epoch-960.onnx models/tts/vits-aishell3/model.onnx
  ms_get "$R" data/lexicon.txt          models/tts/vits-aishell3/lexicon.txt
  ms_get "$R" data/tokens.txt           models/tts/vits-aishell3/tokens.txt
  ms_get "$R" data/rule.far             models/tts/vits-aishell3/rule.far
  ;;
asr)
  R=csukuangfj/sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16
  ms_get "$R" model.int8.onnx models/asr/zh/model.int8.onnx
  ms_get "$R" tokens.txt        models/asr/zh/tokens.txt
  ms_get "$R" bbpe.model        models/asr/zh/bbpe.model
  ;;
# LLM：gemma-4-E2B-it Q4_0（2.9GB，用户 2026-10-20 指定替换；
llm)
  # LFM2.5-230M Q4_0（142MB；用户 2026-10-20 二轮指定替换；lfm2 架构 b11681 原生）
  # 上一代（可一键回滚，模型已在 models/llm/archive/）：
  #   Gemma-4 E2B: ms_get unsloth/gemma-4-E2B-it-GGUF gemma-4-E2B-it-Q4_0.gguf models/llm/<同>
  #   Qwen3-0.6B:  ms_get unsloth/Qwen3-0.6B-GGUF Qwen3-0.6B-Q4_K_M.gguf models/llm/<同>
  ms_get LiquidAI/LFM2.5-230M-GGUF LFM2.5-230M-Q4_0.gguf \
         models/llm/LFM2.5-230M-Q4_0.gguf
  ;;
all) for g in runtime asr llm tts-vits tts-int8 tts; do echo "===== $g ====="; bash tools/fetch-models.sh "$g"; done ;;
esac