#!/usr/bin/env bash
set -euo pipefail

source "$(dirname "$0")/android-arm64-env.sh"
cd "$ROOT"
cargo build --release --target aarch64-linux-android \
  -p openavm-jni -p openavm-microdroid-payload

OUT_DIR="$ROOT/host-app/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT_DIR"
for lib in libopenavm_jni.so libopenavm_microdroid_payload.so; do
  cp "$RELEASE_DIR/$lib" "$OUT_DIR/$lib"
  echo "已生成 16 KiB 对齐原生库: $OUT_DIR/$lib"
  ls -lh "$OUT_DIR/$lib"
done
