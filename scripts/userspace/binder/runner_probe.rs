// SPDX-License-Identifier: AGPL-3.0-only
//! Debug-only exchange between two single-threaded Guest runners. AppOS owns
//! the transactions. Only the graphics fixture can also pass a sealed buffer.
use super::*;
use std::fs::{File, OpenOptions};
use std::io;
use std::os::fd::OwnedFd;
use std::os::unix::fs::{FileExt, MetadataExt, OpenOptionsExt};
use std::os::unix::net::UnixStream;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

const TIMEOUT: Duration = Duration::from_secs(3);
const MAP: u64 = 1;
const IOCTL: u64 = 2;
const READ_MEM: u64 = 3;
const WRITE_MEM: u64 = 4;

#[cfg(any(target_os = "android", target_os = "linux"))]
mod graphics {
    use super::*;
    use std::os::fd::{AsRawFd, FromRawFd, RawFd};
    use std::path::Path;

    const TAKE_FD: u64 = 5;
    const INSTALL_FD: u64 = 6;
    const CLOSE_FD: u64 = 7;
    const BUFFER_SIZE: u64 = 16384;
    const SEALS: i32 = libc::F_SEAL_SEAL | libc::F_SEAL_SHRINK | libc::F_SEAL_GROW;

    #[derive(Clone, Copy, Default, PartialEq)]
    pub(super) enum Transfer {
        #[default]
        Disabled,
        Ready,
        Sent,
        Received(i32),
        RolledBack,
    }

    struct Buffer {
        file: File,
        session: Failure,
    }

    fn invalid() -> io::Error {
        io::Error::other("invalid Guest graphics FD transfer")
    }

    fn validate(file: &File) -> io::Result<()> {
        let stat = file.metadata()?;
        let fd = file.as_raw_fd();
        // SAFETY: the file owns fd and these fcntl queries take no argument.
        let (uid, flags, mode, seals) = unsafe {
            (
                libc::geteuid(),
                libc::fcntl(fd, libc::F_GETFD),
                libc::fcntl(fd, libc::F_GETFL),
                libc::fcntl(fd, libc::F_GET_SEALS),
            )
        };
        if !stat.is_file()
            || stat.uid() != uid
            || stat.nlink() != 0
            || stat.len() != BUFFER_SIZE
            || flags != libc::FD_CLOEXEC
            || mode & libc::O_ACCMODE != libc::O_RDWR
            // A no-exec memfd policy may also seal the execute bits.
            || seals & !libc::F_SEAL_EXEC != SEALS
            || std::fs::read_link(format!("/proc/self/fd/{fd}"))?
                != Path::new("/memfd:openavm-linear (deleted)")
        {
            return Err(invalid());
        }
        Ok(())
    }

