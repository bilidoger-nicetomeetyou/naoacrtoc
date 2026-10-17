#!/usr/bin/env bash
# 带指数退避的持久下载（GitHub Release 限速场景）
cd "$(dirname "$0")/.." || exit 1
GROUP="$1"; MAX="${2:-40}"; DELAY0=10
for i in $(seq 1 $MAX); do
  if bash tools/fetch-models.sh "$GROUP"; then
    echo "[完成] 第 $i 次尝试成功"; exit 0
  fi
  d=$((DELAY0 + i * 4))
  [ "$d" -gt 60 ] && d=60
  echo "[重试 $i/$MAX] ${d}s 后再试"
  sleep "$d"
done
echo "[放弃] $GROUP 超过 $MAX 次"; exit 1
