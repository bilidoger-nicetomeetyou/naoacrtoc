#!/usr/bin/env bash
# 把本地模型推送到设备的应用专属外部目录（供模拟器自检使用）
# 目标: /sdcard/Android/data/<pkg>/files/models
#
# 注意：必须在**安装 App 之后**执行——重装会清空该目录。
# 用法: bash tools/push-models-to-device.sh [包名]
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
export PATH="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools:$PATH"

PKG="${1:-com.naoacrtoc.app}"
EXT="/sdcard/Android/data/$PKG/files/models"
DEV="${NAOACRTOC_DEVICE:-}"   # 多设备时指定 adb serial

adb_s() { [ -n "$DEV" ] && adb -s "$DEV" "$@" || adb "$@"; }

echo "目标目录: $EXT"
# 先让应用创建目录树（属主正确），shell 只负责写入文件。
# 注意：app 外部目录默认权限是 drwxrws---，shell 建的目录应用反而进不去。
adb_s shell mkdir -p "$EXT" 2>/dev/null
adb_s shell am start -n "$PKG/.MainActivity" --ez selftest true >/dev/null 2>&1
sleep 3
adb_s shell mkdir -p "$EXT/asr/multi" "$EXT/tts/vits-aishell3/dict" \
                 "$EXT/tts/kokoro-multi-lang-v1_0" "$EXT/llm" 2>/dev/null
adb_s shell chmod 777 "$EXT" "$EXT/asr" "$EXT/asr/multi" "$EXT/tts" \
       "$EXT/tts/vits-aishell3" "$EXT/tts/vits-aishell3/dict" \
       "$EXT/tts/kokoro-multi-lang-v1_0" "$EXT/llm" 2>/dev/null

push_if_exists() { # 本地路径 远端目录
  local src="$1" dst="$2"
  if [ -s "$src" ]; then
    adb_s push "$src" "$dst/$(basename "$src")" >/dev/null 2>&1 \
      && echo "  ✓ $(basename "$src")  ($(du -h "$src" | cut -f1))" \
      || echo "  ✗ $(basename "$src") 推送失败"
  else
    echo "  - $(basename "$src") 本地不存在，跳过"
  fi
}

# D-ASR-01：ASR 固定中英双语（asr/multi 唯一档）——zh-CTC 主档已退役删除。
# 本地 models/asr/multi 通常不存在（multi 由 APK assets 打包侧提供，ModelInstaller 解压），
# push_if_exists 会自动跳过；模拟器/设备侧缺失时由装机流程自愈。
echo "ASR (multi zh-en transducer):"
for f in models/asr/multi/encoder.int8.onnx models/asr/multi/decoder.onnx \
         models/asr/multi/joiner.int8.onnx models/asr/multi/tokens.txt; do
  push_if_exists "$f" "$EXT/asr/multi"
done

echo "TTS (VITS aishell3):"
for f in models/tts/vits-aishell3/model.onnx models/tts/vits-aishell3/lexicon.txt \
         models/tts/vits-aishell3/tokens.txt models/tts/vits-aishell3/rule.far; do
  push_if_exists "$f" "$EXT/tts/vits-aishell3"
done
push_if_exists models/tts/vits-aishell3/dict/jieba.dict.txt "$EXT/tts/vits-aishell3/dict"

echo "TTS (Kokoro):"
for d in kokoro-multi-lang-v1_0 kokoro-int8-multi-lang-v1_1; do
  if [ -d "models/tts/$d" ]; then
    adb_s shell mkdir -p "$EXT/tts/$d" 2>/dev/null
    adb_s push "models/tts/$d/." "$EXT/tts/$d/" >/dev/null 2>&1 \
      && echo "  ✓ $d" || echo "  ✗ $d 推送失败"
  else
    echo "  - $d 未解压，跳过"
  fi
done

echo "TTS (Supertonic / Pocket):"
for d in sherpa-onnx-supertonic-tts-int8-2026-03-06 sherpa-onnx-pocket-tts-int8-2026-01-26; do
  if [ -d "models/tts/$d" ]; then
    adb_s shell mkdir -p "$EXT/tts/$d" 2>/dev/null
    adb_s push "models/tts/$d/." "$EXT/tts/$d/" >/dev/null 2>&1 \
      && echo "  ✓ $d" || echo "  ✗ $d 推送失败"
  else
    echo "  - $d 未解压，跳过"
  fi
done

# 关键：`adb push dir/.` 会把目录属主改成 shell（权限 drwxrwx---），
# 应用（u0_a2xx）既非属主也不在 shell 组，"other" 无权限 → 无法穿越子目录，
# 表现为 sherpa 报 "xxx does not exist" 而文件其实在（实测踩过）。
echo "修正属主/权限（shell → 应用可读）:"
adb_s shell chmod -R o+rwX "$EXT" 2>/dev/null || true

echo "完成。运行自检："
echo "  adb shell am force-stop $PKG"
echo "  adb shell am start -n $PKG/.MainActivity --ez selftest true"
echo "  adb logcat | grep SpeechSelfTest"