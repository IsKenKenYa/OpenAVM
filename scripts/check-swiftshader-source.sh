#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Separate NDK/LLVM build experiment. No Android native buffer extension.
# Never install this output into the APK or substitute it for Cuttlefish.
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"
export LC_ALL=C
dir="$ROOT/target/softgpu"
pin=8c473a111d30c193683b93600b6f571940800d08
archive="${1:-$dir/swiftshader-$pin.tar.gz}"
if [[ $# -gt 1 || ! -f "$archive" ]]; then
    echo "Expected local https://codeload.github.com/google/swiftshader/tar.gz/$pin" >&2
    exit 1
fi
echo "e3edf388d6cfea0b9aa04a591e222d2aed4b37facaf35ed74d830bee33d7566f  $archive" | sha256sum -c -
for tool in cmake ninja patch; do command -v "$tool" >/dev/null; done
mkdir -p "$dir"
work=$(mktemp -d "$dir/ss.XXXXXXXX")
mkdir "$work/src"
# Skip two documentation symlinks in the unused Subzero backend on Windows.
tar -xzf "$archive" -C "$work/src" --strip-components 1 \
    --exclude='*/third_party/subzero/DESIGN.rst' --exclude='*/third_party/subzero/README.rst'
for patch in cmake hwvulkan; do
    patch --batch --forward --fuzz=0 -p1 -d "$work/src" < "$ROOT/scripts/userspace/swiftshader-$patch.patch"
done
ndk="$NDK_DIR"
if [[ "$HOST_TAG" == windows-x86_64 ]]; then ndk=$(cygpath -m "$ndk"); fi
python="$ndk/toolchains/llvm/prebuilt/$HOST_TAG/python3/python.exe"
if [[ "$HOST_TAG" != windows-x86_64 ]]; then python=$(command -v python3); fi
cmake -S "$work/src" -B "$work/b" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DPython3_EXECUTABLE="$python" -DPYTHON_EXECUTABLE="$python" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-34 -DANDROID_STL=c++_static \
    -DSWIFTSHADER_BUILD_TESTS=OFF -DSWIFTSHADER_BUILD_WSI_XCB=OFF -DSWIFTSHADER_BUILD_WSI_WAYLAND=OFF \
    -DREACTOR_BACKEND=LLVM -DSWIFTSHADER_LLVM_VERSION=16.0 -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_OBJECT_PATH_MAX=235 \
    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now" \
    "-DCMAKE_CXX_FLAGS_RELEASE=-O1 -DNDEBUG" "-DCMAKE_C_FLAGS_RELEASE=-O1 -DNDEBUG"
cmake --build "$work/b" --parallel "${CMAKE_BUILD_PARALLEL_LEVEL:-4}" --target vk_swiftshader
"$TOOLCHAIN/llvm-strip" --strip-unneeded -o "$work/vulkan.pastel.so" "$work/b/vulkan.pastel.so"
"$TOOLCHAIN/llvm-readelf" -W -h -l -d --dyn-syms "$work/vulkan.pastel.so" > "$work/elf.txt"
grep -q 'Machine:.*AArch64' "$work/elf.txt"
grep -q 'OBJECT .*GLOBAL .*DEFAULT .* HMI$' "$work/elf.txt"
awk '$1 == "LOAD" { loads++; if ($NF != "0x4000") exit 1 }
     /\(NEEDED\)/ { if ($NF !~ /^\[(libdl|liblog|libc|libm)\.so\]$/) exit 1 }
     END { if (!loads) exit 1 }' "$work/elf.txt"
bash "$ROOT/scripts/userspace/swiftshader-notices.sh" "$work/src" > "$work/NOTICES.txt"
echo "Source-only SwiftShader experiment, not packaged: $work"
