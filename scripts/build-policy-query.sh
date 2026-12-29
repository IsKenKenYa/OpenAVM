#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Debug-only. Keep the offline policy reader out of production variants.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
bash "$ROOT/scripts/userspace/policy/build.sh" --android
stage="$ROOT/target/starnix-study"
query="$stage/build/aarch64-linux-android/release/openavm-policy-query"
debug="$ROOT/host-app/app/src/debug"
licenses="$debug/assets/licenses/starnix-policy"
test -s "$stage/licenses/Fuchsia-BSD-2-Clause.txt"
mkdir -p "$licenses" "$debug/jniLibs/arm64-v8a"
cp "$stage"/licenses/*.txt "$licenses/"
cp "$query" "$debug/jniLibs/arm64-v8a/libopenavm_policy_query.so"
echo "Debug Guest policy reader: $query"
