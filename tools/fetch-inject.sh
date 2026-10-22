#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# tools/fetch-inject.sh — r9 探针激励产链（D-QTTS-r9 · 入库策略 B · 裁决十六 二-1）
#
# 生成配方（与生产 SherpaKokoroTtsEngine.kt 严格同源）：
#   引擎   : sherpa-onnx 1.13.8（PC python，与生产 AAR 同版本）
#   模型   : app/src/main/assets/install/tts/kokoro-multi-lang-v1_1（model.int8.onnx）
#   音色   : sid=47（zf_083 中文女声，生产 DEFAULT_ZH_SID）
#   语速   : 1.0（生产 SPEED）
#   文本   : A1「你好呀小猫」
#   后处理 : 峰值归一化 0.95（生产同式）→ 24kHz 合成 → 线性插值重采样 16kHz
#   输出   : 16kHz mono 16-bit WAV（PetLoop readWav16k 契约），禁入 Git
#
# 子命令：
#   generate  生成 /tmp/opencode/loop-next.wav + .done（sha256/参数/时长）
#   verify    校验本地产物（header/时长域/尾静音/sha256 对照 .done）
#   push      推送设备 inject/loop-next.wav（/data/local/tmp 中转 + run-as cp）
#   backup    设备 loop.wav → loop.wav.bak（已存在 .bak 则拒绝，防二次覆盖）
#   swap      设备 loop-next.wav → loop.wav（同 fs mv 原子替换，无缺失窗口）
#   rollback  设备 loop.wav.bak → loop.wav（同 fs mv 原子恢复）
#
# 硬门（不在本脚本内自动执行）：
#   预听门 = 替换前装机预听 ≥3 轮（ASR 听写一致 ≥2/3 / audioSec≥1.0 / 非空 /
#   无长尾噪声 / 无语义漂移），任一不过 → 暂停回报，不调用 swap。
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
MODEL_DIR="$REPO/app/src/main/assets/install/tts/kokoro-multi-lang-v1_1"
TEXT="你好呀小猫"
SID=47
SPEED="1.0"
SR_OUT=16000
WORK=/tmp/opencode
OUT_PNG="$WORK/loop-next.wav"
DONE="$OUT_PNG.done"
DEV_PKG="com.naoacrtoc.app"
DEV_INJ="files/models/inject"
STAGING="/data/local/tmp/naoacrtoc-fetchinject.wav"
SHA_LOCAL=""
SHA_DEV=()

die() { echo "fetch-inject: ERROR: $*" >&2; exit 1; }
dev() { adb -s d5b395cf shell "run-as $DEV_PKG sh -c \"$*\""; }

