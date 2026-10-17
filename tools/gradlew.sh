#!/usr/bin/env bash
# 使用本地已缓存的 Gradle distribution（services.gradle.org 在本机不可达，
# 官方 `gradle wrapper` 任务会因 URL 校验失败而中断）。
# 优先级：
#   1. 缓存中已存在的 9.6.0 distribution
#   2. 项目内 gradlew（若 distribution 已缓存到 wrapper dists）
set -euo pipefail
cd "$(dirname "$0")/.."

VER="9.6.0"
CAND=$(ls -d "$HOME"/.gradle/wrapper/dists/gradle-$VER-bin/*/gradle-$VER/bin/gradle 2>/dev/null | head -1 || true)

if [ -n "$CAND" ] && [ -x "$CAND" ]; then
  exec "$CAND" "$@"
fi

if [ -x "./gradlew" ]; then
  exec ./gradlew "$@"
fi

echo "未找到 Gradle $VER。请先运行：bash tools/bootstrap.sh" >&2
exit 1