#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Offline Guest mapper only. Run stage-guest-minigbm.sh first for the driver
# and its notices. Neither this script nor the ELF checks execute Guest code.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
assets="$ROOT/host-app/app/src/debug/assets"
vendor="$ROOT/target/softgpu/gralloc/VENDOR"
so="$vendor/lib64/hw/mapper.minigbm.so"
xml="$vendor/etc/vintf/manifest/mapper.minigbm.xml"
driver="$assets/probes/minigbm/lib64/libminigbm_gralloc.so"
dest="$assets/probes/mapper"
readelf="$TOOLCHAIN/llvm-readelf"
if [[ $# != 0 || ! -f "$so" || ! -f "$xml" || ! -f "$driver" ]]; then
    echo "Expected cached Cuttlefish 17174557 mapper files and staged minigbm driver" >&2
    exit 1
fi

# Fixed lengths and SHA-256 from installed-files-vendor.json, build 17174557.
verify_pair() {
    [[ $(wc -c < "$1") -eq 170344 && $(wc -c < "$2") -eq 246 ]] || {
        echo "Unexpected Guest mapper size" >&2; exit 1;
    }
    sha256sum -c - <<EOF
62e492deebb9c99389526ff816eb30bf7a32616de6be73f030ac6591f6a70d3b  $1
89ea599e25d05f4316d88982b4ea9aa817add552da1817895d5e104e3a33d4c6  $2
EOF
}
verify_pair "$so" "$xml"
# All four content IDs mapped by VENDOR/etc/NOTICE.xml.gz to the two files
# are already staged from the matching Gralloc APEX. Verify the decoded bytes.
(cd "$assets/licenses/minigbm" && sha256sum -c - <<'EOF'
8610954adbca6c6b85d8b1ae5613b44b0014e437d32fcad6683bb27541411686  minigbm.txt
38751245389e1e23f73e6f5384b5cbe7fa972cc4410c5adc9c04b082a0b9561a  frameworks-native.txt
edce82bf1282266ee37497b4b74663afc8b05427a225ba2aa93d37c501608495  Android.txt
cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30  Apache-2.0.txt
EOF
)
grep -Fq '<name>mapper</name>' "$xml"
grep -Fq '<fqname>@5.0/minigbm</fqname>' "$xml"
deps="libbinder_ndk.so libcutils.so libdmabufheap.so libdrm.so liblog.so libnativewindow.so libsync.so"
deps+=" android.hardware.graphics.mapper@4.0.so libgralloctypes.so libhidlbase.so libbase.so libutils.so"
deps+=" android.hardware.graphics.allocator-V2-ndk.so libminigbm_gralloc.so libc++.so libc.so libm.so libdl.so"
"$readelf" -W -h -l -d --dyn-syms -x .data "$so" | awk -v deps="$deps" '
    /Class:.*ELF64/ { elf64=1 }
    /Machine:.*AArch64/ { arm64=1 }
    /Type:.*DYN / { dyn=1 }
    $1 == "LOAD" { loads++; if ($NF != "0x4000") bad=1 }
    /\(SONAME\)/ { soname=$NF }
    /\(NEEDED\)/ { libs=libs (libs ? " " : "") substr($NF, 2, length($NF)-2) }
    $5 == "GLOBAL" && $6 == "DEFAULT" && $7 != "UND" {
        if ($4 == "FUNC" && $8 == "AIMapper_loadIMapper") mapper=1
        if ($4 == "OBJECT" && $8 == "ANDROID_HAL_MAPPER_VERSION" && $3 == 4) version=$2
    }
    $1 == "0x00028000" && $2 == "05000000" { v5=1 }
    END { if (!elf64 || !arm64 || !dyn || loads != 4 || bad || !mapper || !v5 ||
              version != "0000000000028000" || soname != "[mapper.minigbm.so]" || libs != deps) exit 1 }
' || { echo "Unexpected mapper ABI" >&2; exit 1; }

# The original vendor driver and the APEX variant have distinct file hashes.
# Pin the 44 mapper imports supplied by the original driver, sorted as raw names.
echo "288e8b73a53f6ad0b8b2ef11f77567e6ae37d67c07c05cc57f1815d1efbec239  $driver" | sha256sum -c -
required=$("$readelf" -W --dyn-syms "$driver" "$so" | awk '
    /^File:/ { file++ }
    $5 ~ /^(GLOBAL|WEAK)$/ && $6 ~ /^(DEFAULT|PROTECTED)$/ {
        if (file == 1 && $7 != "UND") defined[$8]=1
        if (file == 2 && $7 == "UND" && $8 in defined) { print $8; count++ }
    }
    END { if (file != 2 || count != 44) exit 1 }
' | sort | sha256sum) || { echo "Could not verify all 44 minigbm imports" >&2; exit 1; }
if [[ "${required%% *}" != 82a55f3af3284f75592d895cbf3586548214b2e8649680ce5340140114243b19 ]]; then
    echo "APEX driver does not supply the pinned mapper symbols" >&2
    exit 1
fi

mkdir -p "$dest"
cp "$so" "$xml" "$dest/"
verify_pair "$dest/mapper.minigbm.so" "$dest/mapper.minigbm.xml"
echo "Guest mapper 5.0 staged from Cuttlefish 17174557"
