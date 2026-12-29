#!/usr/bin/env bash
# Standalone adapter for the userspace runner. AppOS stays out of the main Cargo workspace.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
commit=534fd482ab53791365a2f51b476595e8cfcac381
digest=e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd
cache="$root/target/appos"
src="AppOS-$commit"
archive="$cache/$src.tar.gz"
mkdir -p "$cache"
stage=$(mktemp -d "$cache/adapter.XXXXXXXX")

input="$archive"
if [[ ! -f "$input" ]]; then
  input="$stage/source.tar.gz"
  curl --fail --location --proto '=https' --proto-redir '=https' --retry 2 \
    "https://codeload.github.com/jacksonlin-labs/AppOS/tar.gz/$commit" -o "$input"
fi
if command -v sha256sum >/dev/null; then
  actual=$(sha256sum < "$input")
else
  actual=$(shasum -a 256 < "$input")
fi
if [[ "${actual%% *}" != "$digest" ]]; then
  echo "SHA-256 mismatch: $input" >&2
  exit 1
fi
if [[ "$input" != "$archive" ]]; then
  mv "$input" "$archive"
fi

cd "$stage"
tar -xzf "$archive" "$src/LICENSE" "$src/NOTICE" "$src/ukernel/Cargo.toml" \
  "$src/ukernel/binder/Cargo.toml" "$src/ukernel/binder/src" \
  "$src/ukernel/service/src/blockabi.rs" "$src/ukernel/service/src/looptable.rs" \
  "$src/ukernel/service/src/cgtree.rs"
mv "$src" upstream
# Cargo may inherit the enclosing OpenAVM workspace's 2024 edition when
# resolving the path to openavm-core. Pin AppOS to its own edition here.
grep -qx 'edition = "2021"' upstream/ukernel/Cargo.toml
sed -i.bak 's/^edition.workspace = true$/edition = "2021"/' upstream/ukernel/binder/Cargo.toml
grep -qx 'edition = "2021"' upstream/ukernel/binder/Cargo.toml
adapter="$root/scripts/userspace/binder"
(cd upstream/ukernel/binder && patch --batch --forward --fuzz=0 -p1 < "$adapter/transaction-policy.patch")
cp "$adapter/Cargo.toml" "$adapter/lib.rs" "$adapter/tests.rs" "$adapter/guest_loop.rs" \
  "$adapter/allocation.rs" "$adapter/display.rs" "$adapter/graphics_tests.rs" \
  "$adapter/guest_cgroup.rs" "$adapter/guest_meminfo.rs" "$root/Cargo.lock" .
generator="$root/scripts/userspace/apex-packages.awk"
inventory="$root/host-app/app/src/debug/assets/probes/apex-packages.tsv"
LC_ALL=C awk -v lang=rust -f "$generator" "$inventory" > apex-packages.rs
mkdir appos-loop
cp "$adapter/appos-loop/Cargo.toml" "$adapter/appos-loop/lib.rs" appos-loop/
if [[ "${1:-}" == --test || "${1:-}" == --probe ]]; then
  cp "$adapter/probe.rs" "$adapter/runner_probe.rs" .
  # Only the debug graphics probe uses Rust libc for SCM_RIGHTS. Reuse the workspace's
  # locked libc without adding a dependency to the production staticlib.
  cat >> Cargo.toml <<'EOF'

[target.'cfg(any(target_os = "android", target_os = "linux"))'.dependencies]
libc = "=0.2.192"
EOF
fi
# Keep openavm-core's dependency versions from the workspace lockfile. AppOS
# still has no registry dependencies. The PIE build handles 16 KiB alignment.
case "${1:-}" in
  --test)
    # Test the C table too, including fail-closed handling before either
    # compiler gets an incomplete inventory or an untrusted source token.
    LC_ALL=C awk -v lang=c -f "$generator" "$inventory" > apex-packages.inc
    for mutation in 'NR != 1' 'NR==1{name=$1} NR==2{$1=name} 1' 'NR==1{$1="../runtime"} 1' \
        'NR==1{$5="8192"} 1' 'NR==1{$6="134217728"} 1' '$1=="com.android.virt"{$7="ext4"} 1'; do
      LC_ALL=C awk -F '\t' -v OFS='\t' "$mutation" "$inventory" > invalid.tsv
      for lang in c rust; do
        if LC_ALL=C awk -v lang="$lang" -f "$generator" invalid.tsv > /dev/null 2> invalid.log; then
          echo "Unexpectedly accepted invalid $lang inventory: $mutation" >&2
          exit 1
        fi
        grep -q 'Unexpected .*inventory' invalid.log
      done
    done
    cargo clippy --offline --target-dir "$cache/build" --all-targets -- -D warnings
    cargo test --offline --target-dir "$cache/build" --lib -p openavm-binder -p appos-binder -p appos-loop
    cargo test --offline --target-dir "$cache/build" --bin openavm-binder-probe
    cargo run --offline --target-dir "$cache/build" --bin openavm-binder-probe
    exit 0
    ;;
  --probe)
    source "$root/scripts/android-arm64-env.sh"
    cargo build --offline --release --target-dir "$cache/build" --target aarch64-linux-android \
      --bin openavm-binder-probe
    probe="$cache/build/aarch64-linux-android/release/openavm-binder-probe"
    "$TOOLCHAIN/llvm-readelf" -W -h -l -d "$probe" > probe-elf.txt
    grep -q 'Machine:.*AArch64' probe-elf.txt
    grep -q 'FLAGS_1.*PIE' probe-elf.txt
    grep -q 'interpreter: /system/bin/linker64' probe-elf.txt
    awk '$1 == "LOAD" { n++; if ($NF != "0x4000") exit 1 } END { if (!n) exit 1 }' probe-elf.txt
    debug="$root/host-app/app/src/debug/jniLibs/arm64-v8a"
    mkdir -p "$debug"
    cp "$probe" "$debug/libopenavm_binder_probe.so"
    echo "Android Binder probe: $probe"
    exit 0
    ;;
  "") ;;
  *) echo "Usage: $0 [--test|--probe]" >&2; exit 2 ;;
esac
cargo build --lib --release --offline --target aarch64-linux-android --target-dir "$cache/build"
notices="${OPENAVM_RUNNER_OUT:-$root/host-app/app/src/main}/assets/licenses/appos-binder"
mkdir -p "$notices"
cp upstream/LICENSE upstream/NOTICE "$notices/"
echo "appos-binder @$commit: $cache/build/aarch64-linux-android/release/libopenavm_binder.a"
