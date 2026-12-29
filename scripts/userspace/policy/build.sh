#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Standalone, read-only Starnix policy adapter. Nothing is installed globally.
set -euo pipefail
case "${1:-}" in
  --android|--test|--static) mode=$1 ;;
  *) echo "Usage: $0 --test|--android|--static" >&2; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
cache="$root/target/starnix-study"
mkdir -p "$cache"
stage=$(mktemp -d "$cache/query.XXXXXXXX")
commit=4645d72643025b0b9fa56d86d2afd4fa3fc389ff
site=https://fuchsia.googlesource.com/fuchsia
offline=${OPENAVM_POLICY_OFFLINE:-0}
if [[ "$mode" != --test ]]; then
  source "$root/scripts/android-arm64-env.sh"
fi
export CARGO_HOME="$cache/registry" CARGO_TARGET_DIR="$cache/build"
if command -v cygpath >/dev/null; then
  CARGO_HOME=$(cygpath -m "$CARGO_HOME")
  CARGO_TARGET_DIR=$(cygpath -m "$CARGO_TARGET_DIR")
fi

fetch() {
  local url=$1 name=$2
  [[ -f "$cache/$name" ]] && return 0
  if [[ "$offline" == 1 ]]; then
    echo "Missing offline input: $cache/$name" >&2
    exit 1
  fi
  curl --fail --location --proto '=https' --proto-redir '=https' --retry 2 \
    --output "$stage/$name.part" "$url"
  case "$name" in
    selinux.tar.gz) mv "$stage/$name.part" "$cache/$name" ;;
    *) openssl base64 -d -A -in "$stage/$name.part" -out "$stage/$name.raw"
       mv "$stage/$name.raw" "$cache/$name" ;;
  esac
}

cd "$stage"
fetch "$site/+archive/$commit/src/starnix/lib/selinux.tar.gz" selinux.tar.gz
fetch "$site/+/$commit/src/starnix/lib/starnix_uapi/src/selinux.rs?format=TEXT" uapi.rs
fetch "$site/+/$commit/LICENSE?format=TEXT" LICENSE

# Gitiles changes tar metadata between requests. Pin the bytes of every
# selected source, test fixture and license. Extract no other archive entries.
tr -d '\r' < "$here/starnix.sha256" > sources.sha256
while read -r digest file; do
  case "$file" in
    LICENSE|uapi.rs) cp "$cache/$file" "$file" ;;
    *) mkdir -p "$(dirname "$file")"
       tar -xOzf "$cache/selinux.tar.gz" "$file" > "$file" ;;
  esac
done < sources.sha256
if command -v sha256sum >/dev/null; then
  sha256sum -c sources.sha256
else
  shasum -a 256 -c sources.sha256
fi

# Keep the upstream SID numbers and byte-string type, without starnix_uapi.
sed -n '1,3p;15,/^impl From<InitialSid>/ { /^impl From<InitialSid>/!p; }' uapi.rs > src/sids.rs
sed -n '1,3p;44,67p' src/lib.rs > src/bytes.rs
# A single immutable Policy in a dedicated process needs no Fuchsia RCU.
for file in src/policy/*.rs; do
  if grep -q RcuDroppable "$file"; then
    sed -e '/^use fuchsia_rcu::RcuDroppable;$/d' \
        -e 's/, RcuDroppable//g' -e '/^    RcuDroppable,$/d' "$file" > "$file.tmp"
    mv "$file.tmp" "$file"
  fi
done
cp "$here/adapter.rs" src/lib.rs
cp "$here/ffi.rs" src/
cp "$here/main.rs" "$here/Cargo.lock" .
cp "$here/Cargo.toml.in" Cargo.toml
cp "$here/derive.toml.in" src/policy/derive_macros/Cargo.toml
mkdir -p tests
cp "$here/queries.rs" tests/
if [[ "$offline" != 1 ]]; then
  cargo fetch --locked
fi

# The lockfile pins every dependency digest. Preserve license texts,
# including the Unicode data notice of build-time dependency unicode-ident.
notices="$cache/licenses"
mkdir -p "$notices"
{
  # LICENSE carries the project notice. The selected source headers also
  # name their own copyright years; retain all of these in distributions.
  grep -h '^// Copyright ' src/policy/*.rs src/policy/derive_macros/src/*.rs \
    src/bytes.rs src/sids.rs | sed 's|^// ||' | LC_ALL=C sort -u
  cat LICENSE
} > "$notices/Fuchsia-BSD-2-Clause.txt"
awk -F '"' '/^name = / { n=$2 } /^version = "/ { v=$2 } /^checksum = / { print n "-" v }' Cargo.lock > deps.txt
while read -r dep; do
  dirs=("$cache"/registry/registry/src/index.crates.io-*/"$dep")
  [[ ${#dirs[@]} == 1 && -d "${dirs[0]}" ]] || { echo "Missing crate: $dep" >&2; exit 1; }
  dir=${dirs[0]}
  if [[ -f "$dir/LICENSE-MIT" ]]; then
    cp "$dir/LICENSE-MIT" "$notices/$dep-LICENSE-MIT.txt"
  elif grep -q '^license = "MIT"$' "$dir/Cargo.toml"; then
    cp "$dir/LICENSE" "$notices/$dep-LICENSE.txt"
  else
    echo "Review license for $dep" >&2
    exit 1
  fi
  if [[ "$dep" == unicode-ident-* ]]; then
    cp "$dir/LICENSE-UNICODE" "$notices/$dep-LICENSE-UNICODE.txt"
  fi
done < deps.txt

if [[ "$mode" == --test ]]; then
  cargo test --locked --offline --test queries
  exit 0
fi

if [[ "$mode" == --static ]]; then
  cargo build --locked --offline --release --target aarch64-linux-android --lib
  lib="$cache/build/aarch64-linux-android/release/libopenavm_policy.a"
  "$TOOLCHAIN/llvm-nm" --defined-only "$lib" > policy-symbols.txt
  for symbol in load version mls valid permits class perm perm_name access create create_id; do
    grep -q " T avm_policy_${symbol}$" policy-symbols.txt
  done
  echo "Guest policy static library: $lib"
  exit 0
fi

cargo build --locked --offline --release --target aarch64-linux-android --bin openavm-policy-query
bin="$cache/build/aarch64-linux-android/release/openavm-policy-query"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$bin" > "$cache/policy-elf.txt"
grep -q 'Machine:.*AArch64' "$cache/policy-elf.txt"
grep -q 'FLAGS_1.*PIE' "$cache/policy-elf.txt"
grep -q 'interpreter: /system/bin/linker64' "$cache/policy-elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     END { if (!loads) exit 1 }' "$cache/policy-elf.txt"
echo "Guest policy query: $bin"