    // Use CMSG_LEN, not the padded CMSG_SPACE, as the receive limit. On
    // LP64 the padding would fit another FD. Linux closes any excess rights
    // and sets MSG_CTRUNC. Always own the first FD before checking flags.
    fn rights(socket: &UnixStream, outgoing: Option<&File>) -> io::Result<Option<File>> {
        const FD_SIZE: u32 = size_of::<RawFd>() as u32;
        // SAFETY: a single native fd fits in the control message.
        const LEN: usize = unsafe { libc::CMSG_LEN(FD_SIZE) as usize };
        let mut control = [0usize; LEN.div_ceil(size_of::<usize>())];
        let mut byte = b'G';
        let mut iov = libc::iovec {
            iov_base: std::ptr::from_mut(&mut byte).cast(),
            iov_len: 1,
        };
        // SAFETY: zero initializes the optional name/flags. The iovec and
        // aligned control storage stay live throughout the syscall. The
        // kernel can return at most one cmsghdr with a single descriptor.
        unsafe {
            let mut msg: libc::msghdr = std::mem::zeroed();
            msg.msg_iov = &mut iov;
            msg.msg_iovlen = 1;
            msg.msg_control = control.as_mut_ptr().cast();
            msg.msg_controllen = LEN;
            let fd = socket.as_raw_fd();
            if let Some(file) = outgoing {
                let header = libc::CMSG_FIRSTHDR(&msg);
                (*header).cmsg_len = LEN;
                (*header).cmsg_level = libc::SOL_SOCKET;
                (*header).cmsg_type = libc::SCM_RIGHTS;
                libc::CMSG_DATA(header)
                    .cast::<RawFd>()
                    .write(file.as_raw_fd());
                return match libc::sendmsg(fd, &msg, libc::MSG_NOSIGNAL) {
                    1 => Ok(None),
                    -1 => Err(io::Error::last_os_error()),
                    _ => Err(invalid()),
                };
            }
            let n = libc::recvmsg(fd, &mut msg, libc::MSG_CMSG_CLOEXEC);
            if n < 0 {
                return Err(io::Error::last_os_error());
            }
            let header = libc::CMSG_FIRSTHDR(&msg);
            if header.is_null()
                || (*header).cmsg_level != libc::SOL_SOCKET
                || (*header).cmsg_type != libc::SCM_RIGHTS
                || (*header).cmsg_len != LEN
            {
                return Err(invalid());
            }
            let file = File::from_raw_fd(libc::CMSG_DATA(header).cast::<RawFd>().read());
            if n != 1 || byte != b'G' || msg.msg_flags & (libc::MSG_TRUNC | libc::MSG_CTRUNC) != 0 {
                return Err(invalid());
            }
            validate(&file)?;
            Ok(Some(file))
        }
    }

    fn reply(socket: &UnixStream) -> io::Result<i32> {
        match recv(socket)? {
            [0, value, 0] if (-4095..0).contains(&(value as i64)) => {
                Err(io::Error::from_raw_os_error(-(value as i32)))
            }
            [0, value, 0] => i32::try_from(value).map_err(|_| invalid()),
            _ => Err(invalid()),
        }
    }

    impl Runner {
        pub(super) fn take_buffer(&self, fd: i32) -> io::Result<GuestFile> {
            if self.uid != MANAGER_UID || self.transfer.get() != Transfer::Ready || fd < 3 {
                return Err(invalid());
            }
            send(&self.socket, [TAKE_FD, fd as u64, 0])?;
            if reply(&self.socket)? != 0 {
                return Err(invalid());
            }
            let file = rights(&self.socket, None)?.ok_or_else(invalid)?;
            self.transfer.set(Transfer::Sent);
            Ok(Box::new(Buffer {
                file,
                session: self.failure.clone(),
            }))
        }

        pub(super) fn install_buffer(&self, file: &GuestFile) -> io::Result<i32> {
            let buffer = file.downcast_ref::<Buffer>().ok_or_else(invalid)?;
            if self.uid != CLIENT_UID
                || self.transfer.get() != Transfer::Ready
                || !Arc::ptr_eq(&self.failure, &buffer.session)
            {
                return Err(invalid());
            }
            send(&self.socket, [INSTALL_FD, 0, 0])?;
            rights(&self.socket, Some(&buffer.file))?;
            let fd = reply(&self.socket)?;
            if fd < 3 {
                return Err(invalid());
            }
            self.transfer.set(Transfer::Received(fd));
            Ok(fd)
        }

        pub(super) fn close_buffer(&self, fd: i32) -> io::Result<()> {
            if self.uid != CLIENT_UID || self.transfer.get() != Transfer::Received(fd) {
                return Err(invalid());
            }
            send(&self.socket, [CLOSE_FD, fd as u64, 0])?;
            if reply(&self.socket)? != 0 {
                return Err(invalid());
            }
            self.transfer.set(Transfer::RolledBack);
            Ok(())
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        fn memfd(size: u64, seals: i32) -> io::Result<File> {
            // SAFETY: static C string, and ownership of the returned fd is
            // transferred once to File after checking the syscall result.
            let file = unsafe {
                let fd = libc::memfd_create(
                    c"openavm-linear".as_ptr(),
                    libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING,
                );
                if fd < 0 {
                    return Err(io::Error::last_os_error());
                }
                File::from_raw_fd(fd)
            };
            file.set_len(size)?;
            // SAFETY: the file remains live and seals is an integer mask.
            if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_ADD_SEALS, seals) } < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(file)
        }

