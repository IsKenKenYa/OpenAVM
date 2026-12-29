#!/usr/bin/env bash
set -euo pipefail

# 可复现构建最小 7-HAL 虚拟 Vendor EROFS 镜像：
# - 固定时间戳 + 确定性 UUID + 统一 root 属主（--all-root），确保同源码多次构建产出完全一致 SHA-256；
# - 强制校验运行时二进制目录（--hal-dir），拒绝构建缺少 7 项 HAL 或 openavm-guest-agent 的空壳镜像。

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VENDOR_SRC="$(cd "$SCRIPT_DIR/.." && pwd)"
HAL_DIR=""
GUEST_AGENT=""
FILE_CONTEXTS=""
OUT_DIR="$VENDOR_SRC/out"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --hal-dir)
      HAL_DIR="${2:?--hal-dir 需要指定 HAL 目录}"
      shift 2
      ;;
    --guest-agent)
      GUEST_AGENT="${2:?--guest-agent 需要指定代理二进制文件}"
      shift 2
      ;;
    --file-contexts)
      FILE_CONTEXTS="${2:?--file-contexts 需要指定 SELinux 文件上下文}"
      shift 2
      ;;
    --out-dir)
      OUT_DIR="${2:?--out-dir 需要指定输出目录}"
      shift 2
      ;;
    *)
      echo "用法: $0 --hal-dir <HAL目录> [--guest-agent <代理文件>] [--file-contexts <上下文文件>] [--out-dir <输出目录>]" >&2
      exit 2
      ;;
  esac
done

if [ -z "$HAL_DIR" ] || [ ! -d "$HAL_DIR" ]; then
  echo "必须通过 --hal-dir 提供已编译的 7 项 AIDL HAL 产物目录" >&2
  exit 1
fi

GUEST_AGENT="${GUEST_AGENT:-$HAL_DIR/bin/openavm-guest-agent}"
if [ ! -f "$GUEST_AGENT" ] || [ ! -s "$GUEST_AGENT" ]; then
  echo "Guest 代理缺失或为空: $GUEST_AGENT，请用 bash scripts/build-guest-agent.sh 构建并通过 --guest-agent 指定" >&2
  exit 1
fi

# 校验 7 项核心 HAL 必需运行时产物均已就绪
REQUIRED_FILES=(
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
  echo "中止构建：请先使用 AOSP Soong 构建上述 7 项核心 HAL" >&2
  exit 1
fi

MKFS_OPTIONS=(--all-root)
if [ -n "$FILE_CONTEXTS" ]; then
  if [ ! -f "$FILE_CONTEXTS" ] || [ ! -s "$FILE_CONTEXTS" ]; then
    echo "SELinux 文件上下文缺失或为空: $FILE_CONTEXTS" >&2
    exit 1
  fi
  MKFS_OPTIONS+=(--mount-point=/vendor "--file-contexts=$FILE_CONTEXTS")
fi
if ! command -v mkfs.erofs >/dev/null 2>&1; then
  echo "缺少 mkfs.erofs（来自 erofs-utils），请先安装后再构建镜像" >&2
  exit 1
fi
if command -v sha256sum >/dev/null 2>&1; then
  HASH_CMD=(sha256sum)
elif command -v shasum >/dev/null 2>&1; then
  HASH_CMD=(shasum -a 256)
else
  echo "未找到 sha256sum 或 shasum，无法生成镜像校验信息" >&2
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
  "$STAGE_DIR/etc/selinux" \
  "$STAGE_DIR/etc/init" \
  "$STAGE_DIR/bin/hw" \
  "$STAGE_DIR/lib64/hw" \
  "$STAGE_DIR/etc/permissions"

cp "$VENDOR_SRC/vintf/manifest.xml" "$STAGE_DIR/etc/vintf/manifest.xml"
cp "$VENDOR_SRC/etc/fstab.virt" "$STAGE_DIR/etc/fstab.virt"
cp -R "$HAL_DIR/." "$STAGE_DIR/"
# 外部 Vendor 策略若声明了不同映射版本，需要重新构建，不能覆盖其目标版本。
LEVEL_FILE=etc/selinux/plat_sepolicy_vers.txt
if [ -e "$STAGE_DIR/$LEVEL_FILE" ] && ! cmp -s "$STAGE_DIR/$LEVEL_FILE" "$VENDOR_SRC/$LEVEL_FILE"; then
  echo "HAL 目录的 SELinux 策略目标版本与虚拟 Vendor 不符" >&2
  exit 1
fi
install -m 0644 "$VENDOR_SRC/$LEVEL_FILE" "$STAGE_DIR/$LEVEL_FILE"
# 固定代理和 init 配置，以免 HAL 目录中的旧文件覆盖指定版本。
install -m 0644 "$VENDOR_SRC/etc/init/init.virt.rc" "$STAGE_DIR/etc/init/init.virt.rc"
install -m 0755 "$GUEST_AGENT" "$STAGE_DIR/bin/openavm-guest-agent"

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
  "${MKFS_OPTIONS[@]}" \
  --compress-hints="$HINTS_FILE" \
  -L "openavm_vend" \
  "$OUT_IMG" \
  "$STAGE_DIR"

SHA256="$("${HASH_CMD[@]}" < "$OUT_IMG" | awk '{print $1}')"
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
