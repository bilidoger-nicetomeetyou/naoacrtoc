#!/usr/bin/env bash
# 模型与运行时资产完整性校验（ADR-005 / F-07）
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

STATIC_ONLY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --static-only)
      STATIC_ONLY=1
      shift
      ;;
    --help)
      echo "Usage: verify-models.sh [--static-only]"
      echo "  --static-only  Run only the frozen-constraint static scan"
      exit 0
      ;;
    *)
      echo "Usage: verify-models.sh [--static-only]" >&2
      exit 2
      ;;
  esac
done

FAIL=0
ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; FAIL=1; }

if [ "$STATIC_ONLY" -eq 0 ]; then
  echo "== 第三方源码 =="
if [ -f third_party/llama.cpp/include/llama.h ]; then
  tag=$(git -C third_party/llama.cpp describe --tags 2>/dev/null || echo "?")
  [ "$tag" = "b11681" ] && ok "llama.cpp $tag" || bad "llama.cpp 版本异常: $tag（应为 b11681，ADR-014）"
else
  bad "llama.cpp 缺失 → bash tools/bootstrap.sh"
fi

if [ -d third_party/kleidiai/kai ]; then
  kd_ver=$(sed -n 's/^[[:space:]]*VERSION \([0-9.]*\)$/\1/p' third_party/kleidiai/CMakeLists.txt | head -1)
  [ "$kd_ver" = "1.31.0" ] && ok "kleidiai $kd_ver（MD5 在 bootstrap 时校验）" \
    || bad "kleidiai 版本异常: ${kd_ver:-未知}（应为 1.31.0）"
else
  bad "kleidiai 缺失 → bash tools/bootstrap.sh"
fi

echo "== 运行时 AAR =="
AAR=third_party/sherpa/sherpa-onnx-1.13.8.aar
if [ -f "$AAR" ]; then
  sz=$(stat -c%s "$AAR")
  # 期望 50129134 字节；容忍代理镜像带来的极小差异，但拒绝明显残缺
  if [ "$sz" -ge 49000000 ] && [ "$sz" -le 52000000 ]; then
    unzip -t "$AAR" >/dev/null 2>&1 && ok "sherpa-onnx AAR $sz 字节，压缩包完整" \
      || bad "sherpa-onnx AAR 压缩包损坏"
  else
    bad "sherpa-onnx AAR 大小异常: $sz"
  fi
else
  bad "sherpa-onnx AAR 缺失 → bash tools/fetch-models.sh runtime"
fi

echo "== 模型资产 =="
chk_model() {
  local d="$1"; shift
  [ -d "$d" ] || { bad "缺少目录 $d"; return; }
  for f in "$@"; do
    if [ -s "$d/$f" ]; then ok "$d/$f ($(du -h "$d/$f" | cut -f1))"
    else bad "$d/$f 缺失或为空"; fi
  done
}
chk_model models/llm/archive Qwen3-0.6B-Q4_K_M.gguf
# D-ASR-01：asr/zh 主档已退役删除；asr/multi 由 APK assets 打包侧提供（ModelInstaller 解压），
# 本地 models/ 不持有 multi 档，故无 asr 校验行。
chk_model models/tts/kokoro-multi-lang-v1_0 model.onnx voices.bin tokens.txt lexicon-zh.txt
fi

echo "== 冻结约束静态扫描 =="
# 扫描代码时剥离注释（KDoc/XML 注释里提到禁用项是正常的说明，不是违规）
CODE=$(mktemp)
trap 'rm -f "$CODE"' EXIT
find app/src core/src llamacpp/src tools -type f \
     \( -name '*.kt' -o -name '*.java' -o -name '*.cpp' -o -name '*.h' \
        -o -name '*.xml' -o -name '*.kts' -o -name '*.sh' -o -name '*.toml' \) \
     ! -name 'verify-models.sh' -print0 2>/dev/null \
  | xargs -0 grep -h 2>/dev/null \
  | sed -e 's://.*::' -e 's:/\*.*\*/::' -e 's/^\s*[*#]\s*//' -e 's/<!--.*-->//' \
  > "$CODE"

c1=$(grep -cE "TextToSpeech|SpeechRecognizer" "$CODE" 2>/dev/null || true); c1=${c1:-0}
[ "$c1" -eq 0 ] && ok "无系统语音引擎引用 (F-02)" \
                || bad "发现系统 TTS/ASR 代码引用：$c1 处 (F-02 违规)"

