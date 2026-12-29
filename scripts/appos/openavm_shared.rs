// SPDX-License-Identifier: AGPL-3.0-only
//! Fixed-size, instance-local backing files for Guest VFS mappings.
use std::ffi::CStr;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};

pub(crate) fn backing(name: &CStr, size: u64, readonly: bool) -> io::Result<OwnedFd> {
    let flags = libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING;
    let create = |f: u32| unsafe { libc::syscall(libc::SYS_memfd_create, name.as_ptr(), f) };
    let mut raw = create(flags | libc::MFD_NOEXEC_SEAL);
    // Older Android kernels predate MFD_NOEXEC_SEAL. The backing fd
    // stays private to AppOS, with executable mappings always refused.
    if raw < 0 && io::Error::last_os_error().raw_os_error() == Some(libc::EINVAL) {
        raw = create(flags);
    }
    if raw < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: fresh descriptor, ownership is transferred exactly once.
    let fd = unsafe { OwnedFd::from_raw_fd(raw as i32) };
    let mut seals = libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
    if readonly {
        seals |= libc::F_SEAL_WRITE;
    }
    if unsafe { libc::ftruncate(fd.as_raw_fd(), size as libc::off_t) } != 0
        || unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_ADD_SEALS, seals) } != 0
    {
        return Err(io::Error::last_os_error());
    }
    if readonly {
        // F_SEAL_WRITE prevents shared writable mappings. Drop write access
        // on the descriptor too, so MAP_SHARED cannot acquire VM_MAYWRITE.
        let path = format!("/proc/self/fd/{}", fd.as_raw_fd());
        return std::fs::File::open(path).map(OwnedFd::from);
    }
    Ok(fd)
}
