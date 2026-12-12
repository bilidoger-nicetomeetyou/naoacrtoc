#!/usr/bin/env bash
# Offline verifier for a published release APK.
#
# Usage:
#   tools/verify-release.sh <apk> [SHA256SUMS]
#
# The APK SHA-256 is compared with the entry for its basename in SHA256SUMS
# (default: a SHA256SUMS file next to the APK). When aapt and apksigner are
# available (located from ANDROID_HOME, ANDROID_SDK_ROOT, or PATH), the
# script also prints the package name, versionCode, versionName, native
# ABIs, and signing certificate SHA-256, and fails when signature
# verification fails. When a tool is missing, that check is reported as
# skipped and the hash result still decides PASS/FAIL.
# Read-only: the APK is never modified. No network access is used.
set -uo pipefail
export LC_ALL=C

fail() {
  printf 'FAIL: %s\n' "$1" >&2
  exit 1
}

usage() {
  cat <<'EOF'
Usage: tools/verify-release.sh <apk> [SHA256SUMS]

Verify a downloaded release APK offline:
  * compares the APK SHA-256 with the entry for its basename in SHA256SUMS
    (default: a SHA256SUMS file next to the APK)
  * prints package, versionCode, versionName, native ABIs, and the signing
    certificate SHA-256 when aapt/apksigner are available from
    ANDROID_HOME, ANDROID_SDK_ROOT, or PATH; missing tools are reported as
    skipped and do not change the hash result
Exits non-zero on hash mismatch, unreadable APK, or signature failure.
EOF
}

trim_left() {
  local s=$1
  while [ -n "$s" ]; do
    case "${s:0:1}" in
      ' '|$'\t') s=${s:1} ;;
      *) break ;;
    esac
  done
  printf '%s' "$s"
}

trim_right() {
  local s=$1
  while [ -n "$s" ]; do
    case "${s: -1}" in
      ' '|$'\t'|$'\r') s=${s:0:${#s}-1} ;;
      *) break ;;
    esac
  done
  printf '%s' "$s"
}

print_indented() {
  local line
  while IFS= read -r line; do
    printf '  %s\n' "$line"
  done <<< "$1"
}

# Print the value of attr='...' from an aapt badging line; rc=1 when absent.
get_attr() {
  local line=$1 key=$2 rest
  case "$line" in
    *"$key='"*)
      rest=${line#*"$key='"}
      printf '%s' "${rest%%\'*}"
      ;;
    *) return 1 ;;
  esac
}

