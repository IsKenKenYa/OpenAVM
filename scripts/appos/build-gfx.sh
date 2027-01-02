#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Build the AppOS host renderer and its original JNI bridge in a disposable
# directory. No guest image, signing keys, APK or device are accessed.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/../android-arm64-env.sh"
rev=534fd482ab53791365a2f51b476595e8cfcac381
sha=e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd
cache="$ROOT/target/appos"
archive="$cache/AppOS-$rev.tar.gz"
[[ -f "$archive" ]] || { echo "Missing cached AppOS archive: $archive" >&2; exit 1; }
if command -v sha256sum >/dev/null; then hash=(sha256sum); else hash=(shasum -a 256); fi
echo "$sha  $archive" | "${hash[@]}" -c -
base="$cache/gfxstream"
mkdir -p "$base"
work=$(mktemp -d "$base/g.XXXXXX")
echo "Build directory: $work"
tar -xzf "$archive" -C "$work" --strip-components=1 "AppOS-$rev/gfx" \
    "AppOS-$rev/loader/app/jni" "AppOS-$rev/tools/android-env.sh" "AppOS-$rev/tools/py.sh" \
    "AppOS-$rev/LICENSE" "AppOS-$rev/NOTICE" "AppOS-$rev/THIRD_PARTY_LICENSES.txt"
cd "$work"

# Fetch the pinned commit only with explicit opt-in, never a moving branch.
pin=$(cat gfx/PIN)
repo="$base/upstream"
if ! git -C "$repo" cat-file -e "$pin^{commit}" 2>/dev/null; then
    [[ ${OPENAVM_FETCH_GFXSTREAM:-0} == 1 ]] || {
        echo "Missing gfxstream $pin. Set OPENAVM_FETCH_GFXSTREAM=1 to fetch it from Android." >&2
        exit 1
    }
    git init -q "$repo"
    git -C "$repo" fetch --no-tags --depth=1 https://android.googlesource.com/platform/hardware/google/gfxstream "$pin"
