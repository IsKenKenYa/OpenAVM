#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Local diagnostic only. No SDK downloads, ROM modification or host driver access.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
apex="${1:-$ROOT/target/softgpu/cf/VENDOR/apex/com.google.cf.vulkan.pastel.apex}"
if [[ $# -gt 1 || ! -f "$apex" ]]; then
    echo "usage: $0 path/to/com.google.cf.vulkan.pastel.apex (Cuttlefish 17174557)" >&2
    exit 1
fi
mkdir -p "$ROOT/target/softgpu"
work=$(mktemp -d "$ROOT/target/softgpu/pastel.XXXXXXXX")
cargo run --manifest-path "$ROOT/Cargo.toml" --locked --offline -p openavm-userspace \
    --example extract_pastel -- "$apex" "$work"
cd "$work"
sha256sum -c swiftshader.sha256
"$TOOLCHAIN/llvm-readelf" -W -h -l -d --dyn-syms vulkan.pastel.so > elf.txt
grep -q 'Machine:.*AArch64' elf.txt
grep -q 'OBJECT .*GLOBAL .*DEFAULT .* HMI$' elf.txt
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { deps++; if ($NF !~ /^\[(libnativewindow|libhardware|libsync|liblog|libc\+\+|libc|libm|libdl)\.so\]$/) exit 1 }
     END { if (loads != 4 || deps != 8) exit 1 }' elf.txt
deps=(libbase.so libc++.so libcutils.so libhardware.so)
for library in "${deps[@]}"; do
    "$TOOLCHAIN/llvm-readelf" -W -h -l "$library" > "$library.elf"
    grep -q 'Machine:.*AArch64' "$library.elf"
    awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
         END { if (!loads) exit 1 }' "$library.elf"
done
# Only the Apache 2.0 entry mapped to ids 7,10,11,12,14. Cross-check the
# exact text against the block in the corresponding VENDOR/etc/NOTICE.xml.gz.
gzip -dc NOTICE.html.gz | awk '
    /id="3b83ef96387f14655fc854ddc3c6bd57"\/><pre/ { capture=1; previous=""; next }
    /<\/pre>/ { capture=0 }
    capture { print previous; gsub(/&#34;/, "\""); gsub(/&#39;/, "\047"); previous=$0 }
' > LICENSE.txt
echo 'cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30  LICENSE.txt' | sha256sum -c -
assets="$ROOT/host-app/app/src/debug/assets"
mkdir -p "$assets/probes/swiftshader/lib64" "$assets/licenses/swiftshader"
cp "${deps[@]}" "$assets/probes/swiftshader/lib64/"
cp LICENSE.txt "$assets/licenses/swiftshader/"
cp vulkan.pastel.so swiftshader.sha256 "$assets/probes/"
echo "Guest SwiftShader (Cuttlefish 17174557) staged from $work"
