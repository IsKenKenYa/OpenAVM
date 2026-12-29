#!/usr/bin/env bash
# Cross-compile only. This debug asset must run under the Guest interpreter.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
mkdir -p "$ROOT/target/arm-runner"
work=$(mktemp -d "$ROOT/target/arm-runner/probe.XXXXXXXX")
out="$ROOT/host-app/app/src/debug/assets/probes"
build_guest_probe() {
local name="openavm-$1"
"$LINKER" --target=aarch64-linux-android34 -std=gnu11 -fPIE -pie -O2 \
  -Wall -Wextra -Werror -D_FORTIFY_SOURCE=2 -fstack-protector-strong \
  -Wl,-z,max-page-size=16384,-z,relro,-z,now -Wl,--as-needed,--strip-all \
  "$ROOT/scripts/userspace/$1.c" -o "$work/$name"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$work/$name" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'FLAGS_1.*PIE' "$work/elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$work/elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { deps++; if ($NF != "[libc.so]") exit 1 }
     END { if (!loads || deps != 1) exit 1 }' "$work/elf.txt"
mkdir -p "$out"
cp "$work/$name" "$out/$name"
echo "Guest probe: $out/$name"
}
build_guest_probe mount-probe
build_guest_probe binder-peer