# Locate a build tool: newest SDK build-tools dir first, then a loose
# build-tools/<tool> file, then PATH. Sets TOOL and TOOL_FROM (sdk|path).
TOOL=
TOOL_FROM=
find_tool() {
  local name=$1 sdk d cand sorted dir_list
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    [ -n "$sdk" ] || continue
    if [ -d "$sdk/build-tools" ]; then
      dir_list=
      for d in "$sdk"/build-tools/*/; do
        [ -d "$d" ] || continue
        dir_list="${dir_list}${d}"$'\n'
      done
      if [ -n "$dir_list" ]; then
        sorted=$(printf '%s' "$dir_list" | sort -rV)
        while IFS= read -r d; do
          cand="${d}${name}"
          if [ -f "$cand" ] && [ -x "$cand" ]; then
            TOOL=$cand; TOOL_FROM=sdk; return 0
          fi
        done <<< "$sorted"
      fi
      cand="$sdk/build-tools/$name"
      if [ -f "$cand" ] && [ -x "$cand" ]; then
        TOOL=$cand; TOOL_FROM=sdk; return 0
      fi
    fi
  done
  cand=$(command -v "$name" 2>/dev/null || true)
  if [ -n "$cand" ] && [ -x "$cand" ]; then
    TOOL=$cand; TOOL_FROM=path; return 0
  fi
  TOOL=
  TOOL_FROM=
  return 1
}

report_tool() {
  if [ "$TOOL_FROM" = sdk ]; then
    printf '%s: %s\n' "$1" "$TOOL"
  else
    printf '%s: found on PATH\n' "$1"
  fi
}

if [ $# -eq 0 ] || [ $# -gt 2 ]; then
  usage >&2
  exit 2
fi
case "${1:-}" in
  -h|--help|help) usage; exit 0 ;;
esac

APK=$1
SUMS_ARG=${2:-}

command -v sha256sum >/dev/null 2>&1 \
  || fail "sha256sum not found. Install coreutils (it provides sha256sum) and re-run."

[ -f "$APK" ] || fail "unreadable APK: $APK (not a regular file)"
[ -r "$APK" ] || fail "unreadable APK: $APK (not readable)"
[ -s "$APK" ] || fail "unreadable APK: $APK (empty file)"
magic=$(head -c 2 -- "$APK" 2>/dev/null || true)
[ "$magic" = "PK" ] || fail "unreadable APK: $APK (not a ZIP/APK archive)"

apk_base=${APK##*/}
case "$APK" in
  */*) apk_dir=${APK%/*}; [ -n "$apk_dir" ] || apk_dir=/ ;;
  *) apk_dir=. ;;
esac

if [ -n "$SUMS_ARG" ]; then
  SUMS=$SUMS_ARG
else
  SUMS="$apk_dir/SHA256SUMS"
fi
[ -f "$SUMS" ] || fail "SHA256SUMS not found: $SUMS (pass its path as the second argument)"
[ -r "$SUMS" ] || fail "SHA256SUMS not readable: $SUMS"

expected=
while IFS= read -r line || [ -n "$line" ]; do
  line=${line%$'\r'}
  case "$line" in
    '\\'*) line=${line#\\} ;;
  esac
  case "$line" in
    ''|'#'*) continue ;;
  esac
  entry_hash=${line%%[[:space:]]*}
  rest=$(trim_left "${line:${#entry_hash}}")
  case "$rest" in
    '*'*) rest=${rest:1} ;;
  esac
  entry_base=${rest##*/}
  if [ "$entry_base" = "$apk_base" ]; then
    case "$entry_hash" in
      ''|*[!0-9a-fA-F]*)
        fail "malformed SHA-256 entry for $apk_base in $SUMS" ;;
    esac
    [ "${#entry_hash}" -eq 64 ] \
      || fail "malformed SHA-256 entry for $apk_base in $SUMS"
    expected=$entry_hash
    break
  fi
done < "$SUMS"
[ -n "$expected" ] \
  || fail "hash mismatch: no SHA-256 entry for $apk_base in $SUMS (entry absent)"

actual_line=$(sha256sum -- "$APK" 2>/dev/null) \
  || fail "unreadable APK: $APK (sha256sum failed)"
actual=${actual_line%%[[:space:]]*}
expected_lc=${expected,,}
actual_lc=${actual,,}
if [ "$actual_lc" != "$expected_lc" ]; then
  printf 'FAIL: SHA-256 hash mismatch for %s\n' "$apk_base" >&2
  printf '  expected (SHA256SUMS): %s\n' "$expected_lc" >&2
  printf '  actual:                %s\n' "$actual_lc" >&2
  exit 1
fi
printf 'SHA-256: %s (matches SHA256SUMS)\n' "$actual_lc"

SKIPPED=0

