#!/usr/bin/env bash
set -euo pipefail

# 可复现构建最小 7-HAL 虚拟 Vendor EROFS 镜像（16 KiB 块边界 + LZ4 原地解压 + 跳过已压缩 APK）
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VENDOR_SRC="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="${1:-$VENDOR_SRC/out}"
STAGE_DIR="$OUT_DIR/vendor_root"
OUT_IMG="$OUT_DIR/vendor-minimal.erofs"
PROVENANCE="$OUT_DIR/vendor-minimal.provenance.json"
HINTS_FILE="$OUT_DIR/compress-hints.txt"

if ! command -v mkfs.erofs >/dev/null 2>&1; then
  echo "缺少 mkfs.erofs（来自 erofs-utils），请先安装后再构建镜像" >&2
  exit 1
fi

rm -rf "$STAGE_DIR"
mkdir -p \
  "$STAGE_DIR/etc/vintf" \
  "$STAGE_DIR/etc/init" \
  "$STAGE_DIR/bin" \
  "$STAGE_DIR/lib64/hw" \
  "$STAGE_DIR/etc/permissions"

cp "$VENDOR_SRC/vintf/manifest.xml" "$STAGE_DIR/etc/vintf/manifest.xml"
cp "$VENDOR_SRC/etc/fstab.virt" "$STAGE_DIR/etc/fstab.virt"
cp "$VENDOR_SRC/etc/init/init.virt.rc" "$STAGE_DIR/etc/init/init.virt.rc"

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

# 跳过已压缩归档，仅对 ELF/文本/XML 启用 16 KiB 固定输出压缩
cat > "$HINTS_FILE" <<'EOF'
0 \.apk$
0 \.apex$
0 \.capex$
0 \.png$
0 \.webp$
16384 .*
EOF

# 固定时间戳保证可复现构建（Reproducible Builds），强制 16 KiB 块边界匹配 Android 15-17
mkfs.erofs \
  -zlz4hc,9 \
  -b 16384 \
  -C 16384 \
  -T 1735689600 \
  --compress-hints="$HINTS_FILE" \
  -L "openavm_vend" \
  "$OUT_IMG" \
  "$STAGE_DIR"

SHA256="$(shasum -a 256 "$OUT_IMG" | awk '{print $1}')"
SIZE_BYTES="$(stat -f%z "$OUT_IMG" 2>/dev/null || stat -c%s "$OUT_IMG")"

cat > "$PROVENANCE" <<EOF
{
  "artifact": "vendor-minimal.erofs",
  "block_size_bytes": 16384,
  "compression": "lz4hc,9",
  "target_fcm_level": 202504,
  "core_aidl_hals": 7,
  "size_bytes": $SIZE_BYTES,
  "sha256": "$SHA256"
}
EOF

echo "构建完成: $OUT_IMG ($SIZE_BYTES bytes, sha256=$SHA256)"
