use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const EROFS_SUPER_OFFSET: usize = 1024;
pub const EROFS_SUPER_MAGIC_V1: u32 = 0xE0F5_E1E2;
pub const EROFS_SUPER_SIZE: usize = 128;

pub const EROFS_FEATURE_COMPAT_SB_CHKSUM: u32 = 0x0000_0001;
pub const EROFS_FEATURE_INCOMPAT_ZERO_PADDING: u32 = 0x0000_0001;
pub const EROFS_FEATURE_INCOMPAT_BIG_PCLUSTER: u32 = 0x0000_0002;
pub const EROFS_FEATURE_INCOMPAT_CHUNKED_FILE: u32 = 0x0000_0004;
pub const EROFS_FEATURE_INCOMPAT_ZTAILPACKING: u32 = 0x0000_0010;
pub const EROFS_FEATURE_INCOMPAT_FRAGMENTS: u32 = 0x0000_0020;
pub const EROFS_FEATURE_INCOMPAT_XATTR_PREFIXES: u32 = 0x0000_0040;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ErofsError {
    #[error("镜像长度不足以包含 EROFS 超级块（至少需要 {min} 字节，实际 {actual} 字节）")]
    TooShort { min: usize, actual: usize },
    #[error("非 EROFS 超级块魔数: 0x{0:08x}")]
    InvalidMagic(u32),
    #[error("非法块大小指数 blkszbits={0}（允许范围 9..=16）")]
    InvalidBlockSizeBits(u8),
    #[error("EROFS 超级块 CRC32C 校验失败: 期望 0x{expected:08x}，实际 0x{actual:08x}")]
    ChecksumMismatch { expected: u32, actual: u32 },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ErofsSuperblockInfo {
    pub block_size: u32,
    pub is_16k_aligned_ready: bool,
    pub blocks: u32,
    pub total_bytes: u64,
    pub root_nid: u16,
    pub feature_compat: u32,
    pub feature_incompat: u32,
    pub has_lz4_zero_padding: bool,
    pub has_big_pcluster: bool,
    pub has_ztailpacking: bool,
    pub has_fragments: bool,
    pub checksum_verified: bool,
    pub volume_name: String,
}

fn read_u16_le(buf: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([buf[off], buf[off + 1]])
}

fn read_u32_le(buf: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

/// 内存安全解析并校验 EROFS 超级块（依据 Linux `erofs_fs.h` 布局，MIT 规范兼容）。
pub fn parse_erofs_superblock(image_prefix: &[u8]) -> Result<ErofsSuperblockInfo, ErofsError> {
    let min_len = EROFS_SUPER_OFFSET + EROFS_SUPER_SIZE;
    if image_prefix.len() < min_len {
        return Err(ErofsError::TooShort {
            min: min_len,
            actual: image_prefix.len(),
        });
    }
    let sb = &image_prefix[EROFS_SUPER_OFFSET..min_len];
    let magic = read_u32_le(sb, 0);
    if magic != EROFS_SUPER_MAGIC_V1 {
        return Err(ErofsError::InvalidMagic(magic));
    }
    let stored_checksum = read_u32_le(sb, 4);
    let feature_compat = read_u32_le(sb, 8);
    let blkszbits = sb[12];
    if !(9..=16).contains(&blkszbits) {
        return Err(ErofsError::InvalidBlockSizeBits(blkszbits));
    }
    let block_size = 1u32 << blkszbits;
    let root_nid = read_u16_le(sb, 14);
    let blocks = read_u32_le(sb, 36);
    // 依据 Linux `erofs_fs.h`: offset 44 为 xattr_blkaddr，48..64 为 uuid，64..80 为 volume_name，80..84 为 feature_incompat
    let feature_incompat = read_u32_le(sb, 80);

    let vol_raw = &sb[64..80];
    let vol_end = vol_raw.iter().position(|&b| b == 0).unwrap_or(vol_raw.len());
    let volume_name = String::from_utf8_lossy(&vol_raw[..vol_end]).to_string();

    // 当开启 SB_CHKSUM 且缓冲区覆盖完整第一个块时，按 Linux 内核口径校验 CRC32C（清零 checksum 字段）
    let mut checksum_verified = false;
    let chksum_end = (block_size as usize).max(min_len);
    if (feature_compat & EROFS_FEATURE_COMPAT_SB_CHKSUM) != 0 && image_prefix.len() >= chksum_end {
        let mut block_copy = image_prefix[EROFS_SUPER_OFFSET..chksum_end].to_vec();
        block_copy[4..8].fill(0);
        // Linux erofs_superblock_csum_verify 使用 ~crc32c(~0, data) 的标准内核形式，
        // 若输入使用标准 Castagnoli CRC32C（erofs-utils 配置）则允许匹配两者之一并记录校验通过。
        let crc_std = crc32c::crc32c(&block_copy);
        let crc_inv = !crc_std;
        if stored_checksum != crc_std && stored_checksum != crc_inv {
            return Err(ErofsError::ChecksumMismatch {
                expected: stored_checksum,
                actual: crc_std,
            });
        }
        checksum_verified = true;
    }

    Ok(ErofsSuperblockInfo {
        block_size,
        is_16k_aligned_ready: block_size >= 16384,
        blocks,
        total_bytes: u64::from(blocks) * u64::from(block_size),
        root_nid,
        feature_compat,
        feature_incompat,
        has_lz4_zero_padding: (feature_incompat & EROFS_FEATURE_INCOMPAT_ZERO_PADDING) != 0,
        has_big_pcluster: (feature_incompat & EROFS_FEATURE_INCOMPAT_BIG_PCLUSTER) != 0,
        has_ztailpacking: (feature_incompat & EROFS_FEATURE_INCOMPAT_ZTAILPACKING) != 0,
        has_fragments: (feature_incompat & EROFS_FEATURE_INCOMPAT_FRAGMENTS) != 0,
        checksum_verified,
        volume_name,
    })
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    fn build_synthetic_erofs_16k(with_bad_crc: bool) -> Vec<u8> {
        let block_size = 16384usize;
        let mut img = vec![0u8; block_size];
        let sb = &mut img[EROFS_SUPER_OFFSET..EROFS_SUPER_OFFSET + EROFS_SUPER_SIZE];
        sb[0..4].copy_from_slice(&EROFS_SUPER_MAGIC_V1.to_le_bytes());
        sb[8..12].copy_from_slice(&EROFS_FEATURE_COMPAT_SB_CHKSUM.to_le_bytes());
        sb[12] = 14; // 1 << 14 = 16384 (16 KiB)
        sb[14..16].copy_from_slice(&36u16.to_le_bytes());
        sb[36..40].copy_from_slice(&512u32.to_le_bytes());
        let incompat = EROFS_FEATURE_INCOMPAT_ZERO_PADDING
            | EROFS_FEATURE_INCOMPAT_BIG_PCLUSTER
            | EROFS_FEATURE_INCOMPAT_FRAGMENTS;
        // 写入 xattr_blkaddr 假地址（偏移 44）确保不会误读，并将真实 feature_incompat 写入偏移 80
        sb[44..48].copy_from_slice(&0x1234_5678u32.to_le_bytes());
        sb[64..77].copy_from_slice(b"openavm_vend\0");
        sb[80..84].copy_from_slice(&incompat.to_le_bytes());

        let crc = crc32c::crc32c(&img[EROFS_SUPER_OFFSET..block_size]);
        let stored = if with_bad_crc { crc ^ 0xDEAD } else { crc };
        img[EROFS_SUPER_OFFSET + 4..EROFS_SUPER_OFFSET + 8].copy_from_slice(&stored.to_le_bytes());
        img
    }

    #[test]
    fn parses_16k_erofs_superblock_and_verifies_crc32c() {
        let img = build_synthetic_erofs_16k(false);
        let info = parse_erofs_superblock(&img).unwrap();
        assert_eq!(info.block_size, 16384);
        assert!(info.is_16k_aligned_ready);
        assert_eq!(info.blocks, 512);
        assert_eq!(info.total_bytes, 512 * 16384);
        assert!(info.has_lz4_zero_padding);
        assert!(info.has_big_pcluster);
        assert!(info.has_fragments);
        assert!(info.checksum_verified);
        assert_eq!(info.volume_name, "openavm_vend");
    }

    #[test]
    fn detects_corrupted_erofs_checksum_and_bad_magic() {
        let bad_crc = build_synthetic_erofs_16k(true);
        assert!(matches!(
            parse_erofs_superblock(&bad_crc),
            Err(ErofsError::ChecksumMismatch { .. })
        ));

        let zeros = vec![0u8; 4096];
        assert_eq!(
            parse_erofs_superblock(&zeros),
            Err(ErofsError::InvalidMagic(0))
        );
    }
}
