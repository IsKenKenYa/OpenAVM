#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Offline host probe for separate partition images. No installer or Guest.
set -euo pipefail
[[ ( $# == 2 || ( $# == 3 && ( "${3-}" == --audit || "${3-}" == --framework ) ) ) && -n "$1" && -n "$2" ]] ||
  { echo "usage: $0 <image-directory> <output-directory> [--audit|--framework]" >&2; exit 2; }
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
images=$1
output=$2
if command -v cygpath >/dev/null; then
  images=$(cygpath -am -- "$images")
  output=$(cygpath -am -- "$output")
fi
[[ -d "$images" ]] || { echo "Missing image directory: $images" >&2; exit 2; }

cache="$root/target/appos"
name=AppOS-534fd482ab53791365a2f51b476595e8cfcac381
archive="$cache/$name.tar.gz"
sha=e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd
[[ -f "$archive" ]] || { echo "Missing cached AppOS archive: $archive" >&2; exit 1; }
if command -v sha256sum >/dev/null; then hash=(sha256sum); else hash=(shasum -a 256); fi
sum=$("${hash[@]}" < "$archive")
[[ ${sum%% *} == "$sha" ]] || { echo "AppOS archive SHA-256 mismatch" >&2; exit 1; }

tmp=$(mktemp -d "$cache/partitions.XXXXXXXX")
tar -xzf "$archive" -C "$tmp" --strip-components=1 "$name/ukernel" \
  "$name/LICENSE" "$name/NOTICE" "$name/THIRD_PARTY_LICENSES.txt" \
  "$name/loader/app/res/raw/images.json" "$name/loader/app/test/fixtures"
# This patch gates the Unix-only installer and keeps the runtime's APEX reader.
patch -d "$tmp/ukernel" --batch --forward --fuzz=0 -p1 < "$root/scripts/userspace/appos-gsi.patch"
for change in partition-apex partition-limits partition-stream; do
  patch -d "$tmp/ukernel" --batch --forward --fuzz=0 -p1 < "$root/scripts/appos/$change.patch"
done
examples="$tmp/ukernel/unpack/examples"
mkdir -p "$examples/partitions"
cp "$root/scripts/appos/openavm_partitions.rs" "$root/scripts/appos/apex_fstype.rs" "$examples/partitions/"
cp "$root/scripts/appos/partition_probe.rs" "$examples/"

# Keep the caller's working directory for relative input and output paths.
args=(--manifest-path "$tmp/ukernel/Cargo.toml" --locked --offline --release
      --target-dir "$cache/partitions-build" -p appos-unpack)
cargo test "${args[@]}" --lib -- store::tests apex::tests erofs::tests ext4::tests
cargo test "${args[@]}" --example partition_probe
cargo run "${args[@]}" --example partition_probe -- "$images" "$output" "${@:3}"
