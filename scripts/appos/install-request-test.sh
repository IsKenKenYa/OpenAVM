#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/../.."
# Exercise the Guest install path with Android cmd and the receipt FDs substituted.
script=$(sed -e 's|/system/bin/cmd|fake_cmd|g' -e 's|/vendor/etc/openavm-install.apk|/dev/null|g' -e 's|: < /dev/openavm-install-|echo receipt-|g' scripts/appos/openavm-install.sh)
fake_cmd() {
  printf '%s\n' "$*" >> "$trace"
  case "$1 $2" in
    'package install') test "$mode" != rejected ;;
    'package resolve-activity')
      if [[ $mode = delayed && $(wc -l < "$trace") -lt 4 ]]; then
        echo 'No activity found'
      else
        echo "$target"
      fi ;;
    'activity start-activity') test "$mode" != refused ;;
    *) return 40;;
  esac
}
check() {
  local mode=$1 target=$2 want=$3 status=$4 count=$5
  shift 5
  : >"$trace"
  local got rc=0
  got=$(set -- 277 "$@"; eval "$script") || rc=$?
  test "$got" = "receipt-$want" && test "$status" -eq "$rc" && test "$(wc -l <"$trace")" -eq "$count" || { echo "FAIL $mode $got $rc"; exit 1; }
  echo "$mode ok"
}
trace=$(mktemp)
trap 'rm -f -- "$trace"' EXIT
sleep() { test "$1" = 0.5; }
check rejected "" error 21 1 org.example
check default "" ok 0 1
check missing "No activity found" no-launch 22 5 org.example
check other com.other/.Home no-launch 22 2 org.example
check refused org.example/.Home no-launch 22 3 org.example
check delayed org.example/.Home ok 0 5 org.example
check normal 'org.example/.Home$Inner' ok 0 3 org.example
grep -qF 'activity start-activity -W --user 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n org.example/.Home$Inner' "$trace"
