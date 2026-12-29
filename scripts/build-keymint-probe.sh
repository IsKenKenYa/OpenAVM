#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Link a Guest ELF against the exact libraries staged from the approved GSI.
# Only this probe (no platform DSO) is copied into debug assets.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
libs=$(cd "${1:?expected path to the staged Guest system/lib64}" && pwd)
(
  cd "$libs"
  sha256sum -c - <<'SHA'
b46fe5217e5d5b0fac583b931cb25cb60fa9678e44771bd8d14f54e32fa03dde  libkeymint_fake_latest.so
c8eb60f9ee26bf988abd6abeaf0ec006b63dfeb9d9462ec60e3695bda8781189  android.hardware.security.keymint-V6-ndk.so
95c808c7758e0c629b2e0fe98981e95a0241a39a2f7c1568af75eaceb1360e6e  libbinder_ndk.so
0e216010d15bc9ad416b33e70e2df7b6a8a98d6e8d148f42b76fad4b7949aafb  libc++.so
SHA
)
mkdir -p "$ROOT/target/arm-runner"
work=$(mktemp -d "$ROOT/target/arm-runner/keymint.XXXXXXXX")
probe="$work/openavm-keymint-probe"
"$TOOLCHAIN/clang++" --target=aarch64-linux-android34 -std=c++17 -O2 -fPIE -pie \
  -fno-exceptions -fno-rtti -nostdlib++ -Wall -Wextra -Werror \
  -D_FORTIFY_SOURCE=2 -fstack-protector-strong \
  -Wl,-z,max-page-size=16384,-z,relro,-z,now -Wl,--as-needed,--strip-all \
  "$ROOT/scripts/userspace/keymint-probe.cpp" "$libs/libkeymint_fake_latest.so" \
  "$libs/android.hardware.security.keymint-V6-ndk.so" "$libs/libbinder_ndk.so" \
  "$libs/libc++.so" -o "$probe"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$probe" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'FLAGS_1.*PIE' "$work/elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$work/elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { deps++; if ($NF !~ /^\[(libkeymint_fake_latest|android\.hardware\.security\.keymint-V6-ndk|libbinder_ndk|libc\+\+|libc)\.so\]$/) exit 1 }
     END { if (!loads || deps != 5) exit 1 }' "$work/elf.txt"
dest="$ROOT/host-app/app/src/debug/assets/probes"
mkdir -p "$dest"
cp "$probe" "$dest/openavm-keymint-probe"
echo "Guest-only software KeyMint probe: $probe"