        fn runner(uid: u32, failure: &Failure) -> io::Result<(Runner, UnixStream)> {
            let (socket, peer) = UnixStream::pair()?;
            for s in [&socket, &peer] {
                s.set_read_timeout(Some(TIMEOUT))?;
                s.set_write_timeout(Some(TIMEOUT))?;
            }
            Ok((
                Runner {
                    pid: 1,
                    uid,
                    socket,
                    failure: failure.clone(),
                    transfer: Transfer::Ready.into(),
                },
                peer,
            ))
        }

        #[test]
        fn one_buffer_from_manager_to_client_and_rollback() -> Result<()> {
            let failure = Failure::default();
            let (manager, producer) = runner(MANAGER_UID, &failure)?;
            let (client, consumer) = runner(CLIENT_UID, &failure)?;
            let source = memfd(BUFFER_SIZE, SEALS)?;
            send(&producer, [0; 3])?;
            rights(&producer, Some(&source))?;
            let object = manager.take_fd(17).map_err(|e| format!("take_fd: {e}"))?;
            assert_eq!(recv(&producer)?, [TAKE_FD, 17, 0]);
            send(&consumer, [0, 8, 0])?;
            assert_eq!(client.install_fd(&object), Ok(8));
            assert_eq!(recv(&consumer)?, [INSTALL_FD, 0, 0]);
            let buffer = rights(&consumer, None)?.ok_or_else(invalid)?;
            drop(object);
            buffer.write_all_at(b"rgba", 256)?;
            let mut pixel = [0; 4];
            source.read_exact_at(&mut pixel, 256)?;
            assert_eq!(pixel, *b"rgba");
            send(&consumer, [0; 3])?;
            client.close_fd(8);
            assert_eq!(recv(&consumer)?, [CLOSE_FD, 8, 0]);
            assert!(failure.get().is_none());
            assert!(client.transfer.get() == Transfer::RolledBack);
            assert!(manager.take_fd(17).is_err());
            assert!(failure.get().is_some());
            Ok(())
        }

        #[test]
        fn reject_disabled_reversed_and_failed_transfers() -> Result<()> {
            let (client, _) = runner(CLIENT_UID, &Failure::default())?;
            let object: GuestFile = Box::new(());
            client.transfer.set(Transfer::Disabled);
            assert!(matches!(client.take_fd(5), Err(-95)));
            assert_eq!(client.install_fd(&object), Err(-95));
            assert!(client.failure.get().is_none());
            client.transfer.set(Transfer::Ready);
            assert!(client.take_fd(5).is_err());
            assert!(client.failure.get().is_some());
            let (manager, producer) = runner(MANAGER_UID, &Failure::default())?;
            send(&producer, [0, (-9i64) as u64, 0])?;
            assert!(matches!(manager.take_fd(5), Err(-9)));
            assert_eq!(recv(&producer)?, [TAKE_FD, 5, 0]);
            Ok(())
        }

        #[test]
        fn reject_wrong_size_unsealed_and_non_buffer_fds() -> Result<()> {
            let (sender, receiver) = UnixStream::pair()?;
            let (other, mut watch) = UnixStream::pair()?;
            watch.set_read_timeout(Some(TIMEOUT))?;
            for file in [
                memfd(BUFFER_SIZE - 1, SEALS)?,
                memfd(BUFFER_SIZE, libc::F_SEAL_SEAL)?,
                File::from(OwnedFd::from(other)),
            ] {
                rights(&sender, Some(&file))?;
                assert!(rights(&receiver, None).is_err());
            }
            assert_eq!(watch.read(&mut [0])?, 0); // rejected socket was closed
            Ok(())
        }

