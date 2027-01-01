#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Build the pinned AppOS runtime as an isolated, offline experiment.
# No Android app, guest image, test keys or host services are installed.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/android-arm64-env.sh"
rev=534fd482ab53791365a2f51b476595e8cfcac381
sha=e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd
cache="$ROOT/target/appos"
archive="$cache/AppOS-$rev.tar.gz"
[[ -f "$archive" ]] || { echo "Missing cached AppOS archive: $archive" >&2; exit 1; }
if command -v sha256sum >/dev/null; then hash=(sha256sum); else hash=(shasum -a 256); fi
echo "$sha  $archive" | "${hash[@]}" -c -
out=$(mktemp -d "$cache/runtime.XXXXXXXX")
src="$out/AppOS-$rev"
tar -xzf "$archive" -C "$out" "AppOS-$rev/ukernel" "AppOS-$rev/loader" "AppOS-$rev/tools" \
    "AppOS-$rev/LICENSE" "AppOS-$rev/NOTICE" "AppOS-$rev/THIRD_PARTY_LICENSES.txt"

bash "$ROOT/scripts/appos/apply-gsi.sh" "$src"
# Keep the upstream build and ELF checks for the GSI-enabled runtime.
# The loader still needs a 4 KiB host. This does not port the 4 KiB shim.
cd "$src"
export APPOS_LLVM="${TOOLCHAIN%/bin}"
export APPOS_CLANG="$TOOLCHAIN/clang" APPOS_READELF="$TOOLCHAIN/llvm-readelf"
if [[ "$HOST_TAG" == windows-x86_64 ]]; then
    export APPOS_CLANG="$APPOS_CLANG.exe" APPOS_READELF="$APPOS_READELF.exe"
    # A Windows drive letter would split Git Bash's colon-separated PATH.
    APPOS_LLVM="$(cygpath -u "$APPOS_LLVM")"
    export PATH="$APPOS_LLVM/python3:$PATH"
    if [[ -x "$APPOS_LLVM/python3/python.exe" ]]; then
        export OPENAVM_PYTHON="${OPENAVM_PYTHON:-$APPOS_LLVM/python3/python.exe}"
    fi
fi
export CARGO_NET_OFFLINE=true RUSTUP_TOOLCHAIN="${RUSTUP_TOOLCHAIN:-stable}"
vendor="$src/ukernel/service/src/openavm_vendor"
notices="$out/package/assets/appos"
export OPENAVM_UBPF_BUILD="$out/ubpf"
"${OPENAVM_PYTHON:-python3}" "$ROOT/scripts/appos/stage-vendor.py" "$vendor" "$notices"
bash "$ROOT/scripts/appos/build-overlay.sh" "$SDK" "$out/overlay" \
    "$vendor/OpenAvmNetwork.apk" "$ROOT/scripts/appos/network-overlay"
bash "$ROOT/scripts/appos/build-overlay.sh" "$SDK" "$out/snapshot-overlay" \
    "$vendor/OpenAvmSnapshots.apk" "$ROOT/scripts/appos/snapshot-overlay"
bash "$ROOT/scripts/appos/build-ubpf.sh" "$OPENAVM_UBPF_BUILD" "$notices"
cp "$ROOT/scripts/appos/fstab.ranchu" "$ROOT/scripts/appos/init.ranchu.rc" "$vendor/etc/"
tr -d '\r' < "$ROOT/scripts/appos/build.prop" > "$vendor/build.prop"
"${OPENAVM_PYTHON:-python3}" "$ROOT/scripts/appos/egl-stage.py" "$vendor"
if [[ -n ${OPENAVM_RANCHU_GRALLOC:-} ]]; then
    cat "$ROOT/scripts/appos/ranchu-gralloc.NOTICE" "$ROOT/LICENSES/Apache-2.0.txt" \
        > "$notices/ranchu-gralloc-Apache-2.0.txt"
