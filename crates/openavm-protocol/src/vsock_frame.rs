use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Vsock 多路复用帧魔数（ASCII "OAVM" 小端表示）
pub const VSOCK_FRAME_MAGIC: u32 = 0x4D56_414F;
/// 固定帧头字节数：magic(4) + version(1) + channel(1) + flags(2) + seq(4) + len(4) + crc32c(4)
pub const VSOCK_HEADER_BYTES: usize = 20;
/// 协议版本
pub const VSOCK_PROTOCOL_VERSION: u8 = 1;
/// 单帧负载上限（4 MiB，防止恶意或损坏报文触发内存耗尽）
pub const MAX_FRAME_PAYLOAD_BYTES: usize = 4 * 1024 * 1024;

/// 宿主与 Guest 间复用的逻辑通道，全部通过 `VirtualMachine.connectVsock()` 出站连接复用。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum ChannelId {
    Control = 1,
    Display = 2,
    Audio = 3,
    Input = 4,
    Network = 5,
    Storage = 6,
    Sensors = 7,
    Camera = 8,
}

impl ChannelId {
    pub fn from_u8(raw: u8) -> Result<Self, FrameCodecError> {
        match raw {
            1 => Ok(Self::Control),
            2 => Ok(Self::Display),
            3 => Ok(Self::Audio),
            4 => Ok(Self::Input),
            5 => Ok(Self::Network),
            6 => Ok(Self::Storage),
            7 => Ok(Self::Sensors),
            8 => Ok(Self::Camera),
            other => Err(FrameCodecError::UnknownChannel(other)),
        }
    }
}

/// 帧标志位（支持 LZ4 压缩指示、共享内存引用与心跳探测）
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct FrameFlags(pub u16);

impl FrameFlags {
    pub const NONE: Self = Self(0);
    pub const COMPRESSED_LZ4: Self = Self(1 << 0);
    pub const SHM_DESCRIPTOR: Self = Self(1 << 1);
    pub const HEARTBEAT: Self = Self(1 << 2);

