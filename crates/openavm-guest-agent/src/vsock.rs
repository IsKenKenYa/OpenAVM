use socket2::{Domain, SockAddr, Socket, Type};
use std::io;

#[derive(Debug)]
pub enum ListenError {
    Open(io::Error),
    Bind(io::Error),
    Listen(io::Error),
}

impl From<ListenError> for io::Error {
    fn from(err: ListenError) -> Self {
        match err {
            ListenError::Open(e) | ListenError::Bind(e) | ListenError::Listen(e) => e,
        }
    }
}

pub fn listen(port: u32, backlog: i32) -> Result<Socket, ListenError> {
    let listener = Socket::new(Domain::VSOCK, Type::STREAM, None).map_err(ListenError::Open)?;
    listener
        .bind(&SockAddr::vsock(libc::VMADDR_CID_ANY, port))
        .map_err(ListenError::Bind)?;
    listener.listen(backlog).map_err(ListenError::Listen)?;
    Ok(listener)
}

pub fn is_host(peer: &SockAddr) -> bool {
    matches!(peer.as_vsock_address(), Some((libc::VMADDR_CID_HOST, _)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_only_host_cid() {
        assert!(is_host(&SockAddr::vsock(libc::VMADDR_CID_HOST, 5501)));
        assert!(!is_host(&SockAddr::vsock(4, 5501)));
        assert!(!is_host(&SockAddr::vsock(libc::VMADDR_CID_ANY, 5501)));
    }
}
