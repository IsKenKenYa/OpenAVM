//! 跨宿主与 Guest 的核心传输协议：Vsock 多路复用帧、64 字节隔离无锁 SPSC 环形缓冲、
//! PI 分数阶音频重采样控制器与越界安全的虚拟输入编码。

pub mod input;
pub mod ring_spsc;
pub mod vsock_frame;

pub use input::{InputEvent, InputEventEncoder, InputProtocolError, MAX_TOUCH_SLOTS};
pub use ring_spsc::{PiResamplerController, RingError, SpscConsumer, SpscProducer, SpscRing};
pub use vsock_frame::{
    ChannelId, FrameCodecError, FrameFlags, VsockFrame, VsockFrameHeader, MAX_FRAME_PAYLOAD_BYTES,
    VSOCK_FRAME_MAGIC,
};
