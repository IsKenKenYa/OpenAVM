#!/usr/bin/env bash
set -euo pipefail

# 可复现构建最小 7-HAL 虚拟 Vendor EROFS 镜像：
# - 固定时间戳 + 确定性 UUID + 统一 root 属主（--all-root），确保同源码多次构建产出完全一致 SHA-256；
# - 强制校验运行时二进制目录（--hal-dir），拒绝构建缺少 7 项 HAL 或 openavm-guest-agent 的空壳镜像。

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VENDOR_SRC="$(cd "$SCRIPT_DIR/.." && pwd)"
HAL_DIR=""
OUT_DIR="$VENDOR_SRC/out"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --hal-dir)
      HAL_DIR="${2:-}"
      shift 2
      ;;
    --out-dir)
      OUT_DIR="${2:-}"
      shift 2
      ;;
    *)
      echo "用法: $0 --hal-dir <已编译HAL与guest-agent目录> [--out-dir <输出目录>]" >&2
      exit 2
      ;;
  esac
done

if [ -z "$HAL_DIR" ] || [ ! -d "$HAL_DIR" ]; then
  echo "必须通过 --hal-dir 提供已编译的 7 项 AIDL HAL 与 openavm-guest-agent 产物目录" >&2
  exit 1
fi

if ! command -v mkfs.erofs >/dev/null 2>&1; then
  echo "缺少 mkfs.erofs（来自 erofs-utils），请先安装后再构建镜像" >&2
  exit 1
fi

# 校验 7 项核心 HAL 与 guest agent 必需运行时产物均已就绪（Fail-Fast）
REQUIRED_FILES=(
  "bin/openavm-guest-agent"
  "bin/hw/android.hardware.graphics.allocator-service.openavm"
  "bin/hw/android.hardware.graphics.composer3-service.openavm"
  "bin/hw/android.hardware.security.keymint-service.openavm"
  "bin/hw/android.hardware.gatekeeper-service.openavm"
  "bin/hw/android.hardware.health-service.openavm"
  "bin/hw/android.hardware.audio.service.openavm"
  "lib64/hw/mapper.openavm.so"
)

MISSING=0
for rel in "${REQUIRED_FILES[@]}"; do
  if [ ! -f "$HAL_DIR/$rel" ]; then
    echo "缺少必需运行时产物: $HAL_DIR/$rel" >&2
    MISSING=1
  fi
done
if [ "$MISSING" -ne 0 ]; then
  echo "中止构建：请先使用 AOSP Soong 构建上述 7 项核心 HAL 与 openavm-guest-agent" >&2
  exit 1
fi

STAGE_DIR="$OUT_DIR/vendor_root"
OUT_IMG="$OUT_DIR/vendor-minimal.erofs"
PROVENANCE="$OUT_DIR/vendor-minimal.provenance.json"
HINTS_FILE="$OUT_DIR/compress-hints.txt"
FIXED_UUID="6f70656e-6176-4d76-8e6e-646f72303031"

rm -rf "$STAGE_DIR"
mkdir -p \
  "$STAGE_DIR/etc/vintf" \
  "$STAGE_DIR/etc/init" \
  "$STAGE_DIR/bin/hw" \
  "$STAGE_DIR/lib64/hw" \
  "$STAGE_DIR/etc/permissions"

cp "$VENDOR_SRC/vintf/manifest.xml" "$STAGE_DIR/etc/vintf/manifest.xml"
cp "$VENDOR_SRC/etc/fstab.virt" "$STAGE_DIR/etc/fstab.virt"
cp "$VENDOR_SRC/etc/init/init.virt.rc" "$STAGE_DIR/etc/init/init.virt.rc"
cp -R "$HAL_DIR/." "$STAGE_DIR/"

cat > "$STAGE_DIR/build.prop" <<'EOF'
ro.product.vendor.brand=OpenAVM
ro.product.vendor.device=openavm_virt
ro.product.vendor.manufacturer=OpenAVM
ro.product.vendor.model=OpenAVM Virtual Device
ro.product.vendor.name=openavm_arm64
ro.vendor.api_level=202504
ro.hardware.egl=angle
ro.hardware.vulkan=gfxstream
EOF

cat > "$HINTS_FILE" <<'EOF'
0 \.apk$
0 \.apex$
0 \.capex$
0 \.png$
0 \.webp$
16384 .*
EOF

# 固定时间戳 + 确定性 UUID + --all-root 消除宿主 UID/GID 与随机 UUID 差异，保证完全可复现
mkfs.erofs \
  -zlz4hc,9 \
  -b 16384 \
  -C 16384 \
  -T 1735689600 \
  -U "$FIXED_UUID" \
  --all-root \
  --compress-hints="$HINTS_FILE" \
  -L "openavm_vend" \
  "$OUT_IMG" \
  "$STAGE_DIR"

SHA256="$(shasum -a 256 "$OUT_IMG" | awk '{print $1}')"
SIZE_BYTES="$(stat -f%z "$OUT_IMG" 2>/dev/null || stat -c%s "$OUT_IMG")"

cat > "$PROVENANCE" <<EOF
{
  "artifact": "vendor-minimal.erofs",
  "uuid": "$FIXED_UUID",
  "block_size_bytes": 16384,
  "compression": "lz4hc,9",
  "target_fcm_level": 202504,
  "core_aidl_hals": 7,
  "size_bytes": $SIZE_BYTES,
  "sha256": "$SHA256"
}
EOF

echo "构建完成: $OUT_IMG ($SIZE_BYTES bytes, sha256=$SHA256)"