        #[test]
        fn truncated_rights_close_both_references() -> Result<()> {
            let (sender, receiver) = UnixStream::pair()?;
            let (extra, mut watch) = UnixStream::pair()?;
            watch.set_read_timeout(Some(TIMEOUT))?;
            let valid = memfd(BUFFER_SIZE, SEALS)?;
            let fds = [valid.as_raw_fd(), extra.as_raw_fd()];
            let mut control = [0usize; 8];
            let mut tag = b'G';
            let mut iov = libc::iovec {
                iov_base: std::ptr::from_mut(&mut tag).cast(),
                iov_len: 1,
            };
            // SAFETY: aligned control storage is checked before populating
            // both descriptors. The sender keeps them open through sendmsg.
            unsafe {
                let mut msg: libc::msghdr = std::mem::zeroed();
                msg.msg_iov = &mut iov;
                msg.msg_iovlen = 1;
                msg.msg_control = control.as_mut_ptr().cast();
                msg.msg_controllen = libc::CMSG_SPACE(size_of_val(&fds) as u32) as usize;
                assert!(msg.msg_controllen <= size_of_val(&control));
                let header = libc::CMSG_FIRSTHDR(&msg);
                (*header).cmsg_len = libc::CMSG_LEN(size_of_val(&fds) as u32) as usize;
                (*header).cmsg_level = libc::SOL_SOCKET;
                (*header).cmsg_type = libc::SCM_RIGHTS;
                libc::CMSG_DATA(header).cast::<[RawFd; 2]>().write(fds);
                assert_eq!(
                    libc::sendmsg(sender.as_raw_fd(), &msg, libc::MSG_NOSIGNAL),
                    1
                );
            }
            drop(extra);
            assert!(rights(&receiver, None).is_err());
            assert_eq!(watch.read(&mut [0])?, 0);
            Ok(())
        }
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
use graphics::Transfer;

fn send(mut socket: &UnixStream, words: [u64; 3]) -> io::Result<()> {
    socket.write_all(words.map(u64::to_le_bytes).as_flattened())
}

fn recv(mut socket: &UnixStream) -> io::Result<[u64; 3]> {
    let mut frame = [[0; 8]; 3];
    socket.read_exact(frame.as_flattened_mut())?;
    Ok(frame.map(u64::from_le_bytes))
}

// BufferSpace has no error return. Check the first failure after every ioctl,
// even if it came from a write into the *other* runner's receive area.
type Failure = Arc<OnceLock<io::Error>>;

struct ReceiveFile {
    file: File,
    failure: Failure,
}

impl BufferSpace for ReceiveFile {
    fn write(&mut self, off: usize, bytes: &[u8]) {
        if off > AREA || bytes.len() > AREA - off {
            self.failure
                .get_or_init(|| io::Error::other("bad Binder receive range"));
        } else if let Err(e) = self.file.write_all_at(bytes, off as u64) {
            self.failure.get_or_init(|| e);
        }
    }

    fn clear(&mut self, off: usize, len: usize) {
        if let Some(zeros) = [0; AREA].get(..len) {
            self.write(off, zeros);
        } else {
            self.failure
                .get_or_init(|| io::Error::other("bad Binder clear range"));
        }
    }
}

fn receive_files(uid: u32) -> Result<(File, File)> {
    // The app gave this invocation a new private Guest root as its cwd.
    let path = format!(".openavm-binder-{uid}");
    let writer = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&path)?;
    let reader = File::open(&path);
    std::fs::remove_file(&path)?;
    let reader = reader?;
    let a = writer.metadata()?;
    let b = reader.metadata()?;
    check(
        a.is_file() && a.nlink() == 0 && a.ino() == b.ino() && a.dev() == b.dev(),
        "receive backing is not private",
    )?;
    writer.set_len(AREA as u64)?;
    Ok((writer, reader))
}

struct Runner {
    pid: i32,
    uid: u32,
    socket: UnixStream,
    failure: Failure,
    #[cfg(any(target_os = "android", target_os = "linux"))]
    transfer: std::cell::Cell<Transfer>,
}