    pub const fn contains(self, other: Self) -> bool {
        (self.0 & other.0) == other.0
    }
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum FrameCodecError {
    #[error("输入缓冲区长度不足，至少需要 {expected} 字节，实际 {actual} 字节")]
    Truncated { expected: usize, actual: usize },
    #[error("无效帧魔数: 0x{0:08x}")]
    InvalidMagic(u32),
    #[error("不支持的协议版本: {0}")]
    UnsupportedVersion(u8),
    #[error("未知逻辑通道标识: {0}")]
    UnknownChannel(u8),
    #[error("帧负载超限: {size} 字节（上限 {MAX_FRAME_PAYLOAD_BYTES} 字节）")]
    PayloadTooLarge { size: usize },
    #[error("CRC32C 校验失败: 期望 0x{expected:08x}，实际 0x{actual:08x}")]
    ChecksumMismatch { expected: u32, actual: u32 },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VsockFrameHeader {
    pub channel: ChannelId,
    pub flags: FrameFlags,
    pub seq: u32,
    pub payload_len: u32,
    pub payload_crc32c: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VsockFrame {
    pub header: VsockFrameHeader,
    pub payload: Vec<u8>,
}

impl VsockFrame {
    pub fn new(
        channel: ChannelId,
        flags: FrameFlags,
        seq: u32,
        payload: Vec<u8>,
    ) -> Result<Self, FrameCodecError> {
        if payload.len() > MAX_FRAME_PAYLOAD_BYTES {
            return Err(FrameCodecError::PayloadTooLarge {
                size: payload.len(),
            });
        }
        let payload_crc32c = crc32c::crc32c(&payload);
        let payload_len = u32::try_from(payload.len()).map_err(|_| {
            FrameCodecError::PayloadTooLarge {
                size: payload.len(),
            }
        })?;
        Ok(Self {
            header: VsockFrameHeader {
                channel,
                flags,
                seq,
                payload_len,
                payload_crc32c,
            },
            payload,
        })
    }

    /// 编码阶段始终从当前 `self.payload` 实时推导长度与 CRC32C，防止负载被修改后线格式元数据失配。
    pub fn encode(&self) -> Result<Vec<u8>, FrameCodecError> {
        if self.payload.len() > MAX_FRAME_PAYLOAD_BYTES {
            return Err(FrameCodecError::PayloadTooLarge {
                size: self.payload.len(),
            });
        }
        let payload_len = u32::try_from(self.payload.len()).map_err(|_| {
            FrameCodecError::PayloadTooLarge {
                size: self.payload.len(),
            }
        })?;
        let payload_crc32c = crc32c::crc32c(&self.payload);

        let mut out = Vec::with_capacity(VSOCK_HEADER_BYTES + self.payload.len());
        out.extend_from_slice(&VSOCK_FRAME_MAGIC.to_le_bytes());
        out.push(VSOCK_PROTOCOL_VERSION);
        out.push(self.header.channel as u8);
        out.extend_from_slice(&self.header.flags.0.to_le_bytes());
        out.extend_from_slice(&self.header.seq.to_le_bytes());
        out.extend_from_slice(&payload_len.to_le_bytes());
        out.extend_from_slice(&payload_crc32c.to_le_bytes());
        out.extend_from_slice(&self.payload);
        Ok(out)
    }

    pub fn decode_header(buf: &[u8]) -> Result<VsockFrameHeader, FrameCodecError> {
        if buf.len() < VSOCK_HEADER_BYTES {
            return Err(FrameCodecError::Truncated {
                expected: VSOCK_HEADER_BYTES,
                actual: buf.len(),
            });
        }
        let magic = u32::from_le_bytes([buf[0], buf[1], buf[2], buf[3]]);
        if magic != VSOCK_FRAME_MAGIC {
            return Err(FrameCodecError::InvalidMagic(magic));
        }
        let version = buf[4];
        if version != VSOCK_PROTOCOL_VERSION {
            return Err(FrameCodecError::UnsupportedVersion(version));
        }
        let channel = ChannelId::from_u8(buf[5])?;
        let flags = FrameFlags(u16::from_le_bytes([buf[6], buf[7]]));
        let seq = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let payload_len = u32::from_le_bytes([buf[12], buf[13], buf[14], buf[15]]);
        if payload_len as usize > MAX_FRAME_PAYLOAD_BYTES {
            return Err(FrameCodecError::PayloadTooLarge {
                size: payload_len as usize,
            });
        }
        let payload_crc32c = u32::from_le_bytes([buf[16], buf[17], buf[18], buf[19]]);
        Ok(VsockFrameHeader {
            channel,
            flags,
            seq,
            payload_len,
            payload_crc32c,
        })
    }

    pub fn decode(buf: &[u8]) -> Result<(Self, usize), FrameCodecError> {
        let header = Self::decode_header(buf)?;
        let total = VSOCK_HEADER_BYTES + header.payload_len as usize;
        if buf.len() < total {
            return Err(FrameCodecError::Truncated {
                expected: total,
                actual: buf.len(),
            });
        }
        let payload_slice = &buf[VSOCK_HEADER_BYTES..total];
        let actual_crc = crc32c::crc32c(payload_slice);
        if actual_crc != header.payload_crc32c {
            return Err(FrameCodecError::ChecksumMismatch {
                expected: header.payload_crc32c,
                actual: actual_crc,
            });
        }
        Ok((
            Self {
                header,
                payload: payload_slice.to_vec(),
            },
            total,
        ))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_valid_frame_and_empty_heartbeat() {
        let frame = VsockFrame::new(
            ChannelId::Display,
            FrameFlags::COMPRESSED_LZ4,
            42,
            b"frame-data-bytes".to_vec(),
        )
        .unwrap();
        let encoded = frame.encode().unwrap();
        let (decoded, consumed) = VsockFrame::decode(&encoded).unwrap();
        assert_eq!(consumed, encoded.len());
        assert_eq!(decoded, frame);

        let hb = VsockFrame::new(ChannelId::Control, FrameFlags::HEARTBEAT, 7, Vec::new()).unwrap();
        let hb_bytes = hb.encode().unwrap();
        assert_eq!(hb_bytes.len(), VSOCK_HEADER_BYTES);
        let (hb_decoded, hb_consumed) = VsockFrame::decode(&hb_bytes).unwrap();
        assert_eq!(hb_consumed, VSOCK_HEADER_BYTES);
        assert!(hb_decoded.header.flags.contains(FrameFlags::HEARTBEAT));
        assert!(hb_decoded.payload.is_empty());
    }

    #[test]
    fn rejects_corrupted_payload_oversize_and_truncated_stream() {
        let frame = VsockFrame::new(ChannelId::Audio, FrameFlags::NONE, 1, vec![1, 2, 3, 4])
            .unwrap();
        let mut encoded = frame.encode().unwrap();
        // 翻转负载 1 比特，验证 CRC32C 捕获静默损坏
        encoded[VSOCK_HEADER_BYTES] ^= 0x01;
        assert!(matches!(
            VsockFrame::decode(&encoded),
            Err(FrameCodecError::ChecksumMismatch { .. })
        ));

        // 截断流捕获
        assert!(matches!(
            VsockFrame::decode(&encoded[..10]),
            Err(FrameCodecError::Truncated {
                expected: VSOCK_HEADER_BYTES,
                actual: 10
            })
        ));

        // 伪造超长负载字段，防止 DoS 分配
        let mut bad_len = frame.encode().unwrap();
        let huge = (MAX_FRAME_PAYLOAD_BYTES as u32) + 1;
        bad_len[12..16].copy_from_slice(&huge.to_le_bytes());
        assert!(matches!(
            VsockFrame::decode(&bad_len),
            Err(FrameCodecError::PayloadTooLarge { .. })
        ));
    }

    #[test]
    fn encode_recomputes_length_and_crc_after_payload_mutation() {
        let mut frame = VsockFrame::new(ChannelId::Control, FrameFlags::NONE, 9, vec![1, 2]).unwrap();
        frame.payload.extend_from_slice(&[3, 4, 5]);
        let bytes = frame.encode().unwrap();
        let (decoded, consumed) = VsockFrame::decode(&bytes).unwrap();
        assert_eq!(consumed, bytes.len());
        assert_eq!(decoded.payload, vec![1, 2, 3, 4, 5]);
        assert_eq!(decoded.header.payload_len, 5);
    }

    #[test]
    fn rejects_bad_magic_version_and_channel() {
        let mut bytes =
            VsockFrame::new(ChannelId::Input, FrameFlags::NONE, 0, vec![9]).unwrap().encode().unwrap();
        bytes[5] = 99;
        assert_eq!(
            VsockFrame::decode(&bytes),
            Err(FrameCodecError::UnknownChannel(99))
        );

        bytes[4] = 2;
        assert_eq!(
            VsockFrame::decode(&bytes),
            Err(FrameCodecError::UnsupportedVersion(2))
        );

        bytes[0] = 0xFF;
        assert!(matches!(
            VsockFrame::decode(&bytes),
            Err(FrameCodecError::InvalidMagic(_))
        ));
    }
}
