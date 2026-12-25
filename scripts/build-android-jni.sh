#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for fallback in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    if [ -d "$fallback" ]; then
      SDK="$fallback"
      break
    fi
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "未找到 Android SDK，请设置 ANDROID_HOME 或 ANDROID_SDK_ROOT" >&2
  exit 1
fi

# 优先选用最新 NDK（支持 Android 15-17 与 16 KiB ELF 页边界）
NDK_DIR=""
if [ -d "$SDK/ndk" ]; then
  NDK_DIR="$(find "$SDK/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [ -z "$NDK_DIR" ]; then
  echo "未找到 Android NDK，请设置 ANDROID_HOME 或安装 NDK 28+" >&2
  exit 1
fi

HOST_TAG="darwin-x86_64"
[ -d "$NDK_DIR/toolchains/llvm/prebuilt/darwin-arm64" ] && HOST_TAG="darwin-arm64"
[ -d "$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64" ] && HOST_TAG="linux-x86_64"

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin"
LINKER="$TOOLCHAIN/aarch64-linux-android34-clang"
AR_BIN="$TOOLCHAIN/llvm-ar"

if [ ! -x "$LINKER" ]; then
  echo "未找到 ARM64 NDK 链接器: $LINKER" >&2
  exit 1
fi

# 强制 16 KiB LOAD 段对齐，满足 Android 15-17 16 KiB 页设备强制校验
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$LINKER"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR_BIN"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

cd "$ROOT"
cargo build --release --target aarch64-linux-android -p openavm-jni

OUT_DIR="$ROOT/host-app/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT_DIR"
cp "$ROOT/target/aarch64-linux-android/release/libopenavm_jni.so" "$OUT_DIR/libopenavm_jni.so"
echo "已生成 16 KiB 对齐原生库: $OUT_DIR/libopenavm_jni.so"
ls -lh "$OUT_DIR/libopenavm_jni.so"
