use crate::erofs::{EROFS_SUPER_MAGIC_V1, EROFS_SUPER_OFFSET, ErofsSuperblockInfo, parse_erofs_superblock};
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::Read;
use std::path::Path;
use thiserror::Error;

pub const ANDROID_SPARSE_MAGIC: u32 = 0xED26_FF3A;
pub const EXT4_SUPER_OFFSET: usize = 1024;
pub const EXT4_MAGIC_OFFSET: usize = EXT4_SUPER_OFFSET + 56;
pub const EXT4_SUPER_MAGIC: u16 = 0xEF53;

/// Android Dynamic Partition (`super.img`) LP 几何头与元数据头魔数
pub const LP_METADATA_GEOMETRY_OFFSET: usize = 4096;
pub const LP_METADATA_GEOMETRY_MAGIC: u32 = 0x616C_4467;
pub const LP_METADATA_HEADER_MAGIC: u32 = 0x414C_5030;
pub const LP_SECTOR_SIZE: u64 = 512;

#[derive(Debug, Error)]
pub enum ImageInspectError {
    #[error("打开或读取镜像文件失败: {0}")]
    Io(#[from] std::io::Error),
    #[error("Android Sparse 镜像头损坏或字段溢出: {0}")]
    CorruptSparseHeader(&'static str),
    #[error("Dynamic Partition super.img 元数据损坏: {0}")]
    CorruptSuperMetadata(&'static str),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AndroidImageFormat {
    Erofs,
    AndroidSparse,
    DynamicSuper,
    Ext4,
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SparseHeaderInfo {
    pub major_version: u16,
    pub minor_version: u16,
    pub block_size: u32,
    pub total_blocks: u32,
    pub total_chunks: u32,
    pub expanded_size_bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LpPartitionSummary {
    pub name: String,
    pub first_extent_index: u32,
    pub num_extents: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DetectedImageReport {
    pub format: AndroidImageFormat,
    pub file_size_bytes: u64,
    pub erofs: Option<ErofsSuperblockInfo>,
    pub sparse: Option<SparseHeaderInfo>,
    pub super_partitions: Vec<LpPartitionSummary>,
}

fn read_u16_le(buf: &[u8], off: usize) -> Option<u16> {
    let b = buf.get(off..off + 2)?;
    Some(u16::from_le_bytes([b[0], b[1]]))
}

fn read_u32_le(buf: &[u8], off: usize) -> Option<u32> {
    let b = buf.get(off..off + 4)?;
    Some(u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
}

fn parse_sparse_header(buf: &[u8]) -> Result<SparseHeaderInfo, ImageInspectError> {
    if buf.len() < 28 {
        return Err(ImageInspectError::CorruptSparseHeader("头部不足 28 字节"));
    }
    let major_version = read_u16_le(buf, 4).ok_or(ImageInspectError::CorruptSparseHeader("major"))?;
    let minor_version = read_u16_le(buf, 6).ok_or(ImageInspectError::CorruptSparseHeader("minor"))?;
    let file_hdr_sz = read_u16_le(buf, 8).ok_or(ImageInspectError::CorruptSparseHeader("file_hdr_sz"))?;
    let chunk_hdr_sz = read_u16_le(buf, 10).ok_or(ImageInspectError::CorruptSparseHeader("chunk_hdr_sz"))?;
    let block_size = read_u32_le(buf, 12).ok_or(ImageInspectError::CorruptSparseHeader("block_size"))?;
    let total_blocks = read_u32_le(buf, 16).ok_or(ImageInspectError::CorruptSparseHeader("total_blocks"))?;
    let total_chunks = read_u32_le(buf, 20).ok_or(ImageInspectError::CorruptSparseHeader("total_chunks"))?;

    if major_version != 1 || file_hdr_sz < 28 || chunk_hdr_sz < 12 || block_size == 0 || !block_size.is_multiple_of(4) {
        return Err(ImageInspectError::CorruptSparseHeader("版本或块参数非法"));
    }
    let expanded_size_bytes = u64::from(block_size)
        .checked_mul(u64::from(total_blocks))
        .ok_or(ImageInspectError::CorruptSparseHeader("展开体积溢出"))?;

    Ok(SparseHeaderInfo {
        major_version,
        minor_version,
        block_size,
        total_blocks,
        total_chunks,
        expanded_size_bytes,
    })
}

fn parse_lp_super_partitions(buf: &[u8]) -> Result<Vec<LpPartitionSummary>, ImageInspectError> {
    // 校验 4096 处 LP Geometry（主表位于 4096，备份位于 8192，元数据头通常紧随 12288）
    let geom_magic = read_u32_le(buf, LP_METADATA_GEOMETRY_OFFSET)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 LP Geometry"))?;
    if geom_magic != LP_METADATA_GEOMETRY_MAGIC {
        return Err(ImageInspectError::CorruptSuperMetadata("LP Geometry 魔数不匹配"));
    }
    let metadata_max_size = read_u32_le(buf, LP_METADATA_GEOMETRY_OFFSET + 40)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 metadata_max_size"))?;
    if metadata_max_size == 0 {
        return Err(ImageInspectError::CorruptSuperMetadata("metadata_max_size 为零"));
    }

    // 主 LpMetadataHeader 固定位于偏移 4096 + 4096 * 2 = 12288
    let header_off = LP_METADATA_GEOMETRY_OFFSET + 8192;
    let hdr_magic = read_u32_le(buf, header_off)
        .ok_or(ImageInspectError::CorruptSuperMetadata("镜像未覆盖主 LP 元数据头"))?;
    if hdr_magic != LP_METADATA_HEADER_MAGIC {
        return Err(ImageInspectError::CorruptSuperMetadata("LP 元数据头魔数不匹配"));
    }
    let header_size = read_u32_le(buf, header_off + 8)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 header_size"))? as usize;
    let part_table_off = read_u32_le(buf, header_off + 80)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 partitions.offset"))? as usize;
    let part_num = read_u32_le(buf, header_off + 84)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 partitions.num_entries"))? as usize;
    let part_entry_sz = read_u32_le(buf, header_off + 88)
        .ok_or(ImageInspectError::CorruptSuperMetadata("缺少 partitions.entry_size"))? as usize;

    if part_entry_sz < 52 || part_num > 256 {
        return Err(ImageInspectError::CorruptSuperMetadata("分区表项大小或数量非法"));
    }
    let table_start = header_off
        .checked_add(header_size)
        .and_then(|v| v.checked_add(part_table_off))
        .ok_or(ImageInspectError::CorruptSuperMetadata("分区表偏移溢出"))?;

    let mut out = Vec::with_capacity(part_num);
    for idx in 0..part_num {
        let entry_off = table_start
            .checked_add(idx * part_entry_sz)
            .ok_or(ImageInspectError::CorruptSuperMetadata("表项偏移溢出"))?;
        let entry = buf
            .get(entry_off..entry_off + part_entry_sz)
            .ok_or(ImageInspectError::CorruptSuperMetadata("分区表项超出读取窗口"))?;
        let name_raw = &entry[0..36];
        let name_end = name_raw.iter().position(|&b| b == 0).unwrap_or(name_raw.len());
        let name = String::from_utf8_lossy(&name_raw[..name_end]).to_string();
        let first_extent_index = read_u32_le(entry, 40).unwrap_or(0);
        let num_extents = read_u32_le(entry, 44).unwrap_or(0);
        out.push(LpPartitionSummary {
            name,
            first_extent_index,
            num_extents,
        });
    }
    Ok(out)
}

/// 自动识别磁盘/分区镜像前缀（EROFS、Android Sparse、Dynamic `super.img`、Ext4）。
pub fn inspect_image_bytes(
    prefix: &[u8],
    file_size_bytes: u64,
) -> Result<DetectedImageReport, ImageInspectError> {
    if read_u32_le(prefix, 0) == Some(ANDROID_SPARSE_MAGIC) {
        let sparse = parse_sparse_header(prefix)?;
        return Ok(DetectedImageReport {
            format: AndroidImageFormat::AndroidSparse,
            file_size_bytes,
            erofs: None,
            sparse: Some(sparse),
            super_partitions: Vec::new(),
        });
    }
    if read_u32_le(prefix, EROFS_SUPER_OFFSET) == Some(EROFS_SUPER_MAGIC_V1) {
        let erofs = parse_erofs_superblock(prefix).ok();
        return Ok(DetectedImageReport {
            format: AndroidImageFormat::Erofs,
            file_size_bytes,
            erofs,
            sparse: None,
            super_partitions: Vec::new(),
        });
    }
    if read_u32_le(prefix, LP_METADATA_GEOMETRY_OFFSET) == Some(LP_METADATA_GEOMETRY_MAGIC) {
        let parts = parse_lp_super_partitions(prefix)?;
        return Ok(DetectedImageReport {
            format: AndroidImageFormat::DynamicSuper,
            file_size_bytes,
            erofs: None,
            sparse: None,
            super_partitions: parts,
        });
    }
    if read_u16_le(prefix, EXT4_MAGIC_OFFSET) == Some(EXT4_SUPER_MAGIC) {
        return Ok(DetectedImageReport {
            format: AndroidImageFormat::Ext4,
            file_size_bytes,
            erofs: None,
            sparse: None,
            super_partitions: Vec::new(),
        });
    }

    Ok(DetectedImageReport {
        format: AndroidImageFormat::Unknown,
        file_size_bytes,
        erofs: None,
        sparse: None,
        super_partitions: Vec::new(),
    })
}

/// 仅读取镜像前 128 KiB 头部进行安全快速检验（避免大镜像全量读入内存导致 OOM）。
pub fn inspect_image_file(path: &Path) -> Result<DetectedImageReport, ImageInspectError> {
    let mut file = File::open(path)?;
    let file_size_bytes = file.metadata()?.len();
    let read_len = file_size_bytes.min(128 * 1024) as usize;
    let mut prefix = vec![0u8; read_len];
    file.read_exact(&mut prefix)?;
    inspect_image_bytes(&prefix, file_size_bytes)
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn detects_android_sparse_header_safely() {
        let mut buf = vec![0u8; 64];
        buf[0..4].copy_from_slice(&ANDROID_SPARSE_MAGIC.to_le_bytes());
        buf[4..6].copy_from_slice(&1u16.to_le_bytes());
        buf[6..8].copy_from_slice(&0u16.to_le_bytes());
        buf[8..10].copy_from_slice(&28u16.to_le_bytes());
        buf[10..12].copy_from_slice(&12u16.to_le_bytes());
        buf[12..16].copy_from_slice(&4096u32.to_le_bytes());
        buf[16..20].copy_from_slice(&1024u32.to_le_bytes());
        buf[20..24].copy_from_slice(&16u32.to_le_bytes());

        let rep = inspect_image_bytes(&buf, 64).unwrap();
        assert_eq!(rep.format, AndroidImageFormat::AndroidSparse);
        let sp = rep.sparse.unwrap();
        assert_eq!(sp.block_size, 4096);
        assert_eq!(sp.expanded_size_bytes, 4 * 1024 * 1024);
    }

    #[test]
    fn parses_dynamic_super_lp_partitions() {
        let mut buf = vec![0u8; 32768];
        buf[LP_METADATA_GEOMETRY_OFFSET..LP_METADATA_GEOMETRY_OFFSET + 4]
            .copy_from_slice(&LP_METADATA_GEOMETRY_MAGIC.to_le_bytes());
        buf[LP_METADATA_GEOMETRY_OFFSET + 40..LP_METADATA_GEOMETRY_OFFSET + 44]
            .copy_from_slice(&65536u32.to_le_bytes());

        let hdr = LP_METADATA_GEOMETRY_OFFSET + 8192;
        let hdr_size = 128u32;
        buf[hdr..hdr + 4].copy_from_slice(&LP_METADATA_HEADER_MAGIC.to_le_bytes());
        buf[hdr + 8..hdr + 12].copy_from_slice(&hdr_size.to_le_bytes());
        buf[hdr + 80..hdr + 84].copy_from_slice(&0u32.to_le_bytes()); // partitions.offset
        buf[hdr + 84..hdr + 88].copy_from_slice(&2u32.to_le_bytes()); // 2 partitions
        buf[hdr + 88..hdr + 92].copy_from_slice(&52u32.to_le_bytes()); // entry_size

        let p0 = hdr + hdr_size as usize;
        buf[p0..p0 + 8].copy_from_slice(b"system_a");
        buf[p0 + 40..p0 + 44].copy_from_slice(&0u32.to_le_bytes());
        buf[p0 + 44..p0 + 48].copy_from_slice(&1u32.to_le_bytes());

        let p1 = p0 + 52;
        buf[p1..p1 + 8].copy_from_slice(b"vendor_a");
        buf[p1 + 40..p1 + 44].copy_from_slice(&1u32.to_le_bytes());
        buf[p1 + 44..p1 + 48].copy_from_slice(&1u32.to_le_bytes());

        let rep = inspect_image_bytes(&buf, buf.len() as u64).unwrap();
        assert_eq!(rep.format, AndroidImageFormat::DynamicSuper);
        assert_eq!(rep.super_partitions.len(), 2);
        assert_eq!(rep.super_partitions[0].name, "system_a");
        assert_eq!(rep.super_partitions[1].name, "vendor_a");
    }

    #[test]
    fn detects_ext4_magic() {
        let mut buf = vec![0u8; 2048];
        buf[EXT4_MAGIC_OFFSET..EXT4_MAGIC_OFFSET + 2].copy_from_slice(&EXT4_SUPER_MAGIC.to_le_bytes());
        let rep = inspect_image_bytes(&buf, 2048).unwrap();
        assert_eq!(rep.format, AndroidImageFormat::Ext4);
    }
}
