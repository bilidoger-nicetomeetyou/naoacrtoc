#!/usr/bin/env bash
# 把当前模型集打包进 APK assets（ADR-013 旧链路；ADR-022 起仅保留给
# 开发者/无网设备的离线特殊构建，正式发布包不再内置权重）。
#
# 用法：
#   bash tools/package-models.sh --full [--clean] [--dry-run]
#   bash tools/package-models.sh --lite [--clean] [--dry-run]
#
# --full     ASR + LLM + TTS（当前随包全集）
# --lite     ASR + TTS，不含 LLM（Lite 包）
# --clean    复制前清空 assets/install（推荐用于可复现构建）
# --dry-run  只校验并打印计划，不写文件
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=app/src/main/assets/install
MODE=""
CLEAN=0
DRY_RUN=0
TOTAL_BYTES=0
TOTAL_FILES=0

usage() {
  cat <<'EOF'
用法：
  bash tools/package-models.sh --full [--clean] [--dry-run]
  bash tools/package-models.sh --lite [--clean] [--dry-run]

  --full     ASR + LLM + TTS（当前随包全集）
  --lite     ASR + TTS，不含 LLM（Lite 包）
  --clean    复制前清空 assets/install
  --dry-run  只校验并打印计划，不写文件
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --full) MODE=full ;;
    --lite) MODE=lite ;;
    --clean) CLEAN=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数：$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

if [ -z "$MODE" ]; then
  echo "必须指定 --full 或 --lite" >&2
  usage >&2
  exit 2
fi

# 源目录与运行时清单（ModelInstaller.REQUIRED / DIRS）保持一致。
# 注意：Kokoro int8 的源目录名与运行时目录名不同，复制时映射到
# tts/kokoro-multi-lang-v1_1。
ASR_SRC=models/asr/sensevoice
TTS_SRC=models/tts/kokoro-int8-multi-lang-v1_1
LLM_SRC=models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf
ASR_FILES=(model.int8.onnx tokens.txt)
TTS_FILES=(
  model.int8.onnx voices.bin tokens.txt
  lexicon-zh.txt lexicon-us-en.txt lexicon-gb-en.txt
  date-zh.fst number-zh.fst phone-zh.fst
  LICENSE README.md
)
TTS_DIRS=(dict espeak-ng-data)

missing=0
check_file() { [ -f "$1" ] || { echo "缺失文件：$1" >&2; missing=1; }; }
check_dir()  { [ -d "$1" ] || { echo "缺失目录：$1" >&2; missing=1; }; }

for f in "${ASR_FILES[@]}"; do check_file "$ASR_SRC/$f"; done
for f in "${TTS_FILES[@]}"; do check_file "$TTS_SRC/$f"; done
for d in "${TTS_DIRS[@]}"; do check_dir "$TTS_SRC/$d"; done
if [ "$MODE" = "full" ]; then
  check_file "$LLM_SRC"
fi

if [ "$missing" -ne 0 ]; then
  echo "模型文件不完整；未写入 $DEST" >&2
  exit 1
fi

human() { numfmt --to=iec-i --suffix=B "$1" 2>/dev/null || echo "$1 B"; }
add_bytes() { TOTAL_BYTES=$((TOTAL_BYTES + $1)); TOTAL_FILES=$((TOTAL_FILES + $2)); }

copy_file() { # src rel
  local src="$1" rel="$2" bytes
  bytes=$(stat -c %s "$src")
  add_bytes "$bytes" 1
  printf '  %-62s %10s\n' "$rel" "$(human "$bytes")"
  if [ "$DRY_RUN" -eq 0 ]; then
    mkdir -p "$(dirname "$DEST/$rel")"
    cp -f "$src" "$DEST/$rel"
  fi
}

copy_dir() { # src rel
  local src="$1" rel="$2" bytes count
  count=$(find "$src" -type f ! -name '*.done' | wc -l)
  bytes=$(find "$src" -type f ! -name '*.done' -printf '%s\n' | awk '{s+=$1} END {print s+0}')
  add_bytes "$bytes" "$count"
  printf '  %-62s %10s (%s files)\n' "$rel/" "$(human "$bytes")" "$count"
  if [ "$DRY_RUN" -eq 0 ]; then
    while IFS= read -r -d '' f; do
      local sub="${f#"$src"/}"
      mkdir -p "$(dirname "$DEST/$rel/$sub")"
      cp -f "$f" "$DEST/$rel/$sub"
    done < <(find "$src" -type f ! -name '*.done' -print0)
  fi
}

echo "=== 打包模型到 $DEST（mode=$MODE）==="

if [ "$CLEAN" -eq 1 ]; then
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "  --clean：将清空 $DEST"
  elif [ -d "$DEST" ]; then
    find "$DEST" -mindepth 1 -delete
  fi
fi

# Lite 绝不能带 LLM：即使没有 --clean，也移除整个 DEST 下的 .gguf。
if [ "$MODE" = "lite" ] && [ "$DRY_RUN" -eq 0 ] && [ -d "$DEST" ]; then
  find "$DEST" -type f -name '*.gguf' -delete
  if [ -d "$DEST/llm" ]; then
    find "$DEST/llm" -depth -type d -empty -delete
  fi
fi

if [ "$DRY_RUN" -eq 0 ]; then
  mkdir -p "$DEST"
fi

for f in "${ASR_FILES[@]}"; do copy_file "$ASR_SRC/$f" "asr/sensevoice/$f"; done
if [ "$MODE" = "full" ]; then
  copy_file "$LLM_SRC" "llm/$(basename "$LLM_SRC")"
fi
for f in "${TTS_FILES[@]}"; do copy_file "$TTS_SRC/$f" "tts/kokoro-multi-lang-v1_1/$f"; done
for d in "${TTS_DIRS[@]}"; do copy_dir "$TTS_SRC/$d" "tts/kokoro-multi-lang-v1_1/$d"; done

if [ "$MODE" = "lite" ] && [ "$DRY_RUN" -eq 0 ] && find "$DEST" -type f -name '*.gguf' | grep -q .; then
  echo "FAIL：Lite 包仍含 GGUF" >&2
  exit 1
fi

echo "=== 合计 $(human "$TOTAL_BYTES") / $TOTAL_FILES files ==="
if [ "$MODE" = "full" ]; then
  echo "模式：full（ASR + LLM + TTS）"
else
  echo "模式：lite（ASR + TTS，不含 LLM）"
fi
