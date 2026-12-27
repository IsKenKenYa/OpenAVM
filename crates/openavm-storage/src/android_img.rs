use crate::erofs::{
    EROFS_SUPER_MAGIC_V1, EROFS_SUPER_OFFSET, ErofsError, ErofsSuperblockInfo,
    parse_erofs_superblock,
};
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use thiserror::Error;

pub const ANDROID_SPARSE_MAGIC: u32 = 0xED26_FF3A;
const CHUNK_TYPE_RAW: u16 = 0xCAC1;
const CHUNK_TYPE_FILL: u16 = 0xCAC2;
const CHUNK_TYPE_DONT_CARE: u16 = 0xCAC3;
const CHUNK_TYPE_CRC32: u16 = 0xCAC4;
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
    #[error("EROFS 超级块校验失败: {0}")]
    Erofs(#[from] ErofsError),
    #[error("Android Sparse 镜像头损坏或字段溢出: {0}")]
    CorruptSparseHeader(&'static str),
    #[error("Android Sparse CRC32 校验失败: 期望 0x{expected:08x}，实际 0x{actual:08x}")]
    SparseCrcMismatch { expected: u32, actual: u32 },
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

/// 生成 IEEE 802.3 CRC32 查找表（多项式反向写法 0xEDB8_8320），与 AOSP libsparse 一致。
const fn build_crc32_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u32;
        let mut bit = 0;
        while bit < 8 {
            c = if c & 1 != 0 { 0xEDB8_8320 ^ (c >> 1) } else { c >> 1 };
            bit += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
}

static CRC32_TABLE: [u32; 256] = build_crc32_table();

/// 标准 CRC32 累加，等价于 zlib `crc32()` 与 AOSP `sparse_crc32()`（初值 0，标准输出异或）。
fn sparse_crc32(crc: u32, data: &[u8]) -> u32 {
    let mut c = !crc;
    for &byte in data {
        let idx = ((c ^ u32::from(byte)) & 0xFF) as usize;
        c = CRC32_TABLE[idx] ^ (c >> 8);
    }
    !c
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
        // 严格向上传播 EROFS CRC32C 与超级块错误，禁止静默吞错放行损坏镜像
        let erofs = parse_erofs_superblock(prefix)?;
        return Ok(DetectedImageReport {
            format: AndroidImageFormat::Erofs,
            file_size_bytes,
            erofs: Some(erofs),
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

/// 流式展开 Android Sparse 镜像为原生块设备镜像（支持 RAW / FILL / DONT_CARE 空洞跳过 / CRC32 校验块），
/// 使导入的稀疏 AOSP GSI 可直接作为 AVF virtio-blk 磁盘挂载。
///
/// CRC 校验语义与 AOSP libsparse 一致：按输出顺序对 RAW 数据、FILL 重复字与 DONT_CARE 的零填充累计
/// 标准 IEEE CRC32（初值 0）；遇到 CRC32 chunk 时要求其 4 字节值等于当前累计值，且不推进输出块；
/// 头部 `image_checksum` 非零时还须等于全部输出的最终累计值。任何不匹配都返回 SparseCrcMismatch。
pub fn expand_sparse_file(src_path: &Path, dst_path: &Path) -> Result<u64, ImageInspectError> {
    let mut src = File::open(src_path)?;
    let mut hdr_buf = [0u8; 28];
    src.read_exact(&mut hdr_buf)?;
    if read_u32_le(&hdr_buf, 0) != Some(ANDROID_SPARSE_MAGIC) {
        return Err(ImageInspectError::CorruptSparseHeader("非 Android Sparse 魔数"));
    }
    let info = parse_sparse_header(&hdr_buf)?;
    let image_checksum = read_u32_le(&hdr_buf, 24)
        .ok_or(ImageInspectError::CorruptSparseHeader("image_checksum"))?;
    let file_hdr_sz = read_u16_le(&hdr_buf, 8)
        .ok_or(ImageInspectError::CorruptSparseHeader("file_hdr_sz"))? as usize;
    let chunk_hdr_sz = read_u16_le(&hdr_buf, 10)
        .ok_or(ImageInspectError::CorruptSparseHeader("chunk_hdr_sz"))? as usize;

    if file_hdr_sz > 28 {
        src.seek(SeekFrom::Current((file_hdr_sz - 28) as i64))?;
    }

    let mut dst = File::create(dst_path)?;
    let mut written_blocks = 0u64;
    let mut crc = 0u32;
    let mut copy_buf = vec![0u8; 64 * 1024];

    for _ in 0..info.total_chunks {
        let mut chdr = [0u8; 12];
        src.read_exact(&mut chdr)?;
        if chunk_hdr_sz > 12 {
            src.seek(SeekFrom::Current((chunk_hdr_sz - 12) as i64))?;
        }
        let chunk_type = read_u16_le(&chdr, 0)
            .ok_or(ImageInspectError::CorruptSparseHeader("chunk_type"))?;
        let chunk_blocks = u64::from(
            read_u32_le(&chdr, 4).ok_or(ImageInspectError::CorruptSparseHeader("chunk_sz"))?,
        );
        let total_sz = u64::from(
            read_u32_le(&chdr, 8).ok_or(ImageInspectError::CorruptSparseHeader("total_sz"))?,
        );
        let data_bytes = total_sz
            .checked_sub(chunk_hdr_sz as u64)
            .ok_or(ImageInspectError::CorruptSparseHeader("chunk total_sz 小于头长"))?;
        let out_bytes = chunk_blocks
            .checked_mul(u64::from(info.block_size))
            .ok_or(ImageInspectError::CorruptSparseHeader("chunk 输出长度溢出"))?;

        match chunk_type {
            CHUNK_TYPE_RAW => {
                if data_bytes != out_bytes {
                    return Err(ImageInspectError::CorruptSparseHeader("RAW chunk 长度不匹配"));
                }
                let mut remaining = data_bytes;
                while remaining > 0 {
                    let take = (remaining as usize).min(copy_buf.len());
                    src.read_exact(&mut copy_buf[..take])?;
                    crc = sparse_crc32(crc, &copy_buf[..take]);
                    dst.write_all(&copy_buf[..take])?;
                    remaining -= take as u64;
                }
                written_blocks = written_blocks
                    .checked_add(chunk_blocks)
                    .ok_or(ImageInspectError::CorruptSparseHeader("总块数溢出"))?;
            }
            CHUNK_TYPE_FILL => {
                if data_bytes != 4 {
                    return Err(ImageInspectError::CorruptSparseHeader("FILL chunk 必须含 4 字节填充值"));
                }
                let mut fill_word = [0u8; 4];
                src.read_exact(&mut fill_word)?;
                for slot in copy_buf.as_chunks_mut::<4>().0 {
                    *slot = fill_word;
                }
                let mut remaining = out_bytes;
                while remaining > 0 {
                    let take = (remaining as usize).min(copy_buf.len());
                    crc = sparse_crc32(crc, &copy_buf[..take]);
                    dst.write_all(&copy_buf[..take])?;
                    remaining -= take as u64;
                }
                written_blocks = written_blocks
                    .checked_add(chunk_blocks)
                    .ok_or(ImageInspectError::CorruptSparseHeader("总块数溢出"))?;
            }
            CHUNK_TYPE_DONT_CARE => {
                if data_bytes != 0 {
                    return Err(ImageInspectError::CorruptSparseHeader("DONT_CARE chunk 不得携带数据"));
                }
                let skip = i64::try_from(out_bytes)
                    .map_err(|_| ImageInspectError::CorruptSparseHeader("DONT_CARE 偏移超限"))?;
                dst.seek(SeekFrom::Current(skip))?;
                copy_buf.fill(0);
                let mut remaining = out_bytes;
                while remaining > 0 {
                    let take = (remaining as usize).min(copy_buf.len());
                    crc = sparse_crc32(crc, &copy_buf[..take]);
                    remaining -= take as u64;
                }
                written_blocks = written_blocks
                    .checked_add(chunk_blocks)
                    .ok_or(ImageInspectError::CorruptSparseHeader("总块数溢出"))?;
            }
            CHUNK_TYPE_CRC32 => {
                if data_bytes != 4 {
                    return Err(ImageInspectError::CorruptSparseHeader("CRC32 chunk 必须为 4 字节"));
                }
                let mut crc_bytes = [0u8; 4];
                src.read_exact(&mut crc_bytes)?;
                let file_crc = u32::from_le_bytes(crc_bytes);
                if file_crc != crc {
                    return Err(ImageInspectError::SparseCrcMismatch { expected: file_crc, actual: crc });
                }
            }
            _ => {
                return Err(ImageInspectError::CorruptSparseHeader("未知 Sparse chunk 类型"));
            }
        }
    }

    if written_blocks != u64::from(info.total_blocks) {
        return Err(ImageInspectError::CorruptSparseHeader("展开总块数与头声明不符"));
    }
    if image_checksum != 0 && image_checksum != crc {
        return Err(ImageInspectError::SparseCrcMismatch { expected: image_checksum, actual: crc });
    }
    dst.set_len(info.expanded_size_bytes)?;
    dst.sync_all()?;
    Ok(info.expanded_size_bytes)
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
    fn propagates_erofs_checksum_error_instead_of_swallowing() {
        let mut img = vec![0u8; 4096];
        img[EROFS_SUPER_OFFSET..EROFS_SUPER_OFFSET + 4]
            .copy_from_slice(&EROFS_SUPER_MAGIC_V1.to_le_bytes());
        img[EROFS_SUPER_OFFSET + 4..EROFS_SUPER_OFFSET + 8]
            .copy_from_slice(&0xBAD0_C0DEu32.to_le_bytes());
        img[EROFS_SUPER_OFFSET + 8..EROFS_SUPER_OFFSET + 12].copy_from_slice(&1u32.to_le_bytes()); // SB_CHKSUM
        img[EROFS_SUPER_OFFSET + 12] = 12; // 4096 bytes
        assert!(matches!(
            inspect_image_bytes(&img, 4096),
            Err(ImageInspectError::Erofs(_))
        ));
    }

    #[test]
    fn expands_android_sparse_image_to_raw_ext4_correctly() {
        let mut raw_blk0 = vec![0u8; 4096];
        raw_blk0[EXT4_MAGIC_OFFSET..EXT4_MAGIC_OFFSET + 2]
            .copy_from_slice(&EXT4_SUPER_MAGIC.to_le_bytes());

        // 构造包含 1 个 RAW 块 + 1 个 FILL 块 + 1 个 DONT_CARE 块的 Sparse 镜像（展开 12 KiB）
        let mut sparse = Vec::new();
        sparse.extend_from_slice(&ANDROID_SPARSE_MAGIC.to_le_bytes());
        sparse.extend_from_slice(&1u16.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&28u16.to_le_bytes());
        sparse.extend_from_slice(&12u16.to_le_bytes());
        sparse.extend_from_slice(&4096u32.to_le_bytes());
        sparse.extend_from_slice(&3u32.to_le_bytes()); // total_blocks
        sparse.extend_from_slice(&3u32.to_le_bytes()); // total_chunks
        sparse.extend_from_slice(&0u32.to_le_bytes()); // checksum

        // Chunk 1: RAW (1 block)
        sparse.extend_from_slice(&CHUNK_TYPE_RAW.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&(12u32 + 4096u32).to_le_bytes());
        sparse.extend_from_slice(&raw_blk0);

        // Chunk 2: FILL (1 block of 0xAABBCCDD)
        sparse.extend_from_slice(&CHUNK_TYPE_FILL.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&(12u32 + 4u32).to_le_bytes());
        sparse.extend_from_slice(&0xAABB_CCDDu32.to_le_bytes());

        // Chunk 3: DONT_CARE (1 block)
        sparse.extend_from_slice(&CHUNK_TYPE_DONT_CARE.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&12u32.to_le_bytes());

        let base = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../.scratch/test_sparse_expand");
        std::fs::create_dir_all(&base).unwrap();
        let src = base.join("in.sparse");
        let dst = base.join("out.raw");
        std::fs::write(&src, &sparse).unwrap();

        let expanded = expand_sparse_file(&src, &dst).unwrap();
        assert_eq!(expanded, 3 * 4096);
        let rep = inspect_image_file(&dst).unwrap();
        assert_eq!(rep.format, AndroidImageFormat::Ext4);
        let raw_out = std::fs::read(&dst).unwrap();
        assert_eq!(&raw_out[4096..4100], &0xAABB_CCDDu32.to_le_bytes());
        assert_eq!(&raw_out[8192..8196], &[0, 0, 0, 0]);
        std::fs::remove_dir_all(&base).unwrap();
    }

    #[test]
    fn verifies_sparse_crc32_chunk_and_image_checksum() {
        let mut raw_blk0 = vec![0u8; 4096];
        raw_blk0[EXT4_MAGIC_OFFSET..EXT4_MAGIC_OFFSET + 2]
            .copy_from_slice(&EXT4_SUPER_MAGIC.to_le_bytes());
        let fill_word = 0xAABB_CCDDu32;
        let fill_block = fill_word.to_le_bytes().repeat(1024);
        let dont_care_block = vec![0u8; 4096];

        let mut expected_crc = sparse_crc32(0, &raw_blk0);
        expected_crc = sparse_crc32(expected_crc, &fill_block);
        expected_crc = sparse_crc32(expected_crc, &dont_care_block);

        let mut sparse = Vec::new();
        sparse.extend_from_slice(&ANDROID_SPARSE_MAGIC.to_le_bytes());
        sparse.extend_from_slice(&1u16.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&28u16.to_le_bytes());
        sparse.extend_from_slice(&12u16.to_le_bytes());
        sparse.extend_from_slice(&4096u32.to_le_bytes());
        sparse.extend_from_slice(&3u32.to_le_bytes()); // total_blocks
        sparse.extend_from_slice(&4u32.to_le_bytes()); // total_chunks
        sparse.extend_from_slice(&expected_crc.to_le_bytes()); // image_checksum

        // RAW、FILL、DONT_CARE 各一块，随后是覆盖前三块的 CRC32 chunk。
        sparse.extend_from_slice(&CHUNK_TYPE_RAW.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&(12u32 + 4096u32).to_le_bytes());
        sparse.extend_from_slice(&raw_blk0);

        sparse.extend_from_slice(&CHUNK_TYPE_FILL.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&(12u32 + 4u32).to_le_bytes());
        sparse.extend_from_slice(&fill_word.to_le_bytes());

        sparse.extend_from_slice(&CHUNK_TYPE_DONT_CARE.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&1u32.to_le_bytes());
        sparse.extend_from_slice(&12u32.to_le_bytes());

        let crc_chunk_offset = sparse.len();
        sparse.extend_from_slice(&CHUNK_TYPE_CRC32.to_le_bytes());
        sparse.extend_from_slice(&0u16.to_le_bytes());
        sparse.extend_from_slice(&0u32.to_le_bytes());
        sparse.extend_from_slice(&(12u32 + 4u32).to_le_bytes());
        sparse.extend_from_slice(&expected_crc.to_le_bytes());

        let base = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../.scratch/test_sparse_crc32");
        std::fs::create_dir_all(&base).unwrap();
        let src = base.join("in.sparse");
        let dst = base.join("out.raw");
        std::fs::write(&src, &sparse).unwrap();

        // 合法 CRC：展开成功且 CRC32 chunk 与 image_checksum 两个校验点都通过。
        assert_eq!(expand_sparse_file(&src, &dst).unwrap(), 3 * 4096);
        let raw_out = std::fs::read(&dst).unwrap();
        assert_eq!(&raw_out[4096..4100], &fill_word.to_le_bytes());

        // 篡改 CRC32 chunk 的值应被拒绝。
        let mut bad_crc_chunk = sparse.clone();
        let bad_crc = expected_crc ^ 0x1;
        bad_crc_chunk[crc_chunk_offset + 12..crc_chunk_offset + 16]
            .copy_from_slice(&bad_crc.to_le_bytes());
        std::fs::write(&src, &bad_crc_chunk).unwrap();
        let err = expand_sparse_file(&src, &dst).unwrap_err();
        assert!(matches!(
            err,
            ImageInspectError::SparseCrcMismatch { expected, actual }
                if expected == bad_crc && actual == expected_crc
        ));

        // 恢复 CRC32 chunk，但篡改头部 image_checksum，也应被拒绝。
        let mut bad_header_crc = sparse.clone();
        let bad_header = expected_crc ^ 0x8000_0000;
        bad_header_crc[24..28].copy_from_slice(&bad_header.to_le_bytes());
        std::fs::write(&src, &bad_header_crc).unwrap();
        let err = expand_sparse_file(&src, &dst).unwrap_err();
        assert!(matches!(
            err,
            ImageInspectError::SparseCrcMismatch { expected, actual }
                if expected == bad_header && actual == expected_crc
        ));

        std::fs::remove_dir_all(&base).unwrap();
    }

    #[test]
    fn detects_ext4_magic() {
        let mut buf = vec![0u8; 2048];
        buf[EXT4_MAGIC_OFFSET..EXT4_MAGIC_OFFSET + 2].copy_from_slice(&EXT4_SUPER_MAGIC.to_le_bytes());
        let rep = inspect_image_bytes(&buf, 2048).unwrap();
        assert_eq!(rep.format, AndroidImageFormat::Ext4);
    }
}
