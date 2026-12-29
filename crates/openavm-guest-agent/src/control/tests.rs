#![allow(clippy::unwrap_used)]

use super::*;

// 在同一条字节流中拼接多帧，每次读写只传一小段。
struct Wire<'a> {
    input: &'a [u8],
    output: Vec<u8>,
}

fn wire_with(input: &[u8]) -> Wire<'_> {
    Wire {
        input,
        output: Vec::new(),
    }
}

impl Read for Wire<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.input.by_ref().take(3).read(buf)
    }
}

impl Write for Wire<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.output.write(&buf[..buf.len().min(2)])
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn frame(channel: ChannelId, flags: FrameFlags, seq: u32, payload: &[u8]) -> Vec<u8> {
    VsockFrame::new(channel, flags, seq, payload.to_vec())
        .unwrap()
        .encode()
        .unwrap()
}

#[test]
fn requires_one_valid_control_port() {
    let parse = |args: &str| control_port(args.split_ascii_whitespace().map(str::to_owned));
    assert_eq!(parse("5500").unwrap(), 5500);
    assert_eq!(parse("1024").unwrap(), 1024);
    assert_eq!(parse("4294967294").unwrap(), u32::MAX - 1);
    for args in [
        "",
        "55xx",
        "-1",
        "1023",
        "4294967295",
        "4294967296",
        "5500 5501",
    ] {
        assert_eq!(parse(args).unwrap_err().kind(), ErrorKind::InvalidInput);
    }
}

#[test]
fn probe_needs_distinct_echoes_and_a_clean_eof() {
    let first = openavm_jni::encode_vsock_frame_bytes(1, 4, 1, Vec::new()).unwrap();
    let last = openavm_jni::encode_vsock_frame_bytes(1, 4, 2, Vec::new()).unwrap();
    for bytes in [Vec::new(), first.clone(), first.repeat(2)] {
        let mut wire = wire_with(&bytes);
        assert!(!probe_heartbeats(&mut wire).unwrap());
        assert_eq!(wire.output, bytes);
    }
    let bytes = [first.clone(), last].concat();
    let mut wire = wire_with(&bytes);
    assert!(probe_heartbeats(&mut wire).unwrap());
    assert_eq!(wire.output, bytes);

    // 两次回显后仍需读取 EOF，第三帧截断不能被忽略。
    let mut truncated = bytes.clone();
    truncated.push(first[0]);
    let mut wire = wire_with(&truncated);
    assert_eq!(
        probe_heartbeats(&mut wire).unwrap_err().kind(),
        ErrorKind::UnexpectedEof
    );
    assert_eq!(wire.output, bytes);
}

#[test]
fn probe_rejects_commands_even_after_successful_echoes() {
    let first = frame(ChannelId::Control, FrameFlags::HEARTBEAT, 1, &[]);
    let second = frame(ChannelId::Control, FrameFlags::HEARTBEAT, 2, &[]);
    let valid = [first, second].concat();
    for extra in [
        openavm_jni::encode_lmk_trim_frame_bytes(3, 500).unwrap(),
        frame(ChannelId::Display, FrameFlags::NONE, 3, &[]),
        frame(ChannelId::Control, FrameFlags::HEARTBEAT, 3, &[1]),
    ] {
        let bytes = [valid.as_slice(), extra.as_slice()].concat();
        let mut wire = wire_with(&bytes);
        assert_eq!(
            probe_heartbeats(&mut wire).unwrap_err().kind(),
            ErrorKind::InvalidData
        );
        assert_eq!(wire.output, valid);
    }
}

#[test]
fn echoes_only_heartbeats_across_short_reads_and_writes() {
    // 用宿主 JNI 的实际编码路径，包含 Kotlin 传入的通道号和标志。
    let first = openavm_jni::encode_vsock_frame_bytes(1, 4, 1, Vec::new()).unwrap();
    let lmk = openavm_jni::encode_lmk_trim_frame_bytes(2, 500).unwrap();
    let resize = br#"{"op":"display_resize","width":1080,"height":2400}"#;
    let display = openavm_jni::encode_vsock_frame_bytes(2, 0, 3, resize.to_vec()).unwrap();
    let last = frame(ChannelId::Control, FrameFlags::HEARTBEAT, u32::MAX, &[]);
    let bytes = [first.clone(), lmk, display, last.clone()].concat();
    let mut wire = wire_with(&bytes);
    handshake(&mut wire).unwrap();
    assert_eq!(wire.output, first);
    serve(&mut wire).unwrap();
    assert_eq!(wire.output, [first, last].concat());
}

#[test]
fn refuses_invalid_first_frames_without_reply() {
    let mut bad_crc = frame(ChannelId::Control, FrameFlags::HEARTBEAT, 1, &[]);
    let mut short = wire_with(&bad_crc[..VSOCK_HEADER_BYTES - 1]);
    assert_eq!(
        handshake(&mut short).unwrap_err().kind(),
        ErrorKind::UnexpectedEof
    );
    assert!(short.output.is_empty());
    bad_crc[VSOCK_HEADER_BYTES - 1] ^= 1;
    let mixed = FrameFlags(FrameFlags::HEARTBEAT.0 | FrameFlags::COMPRESSED_LZ4.0);
    for bytes in [
        bad_crc,
        frame(ChannelId::Display, FrameFlags::HEARTBEAT, 1, &[]),
        frame(ChannelId::Control, FrameFlags::NONE, 1, &[]),
        frame(ChannelId::Control, mixed, 1, &[]),
        frame(ChannelId::Control, FrameFlags::HEARTBEAT, 1, &[1]),
    ] {
        let mut wire = wire_with(&bytes);
        assert_eq!(
            handshake(&mut wire).unwrap_err().kind(),
            ErrorKind::InvalidData
        );
        assert!(wire.output.is_empty());
    }
}

#[test]
fn distinguishes_truncation_from_corrupt_or_oversized_commands() {
    let mut cmd = frame(ChannelId::Display, FrameFlags::NONE, 2, &[1, 2]);
    cmd[VSOCK_HEADER_BYTES] ^= 1;
    let oversized = frame(
        ChannelId::Control,
        FrameFlags::NONE,
        3,
        &[0; MAX_COMMAND_BYTES + 1],
    );
    for (input, kind) in [
        (&cmd[..1], ErrorKind::UnexpectedEof),
        (&cmd[..cmd.len() - 1], ErrorKind::UnexpectedEof),
        (&cmd[..], ErrorKind::InvalidData),
        // 只提供帧头，确认在读取超长负载前就拒绝。
        (&oversized[..VSOCK_HEADER_BYTES], ErrorKind::InvalidData),
    ] {
        let mut wire = wire_with(input);
        assert_eq!(serve(&mut wire).unwrap_err().kind(), kind);
        assert!(wire.output.is_empty());
    }
}
