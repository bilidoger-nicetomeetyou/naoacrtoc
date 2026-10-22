#!/usr/bin/env bash
# 把模型打包进 APK assets（ADR-013）。
#
# 解决「清除缓存后应用启动失败」：模型原先只在外部私有目录，
# 系统清理时会连模型一起删。打进 APK 后由 ModelInstaller 首次启动解压。
#
# 用法：bash tools/package-models.sh [--clean]
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=app/src/main/assets/install
CLEAN=0
[ "${1:-}" = "--clean" ] && CLEAN=1 && rm -rf "$DEST"

mkdir -p "$DEST"
echo "=== 打包模型到 assets/install ==="

copy() {   # src_rel dest_rel
  local src="$1" dst="$DEST/$2"
  # 跳过 .done 标记文件（那是下载脚本用的，不该进包）
  case "$src" in *.done) return;; esac
  if [ ! -f "$src" ]; then echo "  - 跳过（缺失）: $src"; return; fi
  mkdir -p "$(dirname "$dst")"
  cp -f "$src" "$dst"
  printf "  ✓ %-58s %s\n" "$2" "$(du -h "$dst" | cut -f1)"
}

# ASR：zipformer-zh-en transducer（中英双语唯一档，D-ASR-01——zh-CTC 主档退役）
for f in models/asr/multi/encoder.int8.onnx models/asr/multi/decoder.onnx \
         models/asr/multi/joiner.int8.onnx models/asr/multi/tokens.txt; do
  copy "$f" "asr/multi/$(basename "$f")"
done

# LLM：Qwen3-0.6B-Q4_K_M（约 397MB Q4_K_M；D-QTTS-r5 二批选型，包内只内置它）
copy models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf "llm/Qwen3-0.6B-Q4_K_M.gguf"

# TTS VITS aishell3
for f in models/tts/vits-aishell3/*; do
  copy "$f" "tts/vits-aishell3/$(basename "$f")"
done
# dict/ 目录：jieba 分词词典，TTS 中文断词必需（缺了会导致识别/合成异常）
if [ -d models/tts/vits-aishell3/dict ]; then
  mkdir -p "$DEST/tts/vits-aishell3/dict"
  for f in models/tts/vits-aishell3/dict/*; do
    copy "$f" "tts/vits-aishell3/dict/$(basename "$f")"
  done
fi

echo "=== 合计 $(du -sh "$DEST" | cut -f1) ==="
