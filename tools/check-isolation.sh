#!/usr/bin/env bash
# tools/check-isolation.sh — G-00-007 模块隔离断言执行器（F-15/F-16 第一/第二纪律）
#
# 模式：
#   snapshot                     存量跨模块耦合对清单（stdout，行格式 "from-module to-module"，排序去重）
#   check-new <baseline-file>    对照基线：新增耦合对 == 0 → PASS；否则 FAIL 并列出（存量欠账逐批清偿，不重罚存量）
#   check <base-ref> <declared>  任务级触达面检查：diff(base) 中的 app/|core/ 源路径 ⊆ 声明前缀集（逗号分隔）→ PASS
#   usage                        本帮助
#
# 纪律依据：AGENTS.md §0.5 / FROZEN-baseline.yaml F-15 F-16 / ADR-021
# 豁免面：router 与 core 基础面（缓存/日志工具）为合法耦合中心；同包内引用不入对。
# 触达面：本脚本属基础工具面（tools/），非 app 模块。
set -uo pipefail
export LC_ALL=C   # 基线排序确定性（跨 shell/环境 comm 对齐前提）
cd "$(dirname "$0")/.." || exit 1
mkdir -p /tmp/opencode

usage() { sed -n '2,20p' "$0"; exit 2; }

# ---- snapshot: 跨模块耦合对（模块根取包路径前两段 app/<x> 或 core/<x>）----
cmd_snapshot() {
  local f rel kind p1 p2 pkgA imp seg pkgB
  while IFS= read -r f; do
    case "$f" in
      app/src/main/java/*)  rel=${f#app/src/main/java/com/naoacrtoc/}; kind=app ;;
      core/src/main/java/*) rel=${f#core/src/main/java/com/naoacrtoc/}; kind=core ;;
      *) continue ;;
    esac
    # from-module：rel 前两段（app/speech）；根层单文件（MainActivity.kt）为独立结点
    p1=$(printf '%s' "$rel" | cut -d/ -f1)
    case "$rel" in
      */*) p2=$(printf '%s' "$rel" | cut -d/ -f2); case "$p2" in *.kt) p2=${p2%.kt} ;; esac ;;
      *)   p2="" ;;  # 单段 rel（com/naoacrtoc/ 直下文件）——cut 空字段整行直通防线
    esac
    if [ -n "$p2" ]; then pkgA="$p1/$p2"; else pkgA="${p1%.kt}"; fi
    while IFS= read -r imp; do
      case "$imp" in
        com.naoacrtoc.core.util.*) continue ;;            # 日志/工具全域豁免
        com.naoacrtoc.app.R|com.naoacrtoc.R|com.naoacrtoc.app.BuildConfig|com.naoacrtoc.BuildConfig|*_Databinding*|com.naoacrtoc.databinding*) continue ;;
        com.naoacrtoc.core.*)     seg=${imp#com.naoacrtoc.core.}; pkgB="core/${seg%%.*}" ;;
        com.naoacrtoc.app.*)      seg=${imp#com.naoacrtoc.app.}; pkgB="app/${seg%%.*}" ;;
        *) continue ;;
      esac
      [ "$pkgA" = "$pkgB" ] && continue                   # 同包自引
      printf '%s %s\n' "$pkgA" "$pkgB"
    done < <(git grep -hE '^import com\.naoacrtoc\.' -- "$f" 2>/dev/null | sed 's/^import //; s/ .*//' | sort -u)
  done < <(git ls-files '*.kt' | grep -E '^(app|core)/src/main/java/com/naoacrtoc/') | sort -u
}

cmd_check_new() {
  local basefile="$1"
  [ -s "$basefile" ] || { echo "[FAIL] 基线不存在/为空: $basefile"; exit 2; }
  cmd_snapshot > /tmp/opencode/isolation-now.txt
  local news
  news=$(comm -13 <(sort -u "$basefile") /tmp/opencode/isolation-now.txt | grep -vc '^$' || true)
  if [ "$news" -eq 0 ]; then
    echo "[PASS] 无新增跨模块耦合对（存量欠账见基线，清偿批次见 ADR-021）"; exit 0
  else
    echo "[FAIL] 新增耦合对 $news 条（F-15 星型纪律——新耦合须经 ADR 特批入基线）："
    comm -13 <(sort -u "$basefile") /tmp/opencode/isolation-now.txt | head -20
    exit 1
  fi
}

cmd_check() {
  local base="$1" declared="$2"
  git rev-parse --verify "$base" >/dev/null 2>&1 || { echo "[FAIL] base-ref 无效: $base"; exit 2; }
  local touched news=0 vio=0 f p ok
  touched=$(git diff --name-only "$base" | grep -E '^(app|core)/src/.*\.(kt|java)$' || true)
  [ -z "$touched" ] && { echo "[PASS] 源码触达为空"; exit 0; }
  while IFS= read -r f; do
    ok=0
    IFS=',' read -ra PRE <<< "$declared"
    for p in "${PRE[@]}"; do
      p="${p# }"; p="${p% }"; p="${p%/}"
      [ -n "$p" ] || continue
      case "$f" in ${p}*) ok=1; break ;; esac
    done
    [ $ok -eq 1 ] || { echo "[VIOLATION] $f"; vio=$((vio+1)); }
  done <<< "$touched"
  if [ "$vio" -eq 0 ]; then
    echo "[PASS] 触达路径全部 ⊆ 声明集（声明=「触达模块清单」）"
    exit 0
  else
    echo "[FAIL] 越界 $vio 路径（F-15 条款三：diff ⊄ 声明）"; exit 1
  fi
}

case "${1:-}" in
  snapshot)  cmd_snapshot ;;
  check-new) [ -n "${2:-}" ] || usage; cmd_check_new "$2" ;;
  check)     [ $# -eq 3 ] || usage; cmd_check "$2" "$3" ;;
  *) usage ;;
esac
