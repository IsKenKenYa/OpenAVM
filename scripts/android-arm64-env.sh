#!/usr/bin/env bash
# 由 Android JNI 和 Guest 构建脚本共同加载，统一 NDK、目标 API 和页对齐。
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELEASE_DIR="${CARGO_TARGET_DIR:-$ROOT/target}/aarch64-linux-android/release"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for fallback in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "$HOME/AppData/Local/Android/Sdk"; do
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

NDK_DIR=""
if [ -d "$SDK/ndk" ]; then
  NDK_DIR="$(find "$SDK/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [ -z "$NDK_DIR" ]; then
  echo "未找到 Android NDK，请设置 ANDROID_HOME 或安装 NDK 28+" >&2
  exit 1
fi

PREBUILT="$NDK_DIR/toolchains/llvm/prebuilt"
HOST_TAG="darwin-x86_64"
[ -d "$PREBUILT/darwin-arm64" ] && HOST_TAG="darwin-arm64"
[ -d "$PREBUILT/linux-x86_64" ] && HOST_TAG="linux-x86_64"
[ -d "$PREBUILT/windows-x86_64" ] && HOST_TAG="windows-x86_64"
TOOLCHAIN="$PREBUILT/$HOST_TAG/bin"
LINKER="$TOOLCHAIN/aarch64-linux-android34-clang"
AR_BIN="$TOOLCHAIN/llvm-ar"
TARGET_FLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
if [ "$HOST_TAG" = windows-x86_64 ]; then
  # Git Bash 下直接调用 clang.exe，避免通过 .cmd 转发 Rust 链接参数。
  LINKER="$TOOLCHAIN/clang.exe"
  AR_BIN="$TOOLCHAIN/llvm-ar.exe"
  TARGET_FLAGS="-C link-arg=--target=aarch64-linux-android34 $TARGET_FLAGS"
fi
if [ ! -x "$LINKER" ]; then
  echo "未找到 ARM64 NDK 链接器: $LINKER" >&2
  exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$LINKER"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR_BIN"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="$TARGET_FLAGS"
# Apply to dependencies and the separate Guest workspaces too. Keep local diagnostics readable.
export CARGO_PROFILE_RELEASE_TRIM_PATHS="${CARGO_PROFILE_RELEASE_TRIM_PATHS:-object}"
