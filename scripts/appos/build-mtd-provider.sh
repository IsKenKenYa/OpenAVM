#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Build the separate Guest executable from a local upstream source file.
set -euo pipefail
[[ $# == 2 && -f "$1" && -d "$2" ]] || {
    echo "usage: $0 path/to/mtdstub.c output-directory" >&2
    exit 2
}
ndk=${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to NDK 30.0.16248370}
grep -Eq '^Pkg\.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ndk/source.properties"
tools=("$ndk"/toolchains/llvm/prebuilt/*/bin)
[[ ${#tools[@]} == 1 ]]
out=$2/mtdstub
[[ ! -e "$out" && ! -L "$out" ]] || { echo "output exists" >&2; exit 1; }
work=$(mktemp -d)
trap 'rm -f -- "$work/mtdstub.c" "$work/elf" "$work/mtdstub"; rmdir "$work"' EXIT
cp -- "$1" "$work/mtdstub.c"
check() {
    local digest
    digest=$(sha256sum < "$1" || shasum -a 256 < "$1")
    [[ ${digest%% *} == "$2" ]] || { echo "SHA-256 mismatch for $1" >&2; exit 1; }
}
check "$work/mtdstub.c" 0d6cb55a4c3bdda1e66f6e0c906658e275d78032daaf2c1936a0fc859dab8358
"$tools/clang" --target=aarch64-linux-android34 -O2 -Wall -Wextra -Werror \
    -ffile-prefix-map="$work"=. -fno-ident -Wl,--build-id=none -Wl,-z,max-page-size=16384 -s \
    -o "$work/elf" "$work/mtdstub.c" -lbinder_ndk -ldl
# The NDK linker comment varies by build host. Retain the loadable segments.
"$tools/llvm-objcopy" --remove-section=.comment "$work/elf" "$work/mtdstub"
check "$work/mtdstub" c4b710a22b0e5eef40ba0cb52592fd5dcea3a7986dd5fe6b84cafec208b15440
(set -C; cat "$work/mtdstub" > "$out")