c2=$(grep -c "huggingface\.co" "$CODE" 2>/dev/null || true); c2=${c2:-0}
[ "$c2" -eq 0 ] && ok "构建期无 HuggingFace 依赖 (F-07)" \
                || bad "构建期出现 huggingface.co：$c2 处 (F-07 违规)"

# F-03 / ADR-022：源码 manifest 必须恰为 8 项 allowlist。
# 用 Python 解析 XML，避免 grep 计数把多行 <uses-permission> 或注释算错。
PERM_EXPECTED=$(
  cat <<'EOF'
android.permission.FOREGROUND_SERVICE|
android.permission.FOREGROUND_SERVICE_MICROPHONE|
android.permission.FOREGROUND_SERVICE_SPECIAL_USE|
android.permission.INTERNET|
android.permission.POST_NOTIFICATIONS|
android.permission.READ_EXTERNAL_STORAGE|32
android.permission.RECORD_AUDIO|
android.permission.SYSTEM_ALERT_WINDOW|
EOF
)
PERM_EXPECTED=$(printf '%s\n' "$PERM_EXPECTED" | sort)
PERM_ACTUAL=$(
  python3 - <<'PY'
import sys
import xml.etree.ElementTree as ET

ns = "{http://schemas.android.com/apk/res/android}"
try:
    root = ET.parse("app/src/main/AndroidManifest.xml").getroot()
except Exception as exc:
    print(f"manifest parse error: {exc}", file=sys.stderr)
    sys.exit(2)

rows = []
for node in root.findall("uses-permission"):
    name = node.get(ns + "name") or ""
    max_sdk = node.get(ns + "maxSdkVersion") or ""
    rows.append(f"{name}|{max_sdk}")
print("\n".join(sorted(rows)))
PY
)
PERM_RC=$?
PERM_ACTUAL=$(printf '%s\n' "$PERM_ACTUAL" | sort)
if [ "$PERM_RC" -ne 0 ]; then
  bad "AndroidManifest 解析失败 (F-03)"
elif [ "$PERM_ACTUAL" = "$PERM_EXPECTED" ]; then
  ok "权限恰为 8 项 allowlist (F-03 / ADR-022)"
else
  bad "权限集合与 F-03 allowlist 不符 (F-03 / ADR-022)"
  diff -u <(printf '%s\n' "$PERM_EXPECTED") <(printf '%s\n' "$PERM_ACTUAL") | sed -n '1,30p' || true
fi

# ADR-022：网络 API 只允许出现在 ModelDownloader.kt；不得引入额外网络库。
NET_HITS=$(
  grep -rlE 'HttpURLConnection|java\.net\.URL($|[^A-Za-z])|OkHttp|okhttp|Socket\(|WebView' \
    app/src/main/java core/src/main/java llamacpp/src 2>/dev/null | sort || true
)
NET_EXPECTED="app/src/main/java/com/naoacrtoc/app/speech/ModelDownloader.kt"
if [ "$NET_HITS" = "$NET_EXPECTED" ]; then
  ok "网络 API 仅在 ModelDownloader.kt (ADR-022)"
else
  bad "网络 API 出现在 ModelDownloader.kt 之外 (ADR-022 违规)：${NET_HITS:-<none>}"
fi

NET_DEPS=$(
  grep -rniE 'okhttp|retrofit|ktor|volley|httpclient' \
    --include='*.gradle' --include='*.gradle.kts' --include='*.toml' . 2>/dev/null \
    | grep -v 'third_party/' || true
)
if [ -z "$NET_DEPS" ]; then
  ok "无额外网络库依赖 (ADR-022)"
else
  bad "发现额外网络库依赖 (ADR-022 违规)：${NET_DEPS}"
fi

if grep -qE 'usesCleartextTraffic[[:space:]]*=[[:space:]]*"true"' app/src/main/AndroidManifest.xml 2>/dev/null; then
  bad "manifest 开启 usesCleartextTraffic (SEC 违规)"
else
  ok "未开启明文流量 (SEC)"
fi

echo
[ "$FAIL" -eq 0 ] && echo "全部通过" || echo "存在未通过项（见上）"
exit $FAIL