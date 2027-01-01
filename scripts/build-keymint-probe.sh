#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Keep the optional framework executable separate from the GSI probe.
# --check-abi is offline and never changes APK or engine inputs.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
check=0
framework=0
if [[ ${1-} == --check-abi ]]; then check=1; shift; fi
if [[ ${1-} == --framework ]]; then framework=1; shift; fi
[[ $# == 1 && -d $1 && $((check + framework)) -le 1 ]] ||
  { echo "usage: $0 [--check-abi|--framework] <Guest system/lib64>" >&2; exit 2; }
libs=$(cd -- "$1" && pwd -P)
aidl=android.hardware.security.keymint-V6-ndk.so
if ((check || framework)); then
  # The generated library's version and the reported Binder interface
  # version need not match. Follow the software provider's actual NEEDED.
  provider="$libs/libkeymint_fake_latest.so"
  [[ -f $provider && ! -L $provider ]] || { echo "Missing software KeyMint library" >&2; exit 1; }
  aidl=$("$TOOLCHAIN/llvm-readelf" -Wd "$provider" |
    sed -nE 's/^.*\(NEEDED\).*\[(android\.hardware\.security\.keymint-V[0-9]+-ndk\.so)\]$/\1/p')
  [[ $aidl =~ ^android\.hardware\.security\.keymint-V[56]-ndk\.so$ ]] ||
    { echo "Unsupported or ambiguous KeyMint dependency" >&2; exit 1; }
  for lib in libkeymint_fake_latest.so "$aidl" libbinder_ndk.so libc++.so; do
    [[ -f $libs/$lib && ! -L $libs/$lib ]] || { echo "Missing regular file: $lib" >&2; exit 1; }
    "$TOOLCHAIN/llvm-readelf" -Whd "$libs/$lib" | awk -v lib="$lib" '
      /Machine:.*AArch64/ { arm=1 }
      /Type:.*DYN/ { dso=1 }
      /\(SONAME\)/ && $NF == "[" lib "]" { name=1 }
      END { if (!arm || !dso || !name) exit 1 }' ||
      { echo "Expected an ARM64 shared library with SONAME $lib" >&2; exit 1; }
  done
  if ((framework)); then
    [[ $aidl == android.hardware.security.keymint-V5-ndk.so ]] ||
      { echo "CP2A needs KeyMint V5" >&2; exit 1; }
    (
      cd "$libs"
      sha256sum -c - <<'SHA'
cd2841c0767dc073a096178e6a2204dfd9d155a2d169a8aecf0adfae4faa0af2  libkeymint_fake_latest.so
70d889b2c93f7e3918e14e51fca2c7f75db5a984d9485600bd4aa6ac7d548eb2  android.hardware.security.keymint-V5-ndk.so
deec4072c13cfcb6421dce9edc9e19496a9fd937447e939976fdfd9edc45ecfe  libbinder_ndk.so
cb118e98c74d3454858921123b9b51ba13df9cad7dfa141dd892c453661a4d78  libc++.so
SHA
    )
  fi
else
  (
    cd "$libs"
    sha256sum -c - <<'SHA'
b46fe5217e5d5b0fac583b931cb25cb60fa9678e44771bd8d14f54e32fa03dde  libkeymint_fake_latest.so
c8eb60f9ee26bf988abd6abeaf0ec006b63dfeb9d9462ec60e3695bda8781189  android.hardware.security.keymint-V6-ndk.so
95c808c7758e0c629b2e0fe98981e95a0241a39a2f7c1568af75eaceb1360e6e  libbinder_ndk.so
0e216010d15bc9ad416b33e70e2df7b6a8a98d6e8d148f42b76fad4b7949aafb  libc++.so
SHA
  )
fi
mkdir -p "$ROOT/target/arm-runner"
work=$(mktemp -d "$ROOT/target/arm-runner/keymint.XXXXXXXX")
probe="$work/openavm-keymint-probe"
"$TOOLCHAIN/clang++" --target=aarch64-linux-android34 -std=c++17 -O2 -fPIE -pie \
  -fno-exceptions -fno-rtti -nostdlib++ -Wall -Wextra -Werror \
  -D_FORTIFY_SOURCE=2 -fstack-protector-strong \
  -Wl,-z,max-page-size=16384,-z,relro,-z,now -Wl,--as-needed,--strip-all \
  "$ROOT/scripts/userspace/keymint-probe.cpp" "$libs/libkeymint_fake_latest.so" \
  "$libs/$aidl" "$libs/libbinder_ndk.so" \
  "$libs/libc++.so" -o "$probe"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$probe" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'FLAGS_1.*PIE' "$work/elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$work/elf.txt"
awk -v aidl="[$aidl]" '
     $1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ {
         if (seen[$NF]++) exit 1
         deps++
         if ($NF != aidl && $NF !~ /^\[(libkeymint_fake_latest|libbinder_ndk|libc\+\+|libc)\.so\]$/) exit 1
     }
     END { if (!loads || deps != 5 || !seen[aidl]) exit 1 }' "$work/elf.txt"
if ((check)); then
  echo "Link check only ($aidl): $probe"
  exit 0
fi
if ((framework)); then
  cp "$probe" "$ROOT/target/arm-runner/openavm-keymint-cp2a"
  echo "CP2A software KeyMint: $probe"
  exit 0
fi
dest="$ROOT/host-app/app/src/debug/assets/probes"
mkdir -p "$dest"
cp "$probe" "$dest/openavm-keymint-probe"
echo "Guest-only software KeyMint probe: $probe"
