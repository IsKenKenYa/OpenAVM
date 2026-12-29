//! Guest 只监听控制端口，宿主通过 AVF 主动连接。

#[cfg(any(target_os = "android", target_os = "linux"))]
fn main() -> std::io::Result<()> {
    use openavm_guest_agent::{control, vsock};
    use std::io::ErrorKind;
    use std::time::Duration;

    let port = control::control_port(std::env::args().skip(1))?;
    let listener = vsock::listen(port, 4)?;

    loop {
        let (mut socket, peer) = match listener.accept() {
            Ok(pair) => pair,
            Err(err) if err.kind() == ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
        };
        if !vsock::is_host(&peer) {
            eprintln!("拒绝非宿主控制连接: {peer:?}");
            continue;
        }

        // 每次只服务本 VM 的一个宿主。首帧和后续空闲连接均有超时，允许宿主重新连接。
        let result = (|| {
            socket.set_write_timeout(Some(Duration::from_secs(2)))?;
            socket.set_read_timeout(Some(Duration::from_secs(5)))?;
            control::handshake(&mut socket)?;
            socket.set_read_timeout(Some(Duration::from_secs(60)))?;
            control::serve(&mut socket)
        })();
        if let Err(err) = result {
            eprintln!("关闭控制连接: {err}");
        }
    }
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn main() -> std::io::Result<()> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "Guest 代理需要 Android 或 Linux AF_VSOCK",
    ))
}
