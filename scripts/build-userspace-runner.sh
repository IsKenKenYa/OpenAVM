#!/usr/bin/env bash
# 构建 APK 内的 ARM64 命令行 PIE。运行时使用解释器模式，非 JNI 动态库。
# OPENAVM_BINDER=1 额外编译 AppOS 的 Guest Binder 启动接口。
# OPENAVM_RUNNER_OUT 可指向独立的验证目录，避免覆盖正在打包的产物。
set -euo pipefail
source "$(dirname "$0")/android-arm64-env.sh"

export LC_ALL=C
commit=90fe88ca71794d29eecddc4b8925d68b79a2c342
digest=366021212b4f68b34e724092f1b1f7f14d7ee88ed1f9a74471779e693050d7e7
cache="$ROOT/target/arm-runner"
src="arm64emu-user-$commit"
archive="$cache/$src.tar.gz"
out="${OPENAVM_RUNNER_OUT:-$ROOT/host-app/app/src/main}"
[[ "$out" = /* || "$out" = ?:/* ]] || out="$PWD/$out"
export OPENAVM_RUNNER_OUT="$out"
mkdir -p "$cache"
bash "$ROOT/scripts/userspace/policy/build.sh" --static
policy="$ROOT/target/starnix-study"

# 仅在缓存不存在时获取 GitHub 固定提交。哈希不符时拒绝解包。
if [[ ! -f "$archive" ]]; then
  curl --fail --location --proto '=https' --proto-redir '=https' --retry 2 \
    "https://codeload.github.com/sylirre/arm64emu-user/tar.gz/$commit" -o "$archive.part"
  mv "$archive.part" "$archive"
fi
if command -v sha256sum >/dev/null; then
  actual=$(sha256sum < "$archive")
else
  actual=$(shasum -a 256 < "$archive")
fi
if [[ "${actual%% *}" != "$digest" ]]; then
  echo "SHA-256 mismatch: $archive" >&2
  exit 1
fi

# 始终从已校验压缩包重新展开，补丁只在本次构建目录内生效。
build=$(mktemp -d "$cache/build.XXXXXXXX")
tar -xzf "$archive" -C "$build" "$src/LICENSE" "$src/NOTICE" "$src/src"
extra=()
binder=${OPENAVM_BINDER:-1}
if [[ "$binder" == 1 ]]; then
  bash "$ROOT/scripts/build-userspace-binder.sh"
  bridge="$ROOT/scripts/userspace"
  awk -v lang=c -f "$bridge/apex-packages.awk" \
    "$ROOT/host-app/app/src/debug/assets/probes/apex-packages.tsv" > "$build/$src/src/apex-packages.inc"
  (cd "$build/$src" && patch --batch --forward -p1 --fuzz=0 < "$bridge/binder.patch")
  extra+=(-DOPENAVM_GUEST_LOOP=1 "-I$bridge" "$bridge/binder.c" "$bridge/guest-loop.c" "$bridge/guest-drm.c"
    "$ROOT/target/appos/build/aarch64-linux-android/release/libopenavm_binder.a"
    -Wl,--gc-sections,--as-needed -ldl -llog)
elif [[ "$binder" != 0 ]]; then
  echo "OPENAVM_BINDER must be 0 or 1" >&2
  exit 2
fi
cd "$build/$src"
bash "$ROOT/scripts/userspace/guest-metadata.sh"
bash "$ROOT/scripts/userspace/jit-report.sh"
bash "$ROOT/scripts/userspace/mount-watch.sh"
bash "$ROOT/scripts/userspace/guest-namespace.sh"
bash "$ROOT/scripts/userspace/guest-exec.sh"
bash "$ROOT/scripts/userspace/guest-peer.sh"
bash "$ROOT/scripts/userspace/guest-security.sh"
bash "$ROOT/scripts/userspace/guest-zygote-fd.sh"
bash "$ROOT/scripts/userspace/guest-arm64-frame.sh"
bash "$ROOT/scripts/userspace/guest-caps.sh"
case ${OPENAVM_JIT_A64:-1} in
  1) bash "$ROOT/scripts/userspace/jit-a64.sh" ;;
  0) ;; # Unmodified A64 code generator for on-device comparisons.
  *) echo "OPENAVM_JIT_A64 must be 0 or 1" >&2; exit 2 ;;
esac
runner=libopenavm_runner.so
"$LINKER" --target=aarch64-linux-android34 -std=gnu11 \
  -D_GNU_SOURCE -D_FILE_OFFSET_BITS=64 -D_TIME_BITS=64 -fPIE -pie \
  -D_FORTIFY_SOURCE=2 -fstack-protector-strong -O2 -fno-math-errno \
  -Wall -Wextra -Wno-unused-parameter -Wno-atomic-alignment \
  -Isrc -Isrc/core -Isrc/jit -Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now \
  -I"$ROOT/scripts/userspace/policy" -Wl,--build-id=sha1 src/*.c src/core/*.c src/jit/*.c "${extra[@]}" \
  "$policy/build/aarch64-linux-android/release/libopenavm_policy.a" -ldl -llog -lm -o "$runner"

"$TOOLCHAIN/llvm-readelf" -W -h -l -d "$runner" > elf.txt
grep -q 'Machine:.*AArch64' elf.txt
grep -q 'FLAGS_1.*PIE' elf.txt
grep -q 'interpreter: /system/bin/linker64' elf.txt
awk '$1 == "LOAD" { segments++; if ($NF != "0x4000") exit 1 } END { if (!segments) exit 1 }' elf.txt
if [[ "$binder" == 1 ]]; then
  "$TOOLCHAIN/llvm-nm" --defined-only "$runner" > symbols.txt
  for fn in open close mmap ioctl graphics_ioctl; do
    grep -q " openavm_binder_${fn}$" symbols.txt
  done
fi

notices="$out/assets/licenses/arm64emu-user"
mkdir -p "$notices" "$out/jniLibs/arm64-v8a"
cp LICENSE NOTICE "$notices/"
mkdir -p "$out/assets/licenses/starnix-policy"
cp "$policy"/licenses/*.txt "$out/assets/licenses/starnix-policy/"
cp "$runner" "$out/jniLibs/arm64-v8a/$runner"
echo "arm64emu-user @$commit (OPENAVM_BINDER=$binder): $out/jniLibs/arm64-v8a/$runner"
