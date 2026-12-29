#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Offline, pinned uBPF translator and interpreter. Same NDK as the Guest shim.
set -euo pipefail
source "$(dirname "$0")/../android-arm64-env.sh"
rev=26ef162fc415c5d6a495290894ba29d436f7715a
archive="$ROOT/target/appos/ubpf-$rev.tar.gz"
sha=f54b8624f53e3bec04f68f4942cbd84349f161e4472a5628b4e1a428ff3da562
if command -v sha256sum >/dev/null; then hash=(sha256sum); else hash=(shasum -a 256); fi
echo "$sha  $archive" | "${hash[@]}" -c -
out=${1:?expected fresh build directory}
notices=${2:?expected license directory}
mkdir "$out"
tar -xzf "$archive" -C "$out" --strip-components=1 "ubpf-$rev/vm" "ubpf-$rev/LICENSE.txt"
mkdir -p "$notices"
{
  echo "IO Visor uBPF https://github.com/iovisor/ubpf/tree/$rev"
  grep -hi 'copyright' "$out"/vm/{ubpf*.c,*.h,inc/ubpf.h} | sort -u
  cat "$out/LICENSE.txt"
} > "$notices/ubpf-Apache-2.0.txt"
cd "$out/vm"
# No ELF loader. Android's own Guest loader has already parsed the objects.
sed 's/^#cmakedefine .*$//' ubpf_config.h.inc > ubpf_config.h
# Bionic's fortified memcpy overload requires an explicit pointer conversion
# in the upstream copy-JIT helper. Keep fortification enabled.
sed -i 's/memcpy(buffer, vm->jitted, /memcpy(buffer, (const void *)vm->jitted, /' ubpf_jit.c
"$TOOLCHAIN/clang" --target=aarch64-linux-android34 -std=gnu11 -O2 -fPIC -fvisibility=hidden \
  -fstack-protector-strong -D_FORTIFY_SOURCE=2 -DNDEBUG -ffunction-sections -fdata-sections \
  -I. -Iinc -c ubpf_{vm,safe,instruction_valid,jit,jit_support,jit_arm64}.c \
  "$ROOT/scripts/appos/ubpf-translate.c" "$ROOT/scripts/appos/ubpf-socket.c"
"$TOOLCHAIN/llvm-ar" rcs ../libubpf.a ./*.o
