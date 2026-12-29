//! GSI 常驻代理与 Microdroid 一次性负载共用的控制帧和 Guest 监听入口。

pub mod control;

#[cfg(any(target_os = "android", target_os = "linux"))]
pub mod vsock;
