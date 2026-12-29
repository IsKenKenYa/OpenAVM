//! 由 Microdroid 的 payload loader 调用。先自检 OAVM 编解码，再在 Guest 监听一次宿主会话。

use openavm_protocol::{ChannelId, FrameFlags, VsockFrame};
use std::ffi::c_int;
#[cfg(any(test, target_os = "android", target_os = "linux"))]
use std::io::{self, ErrorKind};

// docs/architecture/avf-control.md 中的 OAVM v1 向量，独立于协议库中的常量。
const HEARTBEAT: [u8; 20] = [
    0x4f, 0x41, 0x56, 0x4d, 1, 1, 4, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
];

#[derive(Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum ExitCode {
    DecodeFailed = 11,
    UnexpectedFrame = 12,
    EncodeFailed = 13,
    WireMismatch = 14,
    InternalError = 15,
    SocketFailed = 20,
    BindFailed = 21,
    ListenFailed = 22,
    TimeoutSetupFailed = 23,
    AcceptTimeout = 24,
    AcceptFailed = 25,
    UnexpectedPeer = 26,
    SessionTimeout = 27,
    SessionIo = 28,
    Truncated = 29,
    InvalidFrame = 30,
    InsufficientHeartbeats = 31,
    Passed = 42,
}

fn check_heartbeat(wire: &[u8]) -> ExitCode {
    let Ok((frame, consumed)) = VsockFrame::decode(wire) else {
        return ExitCode::DecodeFailed;
    };
    if consumed != wire.len()
        || frame.header.channel != ChannelId::Control
        || frame.header.flags != FrameFlags::HEARTBEAT
        || frame.header.seq != 1
        || !frame.payload.is_empty()
    {
        return ExitCode::UnexpectedFrame;
    }
    let Ok(encoded) = frame.encode() else {
        return ExitCode::EncodeFailed;
    };
    if encoded != HEARTBEAT {
        return ExitCode::WireMismatch;
    }
    ExitCode::Passed
}

// Linux 的 SO_RCVTIMEO/SO_SNDTIMEO 通常返回 EAGAIN。
#[cfg(any(test, target_os = "android", target_os = "linux"))]
fn session_result(result: io::Result<bool>) -> ExitCode {
    match result {
        Ok(true) => ExitCode::Passed,
        Ok(false) => ExitCode::InsufficientHeartbeats,
        Err(err) => match err.kind() {
            ErrorKind::TimedOut | ErrorKind::WouldBlock => ExitCode::SessionTimeout,
            ErrorKind::UnexpectedEof => ExitCode::Truncated,
            ErrorKind::InvalidData => ExitCode::InvalidFrame,
            _ => ExitCode::SessionIo,
        },
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn run_session() -> ExitCode {
    use openavm_guest_agent::{control, vsock};
    use std::time::Duration;

    let listener = match vsock::listen(5500, 1) {
        Ok(listener) => listener,
        Err(vsock::ListenError::Open(_)) => return ExitCode::SocketFailed,
        Err(vsock::ListenError::Bind(_)) => return ExitCode::BindFailed,
        Err(vsock::ListenError::Listen(_)) => return ExitCode::ListenFailed,
    };
    if listener
        .set_read_timeout(Some(Duration::from_secs(15)))
        .is_err()
    {
        return ExitCode::TimeoutSetupFailed;
    }
    let (mut socket, peer) = match listener.accept() {
        Ok(pair) => pair,
        Err(err) if matches!(err.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
            return ExitCode::AcceptTimeout;
        }
        Err(_) => return ExitCode::AcceptFailed,
    };
    drop(listener);
    if !vsock::is_host(&peer) {
        return ExitCode::UnexpectedPeer;
    }
    if socket
        .set_read_timeout(Some(Duration::from_secs(30)))
        .is_err()
        || socket
            .set_write_timeout(Some(Duration::from_secs(2)))
            .is_err()
    {
        return ExitCode::TimeoutSetupFailed;
    }
    session_result(control::probe_heartbeats(&mut socket))
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn run_session() -> ExitCode {
    ExitCode::SocketFailed
}

/// AVF 将返回值交给宿主的 onPayloadFinished。仅在自检和宿主通信都成功后返回 42。
#[unsafe(no_mangle)]
pub extern "C" fn AVmPayload_main() -> c_int {
    std::panic::catch_unwind(|| match check_heartbeat(&HEARTBEAT) {
        ExitCode::Passed => run_session(),
        failure => failure,
    })
    .unwrap_or(ExitCode::InternalError) as c_int
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn codec_and_probe_require_both_stages() {
        assert_eq!(check_heartbeat(&HEARTBEAT), ExitCode::Passed);
        assert_eq!(session_result(Ok(true)) as c_int, 42);
        assert_eq!(session_result(Ok(false)), ExitCode::InsufficientHeartbeats);
        for (kind, expected) in [
            (ErrorKind::WouldBlock, ExitCode::SessionTimeout),
            (ErrorKind::TimedOut, ExitCode::SessionTimeout),
            (ErrorKind::InvalidData, ExitCode::InvalidFrame),
            (ErrorKind::UnexpectedEof, ExitCode::Truncated),
            (ErrorKind::BrokenPipe, ExitCode::SessionIo),
        ] {
            assert_eq!(session_result(Err(kind.into())), expected);
        }
    }

    #[test]
    fn rejects_truncation_wrong_sequence_and_trailing_data() {
        assert_eq!(check_heartbeat(&HEARTBEAT[..19]), ExitCode::DecodeFailed);
        let mut stale = HEARTBEAT;
        stale[8] = 2;
        assert_eq!(check_heartbeat(&stale), ExitCode::UnexpectedFrame);
        let mut extra = HEARTBEAT.to_vec();
        extra.push(0);
        assert_eq!(check_heartbeat(&extra), ExitCode::UnexpectedFrame);
    }
}
