#!/usr/bin/env bash
# Offline. Build the optional reader, inspect a GSI, or exercise the upstream scanner.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
[[ $# == 1 && ( "$1" == --android || "$1" == --test-compose || -f "$1" ) ]] ||
  { echo "usage: $0 system.img | --android | --test-compose" >&2; exit 2; }
if [[ "$1" == --android ]]; then
  source "$root/scripts/android-arm64-env.sh"
elif [[ "$1" != --test-compose ]]; then
  image=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
fi
cache="$root/target/appos"
name=AppOS-534fd482ab53791365a2f51b476595e8cfcac381
archive="$cache/$name.tar.gz"
sha=e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd
if command -v sha256sum >/dev/null; then
  sum=$(sha256sum < "$archive")
else
  sum=$(shasum -a 256 < "$archive")
fi
[[ ${sum%% *} == "$sha" ]] || { echo "AppOS archive SHA-256 mismatch" >&2; exit 1; }
tmp=$(mktemp -d "$cache/gsi.XXXXXXXX")
echo "AppOS experiment $tmp"
cd "$tmp"
if [[ "$1" == --test-compose ]]; then
  # No fetch, renderer, APK or Guest. The upstream tests consume only byte streams.
  tar -xzf "$archive" --strip-components=1 "$name/LICENSE" "$name/NOTICE" \
    "$name/gfx/entry/appos_compose_scan.h" "$name/gfx/tests" "$name/gfx/PIN" "$name/gfx/bom.tsv"
  printf 'AppOS gfxstream pin: %s\n' "$(cat gfx/PIN)"
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
      MSYS2_ARG_CONV_EXCL='*' cl.exe /nologo /std:c++17 /EHsc /W4 /WX /Igfx/entry \
        gfx/tests/compose_scan_test.cpp /Fe:compose-test.exe
      ./compose-test.exe
      ;;
    *) TMPDIR="$tmp" bash gfx/tests/run.sh ;;
  esac
  exit 0
fi
tar -xzf "$archive" --strip-components=1 "$name/ukernel" "$name/LICENSE" "$name/NOTICE" \
  "$name/THIRD_PARTY_LICENSES.txt" "$name/loader/app/res/raw/images.json" "$name/loader/app/test/fixtures"

# Only the upstream installer requires Unix file descriptors. Use the
# unpack library directly, without installing or booting an upstream image.
cd ukernel
patch --batch --fuzz=0 -p1 < "$root/scripts/userspace/appos-gsi.patch"
args=(--manifest-path Cargo.toml --locked --offline --release --target-dir "$cache/gsi-build")
if [[ "$1" == --android ]]; then
  # Compile the real service-side index reader too, without the kernel binary.
  mkdir -p service/examples/apex_stage
  cp "$root/scripts/userspace/appos-gsi.rs" service/examples/openavm_gsi.rs
  cp "$root/scripts/userspace/appos-apex-stage.rs" service/examples/apex_stage/mod.rs
  cargo build "${args[@]}" -p appos-kernel --no-default-features --target aarch64-linux-android --example openavm_gsi
  debug="$root/host-app/app/src/debug"
  dest="$debug/jniLibs/arm64-v8a"
  notices="$debug/assets/licenses/appos-unpack"
  mkdir -p "$dest" "$notices"
  cp ../LICENSE ../NOTICE ../THIRD_PARTY_LICENSES.txt "$notices/"
  cp "$cache/gsi-build/aarch64-linux-android/release/examples/openavm_gsi" "$dest/libopenavm_gsi_probe.so"
  echo "Debug reader only: $dest/libopenavm_gsi_probe.so"
  exit 0
fi
mkdir -p unpack/examples/apex_stage
cp "$root/scripts/userspace/appos-gsi.rs" unpack/examples/openavm_gsi.rs
cp "$root/scripts/userspace/appos-apex-stage.rs" unpack/examples/apex_stage/mod.rs
args+=(-p appos-unpack)
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    # Upstream's Android 14 store upgrade opens a directory as a File to
    # fsync it. Windows denies this. Only new stores are used by this probe.
    echo "Windows: skipping unsupported AppOS in-place directory fsync test" >&2
    cargo test "${args[@]}" --lib -- --skip facts::tests::upgrade_layout_in_place_idempotent_and_crash_resumable ;;
  *) cargo test "${args[@]}" --lib ;;
esac
cargo test "${args[@]}" --example openavm_gsi
cargo run "${args[@]}" --example openavm_gsi -- "$image" "$tmp/store"