impl Runner {
    fn copy(
        &self,
        op: u64,
        addr: u64,
        bytes: usize,
        data: &[u8],
        out: &mut [u8],
    ) -> io::Result<()> {
        if bytes > AREA || addr.checked_add(bytes as u64).is_none() {
            return Err(io::Error::other("bad Guest memory range"));
        }
        let mut socket = &self.socket;
        send(socket, [op, addr, bytes as u64])?;
        socket.write_all(data)?;
        match recv(socket)? {
            [0, 0, 0] => socket.read_exact(out),
            [0, e, 0] if (-4095..0).contains(&(e as i64)) => {
                Err(io::Error::from_raw_os_error(-(e as i32)))
            }
            _ => Err(io::Error::other("invalid Guest memory reply")),
        }
    }

    fn fault(&self, e: io::Error) -> i64 {
        let errno = e.raw_os_error().unwrap_or(5);
        self.failure.get_or_init(|| e);
        -i64::from(errno)
    }
}

impl Caller for Runner {
    fn pid(&self) -> i32 {
        self.pid
    }
    fn tid(&self) -> i32 {
        self.pid
    }
    fn euid(&self) -> u32 {
        self.uid
    }
    fn read_mem(&self, addr: u64, dst: &mut [u8]) -> std::result::Result<(), i64> {
        self.copy(READ_MEM, addr, dst.len(), &[], dst)
            .map_err(|e| self.fault(e))
    }
    fn read_mem_short(&self, addr: u64, dst: &mut [u8]) -> usize {
        if self.read_mem(addr, dst).is_ok() {
            dst.len()
        } else {
            0
        }
    }
    fn write_mem(&self, addr: u64, src: &[u8]) -> std::result::Result<(), i64> {
        self.copy(WRITE_MEM, addr, src.len(), src, &mut [])
            .map_err(|e| self.fault(e))
    }
    fn waker(&self) -> Arc<dyn Waker> {
        Arc::new(Wake(std::thread::current()))
    }
    fn sleep(&self) -> Sleep {
        Sleep::Interrupted
    }
    fn take_fd(&self, _fd: i32) -> std::result::Result<GuestFile, i64> {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if self.transfer.get() != Transfer::Disabled {
            return self.take_buffer(_fd).map_err(|e| self.fault(e));
        }
        Err(-95)
    }
    fn install_fd(&self, _file: &GuestFile) -> std::result::Result<i32, i64> {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if self.transfer.get() != Transfer::Disabled {
            return self.install_buffer(_file).map_err(|e| self.fault(e));
        }
        Err(-95)
    }
    fn close_fd(&self, _fd: i32) {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if self.transfer.get() != Transfer::Disabled
            && let Err(e) = self.close_buffer(_fd)
        {
            self.fault(e);
        }
    }
}

struct Guest {
    runner: Runner,
    child: Child,
    driver: Arc<Driver>,
    proc: ProcId,
}

