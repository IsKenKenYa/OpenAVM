use openavm_protocol::vsock_frame::VSOCK_HEADER_BYTES;
use openavm_protocol::{ChannelId, FrameFlags, VsockFrame};
use std::io::{self, Error, ErrorKind, Read, Write};

#[cfg(test)]
mod tests;

// 控制端口只接收心跳、LMK 和小型显示指令，不为其他通道的大帧分配空间。
const MAX_COMMAND_BYTES: usize = 4096;

// init 从 ro.boot.openavm.vsock_ctrl 传入，无须提升权限读取 /proc/cmdline。
pub fn control_port(mut args: impl Iterator<Item = String>) -> io::Result<u32> {
    let port = args
        .next()
        .filter(|value| value.bytes().all(|byte| byte.is_ascii_digit()))
        .and_then(|value| value.parse::<u32>().ok())
        .filter(|port| (1024..u32::MAX).contains(port))
        .ok_or_else(|| Error::new(ErrorKind::InvalidInput, "缺少或无效的 openavm.vsock_ctrl"))?;
    if args.next().is_some() {
        return Err(Error::new(ErrorKind::InvalidInput, "控制端口重复"));
    }
    Ok(port)
}

fn invalid_frame(err: impl Into<Box<dyn std::error::Error + Send + Sync>>) -> Error {
    Error::new(ErrorKind::InvalidData, err)
}

pub fn handshake(stream: &mut (impl Read + Write)) -> io::Result<()> {
    next_heartbeat(stream)?
        .ok_or_else(|| Error::new(ErrorKind::UnexpectedEof, "未收到首帧心跳"))?;
    Ok(())
}

// 仅帧边界上的 EOF 表示正常断开，帧内 EOF 是截断错误。
fn read_header(stream: &mut impl Read, bytes: &mut [u8]) -> io::Result<bool> {
    loop {
        match stream.read(&mut bytes[..1]) {
            Ok(0) => return Ok(false),
            Err(err) if err.kind() == ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
            Ok(_) => break,
        }
    }
    stream.read_exact(&mut bytes[1..VSOCK_HEADER_BYTES])?;
    Ok(true)
}

/// 一次性探测要求至少两次不同序号的往返，并且由宿主在帧边界关闭连接。
pub fn probe_heartbeats(stream: &mut (impl Read + Write)) -> io::Result<bool> {
    let Some(first) = next_heartbeat(stream)? else {
        return Ok(false);
    };
    let mut distinct = false;
    while let Some(seq) = next_heartbeat(stream)? {
        distinct |= seq != first;
    }
    Ok(distinct)
}

// 仅接收空心跳。完整回显后才返回序号，帧边界上的 EOF 返回 None。
fn next_heartbeat(stream: &mut (impl Read + Write)) -> io::Result<Option<u32>> {
    let mut bytes = [0u8; VSOCK_HEADER_BYTES];
    if !read_header(stream, &mut bytes)? {
        return Ok(None);
    }
    // 仅给解码和 CRC 校验通过的空心跳回包。首帧声明非零长度会直接被拒绝。
    echo_heartbeat(stream, &bytes).map(Some)
}

fn echo_heartbeat(stream: &mut impl Write, bytes: &[u8]) -> io::Result<u32> {
    let (frame, _) = VsockFrame::decode(bytes).map_err(invalid_frame)?;
    if frame.header.channel != ChannelId::Control
        || frame.header.flags != FrameFlags::HEARTBEAT
        || !frame.payload.is_empty()
    {
        return Err(invalid_frame("需要 Control 空心跳"));
    }
    stream.write_all(bytes)?;
    Ok(frame.header.seq)
}

pub fn serve(stream: &mut (impl Read + Write)) -> io::Result<()> {
    let mut bytes = [0u8; VSOCK_HEADER_BYTES + MAX_COMMAND_BYTES];
    while read_header(stream, &mut bytes)? {
        let header = VsockFrame::decode_header(&bytes).map_err(invalid_frame)?;
        if header.flags == FrameFlags::HEARTBEAT {
            echo_heartbeat(stream, &bytes[..VSOCK_HEADER_BYTES])?;
            continue;
        }
        if header.flags != FrameFlags::NONE
            || !matches!(header.channel, ChannelId::Control | ChannelId::Display)
            || header.payload_len as usize > MAX_COMMAND_BYTES
        {
            return Err(invalid_frame("不支持的控制帧"));
        }
        let end = VSOCK_HEADER_BYTES + header.payload_len as usize;
        stream.read_exact(&mut bytes[VSOCK_HEADER_BYTES..end])?;
        VsockFrame::decode(&bytes[..end]).map_err(invalid_frame)?;
        // 后续接入 Guest LMK / HWC3；当前不执行或确认副作用指令。
        eprintln!(
            "尚未实现的 Guest 指令: {:?} seq={}",
            header.channel, header.seq
        );
    }
    Ok(())
}
