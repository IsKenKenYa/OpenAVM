#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Cuttlefish 17174557 Guest diagnostics only. No host driver access or downloads.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
apex="${1:-$ROOT/target/softgpu/gralloc/VENDOR/apex/com.google.cf.gralloc.apex}"
if [[ $# -gt 1 || ! -f "$apex" ]]; then
    echo "usage: $0 path/to/com.google.cf.gralloc.apex (Cuttlefish 17174557)" >&2
    exit 1
fi
mkdir -p "$ROOT/target/softgpu"
work=$(mktemp -d "$ROOT/target/softgpu/minigbm.XXXXXXXX")
cargo run --manifest-path "$ROOT/Cargo.toml" --locked --offline -p openavm-userspace \
    --example extract_minigbm -- "$apex" "$work"
cd "$work"
sha256sum -c libraries.sha256 allocator.sha256 allocator-vendor.sha256

check_elf() {
    local so="$1" needed="$2" symbol="${3:-}" pie="${4:-0}" count="${5:-4}"
    "$TOOLCHAIN/llvm-readelf" -W -h -l -d --dyn-syms "$so" > "$so.elf"
    awk -v name="$so" -v deps="$needed" -v symbol="$symbol" -v pie="$pie" -v count="$count" '
        /Class:.*ELF64/ { elf64=1 }
        /Machine:.*AArch64/ { arm64=1 }
        /Type:.*DYN / { dyn=1 }
        $1 == "LOAD" { loads++; if ($NF != "0x4000") bad=1 }
        /Requesting program interpreter:/ { interp=$NF }
        /\(FLAGS_1\).*PIE/ { has_pie=1 }
        /\(SONAME\)/ { soname=$NF }
        /\(NEEDED\)/ { libs=libs (libs ? " " : "") substr($NF, 2, length($NF)-2) }
        $4 == "FUNC" && $5 == "GLOBAL" && $8 == symbol && (($7 == "UND") == pie) { found=1 }
        END {
            if (!elf64 || !arm64 || !dyn || loads != count || bad || (symbol && !found) || libs != deps) exit 1
            if (pie) {
                if (!has_pie || soname || interp != "/system/bin/linker64]") exit 1
            } else if (has_pie || interp || soname != "[" name "]") exit 1
        }
    ' "$so.elf" || { echo "Unexpected Guest ABI for $so" >&2; exit 1; }
}
common="libc++.so libc.so libm.so libdl.so"
check_elf libdrm.so "$common" drmGetVersion
check_elf libminigbm_gralloc.so \
    "libbinder_ndk.so libcutils.so libdmabufheap.so libdrm.so libgralloctypes.so liblog.so libnativewindow.so libsync.so $common" \
    drv_create
service=android.hardware.graphics.allocator-service.minigbm
utils=libminigbm_gralloc4_utils.so
aidl=android.hardware.graphics.allocator-V3-ndk.so
mapper=android.hardware.graphics.mapper@4.0.so
check_elf "$aidl" \
    "libbinder_ndk.so android.hardware.graphics.common-V7-ndk.so android.hardware.common-V2-ndk.so $common" \
    _ZN4aidl7android8hardware8graphics9allocator11BnAllocatorC2Ev
check_elf "$utils" \
    "libbinder_ndk.so libcutils.so libdmabufheap.so libdrm.so liblog.so libnativewindow.so libsync.so $mapper libgralloctypes.so libhidlbase.so libminigbm_gralloc.so $common" \
    _Z23convertToCrosDescriptorRKN7android8hardware8graphics6mapper4V4_07IMapper20BufferDescriptorInfoEP30cros_gralloc_buffer_descriptor
check_elf "$service" \
    "libcutils.so libdmabufheap.so libdrm.so libnativewindow.so libsync.so $aidl $mapper libbase.so libbinder_ndk.so libgralloctypes.so libhidlbase.so liblog.so libminigbm_gralloc.so $utils $common" \
    AServiceManager_addServiceWithFlags@LIBBINDER_NDK34 1

# Android 17 isolates /vendor/bin/hw. Only the system link's public libraries
# can cross it. libbase, libc++ and libcutils already come from Guest SwiftShader.
common_v2=android.hardware.common-V2-ndk.so
graphics_v7=android.hardware.graphics.common-V7-ndk.so
v10=android.hardware.graphics.common@1.0.so
v11=android.hardware.graphics.common@1.1.so
v12=android.hardware.graphics.common@1.2.so
hidl="libhidlbase.so liblog.so libutils.so libcutils.so $common"
vendor_libs=("$common_v2" "$graphics_v7" "$v10" "$v11" "$v12" "$mapper"
             libdmabufheap.so libgralloctypes.so libhidlbase.so libutils.so)
check_elf "$common_v2" "libbinder_ndk.so $common"
check_elf "$graphics_v7" "libbinder_ndk.so $common_v2 $common"
# The HIDL common interfaces have three PT_LOADs, all other members have four.
check_elf "$v10" "$hidl" "" 0 3
check_elf "$v11" "$v10 $hidl" "" 0 3
check_elf "$v12" "$v10 $v11 $hidl" "" 0 3
check_elf "$mapper" "$v10 $v11 $v12 $hidl"
check_elf libdmabufheap.so "liblog.so $common" DmabufHeapAlloc3
check_elf libgralloctypes.so "$mapper libhidlbase.so liblog.so $graphics_v7 $common"
check_elf libhidlbase.so "libbase.so liblog.so libutils.so libcutils.so libvndksupport.so $common"
check_elf libutils.so "libcutils.so liblog.so libvndksupport.so $common"

# The APEX maps each selected file to Android. Keep that exact Apache block and
# the component-specific texts identified in this build's vendor NOTICE.xml.gz.
# Decode only pinned entries, never copy the aggregate HTML to assets.
gzip -dc NOTICE.html.gz > NOTICE.html
for entry in "bin/hw/$service" "lib64/$utils" "lib64/$aidl" lib64/libdrm.so lib64/libminigbm_gralloc.so \
             "${vendor_libs[@]/#/lib64/}"; do
    awk -v item="<strong>com.google.cf.gralloc/$entry</strong>" '
        index($0, item) { active=1; seen++ }
        active && index($0, "href=\"#3b83ef96387f14655fc854ddc3c6bd57\">Android</a>") { mapped++ }
        /<\/ul>/ { active=0 }
        END { if (seen != 1 || mapped != 1) exit 1 }
    ' NOTICE.html || { echo "Unexpected license mapping for $entry" >&2; exit 1; }
done
extract_notice() {
    local id="$1" file="$2" digest="$3"
    awk -v id="$id" '
        index($0, "<a id=\"" id "\"/><pre class=\"license-text\">") {
            count++; capture=1; sub(/^.*<pre class="license-text">/, "")
        }
        /<\/pre>/ { capture=0 }
        capture {
            gsub(/&#34;/, "\""); gsub(/&#39;/, "\047")
            gsub(/&lt;/, "<"); gsub(/&gt;/, ">")
            if (seen++) print previous
            previous=$0
        }
        END { if (capture || count != 1 || !seen) exit 1 }
    ' NOTICE.html > "$file"
    echo "$digest  $file" | sha256sum -c -
}
extract_notice 3b83ef96387f14655fc854ddc3c6bd57 Apache-2.0.txt cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30
extract_notice 72f855f00b364ec8bdc025e1a36b39c3 minigbm.txt 8610954adbca6c6b85d8b1ae5613b44b0014e437d32fcad6683bb27541411686
extract_notice 17789b29cef915d864b4adfdf30fdc2f libdrm.txt fbbcddffe97266ce2282a39cb6ad0528c5c47e5eba0c9b0106c00425ad6d2adc
extract_notice 9645f39e9db895a4aa6e02cb57294595 frameworks-native.txt 38751245389e1e23f73e6f5384b5cbe7fa972cc4410c5adc9c04b082a0b9561a
extract_notice 296887cec2386f946129822a35f9a754 Android.txt edce82bf1282266ee37497b4b74663afc8b05427a225ba2aa93d37c501608495
# Vendor NOTICE maps these additional blocks to libdmabufheap and libgralloctypes.
extract_notice e832036c59491b20e1665b084eaee6cf dmabufheap.txt e0afbb47be661ce2076d21a1d4dc02caa58b7c215ab7ff9d151b6724be341f77
extract_notice b9257785fc4f3803a4b71b76c1412729 fmtlib.txt 07580f2a3b35709ce703d523f447b242f6dfec7582a8c0df102c7fa2849375f8
extract_notice c2e38bc8629eac247a73b65c1548b2f0 fmtlib-bsd.txt 560d39617dfb4b4e4088597291a070ed6c3a8d67668114ed475c673430c3e49a
extract_notice c1a3ff0b97f199c7ebcfdd4d3fed238e gralloctypes.txt 5f28c11f8b1b3f97b9d42c74b85371ebf4127f241b799279bcecd69f7ee542dc

assets="$ROOT/host-app/app/src/debug/assets"
libs="$assets/probes/minigbm/lib64"
allocator="$assets/probes/allocator"
vendor="$assets/probes/allocator-vendor"
licenses="$assets/licenses/minigbm"
mkdir -p "$libs" "$allocator" "$vendor" "$licenses"
cp Apache-2.0.txt minigbm.txt libdrm.txt frameworks-native.txt Android.txt "$licenses/"
cp dmabufheap.txt fmtlib.txt fmtlib-bsd.txt gralloctypes.txt "$licenses/"
cp libminigbm_gralloc.so libdrm.so "$libs/"
cp "$service" "$utils" "$aidl" "$allocator/"
cp "${vendor_libs[@]}" "$vendor/"
(cd "$libs" && sha256sum -c "$work/libraries.sha256")
(cd "$allocator" && sha256sum -c "$work/allocator.sha256")
(cd "$vendor" && sha256sum -c "$work/allocator-vendor.sha256")
echo "Guest minigbm and allocator (Cuttlefish 17174557) staged from $work"