impl Guest {
    fn start(
        driver: &Arc<Driver>,
        node: usize,
        failure: &Failure,
        uid: u32,
        args: &[&str],
    ) -> Result<Self> {
        let apk = std::env::args().next().ok_or("missing probe path")?;
        check(installed_probe(&apk), "unexpected APK probe path")?;
        let exe = apk.replace("libopenavm_binder_probe.so", "libopenavm_runner.so");
        let root = std::env::current_dir()?;
        let (socket, remote) = UnixStream::pair()?;
        socket.set_read_timeout(Some(TIMEOUT))?;
        socket.set_write_timeout(Some(TIMEOUT))?;
        let (file, reader) = receive_files(uid)?;
        let child = Command::new("/system/bin/linker64")
            .env_clear()
            .env("TMPDIR", &root)
            .args([
                &exe,
                "--no-dev",
                "--no-proc",
                "--strace-full",
                &format!("--fake-id={uid}:{uid}"),
            ])
            .args(["-E", "LD_LIBRARY_PATH=/system/lib64"])
            .arg(root)
            .arg("/openavm-binder-peer")
            .args(args)
            .stdin(Stdio::from(OwnedFd::from(remote)))
            .stdout(reader)
            .stderr(Stdio::inherit())
            .spawn()?;
        let runner = Runner {
            pid: child.id() as i32, // Android pid_t is a signed 32-bit integer.
            uid,
            socket,
            failure: failure.clone(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            transfer: Default::default(),
        };
        let proc = driver.open(node, &runner, Arc::new(User(uid)), &[]);
        let guest = Self {
            runner,
            child,
            driver: driver.clone(),
            proc,
        };
        let [op, base, size] = recv(&guest.runner.socket)?;
        check(
            op == MAP
                && base != 0
                && base.is_multiple_of(4096)
                && size == AREA as u64
                && base.checked_add(size).is_some(),
            "invalid Guest Binder mapping",
        )?;
        let len = driver
            .check_mmap(proc, &guest.runner, size, 1)
            .map_err(|e| format!("check_mmap {e}"))?;
        check(len == AREA, "unexpected AppOS receive area length")?;
        driver.map_area(
            proc,
            Box::new(ReceiveFile {
                file,
                failure: failure.clone(),
            }),
            len,
        );
        driver.area_mapped(proc, base);
        send(&guest.runner.socket, [0; 3])?;
        Ok(guest)
    }

    fn step(&self, expected: u32) -> Result<()> {
        let [op, cmd, arg] = recv(&self.runner.socket)?;
        check(
            op == IOCTL && cmd == u64::from(expected),
            "unexpected Guest ioctl",
        )?;
        let ret = self
            .driver
            .ioctl(self.proc, &self.runner, expected, arg, true)
            .ret;
        send(&self.runner.socket, [0, ret as u64, 0])?;
        if let Some(e) = self.runner.failure.get() {
            return Err(format!("Guest Binder transfer failed: {e}").into());
        }
        if ret != 0 {
            return Err(format!("Guest ioctl {cmd:#x} returned {ret}").into());
        }
        Ok(())
    }

    fn finish(&mut self) -> Result<()> {
        let deadline = Instant::now() + TIMEOUT;
        loop {
            if let Some(status) = self.child.try_wait()? {
                return check(status.success(), "Guest Binder peer failed");
            }
            check(Instant::now() < deadline, "Guest Binder peer did not exit")?;
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}

impl Drop for Guest {
    fn drop(&mut self) {
        if !matches!(self.child.try_wait(), Ok(Some(_))) {
            if let Err(e) = self.child.kill() {
                eprintln!("Guest Binder peer kill: {e}");
            }
            if let Err(e) = self.child.wait() {
                eprintln!("Guest Binder peer wait: {e}");
            }
        }
        self.driver.release(self.proc);
    }
}

pub(super) fn run(graphics: bool) -> Result<()> {
    let driver = Driver::new();
    let node = driver.add_device();
    driver.watch_manager(true);
    let failure = Arc::new(OnceLock::new());
    let (client_role, manager_role) = if graphics {
        ("buffer-client", "buffer-manager")
    } else {
        ("client", "manager")
    };
    let mut client = Guest::start(&driver, node, &failure, CLIENT_UID, &[client_role])?;
    let pid = client.runner.pid;
    let mut manager = Guest::start(
        &driver,
        node,
        &failure,
        MANAGER_UID,
        &[manager_role, &pid.to_string()],
    )?;
    check(manager.runner.pid != pid, "identical Guest pids")?;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if graphics {
        client.runner.transfer.set(Transfer::Ready);
        manager.runner.transfer.set(Transfer::Ready);
    }
    manager.step(BINDER_SET_CONTEXT_MGR_EXT)?;
    manager.step(BINDER_WRITE_READ)?;
    client.step(BINDER_WRITE_READ)?;
    manager.step(BINDER_WRITE_READ)?;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if graphics {
        check(
            manager.runner.transfer.get() == Transfer::Ready
                && client.runner.transfer.get() == Transfer::Ready,
            "unexpected graphics FD in request",
        )?;
    }
    manager.step(BINDER_WRITE_READ)?;
    client.step(BINDER_WRITE_READ)?;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if graphics {
        check(
            manager.runner.transfer.get() == Transfer::Sent
                && matches!(client.runner.transfer.get(), Transfer::Received(_)),
            "AppOS did not deliver one graphics FD",
        )?;
    }
    client.step(BINDER_WRITE_READ)?;
    let manager_pid = manager.runner.pid;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if graphics {
        client.finish()?;
        check(
            matches!(client.runner.transfer.get(), Transfer::Received(_)),
            "AppOS rolled back graphics FD",
        )?;
        drop(client);
        manager.step(BINDER_VERSION)?;
        manager.finish()?;
        drop(manager);
        println!(
            "PASS Guest AppOS graphics probe: broker={} manager={manager_pid} client={pid} fd=1 shared_pixels=16",
            std::process::id(),
        );
        return Ok(());
    }
    manager.step(BINDER_VERSION)?;
    manager.finish()?;
    drop(manager); // Release the real peer only after observing process exit.
    client.step(BINDER_WRITE_READ)?; // BR_DEAD_BINDER + the registered cookie
    client.step(BINDER_WRITE_READ)?; // acknowledge and try the stale handle
    client.finish()?;
    let event = ManagerEvent {
        op: "checkService",
        name: SERVICE.into(),
        pid,
        status: 0,
        object: true,
    };
    check(
        driver.take_manager_events() == [event],
        "Guest AppOS manager audit mismatch",
    )?;
    println!(
        "PASS Guest AppOS Binder probe: broker={} manager={manager_pid} client={pid} checkService({SERVICE}) status=0 translated_handle=1 death=1 stale=dead",
        std::process::id(),
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn memory_requests_keep_addresses_and_negative_errno() -> Result<()> {
        let (socket, mut peer) = UnixStream::pair()?;
        for s in [&socket, &peer] {
            s.set_read_timeout(Some(TIMEOUT))?;
            s.set_write_timeout(Some(TIMEOUT))?;
        }
        let task = Runner {
            pid: 1,
            uid: CLIENT_UID,
            socket,
            failure: Arc::default(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            transfer: Default::default(),
        };
        let addr = 0x7f_1234_5000;
        let mut buf = [0; 3];
        send(&peer, [0; 3])?;
        peer.write_all(b"abc")?;
        assert_eq!(task.read_mem(addr, &mut buf), Ok(()));
        assert_eq!(buf, *b"abc");
        assert_eq!(recv(&peer)?, [READ_MEM, addr, 3]);
        send(&peer, [0, (-14i64) as u64, 0])?;
        assert_eq!(task.write_mem(addr, b"xyz"), Err(-14));
        assert_eq!(recv(&peer)?, [WRITE_MEM, addr, 3]);
        peer.read_exact(&mut buf)?;
        assert_eq!(buf, *b"xyz");
        assert!(task.failure.get().is_some());
        Ok(())
    }

    #[test]
    fn receive_area_is_anonymous_and_read_only_for_the_runner() -> Result<()> {
        let (file, reader) = receive_files(CLIENT_UID)?;
        let mut map = ReceiveFile {
            file,
            failure: Arc::default(),
        };
        assert_eq!(reader.metadata()?.nlink(), 0);
        assert!(reader.write_at(b"x", 0).is_err());
        map.write(AREA - 2, b"xy");
        map.clear(AREA - 1, 1);
        let mut buf = [0; 2];
        reader.read_exact_at(&mut buf, (AREA - 2) as u64)?;
        assert_eq!(buf, [b'x', 0]);
        assert!(map.failure.get().is_none());
        map.write(AREA - 1, b"zz");
        assert!(map.failure.get().is_some());
        assert_eq!(reader.metadata()?.len(), AREA as u64);
        Ok(())
    }
}
