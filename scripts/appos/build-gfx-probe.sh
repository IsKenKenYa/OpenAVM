#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# From the repo root: bash scripts/appos/build-gfx-probe.sh
# Offline, private debug APK only. Reuses build-gfx.sh outputs and NDK r30.
# The Guest bundle stays outside APK inputs and uses a local Cuttlefish cache.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/../android-arm64-env.sh"
cd "$ROOT"
if command -v sha256sum >/dev/null; then hash=(sha256sum); else hash=(shasum -a 256); fi
rev=534fd482ab53791365a2f51b476595e8cfcac381
cache=target/appos
archive="$cache/AppOS-$rev.tar.gz"
echo "e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd  $archive" | "${hash[@]}" -c -

# Check the exact renderer/JNI pair and both license assets before staging.
manifest=45f8d4965417973ba9cc4c8eec356d47b983e5a129ef6b50bda76dde8ee18f6d
renderer=
for sums in "$cache"/gfxstream/g.*/SHA256SUMS; do
    [[ -f "$sums" ]] || continue
    if [[ $("${hash[@]}" "$sums") == "$manifest "* ]]; then
        renderer=${sums%/*}
        break
    fi
done
[[ -n "$renderer" ]] || { echo "Missing pinned graphics build $manifest" >&2; exit 1; }
(cd "$renderer" && "${hash[@]}" -c SHA256SUMS)

work=$(mktemp -d "$cache/gfxstream/probe.XXXXXXXX")
src="$work/m3_06_probe_cf.c"
tar -xOzf "$archive" "AppOS-$rev/loader/app/guest/m3_06_probe.c" > "$src"
patch --batch --fuzz=0 "$src" < scripts/appos/m3_06-17174557.patch
echo "5c0d630495178cbf20662bf12c07bb5e52cd4500fda938612dea23bd79d8e804  $src" | "${hash[@]}" -c -
cc=("$TOOLCHAIN/clang" --target=aarch64-linux-android34 -O2 -Wall -fPIE -pie -Wl,-z,max-page-size=16384)
MSYS2_ARG_CONV_EXCL='-Wl,' "${cc[@]}" -Wl,--dynamic-linker=/system/bin/bootstrap/linker64 \
    "$src" -ldl -o "$work/m3_06_probe"
echo "9e48dcc0392122e0c3e7d730e7db40c70615fbbd1bce952aaed9bcd1e1040852  $work/m3_06_probe" | "${hash[@]}" -c -
"${cc[@]}" -std=gnu11 -Wextra -Werror scripts/appos/gfx-smoke.c -ldl -lmediandk -landroid \
    -o "$work/libopenavm_gfx_smoke.so"

out="$cache/gfx-probe"
lib="$out/jniLibs/arm64-v8a"
mkdir -p "$lib" "$out/assets/openavm-licenses"
cp "$work/libopenavm_gfx_smoke.so" "$renderer"/gfx/out/arm64-v8a/lib{gfxstream_backend,apposgfx}.so "$lib/"
cp "$renderer"/assets/openavm-licenses/appos-graphics{.txt,-bom.tsv} "$out/assets/openavm-licenses/"
echo "Private APK inputs: $out"

# Use the kernel's allowlist so host and Guest cannot silently select different builds.
bundle=openavm-gfxstream-17174557
umask 077
mkdir "$work/$bundle"
count=0
while read -r name digest; do
    blob="$cache/cf-store/blobs/${digest:0:2}/$digest"
    dest="$work/$bundle/$name"
    [[ ! -e "$dest" && -f "$blob" && ! -L "$blob" ]] || exit 1
    cp "$blob" "$dest"
    echo "$digest  $dest" | "${hash[@]}" -c -
    ((++count))
done < <(sed -n '/^const GFX_PINS:/,/^\];/s/^    ("\([a-zA-Z0-9_.]*\)", [0-9]*, "\([a-f0-9]\{64\}\)"),.*/\1 \2/p' scripts/appos/openavm_egl.rs)
[[ $count == 9 ]] || { echo "Incomplete Guest graphics inputs" >&2; exit 1; }
cp "$work/m3_06_probe" "$work/$bundle/"
tar -cf "$work/$bundle.tar" -C "$work" "$bundle"
echo "Guest cache input: $work/$bundle.tar"
