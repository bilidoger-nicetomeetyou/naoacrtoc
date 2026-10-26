#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# tools/gen-qstim.sh — convinject 探针激励产链（InjectedConversation q-<hash>.wav）
#
# 配方与 tools/fetch-inject.sh gen_py 严格同源（2026-10-26 设备实测通行）：
#   sherpa-onnx 1.13.8 PC 侧 / kokoro-multi-lang-v1_1 model.int8.onnx（assets）
#   / sid=47 zf_083 / speed=1.0 / 峰值归一 0.95 / 24k→16k 线性插值 / PCM16 mono
# 已知良性告警：词典缺 ❓ 映射 → token 丢弃；不影响 ASR 往返
# （实测 q="你好，你叫什么名字"？特征音 → ASR 听取 [你好你叫什么名字] 全取）。
#
# 用法:
#   bash tools/gen-qstim.sh <question>            # 产物 /tmp/opencode/q-<hash>.wav
#   bash tools/gen-qstim.sh <question> --push     # 产物 + 三方校验推送设备 inject/
#
# 文件名公式 = Kotlin String.hashCode().toUInt().toString(16)
#   （BMP 单 code-unit 域内与 Kotlin 一致；非 BMP 字符须按 UTF-16 展开——
#    现探针语料无此面，扩语料前先补差）
# 协议：*.wav 禁入 Git（同 fetch-inject.sh）；swap/backup 硬门见 fetch-inject.sh。
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail
cd "$(dirname "$0")/.." || exit 1

TEXT="${1:?用法: gen-qstim.sh <question> [--push]}"
MODE="${2:-}"
MODEL_DIR="app/src/main/assets/install/tts/kokoro-multi-lang-v1_1"
PKG="com.naoacrtoc.app"
[ -d "$MODEL_DIR" ] || { echo "[FAIL] 模型缺失: $MODEL_DIR" >&2; exit 2; }

GEN=$(TEXT="$TEXT" python3 - "$MODEL_DIR" <<'PYEOF'
import sys, wave, hashlib, os
import numpy as np, sherpa_onnx

MODEL_DIR, TEXT = sys.argv[1], os.environ["TEXT"]

h = 0
for c in TEXT:                                  # Kotlin String.hashCode() BMP 域
    h = (h * 31 + ord(c)) & 0xFFFFFFFF
name = "q-" + format(h, "x") + ".wav"
OUT = "/tmp/opencode/" + name

lexicon = ",".join([f"{MODEL_DIR}/lexicon-us-en.txt", f"{MODEL_DIR}/lexicon-zh.txt"])
fsts = ",".join(f"{MODEL_DIR}/{f}" for f in ["date-zh.fst", "number-zh.fst", "phone-zh.fst"])
cfg = sherpa_onnx.OfflineTtsConfig(
    model=sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
            model=f"{MODEL_DIR}/model.int8.onnx",
            voices=f"{MODEL_DIR}/voices.bin",
            tokens=f"{MODEL_DIR}/tokens.txt",
            data_dir=f"{MODEL_DIR}/espeak-ng-data",
            lexicon=lexicon,
            dict_dir=f"{MODEL_DIR}/dict",
        ),
        num_threads=4,
    ),
    rule_fsts=fsts,
    max_num_sentences=1,
)
tts = sherpa_onnx.OfflineTts(cfg)
audio = tts.generate(TEXT, sid=47, speed=1.0)
f = np.asarray(audio.samples, dtype=np.float32)
assert f.size > 0, "empty synthesis"

peak = float(np.max(np.abs(f)))
f = f * (0.95 / peak if peak > 0 else 1.0)       # 峰值归一（生产同式）

n = int(round(f.size * 16000 / audio.sample_rate))  # 24k -> 16k 线性插值
t = np.linspace(0.0, f.size - 1.0, num=n)
pcm = np.interp(t, np.arange(f.size), f).astype(np.float32)
s16 = np.clip(np.round(pcm * 32767.0), -32768, 32767).astype(np.int16)
with wave.open(OUT, "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
    w.writeframes(s16.tobytes())

raw = open(OUT, "rb").read()
print(f"OUT={OUT}")
print(f"NAME={name}")
print(f"DUR={len(s16)/16000.0:.3f}s")
print(f"SHA={hashlib.sha256(raw).hexdigest()}")
PYEOF
)
WAV=$(echo "$GEN" | sed -n 's/^OUT=//p')
NAME=$(echo "$GEN" | sed -n 's/^NAME=//p')
SHA=$(echo "$GEN" | sed -n 's/^SHA=//p')
DUR=$(echo "$GEN" | sed -n 's/^DUR=//p')
[ -n "$WAV" ] && [ -s "$WAV" ] || { echo "[FAIL] 生成失败" >&2; exit 3; }
echo "[OK] 生成 $NAME 时长=$DUR sha=${SHA:0:12}…  → $WAV"

if [ "$MODE" = "--push" ]; then
  STAGING="/data/local/tmp/naoacrtoc-gqstim.wav"
  adb push "$WAV" "$STAGING" >/dev/null
  S1=$(adb shell "sha256sum $STAGING" | awk '{print $1}')
  [ "$S1" = "$SHA" ] || { echo "[FAIL] staging sha 不一致" >&2; adb shell rm -f "$STAGING"; exit 4; }
  adb shell run-as "$PKG" mkdir -p files/models/inject
  adb shell run-as "$PKG" cp "$STAGING" "files/models/inject/$NAME"
  S2=$(adb shell run-as "$PKG" sha256sum "files/models/inject/$NAME" | awk '{print $1}')
  [ "$S2" = "$SHA" ] || { echo "[FAIL] 设备 sha 不一致: expect=$SHA dev=$S2" >&2; exit 5; }
  adb shell rm -f "$STAGING" >/dev/null
  echo "[OK] 已入库 files/models/inject/$NAME（三方校验一致）"
fi
