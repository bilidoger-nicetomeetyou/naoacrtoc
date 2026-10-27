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
  # ADR-019（2026-10-23）：VITS aishell3 打包退役——本组仅保留**基准面**拉取
  #（models/tts/ 归档，供 TtsBench/PerfProbe 手动复跑；不再进 APK assets）。
  # 基准面可选执行：默认全量拉取流程已不再依赖本组零。
  R=csukuangfj/icefall-tts-aishell3-vits-low-2024-04-06
  ms_get "$R" exp/vits-epoch-960.onnx models/tts/vits-aishell3/model.onnx
  ms_get "$R" data/lexicon.txt          models/tts/vits-aishell3/lexicon.txt
  ms_get "$R" data/tokens.txt           models/tts/vits-aishell3/tokens.txt
  ms_get "$R" data/rule.far             models/tts/vits-aishell3/rule.far
  ;;
asr)
  # D-ASR-01：ASR 固定中英双语（zipformer-zh-en transducer，asr/multi 唯一档）。
  # zh-CTC 中文主档（zipformer-ctc-small-zh）已退役，不再提供拉取。
  # asr/multi 由打包侧本地资产提供（app/src/main/assets/install/asr/multi，
  # 5 文件：encoder.int8/decoder/joiner.int8/tokens/bbpe），不在构建期引入未验证源仓
  # （AGENTS §4 禁 #5 精神）；如需远端补拉，另批验证 GitHub Release 可达性后加段。
  echo "[asr] multi 由打包侧本地资产提供；zh 主档已退役（D-ASR-01），本组无下载动作。"
  ;;
asr-sv)
  # DEF-20（2026-10-27 用户「主要识别英文要高」）：SenseVoice-Small int8 双语句。
  #
  # 源：ModelScope `iic/SenseVoiceSmall-onnx`（FunASR 官方导出件，241MB）
  # ——**不用** HuggingFace（F-02/ADR-005 禁）；也不下 GitHub 的 1.05GB 成品包
  # （含 fp32 900MB，本机单流限速 ~60KB/s）。
  #
  # 原版导出件缺 sherpa-onnx 必需的 14 个元数据键（缺一则 native 层 exit(-1)），
  # 由 tools/convert-sensevoice.py 本地注入（含 am.mvn 的 CMVN 两向量）。
  SV_SRC="models/asr/sensevoice-src"
  SV_OUT="models/asr/sensevoice"
  ms_get iic/SenseVoiceSmall-onnx model_quant.onnx "$SV_SRC/model_quant.onnx"
  ms_get iic/SenseVoiceSmall-onnx tokens.json    "$SV_SRC/tokens.json"
  ms_get iic/SenseVoiceSmall-onnx am.mvn         "$SV_SRC/am.mvn"
  # 体积校验（防「假成功」：ModelScope 出错时返回 JSON 错误体，curl 退出码仍为 0）
  check_size() { [ "$(stat -c%s "$1" 2>/dev/null || echo 0)" = "$2" ] \
      || { echo "[FAIL] 体积不符 $1（期望 $2，实得 $(stat -c%s "$1" 2>/dev/null || echo 0)）"; return 1; }; }
  check_size "$SV_SRC/model_quant.onnx" 241216270 \
    && check_size "$SV_SRC/tokens.json" 352064 \
    && check_size "$SV_SRC/am.mvn" 11203 \
    || { echo "[FAIL] asr-sv 源文件校验失败，转换中止"; exit 1; }
  python3 tools/convert-sensevoice.py "$SV_SRC" "$SV_OUT" || exit 1
  echo "[OK]   $SV_OUT（model.int8.onnx + tokens.txt）"
  ;;
# LLM：现役 Qwen3-0.6B-Q4_K_M（约 397MB；D-QTTS-r5 二批选型，打包源 = archive）
llm)
  ms_get unsloth/Qwen3-0.6B-GGUF Qwen3-0.6B-Q4_K_M.gguf \
         models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf
  # 退役档案一键回滚（本地文件已删，需要时按此恢复）：
  #   Gemma-4 E2B:      ms_get unsloth/gemma-4-E2B-it-GGUF gemma-4-E2B-it-Q4_0.gguf models/llm/<同>
  #   LFM2.5-230M-Q4_0: ms_get LiquidAI/LFM2.5-230M-GGUF LFM2.5-230M-Q4_0.gguf models/llm/<同>
  ;;
all) for g in runtime asr llm tts-vits tts-int8 tts; do echo "===== $g ====="; bash tools/fetch-models.sh "$g"; done ;;
esac