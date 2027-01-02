#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
trace="$work/trace"
target=org.example/.Home
mode=ok
dump_mode=foreground
top_pkg=org.example
: > "$trace"
: > "$work/resolve_count"
printf 'base\n' > "$work/inst-0.apk"
printf 'split\n' > "$work/inst-1.apk"
list="$work/inst.list"
script=$(sed -e 's|/system/bin/cmd|fake_cmd|g' \
    -e 's|/system/bin/dumpsys|fake_dumpsys|g' \
    -e "s|/vendor/etc/openavm-install|$work/inst|g" \
    -e 's|: < /dev/openavm-install-|echo receipt-|g' scripts/appos/openavm-install.sh)
fake_cmd() {
  printf '%s\n' "$*" >> "$trace"
  case "$1 $2" in
    'package install-create')
      case "$mode" in create_fail) return 1 ;; *) echo 'Success: created install session [42]' ;; esac ;;
    'package install-write')
      case "$mode" in
        write_fail) return 1 ;;
        hang_write) : > "$work/writing"; while [ ! -f "$work/release" ]; do command sleep 0.05; done; return 0 ;;
        *) return 0 ;;
      esac ;;
    'package install-commit')
      case "$mode" in commit_fail) return 1 ;; *) return 0 ;; esac ;;
    'package install-abandon') return 0 ;;
    'package resolve-activity')
      n=$(cat "$work/resolve_count" 2>/dev/null || echo 0)
      n=$((n + 1))
      printf '%s\n' "$n" > "$work/resolve_count"
      if [[ $mode = delayed && $n -lt 4 ]]; then
        echo 'No activity found'
      else
        printf '%s\n' "$target"
      fi ;;
    'activity start-activity')
      case "$mode" in refused) return 1 ;; *) return 0 ;; esac ;;
    *) return 40 ;;
  esac
}
fake_dumpsys() {
  printf 'dumpsys %s\n' "$*" >> "$trace"
  case "$dump_mode" in
    foreground) printf '  topResumedActivity=ActivityRecord{123 u0 %s/.Home t1}\n  ResumedActivity: ActivityRecord{456 u0 com.other/.Home t1}\n' "$top_pkg" ;;
    other) printf '  topResumedActivity=ActivityRecord{123 u0 com.other/.Home t1}\n' ;;
    other_user) printf '  topResumedActivity=ActivityRecord{123 u10 org.example/.Home t1}\n' ;;
    locked) printf '  topResumedActivity=ActivityRecord{123 u0 com.android.systemui/.Keyguard t1}\n' ;;
    delayed_unlock)
        printf '  topResumedActivity=ActivityRecord{123 u0 org.example/.Home t1}\n'
        if [ "$(grep -c '^dumpsys ' "$trace")" -lt 6 ]; then
            printf '   isKeyguardShowing=true\n'
        else
            printf '   isKeyguardShowing=false\n'
        fi ;;
    multiline_background) printf '  topResumedActivity=ActivityRecord{123 u0 com.other/.Home t1}\n  * Task{abc A=org.example/.Home}\n  ResumedActivity: ActivityRecord{456 u0 org.example/.Home t1}\n' ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
run() {
  : > "$trace"
  : > "$work/resolve_count"
  local got rc=0
  got=$(set -- "$@"; eval "$script") || rc=$?
  printf '%s|%s\n' "$got" "$rc"
}
expect() {
  local want=$1 got=$2
  [[ $got == "$want" ]] || { echo "FAIL expected [$want] got [$got]"; cat "$trace"; exit 1; }
}
check_contains() {
  grep -qF -- "$1" "$trace" || { echo "FAIL missing [$1]"; cat "$trace"; exit 1; }
}
check_not_contains() {
  if grep -qF -- "$1" "$trace"; then echo "FAIL unexpected [$1]"; cat "$trace"; exit 1; fi
}
check_count() {
  local want=$1 got
  got=$(wc -l < "$trace" | tr -d ' ')
  [[ $got == "$want" ]] || { echo "FAIL expected $want trace lines, got $got"; cat "$trace"; exit 1; }
}

# Single APK, no open request.
printf 'base.apk %s 277\n' "$work/inst-0.apk" > "$list"
mode=ok; dump_mode=foreground
got=$(run 277); expect 'receipt-ok|0' "$got"
check_contains 'package install-create --user 0 -r -S 277'
check_contains 'package install-write -S 277 42 base.apk -'
check_contains 'package install-commit 42'
check_not_contains 'package install-abandon'
check_not_contains 'activity start-activity'
check_count 3
echo 'single ok'

# Base plus split in one session.
printf 'base.apk %s 200\nsplit_config.arm64_v8a.apk %s 100\n' "$work/inst-0.apk" "$work/inst-1.apk" > "$list"
got=$(run 300); expect 'receipt-ok|0' "$got"
check_contains 'package install-create --user 0 -r -S 300'
check_contains 'package install-write -S 200 42 base.apk -'
check_contains 'package install-write -S 100 42 split_config.arm64_v8a.apk -'
check_contains 'package install-commit 42'
check_count 4
echo 'split session ok'