fi
[[ $(git -C "$repo" rev-parse "$pin^{commit}") == "$pin" ]]
src=gfx/.deps/gfxstream
mkdir -p "$src"
# Kokoro's CI-only symlink is unavailable on Windows without Developer Mode.
git -C "$repo" archive "$pin" | tar -xf - -C "$src" --exclude='.kokoro'
for change in gfx/patches/*.patch; do patch -d "$src" -p1 --batch --fuzz=0 < "$change"; done
# Use the emulator's post path after composition completes. Keep the packaged
# backend and its AppOS entry in sync without enabling emulator-only targets.
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-compose-post.patch"

# Ordered backports on top of the pinned AppOS protocol. Keep the guest
# wire format and use the same source references in the packaged notices.
backports=("$ROOT"/scripts/appos/gfxstream/0*.patch)
for change in "${backports[@]}"; do
    patch -d "$src" -p1 --batch --fuzz=0 < "$change"
done
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-android-target.patch"
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-vulkan.patch"
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-asg.patch"
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-vk-fence.patch"
patch -d gfx -p1 --batch --fuzz=0 < "$ROOT/scripts/appos/gfx-vk-pipeline.patch"

# The Android Java shell requires SDK 36.1. Reuse only the upstream tool
# helpers here, using OpenAVM's NDK and an existing CMake/Ninja installation.
sed '/^appos_android_env() {/,$d' tools/android-env.sh > tools/native-env.sh
source tools/native-env.sh
export APPOS_LLVM=$(appos_shell_path "${TOOLCHAIN%/bin}")
export PATH="$APPOS_LLVM/python3:$PATH"
if [[ -d "$SDK/cmake" ]]; then
    cmake_dir=$(appos_latest "$(appos_shell_path "$SDK")/cmake")/bin
    export PATH="$cmake_dir:$PATH"
fi
export APPOS_CMAKE=$(appos_shell_path "${APPOS_CMAKE:-$(command -v cmake || true)}")
export APPOS_NINJA=$(appos_shell_path "${APPOS_NINJA:-$(command -v ninja || true)}")
command -v "$APPOS_CMAKE" >/dev/null || { echo "Set APPOS_CMAKE to cmake" >&2; exit 1; }
command -v "$APPOS_NINJA" >/dev/null || { echo "Set APPOS_NINJA to ninja" >&2; exit 1; }

# gfxstream uses __FILE__ in diagnostics. Avoid embedding the builder's
# account name or the per-run temporary directory in the shipped renderer.
export APPOS_PATH_MAP="-ffile-prefix-map=\"$(appos_native_path "$work")\"=AppOS -ffile-prefix-map=\"$(appos_native_path "$NDK_DIR")\"=NDK"

# Preserve the pinned build's BOM and artifact checks. Keep unrelated
# CMake downloads disabled and apply our 16 KiB segment policy.
# The stock BOM scanner reads compiler depfiles. Recent CMake can also
# emit linker depfiles for already built archives; turn those off here.
# Static NDK inputs remain in the upstream NDK_STATIC inventory.
sed -e 's@/tools/android-env.sh@/tools/native-env.sh@' \
    -e '/^bash .*fetch.sh/d' \
    -e '/^CMAKE_BIN=/d' -e 's/^CMAKE=.*/CMAKE="$APPOS_CMAKE"/' \
    -e 's/^NINJA=$(appos_tool .*/NINJA="$APPOS_NINJA"/' \
    -e 's/-DCMAKE_BUILD_TYPE=Release/-DCMAKE_BUILD_TYPE=Release -DFETCHCONTENT_FULLY_DISCONNECTED=ON -DCMAKE_LINK_DEPENDS_USE_LINKER=OFF -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384/' \
    -e 's/-DANDROID_ABI=arm64-v8a/-DANDROID_ABI=arm64-v8a "-DCMAKE_C_FLAGS:STRING=$APPOS_PATH_MAP" "-DCMAKE_CXX_FLAGS:STRING=$APPOS_PATH_MAP"/' \
    -e 's/"$NINJA" -C/"$NINJA" -j "${OPENAVM_GFX_JOBS:-6}" -C/' \
    -e 's/^NINJA="$NINJA" bash/NINJA="$(appos_native_path "$NINJA")" bash/' \
    gfx/build.sh > gfx/openavm.sh
grep -q 'tools/bom.py.*--check' gfx/openavm.sh
bash gfx/openavm.sh
grep -q 'entry/appos_gfx.cpp' gfx/bom.tsv
grep -q 'host/frame_buffer.cpp' gfx/bom.tsv
grep -q 'host/render_control.cpp' gfx/bom.tsv
grep -Fq 'host/common/include/gfxstream/host/ahb_read.h' gfx/bom.tsv
grep -Fq 'host/gl/glestranslator/egl/egl_imp.cpp' gfx/bom.tsv
grep -Fq 'host/gl/glestranslator/egl/egl_os_api_egl.cpp' gfx/bom.tsv

lib=gfx/out/arm64-v8a
"$TOOLCHAIN/clang" --target=aarch64-linux-android34 -O2 -fPIC -shared -Wl,-z,max-page-size=16384 \
    loader/app/jni/gfx_jni.c -o "$lib/libapposgfx.so" -ldl -llog -landroid
for file in "$lib"/lib{gfxstream_backend,apposgfx}.so; do
    "$TOOLCHAIN/llvm-readelf" -lW "$file" | awk '$1=="LOAD" {n++; if ($NF!="0x4000" && $NF!="0x10000") bad=1}
        END {exit (!n || bad)}' || { echo "Check segment alignment: $file" >&2; exit 1; }
done
exports=$("$TOOLCHAIN/llvm-nm" --dynamic --defined-only "$lib/libgfxstream_backend.so")
for name in start status input set_window; do
    grep -Eq "[[:space:]]T appos_gfx_$name$" <<< "$exports" || { echo "Missing appos_gfx_$name" >&2; exit 1; }
done
# Keep the local build's notices beside its binaries. The outer project
# stages these assets only when it also stages the matching native libraries.
bash tools/py.sh - "$(appos_native_path "$NDK_DIR")" "$(appos_native_path "$APPOS_LLVM")" "$rev" "$pin" \
    "$(appos_native_path "$ROOT/scripts/appos/gfxstream")" <<'PY'
import csv, hashlib, pathlib, re, sys

P = pathlib.Path
ndk, llvm = map(P, sys.argv[1:3])
rev, pin, backports = sys.argv[3:]
gfx = P('gfx/.deps/gfxstream')
x11 = gfx / 'third_party/x11/include/X11'
headers = llvm / 'sysroot/usr/include'
# bom.py uses an approximate short-notice matcher. Limit that exception
# to the six reviewed inputs, including the exact copyright texts.
reviewed = {
    'X.h':        (x11, 51, 'a263524361a7e62ff160d004a1e38066039423e6a28805716491648fa5686ed1'),
    'Xutil.h':    (x11, 47, '7bdcdbea16d7421321268e23a8c0e8bd6f5b7bf1a7f3ccf5db6c0c63f7cd0f6e'),
    'keysym.h':   (x11, 46, '8bbeffe80aa7f64d2f5ea8c301e84622f60beb20a5306ec7e3274bd8e41fbb28'),
    'keysymdef.h':(x11, 47, '9ae4ddc57bbedbfa6b1c052f7159c42b79a26108cdc955c97683ab4dec934e6a'),
    'inttypes.h': (headers, 17, 'f7c50414b6dee419211b049d2c8df46b929a773213eb94f0d0f795993c444ccb'),
    'math.h':     (headers, 10, 'e50651fab9321e622d899d48dc3c30113f3d11f65a97775253c543afec8aaa10'),
}
allowed = {'Apache-2.0', 'MIT', 'BSD', 'BSD/Apache (bionic NOTICE)', 'Apache-2.0 OR MIT',
           'Apache-2.0 / BSD (bionic NOTICE)', 'Apache-2.0 WITH LLVM-exception'}
components = {'android', 'drm', 'glm', 'opengl', 'renderdoc', 'vulkan', 'x11'}
seen, notices = set(), {}
with open('gfx/bom.tsv', encoding='utf-8', newline='') as source:
    rows = list(csv.DictReader(source, delimiter='\t'))
for row in rows:
    # Normalize only the generated work directory, never a dependency path.
    path = re.sub(r'^gfxstream/g\.[a-zA-Z0-9]+/gfx/(?:\.deps/)?', '', row['file'])
    row['file'] = path
    license_id = row['license']
    if license_id == 'ISC':
        name = P(path).name
        if name not in reviewed:
            raise SystemExit('Review additional license before packaging: ' + path)
        root, count, digest = reviewed[name]
        data = (root / name).read_bytes()
        prefix = 'gfxstream/third_party/x11/include/X11/' if root == x11 else 'sysroot/usr/include/'
        if path != prefix + name or hashlib.sha256(data).hexdigest() != digest:
            raise SystemExit('Review changed notice before packaging: ' + path)
        seen.add(name)
        notices[path] = '\n'.join(data.decode('utf-8').splitlines()[:count])
    elif license_id not in allowed:
        raise SystemExit('Unreviewed license: ' + path)
    if path.startswith('gfxstream/third_party/'):
        if path.split('/')[2] not in components:
            raise SystemExit('Review third-party dependency: ' + path)
        if license_id == 'MIT' and row['evidence'] == 'file header':
            text = P('gfx/.deps', path).read_text(encoding='utf-8')
            for block in re.findall(r'/\*.*?\*/', text, re.S):
                if 'Permission is hereby granted' in block and block not in notices.values():
                    notices[path] = block
if seen != set(reviewed):
    raise SystemExit('Changed short-notice dependencies. Recheck license coverage.')
assets = P('assets/openavm-licenses')
assets.mkdir(parents=True, exist_ok=True)
with (assets / 'appos-graphics-bom.tsv').open('w', encoding='utf-8', newline='') as out:
    writer = csv.DictWriter(out, fieldnames=list(rows[0]), delimiter='\t', lineterminator='\n')
    writer.writeheader()
    writer.writerows(rows)
with (assets / 'appos-graphics.txt').open('w', encoding='utf-8', newline='\n') as out:
    print('OpenAVM graphics build • Android ARM64', file=out)
    print('AppOS — https://github.com/jacksonlin-labs/AppOS/tree/' + rev, file=out)
    print('gfxstream — https://android.googlesource.com/platform/hardware/google/gfxstream/+/' + pin, file=out)
    for patch in sorted(P(backports).glob('0*.patch')):
        change = patch.read_text(encoding='utf-8')
        source = re.search(r'^# Source: (https://github\.com/google/gfxstream/commit/[0-9a-f]{40})$', change, re.M)
        if not source:
            raise SystemExit('Missing upstream revision for ' + patch.name)
        print('gfxstream backport —', source[1], file=out)
        for path in re.findall(r'^\+\+\+ b/(.+)$', change, re.M):
            print('    modified:', path, file=out)
    print('Applied AppOS Android CMake patch. Built with OpenAVM tool paths and 16 KiB ELF alignment.', file=out)
    print('OpenAVM modified gfxstream host/frame_buffer.cpp, host/render_control.cpp, host/gl/glestranslator/egl/egl_imp.cpp, host/gl/glestranslator/egl/egl_os_api_egl.cpp and AppOS entry/appos_gfx.cpp.', file=out)
    print('Changes cover composition, frame timing, address-space DMA and display diagnostics.', file=out)
    print('OpenAVM added entry/appos_gfx_reply.h for optional direct graphics replies (Apache-2.0).', file=out)
    print('OpenAVM added host/common/include/gfxstream/host/ahb_read.h and adapted host/{color_buffer,frame_buffer,render_control,vulkan/color_buffer_vk} for CPU-readable Android buffers (Apache-2.0).', file=out)
    print('OpenAVM adapted AppOS entry/appos_gfx.cpp and gfxstream host/ring_stream.cpp for Goldfish ASG.', file=out)
    print('Vulkan decoder pipeline ordering and ARM64 wait backport: https://github.com/google/gfxstream/commit/480420d4e57b0b59299ffdd922506e6f22a7cb0e (Apache-2.0).', file=out)
    print('ASG notification and bounded spin backport: https://github.com/google/gfxstream/commit/44d82925976e11fb21dd9402773836eafc05c47d (Apache-2.0).', file=out)
    print('OpenAVM adapted gfxstream host/vulkan/{vk_decoder_global_state,device_op_tracker}.cpp for fence reset, acquire and abort (Apache-2.0).', file=out)
    print('https://github.com/google/gfxstream/commit/ec470966ea713d7cffdf8d418412c51610c6c08e', file=out)
    print('https://github.com/google/gfxstream/commit/d4f45500fefe615337de38b97993232d10687855', file=out)
    print('OpenAVM also modified host/CMakeLists.txt, host/gl/color_buffer_gl.{h,cpp},', file=out)
    print('host/gl/compositor_gl.cpp and AppOS tools/check_artifact.py for Android EGL buffers.', file=out)
    print('OpenAVM modified AppOS entry/appos_gfx_wire.h and gfxstream host/color_buffer.cpp,', file=out)
    print('host/vulkan/vk_common_operations.{h,cpp} and host/vulkan/vk_android_native_buffer_operations.cpp', file=out)
    print('for optional Vulkan and Android hardware buffer sharing.', file=out)
    print('The included notices cover upstream distributions and toolchains more broadly than this build.', file=out)
    print('For actual renderer inputs see appos-graphics-bom.tsv. The JNI bridge is AppOS loader/app/jni/gfx_jni.c.', file=out)
    for name in ('LICENSE', 'NOTICE', 'THIRD_PARTY_LICENSES.txt'):
        notices['AppOS/' + name] = P(name).read_text(encoding='utf-8')
    for name in ['LICENSE', 'third_party/glm/include/glm/LICENSE'] + [
        'third_party/' + item + '/LICENSE' for item in sorted(components)
    ]:
        notices['gfxstream/' + name] = (gfx / name).read_text(encoding='utf-8')
    for name in ('NOTICE', 'NOTICE.toolchain'):
        notices['Android NDK/' + name] = (ndk / name).read_text(encoding='utf-8')
    notices['Android NDK LLVM/NOTICE'] = (llvm / 'NOTICE').read_text(encoding='utf-8')
    for label, body in notices.items():
        print('\n--- ' + label + ' ---\n' + body, file=out)
print('Graphics notices:', len(rows), 'BOM entries,', len(seen), 'reviewed headers,', len(notices), 'sections')
PY
"${hash[@]}" "$lib"/lib{gfxstream_backend,apposgfx}.so assets/openavm-licenses/* | tee SHA256SUMS
echo "AppOS host graphics (not packaged): $work/$lib"
