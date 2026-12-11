#!/usr/bin/env bash
# 首次环境准备（全部免 sudo）
#   1. 安装 SDK 组件：cmake 3.31.6 + NDK 29
#   2. vendored llama.cpp（pin 到 tag b11681）
#
# 用法: bash tools/bootstrap.sh [--skip-sdk] [--skip-llama]
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
CMAKE_VER="3.31.6"
NDK_VER="${NDK_VER:-29.0.14206865}"
LLAMA_TAG="${LLAMA_TAG:-b11681}"

# KleidiAI：ggml 会尝试从 github.com 自动下载，本机不可达（F-05）。
# 改为预置到 third_party/kleidiai，由 CMake 的 FETCHCONTENT_SOURCE_DIR_* 指向它。
KLEIDIAI_TAG="v1.31.0"
KLEIDIAI_MD5="930495f3aeb16b25dc18a2bde45924f4"
KLEIDIAI_SOURCES=(
  "https://gh-proxy.com/https://github.com/ARM-software/kleidiai/releases/download/${KLEIDIAI_TAG}/kleidiai-${KLEIDIAI_TAG}-src.tar.gz"
  "https://ghfast.top/https://github.com/ARM-software/kleidiai/releases/download/${KLEIDIAI_TAG}/kleidiai-${KLEIDIAI_TAG}-src.tar.gz"
)

# GitHub 直连极慢，gitcode 镜像为默认源（ADR-005 分层策略的延伸：源码源）
LLAMA_SOURCES=(
  "https://gitcode.com/gh_mirrors/ll/llama.cpp.git"
  "https://github.com/ggml-org/llama.cpp.git"
)

SKIP_SDK=0; SKIP_LLAMA=0
for a in "$@"; do
  case "$a" in
    --skip-sdk)   SKIP_SDK=1 ;;
    --skip-llama) SKIP_LLAMA=1 ;;
  esac
done

if [ "$SKIP_SDK" -eq 0 ]; then
  echo "== [1/3] 安装 SDK 组件 =="
  need=""
  [ -d "$ANDROID_HOME/cmake/$CMAKE_VER" ] || need+=" cmake;$CMAKE_VER"
  [ -d "$ANDROID_HOME/ndk/$NDK_VER" ] || need+=" ndk;$NDK_VER"
  if [ -n "$need" ]; then
    echo "   安装:$need"
    yes | "$SDKMANAGER" --install $need 2>&1 | tr '\r' '\n' | grep -viE "^$|deprecated|android CLI|learn more|replacement" || true
  else
    echo "   cmake $CMAKE_VER 与 ndk $NDK_VER 均已就绪"
  fi
fi

if [ "$SKIP_LLAMA" -eq 0 ]; then
  echo "== [2/3] vendored llama.cpp (tag $LLAMA_TAG) =="
  if [ -f third_party/llama.cpp/include/llama.h ]; then
    got=$(git -C third_party/llama.cpp describe --tags 2>/dev/null || echo "?")
    [ "$got" = "$LLAMA_TAG" ] && echo "   已就绪 ($got)" || echo "   版本不符(现 $got)，需重拉"
  else
    for src in "${LLAMA_SOURCES[@]}"; do
      echo "   尝试 $src"
      rm -rf third_party/llama.cpp
      if timeout 300 git clone --depth 1 --branch "$LLAMA_TAG" --single-branch "$src" third_party/llama.cpp 2>&1 | tail -1; then
        [ -f third_party/llama.cpp/include/llama.h ] && { echo "   ✓ 完成（$src）"; break; }
      fi
    done
  fi

  echo "== [3/3] KleidiAI ($KLEIDIAI_TAG) =="
  if [ -d third_party/kleidiai/kai ]; then
    echo "   已就绪"
  else
    tmp=$(mktemp -d)
    for u in "${KLEIDIAI_SOURCES[@]}"; do
      echo "   尝试 ${u:0:56}..."
      curl -sSL --max-time 300 -o "$tmp/kd.tar.gz" "$u" && break
    done
    got_md5=$(md5sum "$tmp/kd.tar.gz" | cut -d' ' -f1)
    if [ "$got_md5" = "$KLEIDIAI_MD5" ]; then
      mkdir -p third_party/kleidiai
      tar xzf "$tmp/kd.tar.gz" -C third_party/kleidiai --strip-components=1
      echo "   ✓ 完成（MD5 校验通过）"
    else
      echo "   ✗ MD5 不符: $got_md5 != $KLEIDIAI_MD5"
    fi
    rm -rf "$tmp"
  fi
fi

echo
echo "== 自检 =="
printf "  cmake : "; [ -d "$ANDROID_HOME/cmake/$CMAKE_VER" ] && echo "✓ $CMAKE_VER" || echo "✗ 缺失"
printf "  ndk   : "; [ -d "$ANDROID_HOME/ndk/$NDK_VER" ] && echo "✓ $NDK_VER" || echo "✗ 缺失"
printf "  llama.cpp : "; [ -f third_party/llama.cpp/include/llama.h ] && echo "✓ $(git -C third_party/llama.cpp describe --tags 2>/dev/null)" || echo "✗ 缺失"
printf "  kleidiai  : "; [ -d third_party/kleidiai/kai ] && echo "✓" || echo "✗ 缺失"