# Open requested and foreground confirmed.
printf 'base.apk %s 277\n' "$work/inst-0.apk" > "$list"
mode=ok; dump_mode=foreground; target=org.example/.Home
got=$(run 277 org.example); expect 'receipt-foreground|0' "$got"
check_contains 'package resolve-activity --components --user 0'
check_contains 'activity start-activity -W --user 0'
check_contains 'dumpsys activity activities'
echo 'foreground ok'

dump_mode=delayed_unlock
got=$(run 277 org.example); expect 'receipt-foreground|0' "$got"
check_count 11
dump_mode=locked
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_count 17
echo 'late unlock and persistent keyguard ok'

# Start request succeeded, but another package is on top.
mode=ok; dump_mode=other
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_contains 'activity start-activity -W --user 0'
check_count 9
echo 'foreground not confirmed ok'

# The same package in a different Android profile cannot confirm a user 0 launch.
dump_mode=other_user
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_count 9
echo 'other profile not foreground ok'

# Start refused.
mode=refused; dump_mode=foreground
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_contains 'activity start-activity -W --user 0'
check_not_contains 'dumpsys activity activities'
check_count 5
echo 'start refused ok'

# Missing activity entry: retry lookup only, never start.
mode=ok; target='No activity found'
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_not_contains 'activity start-activity'
check_count 7
echo 'missing launcher ok'

# Activity resolves to another package.
target=com.other/.Home
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_not_contains 'activity start-activity'
check_count 4
echo 'other launcher ok'

# Delayed launcher visibility.
mode=delayed; target=org.example/.Home; dump_mode=foreground
got=$(run 277 org.example); expect 'receipt-foreground|0' "$got"
check_count 9
echo 'delayed launcher ok'

# Session creation failure.
mode=create_fail; target=org.example/.Home
got=$(run 277); expect 'receipt-error|21' "$got"
check_not_contains 'package install-write'
check_not_contains 'package install-commit'
check_not_contains 'package install-abandon'
check_count 1
echo 'create failure ok'

# Write failure abandons the uncommitted session.
mode=write_fail
got=$(run 277); expect 'receipt-error|21' "$got"
check_contains 'package install-abandon 42'
check_not_contains 'package install-commit'
check_count 3
echo 'write failure ok'

# Commit failure abandons the session and keeps the error receipt.
mode=commit_fail
got=$(run 277); expect 'receipt-error|21' "$got"
check_contains 'package install-abandon 42'
check_count 4
echo 'commit failure ok'

# Part sizes must match the verified total.
mode=ok
printf 'base.apk %s 200\nsplit_config.arm64_v8a.apk %s 50\n' "$work/inst-0.apk" "$work/inst-1.apk" > "$list"
got=$(run 300); expect 'receipt-error|21' "$got"
check_contains 'package install-abandon 42'
check_not_contains 'package install-commit'
check_count 4
echo 'size mismatch ok'

# Unsafe names are rejected before writing.
printf 'bad/name %s 277\n' "$work/inst-0.apk" > "$list"
got=$(run 277); expect 'receipt-error|21' "$got"
check_not_contains 'package install-write'
check_contains 'package install-abandon 42'
check_count 2
echo 'unsafe name ok'

# Reject another part's path even when the prefix and suffix look valid.
printf 'base.apk %s 277\n' "$work/inst-1.apk" > "$list"
got=$(run 277); expect 'receipt-error|21' "$got"
check_not_contains 'package install-write'
check_contains 'package install-abandon 42'
check_count 2
echo 'misordered path rejected'

# A package mentioned only in a background task line is not foreground.
printf 'base.apk %s 277\n' "$work/inst-0.apk" > "$list"
mode=ok; dump_mode=multiline_background
got=$(run 277 org.example); expect 'receipt-no-launch|22' "$got"
check_contains 'activity start-activity -W --user 0'
check_count 9
echo 'multiline background not foreground ok'

# SIGTERM while a session is open abandons it and writes the error receipt.
mode=hang_write
printf 'base.apk %s 277\n' "$work/inst-0.apk" > "$list"
: > "$trace"
: > "$work/resolve_count"
rm -f "$work/writing" "$work/release"
script_file="$work/install-signal.sh"
printf '%s\n' "$script" > "$script_file"
export -f fake_cmd fake_dumpsys sleep
export work trace target mode dump_mode top_pkg
bash "$script_file" 277 > "$work/signal.out" 2>&1 &
pid=$!
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
  [ -f "$work/writing" ] && break
  command sleep 0.05
done
kill -TERM "$pid"
rc=0
wait "$pid" || rc=$?
got=$(tail -n 1 "$work/signal.out" | tr -d '\r')
expect 'receipt-error|21' "$got|$rc"
check_contains 'package install-abandon 42'
check_not_contains 'package install-commit'
echo 'signal cleanup ok'
