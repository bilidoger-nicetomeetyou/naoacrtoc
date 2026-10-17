#!/usr/bin/env bash
# 断点续传 + 多路 Range 并行下载器
# 用法: fetch.sh <输出文件> <并发数> <候选URL> [更多候选URL...]
#
# 说明:
#  - GitHub Release 单流约 60KB/s，8 路 Range 并发约 300KB/s
#  - 不用 HEAD 探大小（Release CDN 的 HEAD 不稳定），改用 Range 探针
#  - 候选 URL 顺序尝试，命中后固定使用该源
set -uo pipefail

OUT="${1:?用法: fetch.sh <out> [jobs] <url...>}"
JOBS="${2:-8}"
shift 2
CANDIDATES=("$@")
[ ${#CANDIDATES[@]} -eq 0 ] && { echo "缺少 URL"; exit 1; }

CHUNK=$((2 * 1024 * 1024))
[ -s "$OUT.done" ] && { echo "[SKIP] 已完成 $OUT"; exit 0; }
mkdir -p "$(dirname "$OUT")"

# 并发锁：同一目标只允许一个实例写分片。
# （实测踩过：重试循环启动新实例时旧实例未退出，两者并发追加导致分片超量、静默损坏）
LOCK="${OUT}.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  # 陈旧锁：持有进程已不存在则清除
  oldpid=$(cat "$LOCK/pid" 2>/dev/null || echo "")
  if [ -n "$oldpid" ] && ! kill -0 "$oldpid" 2>/dev/null; then
    rm -rf "$LOCK"
  else
    echo "[BUSY] 已有实例在下载 $OUT，跳过（pid=${oldpid:-?}）"; exit 0
  fi
  mkdir -p "$LOCK" || { echo "[BUSY] $OUT"; exit 0; }
fi
echo $$ > "$LOCK/pid"
cleanup() { rm -rf "$LOCK"; }
trap cleanup EXIT INT TERM

probe_size() {
  curl -sSL --max-time 45 -r 0-0 -D - -o /dev/null "$1" 2>/dev/null \
    | tr -d '\r' | awk 'BEGIN{IGNORECASE=1}
        /^content-range:/{n=split($0,a,"/"); v=a[n]}
        END{gsub(/[^0-9]/,"",v); if(v!="") print v}'
}

TOTAL=""; URL=""
for u in "${CANDIDATES[@]}"; do
  n=$(probe_size "$u")
  if [ -n "$n" ] && [ "$n" -gt 100000 ] 2>/dev/null; then TOTAL="$n"; URL="$u"; break; fi
  echo "[探测失败] $u"
done

if [ -z "$TOTAL" ]; then
  # 单流兜底：必须校验产物大小，防止把 "Not Found" 错误页当成功（实测踩过）
  echo "[WARN] 无法探测大小，尝试单流续传"
  for u in "${CANDIDATES[@]}"; do
    curl -sSL -C - --max-time 900 -o "$OUT" "$u" || continue
    sz=$(stat -c%s "$OUT" 2>/dev/null || echo 0)
    if [ "$sz" -gt 100000 ] && [ "$(head -c 15 "$OUT" | tr -d '\0')" != "Not Found" ]; then
      touch "$OUT.done"; echo "[OK] $OUT (单流 $sz 字节)"; exit 0
    fi
    echo "[拒绝] $u 返回 $sz 字节，疑似错误页"
    rm -f "$OUT"
  done
  echo "[FAIL] $OUT"; exit 1
fi

echo "[开始] $OUT  共 $((TOTAL/1048576))MB  并发 $JOBS  源=${URL:0:70}"
PARTDIR="${OUT}.parts"; mkdir -p "$PARTDIR"
SEG=$(( (TOTAL + JOBS - 1) / JOBS ))

# 分段一致性守卫：并发数或总长变化时必须丢弃旧分片，
# 否则续传偏移错位会产出**静默损坏**的文件（实测踩过）
META="$PARTDIR/.meta"
if [ -f "$META" ]; then
  old_seg=$(cat "$META")
  if [ "$old_seg" != "$TOTAL:$JOBS" ]; then
    echo "[警告] 分段参数变化($old_seg → $TOTAL:$JOBS)，丢弃旧分片重来"
    rm -f "$PARTDIR"/p*
  fi
else
  [ -n "$(ls -1 "$PARTDIR"/p* 2>/dev/null)" ] && { echo "[警告] 分片存在但无元数据，丢弃重来"; rm -f "$PARTDIR"/p*; }
fi
echo "$TOTAL:$JOBS" > "$META"

START=$(date +%s)

# 每个 job 负责一段**连续区间**，覆盖全部字节（不是固定 2MB 分片，否则大文件永远下不完）
for i in $(seq 0 $((JOBS - 1))); do
  (
    s=$((i * SEG))
    e=$((s + SEG - 1))
    [ "$e" -ge "$TOTAL" ] && e=$((TOTAL - 1))
    [ "$s" -gt "$e" ] && exit 0
    f="$PARTDIR/p$i"; want=$((e - s + 1))
    while :; do
      have=0; [ -f "$f" ] && have=$(stat -c%s "$f" 2>/dev/null || echo 0)
      [ "$have" -ge "$want" ] && break
      [ "$have" -gt "$want" ] && { rm -f "$f"; have=0; }   # 超量即损坏，丢弃本段重来

      rs=$((s + have)); need=$((want - have))
      tmp="$PARTDIR/.t$i"
      code=$(timeout 300 curl -sSL --speed-time 90 --speed-limit 500 \
              -w '%{http_code}' -r ${rs}-${e} -o "$tmp" "$URL" 2>/dev/null | tail -1)

      sz=0; [ -f "$tmp" ] && sz=$(stat -c%s "$tmp" 2>/dev/null || echo 0)

      if [ "$code" = "206" ] && [ "$sz" -gt 0 ]; then
        # 正常：只接受不超过剩余量的数据
        if [ "$sz" -gt "$need" ]; then
          dd if="$tmp" of="$f" bs=1 count="$need" oflag=append conv=notrunc status=none
        else
          cat "$tmp" >> "$f"
        fi
      elif [ "$code" = "200" ] && [ "$sz" -ge "$TOTAL" ]; then
        # 服务器忽略 Range 返回全量：自行切片
        echo "   [段$i] 服务器忽略 Range，本地切片"
        dd if="$tmp" of="$f" bs=1 skip="$rs" count="$need" oflag=append conv=notrunc status=none
      else
        sleep 2
      fi
      rm -f "$tmp"
    done
  ) &
done
wait

cat $(ls -1 "$PARTDIR"/p* 2>/dev/null | sort -V) > "$OUT" 2>/dev/null
GOT=$(stat -c%s "$OUT" 2>/dev/null || echo 0)
ELAPSED=$(( $(date +%s) - START + 1 ))

if [ "$GOT" = "$TOTAL" ]; then
  touch "$OUT.done"
  echo "[OK] $OUT  $((GOT/1048576))MB / ${ELAPSED}s = $((GOT/ELAPSED/1024)) KB/s"
  rm -rf "$PARTDIR"
else
  echo "[PAUSE] $OUT  期望 $TOTAL 实得 $GOT（重跑自动续传）"
  exit 1
fi