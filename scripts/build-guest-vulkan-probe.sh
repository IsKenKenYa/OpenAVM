#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Link against the NDK stub. The Guest's linker supplies its own Vulkan loader.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
mkdir -p "$ROOT/target/arm-runner"
work=$(mktemp -d "$ROOT/target/arm-runner/vulkan.XXXXXXXX")
probe="$work/openavm-vulkan-probe"
"$TOOLCHAIN/clang" --target=aarch64-linux-android34 -std=c11 -O2 -fPIE -pie \
  -Wall -Wextra -Werror -D_FORTIFY_SOURCE=2 -fstack-protector-strong \
  -Wl,-z,max-page-size=16384,-z,relro,-z,now -Wl,--as-needed,--strip-all \
  "$ROOT/scripts/userspace/guest-vulkan-probe.c" -lvulkan -o "$probe"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$probe" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'FLAGS_1.*PIE' "$work/elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$work/elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { deps++; if ($NF !~ /^\[(libvulkan|libc)\.so\]$/) exit 1 }
     END { if (!loads || deps != 2) exit 1 }' "$work/elf.txt"
dest="$ROOT/host-app/app/src/debug/assets/probes"
mkdir -p "$dest"
cp "$probe" "$dest/openavm-vulkan-probe"
echo "Guest Vulkan probe: $probe"
