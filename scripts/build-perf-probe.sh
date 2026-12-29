#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# One binary under both paths. Start the host copy only through the signed APK.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
mkdir -p "$ROOT/target/arm-runner"
work=$(mktemp -d "$ROOT/target/arm-runner/perf.XXXXXXXX")
probe="$work/openavm-perf-probe"
debug="$ROOT/host-app/app/src/debug"
native="$debug/jniLibs/arm64-v8a/libopenavm_perf_probe.so"
asset="$debug/assets/probes/openavm-perf-probe"

"$LINKER" --target=aarch64-linux-android34 -std=gnu11 -fPIE -pie -O2 \
  -fno-vectorize -fno-slp-vectorize -Wall -Wextra -Werror \
  -D_FORTIFY_SOURCE=2 -fstack-protector-strong \
  -Wl,-z,max-page-size=16384,-z,relro,-z,now -Wl,--as-needed,--strip-all \
  "$ROOT/scripts/userspace/perf-probe.c" -o "$probe"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$probe" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'FLAGS_1.*PIE' "$work/elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$work/elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { deps++; if ($NF != "[libc.so]") exit 1 }
     END { if (!loads || deps != 1) exit 1 }' "$work/elf.txt"
mkdir -p "$(dirname "$native")" "$(dirname "$asset")"
cp "$probe" "$native"
cp "$probe" "$asset"
cmp "$native" "$asset"
echo "Debug ARM64 performance probe: $probe"