if find_tool aapt; then
  report_tool aapt
  badging=$("$TOOL" dump badging "$APK" 2>&1)
  rc=$?
  if [ $rc -ne 0 ]; then
    printf 'FAIL: aapt dump badging failed for %s\n' "$apk_base" >&2
    [ -n "$badging" ] && print_indented "$badging" >&2
    exit 1
  fi
  pkg_line=
  abi_line=
  while IFS= read -r l; do
    case "$l" in
      'package: '*) [ -z "$pkg_line" ] && pkg_line=$l ;;
      'native-code: '*) [ -z "$abi_line" ] && abi_line=$l ;;
    esac
  done <<< "$badging"
  pkg_name=$(get_attr "$pkg_line" name || true)
  vcode=$(get_attr "$pkg_line" versionCode || true)
  vname=$(get_attr "$pkg_line" versionName || true)
  if [ -z "$pkg_line" ] || [ -z "$pkg_name" ] || [ -z "$vcode" ] || [ -z "$vname" ]; then
    fail "unreadable APK: could not read package/versionCode/versionName from aapt badging for $apk_base"
  fi
  abis=
  if [ -n "$abi_line" ]; then
    abi_rest=$(trim_left "${abi_line#'native-code: '}")
    while [ -n "$abi_rest" ]; do
      abi_rest=$(trim_left "$abi_rest")
      case "$abi_rest" in
        "'"*)
          abi_rest=${abi_rest:1}
          tok=${abi_rest%%\'*}
          abi_rest=${abi_rest:${#tok}}
          case "$abi_rest" in
            "'"*) abi_rest=${abi_rest:1} ;;
            *) break ;;
          esac
          if [ -n "$tok" ]; then
            abis="${abis:+$abis }$tok"
          fi
          ;;
        *) break ;;
      esac
    done
  fi
  [ -n "$abis" ] || abis="(none reported by aapt)"
  printf 'package: %s\n' "$pkg_name"
  printf 'versionCode: %s\n' "$vcode"
  printf 'versionName: %s\n' "$vname"
  printf 'native ABIs: %s\n' "$abis"
else
  SKIPPED=1
  printf 'SKIP: aapt not found; package, versionCode, versionName, and native ABIs not reported.\n'
  printf '      Install Android SDK build-tools (e.g. sdkmanager %s) and set ANDROID_HOME or ANDROID_SDK_ROOT, or put aapt on PATH.\n' "'build-tools;36.0.0'"
fi

if find_tool apksigner; then
  report_tool apksigner
  cert_out=$("$TOOL" verify --print-certs "$APK" 2>&1)
  rc=$?
  if [ $rc -ne 0 ]; then
    printf 'FAIL: signature verification failed for %s (apksigner verify)\n' "$apk_base" >&2
    [ -n "$cert_out" ] && print_indented "$cert_out" >&2
    exit 1
  fi
  cert=
  while IFS= read -r l; do
    lower=${l,,}
    case "$lower" in
      *'sha-256 digest:'*)
        if [[ $l =~ [Dd]igest:[[:space:]]*([^[:space:]]+) ]]; then
          cert=$(trim_right "$(trim_left "${BASH_REMATCH[1]}")")
        fi
        break
        ;;
    esac
  done <<< "$cert_out"
  [ -n "$cert" ] \
    || fail "signature verification failed for $apk_base: could not read signing certificate SHA-256 from apksigner output"
  # Normalize to the colon-separated uppercase form used in the release notes
  # (apksigner versions differ: some print colons, some print plain hex).
  cert_hex=${cert//[!0-9a-fA-F]/}
  if [ "${#cert_hex}" -eq 64 ]; then
    cert_hex=${cert_hex^^}
    cert=
    i=0
    while [ $i -lt 64 ]; do
      pair=${cert_hex:$i:2}
      cert="${cert:+$cert:}$pair"
      i=$((i + 2))
    done
  fi
  printf 'Signing certificate SHA-256: %s\n' "$cert"
else
  SKIPPED=1
  printf 'SKIP: apksigner not found; signature verification and signing certificate SHA-256 not reported.\n'
  printf '      Install Android SDK build-tools (e.g. sdkmanager %s) and set ANDROID_HOME or ANDROID_SDK_ROOT, or put apksigner on PATH.\n' "'build-tools;36.0.0'"
fi

if [ $SKIPPED -eq 1 ]; then
  printf 'PASS: %s SHA-256 matches SHA256SUMS (build-tools checks skipped, see above).\n' "$apk_base"
else
  printf 'PASS: %s SHA-256 matches SHA256SUMS and signature verification.\n' "$apk_base"
fi
exit 0