fi
"${OPENAVM_PYTHON:-python3}" "$ROOT/scripts/appos/drm-abi.py" "$APPOS_CLANG" "$src/ukernel/service/src/drm_abi.rs"
# OpenAVM's existing Guest service entry point only. All platform libraries
# including AOSP's SOFTWARE factory come from the approved GSI at runtime.
probe="$ROOT/host-app/app/src/debug/assets/probes/openavm-keymint-probe"
echo "1f25e8f0e047c0147067d33fa2ce5f233343a0b66ca413732a8ea2cc344556ed  $probe" | "${hash[@]}" -c -
cp "$probe" "$vendor/openavm-keymint"
framework_probe="$ROOT/target/arm-runner/openavm-keymint-cp2a"
if [[ -f $framework_probe ]]; then
    echo "396842f7bcd087bc95eb1c802f59511de11b1eff49f87f1a2901c58d7c2193f6  $framework_probe" | "${hash[@]}" -c -
    cp "$framework_probe" "$vendor/openavm-keymint-cp2a"
else
    echo "CP2A unavailable. Use scripts/build-keymint-probe.sh --framework to include its KeyMint executable." >&2
    : > "$vendor/openavm-keymint-cp2a"
fi
cp "$ROOT/scripts/appos/openavm-keymint."{rc,xml} "$vendor/"
cp "$ROOT/scripts/appos/openavm-display.rc" "$vendor/"
# Reuse the same pinned Starnix sources and licenses as the interpreter.
OPENAVM_POLICY_OFFLINE=1 bash "$ROOT/scripts/userspace/policy/build.sh" --static
cp -R "$ROOT/target/starnix-study/licenses" "$notices/starnix"
export OPENAVM_POLICY_BUILD="$ROOT/target/starnix-study/build"
# Do not require the upstream Java shell's SDK 36.1 to build native programs.
sed '/^appos_tool() {/,$d' tools/android-env.sh > tools/native-env.sh
sed -e 's@/tools/android-env.sh@/tools/native-env.sh@' \
    -e 's/max-page-size=4096/max-page-size=16384/g' loader/build.sh > loader/native.sh
sed 's/ALIGN(4096)/ALIGN(16384)/g' loader/loader.ld > loader/native.ld
sed 's@loader/loader.ld@loader/native.ld@g' loader/native.sh > loader/openavm.sh
sed -e 's@/tools/android-env.sh@/tools/native-env.sh@' \
    -e "s/--target=aarch64-linux-android34'/--target=aarch64-linux-android34 -C link-arg=-Wl,-z,max-page-size=16384'/" \
    -e 's/cargo build /cargo build --offline --locked /' \
    -e '/^        cargo build .* -p appos-kernel /i\
        source "$OPENAVM_POLICY_FLAGS"
    ' \
    -e '/^        cargo build .* -p appos-kernel /{s/cargo build /cargo rustc /;s/$/ --bin appos-kernel -- "${policy_flags[@]}"/;}' \
    ukernel/build.sh > ukernel/openavm.sh
export OPENAVM_POLICY_FLAGS="$ROOT/scripts/appos/policy-flags.sh"
grep -q 'cargo rustc .* --bin appos-kernel' ukernel/openavm.sh
bash loader/openavm.sh aarch64 --release
bash ukernel/openavm.sh aarch64 --release
files=(loader/out/aarch64-release/libappos{loader,exec}.so ukernel/out/aarch64-release/libappos{kernel,unpack}.so)
for file in "${files[@]}"; do
    "$APPOS_READELF" -lW "$file" | awk '$1=="LOAD" {n++; if ($NF!="0x4000" && $NF!="0x10000") bad=1}
        END {exit (!n || bad)}' || { echo "Check segment alignment: $file" >&2; exit 1; }
done
"${hash[@]}" "${files[@]}" | tee "$out/SHA256SUMS"
mkdir -p "$out/package/jniLibs/arm64-v8a" "$out/package/assets/appos"
cp "${files[@]}" "$out/package/jniLibs/arm64-v8a/"
cp LICENSE NOTICE THIRD_PARTY_LICENSES.txt "$out/package/assets/appos/"
# Upstream's notices only cover its original 0.10.x dependency graph.
cargo metadata --manifest-path ukernel/Cargo.toml --format-version 1 --offline --locked \
    --filter-platform aarch64-linux-android | \
    "${OPENAVM_PYTHON:-python3}" "$ROOT/scripts/appos/digest-notices.py" >> "$notices/THIRD_PARTY_LICENSES.txt"
echo "AppOS debug option: -PopenavmAppOs=${out##*/}"