gen_py() { python3 - "$MODEL_DIR" "$OUT_PNG" <<'PYEOF'
import sys, wave, hashlib
import numpy as np
import sherpa_onnx

MODEL_DIR, OUT = sys.argv[1], sys.argv[2]
TEXT, SID, SPEED = "你好呀小猫", 47, 1.0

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
audio = tts.generate(TEXT, sid=SID, speed=SPEED)
f = np.asarray(audio.samples, dtype=np.float32)
assert f.size > 0, "empty synthesis"

peak = float(np.max(np.abs(f)))
gain = 0.95 / peak if peak > 0 else 1.0          # 峰值归一化（生产同式）
f = f * gain

n = int(round(f.size * 16000 / audio.sample_rate))  # 24k -> 16k 线性插值
t = np.linspace(0.0, f.size - 1.0, num=n)
pcm = np.interp(t, np.arange(f.size), f).astype(np.float32)
tail = pcm[-int(0.2 * 16000):]
tail_rms = float(np.sqrt(np.mean(tail ** 2)))
full_rms = float(np.sqrt(np.mean(pcm ** 2)))

s16 = np.clip(np.round(pcm * 32767.0), -32768, 32767).astype(np.int16)
with wave.open(OUT, "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
    w.writeframes(s16.tobytes())

raw = open(OUT, "rb").read()
sha = hashlib.sha256(raw).hexdigest()
dur = len(s16) / 16000.0
meta = (
    f"file={OUT}\nsha256={sha}\nbytes={len(raw)}\nduration_s={dur:.3f}\n"
    f"samples_16k={len(s16)}\nengine=sherpa_onnx-{sherpa_onnx.__version__ if hasattr(sherpa_onnx,'__version__') else '1.13.8'}\n"
    f"model=kokoro-multi-lang-v1_1 (model.int8.onnx)\nsid={SID} speed={SPEED} text={TEXT}\n"
    f"pipeline=24k-synth -> peak-norm-0.95 -> linear-resample-16k -> pcm16-mono\n"
    f"rms_full={full_rms:.4f} rms_tail_0.2s={tail_rms:.4f}\n"
)
open(OUT + ".done", "w").write(meta)
print(meta, end="")
PYEOF
}

sha_of() { sha256sum "$1" | awk '{print $1}'; }

cmd_generate() {
  [ -f "$MODEL_DIR/model.int8.onnx" ] || die "模型缺失: $MODEL_DIR/model.int8.onnx"
  gen_py
}

cmd_verify() {
  [ -f "$OUT_PNG" ] || die "本地产物不存在: $OUT_PNG"
  [ -f "$DONE" ] || die "complete 标记缺失: $DONE"
  SHA_LOCAL=$(sha_of "$OUT_PNG")
  grep -q "sha256=$SHA_LOCAL" "$DONE" || die "sha256 与 .done 不一致: $SHA_LOCAL"
  python3 - "$OUT_PNG" "$SHA_LOCAL" <<'PYEOF'
import sys, wave, hashlib, re
out, expect_sha = sys.argv[1], sys.argv[2]
with wave.open(out, "rb") as w:
    ch, wdt, sr = w.getnchannels(), w.getsampwidth(), w.getframerate()
    n = w.getnframes()
with open(out, "rb") as f:
    sha = hashlib.sha256(f.read()).hexdigest()
dur = n / sr
done = open(out + ".done").read()
tail_rms = float(re.search(r"rms_tail_0\.2s=([\d.]+)", done).group(1))
full_rms = float(re.search(r"rms_full=([\d.]+)", done).group(1))
ok = True
def chk(name, cond):
    global ok
    print(f"  [{'PASS' if cond else 'FAIL'}] {name}")
    ok = ok and cond
chk("header PCM16 mono", ch == 1 and wdt == 2)
chk(f"sample-rate=16000 (got {sr})", sr == 16000)
chk("非空", n > 0)
chk(f"时长域 [1.0,1.8]s (got {dur:.3f})", 1.0 <= dur <= 1.8)
chk(f"006b 恒域 <1.6s (got {dur:.3f})", dur < 1.6)
chk("尾静音比 <5% (0.2s tail/full)", full_rms == 0 or tail_rms / full_rms < 0.05)
chk("sha256 与 .done 一致", sha == expect_sha)
sys.exit(0 if ok else 1)
PYEOF
}

cmd_push() {
  [ -f "$OUT_PNG" ] || die "本地产物不存在（先 generate）"
  cmd_verify >/dev/null
  adb -s d5b395cf push "$OUT_PNG" "$STAGING" >/dev/null
  DEV_SHA=$(adb -s d5b395cf shell "sha256sum $STAGING" | awk '{print $1}')
  SHA_LOCAL=$(sha_of "$OUT_PNG")
  [ "$DEV_SHA" = "$SHA_LOCAL" ] || die "staging sha 不一致: local=$SHA_LOCAL staging=$DEV_SHA"
  dev "cp /data/local/tmp/naoacrtoc-fetchinject.wav $DEV_INJ/loop-next.wav"
  DEV_SHA2=$(adb -s d5b395cf shell "run-as $DEV_PKG sha256sum $DEV_INJ/loop-next.wav" | awk '{print $1}')
  [ "$DEV_SHA2" = "$SHA_LOCAL" ] || die "inject sha 不一致: expect=$SHA_LOCAL device=$DEV_SHA2"
  adb -s d5b395cf shell "rm -f $STAGING" >/dev/null
  echo "push OK: dev sha=$DEV_SHA2"
}

cmd_backup() {
  # 事故加固（r9 · 裁决 2026-10-22 十八 二-1）：判定必须走与功能同链路且真实可达 exit code。
  # 禁用 `adb exec-out "run-as … test"`——该链路 fail-open（远端失败仍 exit=0，事故①根源）。
  if adb -s d5b395cf shell "run-as $DEV_PKG sh -c 'test -f $DEV_INJ/loop.wav.bak'" >/dev/null 2>&1; then
    die "loop.wav.bak 已存在（防二次覆盖，先 rollback 或人工裁决）"
  fi
  dev "cp -p $DEV_INJ/loop.wav $DEV_INJ/loop.wav.bak"
  A=$(dev "sha256sum $DEV_INJ/loop.wav" | awk '{print $1}')
  B=$(dev "sha256sum $DEV_INJ/loop.wav.bak" | awk '{print $1}')
  [ "$A" = "$B" ] || die "备份 sha 不一致: loop=$A bak=$B"
  echo "backup OK: loop.wav.bak sha=$B"
}

cmd_swap() {
  # 事故加固（r9 · 裁决十八 二-1）：swap 必须 fail-fast 前置——
  # loop.wav.bak 存在且与替换前 loop.wav 逐位一致，否则拒绝（杜绝无备份覆盖重演）。
  if ! adb -s d5b395cf shell "run-as $DEV_PKG sh -c 'test -f $DEV_INJ/loop.wav.bak'" >/dev/null 2>&1; then
    die "loop.wav.bak 不存在——拒绝 swap（事故加固：先 backup 成功才允许替换）"
  fi
  CUR=$(dev "sha256sum $DEV_INJ/loop.wav" | awk '{print $1}')
  BAK=$(dev "sha256sum $DEV_INJ/loop.wav.bak" | awk '{print $1}')
  [ "$CUR" = "$BAK" ] || die "loop.wav($CUR) ≠ bak($BAK)——拒绝（替换已完成过或备份过期）"
  DEV_SHA=$(adb -s d5b395cf shell "run-as $DEV_PKG sha256sum $DEV_INJ/loop-next.wav" | awk '{print $1}')
  SHA_LOCAL=$(grep -oP 'sha256=\K[0-9a-f]{64}' "$DONE" 2>/dev/null || sha_of "$OUT_PNG")
  [ "$DEV_SHA" = "$SHA_LOCAL" ] || die "loop-next 与本地不一致（先 push）"
  # 原子替换：cp 到同 fs 的 .new 再 mv（PetLoop 自举只在缺失时重建，杜绝缺失窗口）
  dev "cp $DEV_INJ/loop-next.wav $DEV_INJ/loop.wav.new && mv -f $DEV_INJ/loop.wav.new $DEV_INJ/loop.wav"
  FINAL=$(adb -s d5b395cf shell "run-as $DEV_PKG sha256sum $DEV_INJ/loop.wav" | awk '{print $1}')
  [ "$FINAL" = "$SHA_LOCAL" ] || die "替换后 sha 不一致: $FINAL"
  echo "swap OK: loop.wav sha=$FINAL"
}

cmd_rollback() {
  dev "test -f $DEV_INJ/loop.wav.bak" || die "loop.wav.bak 不存在"
  dev "cp $DEV_INJ/loop.wav.bak $DEV_INJ/loop.wav.new && mv -f $DEV_INJ/loop.wav.new $DEV_INJ/loop.wav"
  FINAL=$(adb -s d5b395cf shell "run-as $DEV_PKG sha256sum $DEV_INJ/loop.wav" | awk '{print $1}')
  BAK=$(adb -s d5b395cf shell "run-as $DEV_PKG sha256sum $DEV_INJ/loop.wav.bak" | awk '{print $1}')
  [ "$FINAL" = "$BAK" ] || die "回滚 sha 不一致: loop=$FINAL bak=$BAK"
  echo "rollback OK: loop.wav sha=$FINAL"
}

case "${1:-help}" in
  generate) cmd_generate ;;
  verify)   cmd_verify ;;
  push)     cmd_push ;;
  backup)   cmd_backup ;;
  swap)     cmd_swap ;;
  rollback) cmd_rollback ;;
  *) sed -n '2,40p' "$0" ;;
esac
