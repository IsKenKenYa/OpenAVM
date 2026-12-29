// SPDX-License-Identifier: AGPL-3.0-only
//! Android 17 minigbm's linear path, using AppOS VFS, Binder fd passing
//! and mappings. Only an instance-owned virtual card is exposed. No KMS,
//! hardware DMA, user-selected host paths or host DRM ioctls.
#[path = "drm_abi.rs"]
mod abi;
#[path = "openavm_gem.rs"]
mod gem;
use crate::channel::Call;
use crate::shm::NodeAttrs;
use crate::vfs::{self, File, Mapping, MmapReq, Node, OpenFile, Vfs};
use abi::*;
use appos_proto::NODE_F_SYNC;
use gem::Operation;
use std::io;
use std::os::fd::{AsRawFd, OwnedFd};
use std::sync::{Arc, Mutex, MutexGuard};

fn err(code: i32) -> i64 {
    -i64::from(code)
}
fn os_err(e: io::Error) -> i64 {
    err(e.raw_os_error().unwrap_or(libc::EIO))
}
fn report_failure(budget: &gem::Budget, operation: Operation, result: i64) {
    if let Some(line) = budget.failure(operation, result) {
        eprintln!("{line}");
    }
}
fn read<const N: usize>(c: &Call, addr: u64) -> Result<[u8; N], i64> {
    let mut data = [0; N];
    c.read_mem(addr, &mut data)?;
    Ok(data)
}
// The NDK LP64 layout of every field below is asserted by drm-abi.c.
fn word(data: &[u8], at: usize) -> u32 {
    let mut b = [0; 4];
    b.copy_from_slice(&data[at..at + 4]);
    u32::from_le_bytes(b)
}
fn wide(data: &[u8], at: usize) -> u64 {
    let mut b = [0; 8];
    b.copy_from_slice(&data[at..at + 8]);
    u64::from_le_bytes(b)
}

struct Buffer {
    lease: gem::Lease,
    fd: OwnedFd,
}

impl Buffer {
    fn new(lease: gem::Lease) -> Result<Self, i64> {
        let fd =
            crate::openavm_shared::backing(c"openavm-linear", lease.size, false).map_err(os_err)?;
        Ok(Self { lease, fd })
    }
    fn map(&self, req: &MmapReq, off: u64) -> Result<Mapping, i64> {
        if req.prot & !(libc::PROT_READ | libc::PROT_WRITE) != 0
            || req.flags & libc::MAP_TYPE != libc::MAP_SHARED
        {
            return Err(err(libc::EACCES));
        }
        if req.len == 0
            || off
                .checked_add(req.len)
                .is_none_or(|end| end > self.lease.size)
        {
            return Err(err(libc::EINVAL));
        }
        let fd = self.fd.try_clone().map_err(os_err)?;
        Ok(Mapping {
            fd,
            off,
            prot: req.prot,
            flags: req.flags,
            notify: false,
            dontfork: false,
        })
    }
}

// Only a Vfs::install of this type can be imported as PRIME. An unrelated
// memfd (including one with the same name and seals) is not a buffer.
struct Prime(Arc<Buffer>);
impl File for Prime {
    fn size(&self) -> u64 {
        self.0.lease.size
    }
    fn as_any(&self) -> Option<&dyn std::any::Any> {
        Some(self)
    }
    fn mmap(&self, _: &OpenFile, _: &Call, req: &MmapReq) -> Result<Mapping, i64> {
        self.0
            .map(req, req.off)
            .inspect_err(|&e| report_failure(&self.0.lease.budget, Operation::Map, e))
    }
    fn ioctl(&self, _: &OpenFile, c: &Call, cmd: u64, arg: u64) -> i64 {
        if cmd as u32 != DMA_BUF_IOCTL_SYNC {
            return err(libc::ENOTTY);
        }
        let flags = match read::<8>(c, arg) {
            Ok(b) => u64::from_le_bytes(b),
            Err(e) => return e,
        };
        if flags & !u64::from(DMA_BUF_SYNC_VALID_FLAGS_MASK) != 0
            || flags & u64::from(DMA_BUF_SYNC_RW) == 0
        {
            return err(libc::EINVAL);
        }
        // Only coherent CPU mappings exist. No GPU work or fences to wait on.
        std::sync::atomic::fence(std::sync::atomic::Ordering::SeqCst);
        0
    }
}

struct Card {
    render: bool,
    handles: Mutex<gem::Handles<Buffer>>,
    budget: Arc<gem::Budget>,
    prime: u32,
}

impl Card {
    fn table(&self) -> Result<MutexGuard<'_, gem::Handles<Buffer>>, i64> {
        self.handles.lock().map_err(|_| err(libc::EIO))
    }

    fn publish(
        &self,
        buffer: Arc<Buffer>,
        c: &Call,
        arg: u64,
        bytes: &mut [u8],
        at: usize,
    ) -> Result<(), i64> {
        let (id, fresh) = self.table()?.insert(buffer).ok_or(err(libc::ENOSPC))?;
        bytes[at..at + 4].copy_from_slice(&id.to_le_bytes());
        if let Err(e) = c.write_mem(arg, bytes) {
            if fresh {
                self.table()?.close(id);
            }
            return Err(e);
        }
        Ok(())
    }

    fn export(&self, c: &Call, arg: u64) -> Result<(), i64> {
        let mut req = read::<12>(c, arg)?;
        let flags = word(&req, 4);
        if flags & !(DRM_CLOEXEC | DRM_RDWR) != 0 {
            return Err(err(libc::EINVAL));
        }
        let buffer = self.table()?.get(word(&req, 0)).ok_or(err(libc::ENOENT))?;
        let mode = if flags & DRM_RDWR != 0 {
            libc::O_RDWR
        } else {
            libc::O_RDONLY
        };
        let (fd, _) = c
            .inst()
            .vfs
            .install(c, self.prime, mode as u32, Arc::new(Prime(buffer)))?;
        req[8..].copy_from_slice(&fd.to_le_bytes());
        if let Err(e) = c.write_mem(arg, &req) {
            c.close_guest_fd(fd)?;
            return Err(e);
        }
        Ok(())
    }
    fn import(&self, c: &Call, arg: u64) -> Result<(), i64> {
        let mut req = read::<12>(c, arg)?;
        if word(&req, 4) != 0 {
            return Err(err(libc::EINVAL));
        }
        let fd = c.guest_file(word(&req, 8) as i32)?;
        let (dev, ino) = vfs::fstat_key(fd.as_raw_fd()).map_err(os_err)?;
        let of = c.inst().vfs.file_by_key(dev, ino).ok_or(err(libc::EBADF))?;
        let prime = of
            .file()
            .as_any()
            .and_then(|v| v.downcast_ref::<Prime>())
            .ok_or(err(libc::EINVAL))?;
        self.publish(prime.0.clone(), c, arg, &mut req, 0)
    }

    fn command(&self, c: &Call, cmd: u32, arg: u64, requested: &mut u64) -> Result<(), i64> {
        if self.render
            && !matches!(
                cmd,
                DRM_IOCTL_VERSION
                    | DRM_IOCTL_GET_CAP
                    | DRM_IOCTL_PRIME_FD_TO_HANDLE
                    | DRM_IOCTL_GEM_CLOSE
                    // minigbm's vkms backend also uses DESTROY_DUMB to drop
                    // imported handles. Both close paths only affect this file.
                    | DRM_IOCTL_MODE_DESTROY_DUMB
                    | DRM_IOCTL_MODE_MAP_DUMB
            )
        {
            return Err(err(libc::EACCES));
        }
        match cmd {
            DRM_IOCTL_VERSION => {
                let mut req = read::<64>(c, arg)?;
                // The same linear minigbm driver selection as guest-drm.c.
                req[..12].fill(0);
                req[0] = 1;
                for (at, s) in [
                    (16, "vkms"),
                    (32, "20261227"),
                    (48, "OpenAVM Guest linear buffers"),
                ] {
                    let len = wide(&req, at).min(s.len() as u64);
                    let dest = wide(&req, at + 8);
                    if dest != 0 && len != 0 {
                        c.write_mem(dest, &s.as_bytes()[..len as usize])?;
                    }
                    req[at..at + 8].copy_from_slice(&(s.len() as u64).to_le_bytes());
                }
                c.write_mem(arg, &req)
            }
            DRM_IOCTL_GET_CAP => {
                let mut req = read::<16>(c, arg)?;
                let value = match u32::try_from(wide(&req, 0)) {
                    Ok(DRM_CAP_DUMB_BUFFER) if self.render => 0,
                    Ok(DRM_CAP_PRIME) if self.render => DRM_PRIME_CAP_IMPORT,
                    Ok(DRM_CAP_DUMB_BUFFER) => 1,
                    Ok(DRM_CAP_PRIME) => DRM_PRIME_CAP_IMPORT | DRM_PRIME_CAP_EXPORT,
                    _ => return Err(err(libc::EINVAL)),
                };
                req[8..].copy_from_slice(&u64::from(value).to_le_bytes());
                c.write_mem(arg, &req)
            }
            DRM_IOCTL_MODE_CREATE_DUMB => {
                let mut req = read::<32>(c, arg)?;
                if word(&req, 12) != 0 {
                    return Err(err(libc::EINVAL));
                }
                let (pitch, size) = gem::layout(word(&req, 4), word(&req, 0), word(&req, 8))
                    .ok_or(err(libc::EINVAL))?;
                *requested = size;
                let charge = self.budget.reserve(size).ok_or(err(libc::ENOMEM))?;
                let buffer = Arc::new(Buffer::new(charge)?);
                req[20..24].copy_from_slice(&pitch.to_le_bytes());
                req[24..].copy_from_slice(&size.to_le_bytes());
                self.publish(buffer, c, arg, &mut req, 16)
            }
            DRM_IOCTL_MODE_MAP_DUMB => {
                let mut req = read::<16>(c, arg)?;
                if word(&req, 4) != 0 {
                    return Err(err(libc::EINVAL));
                }
                let offset = self
                    .table()?
                    .enable_map(word(&req, 0))
                    .ok_or(err(libc::ENOENT))?;
                req[8..].copy_from_slice(&offset.to_le_bytes());
                c.write_mem(arg, &req)
            }
            DRM_IOCTL_PRIME_HANDLE_TO_FD => self.export(c, arg),
            DRM_IOCTL_PRIME_FD_TO_HANDLE => self.import(c, arg),
            DRM_IOCTL_MODE_DESTROY_DUMB | DRM_IOCTL_GEM_CLOSE => {
                let id = if cmd == DRM_IOCTL_GEM_CLOSE {
                    let req = read::<8>(c, arg)?;
                    if word(&req, 4) != 0 {
                        return Err(err(libc::EINVAL));
                    }
                    word(&req, 0)
                } else {
                    u32::from_le_bytes(read(c, arg)?)
                };
                if !self.table()?.close(id) {
                    return Err(err(libc::ENOENT));
                }
                if self.render && cmd == DRM_IOCTL_MODE_DESTROY_DUMB {
                    use std::sync::atomic::{AtomicBool, Ordering};
                    static REPORTED: AtomicBool = AtomicBool::new(false);
                    if !REPORTED.swap(true, Ordering::Relaxed) {
                        eprintln!("appos-kernel: Guest DRM render handle released");
                    }
                }
                Ok(())
            }
            _ => Err(err(libc::ENOTTY)),
        }
    }
}

impl File for Card {
    fn ioctl(&self, _: &OpenFile, c: &Call, cmd: u64, arg: u64) -> i64 {
        use std::sync::atomic::{AtomicU32, Ordering};
        static LOG: AtomicU32 = AtomicU32::new(0);
        // Never re-read mutable Guest memory to diagnose a failed request.
        let mut requested = 0;
        let cmd = cmd as u32;
        if let Err(e) = self.command(c, cmd, arg, &mut requested) {
            let operation = match cmd {
                DRM_IOCTL_MODE_CREATE_DUMB => Operation::Create(requested),
                DRM_IOCTL_PRIME_FD_TO_HANDLE => Operation::Import,
                DRM_IOCTL_PRIME_HANDLE_TO_FD => Operation::Export,
                DRM_IOCTL_MODE_MAP_DUMB => Operation::Map,
                _ => return e,
            };
            report_failure(&self.budget, operation, e);
            return e;
        }
        let operation = match cmd {
            DRM_IOCTL_MODE_CREATE_DUMB => "create",
            DRM_IOCTL_PRIME_FD_TO_HANDLE => "import",
            DRM_IOCTL_PRIME_HANDLE_TO_FD => "export",
            _ => return 0,
        };
        if LOG.fetch_add(1, Ordering::Relaxed) < 24 {
            eprintln!(
                "appos-kernel: Guest DRM tid={} op={operation} cmd={cmd} result=0",
                c.tid()
            );
        }
        0
    }
    fn mmap(&self, _: &OpenFile, _: &Call, req: &MmapReq) -> Result<Mapping, i64> {
        self.table()
            .and_then(|table| table.mapping(req.off).ok_or(err(libc::EINVAL)))
            .and_then(|buffer| buffer.map(req, 0))
            .inspect_err(|&e| report_failure(&self.budget, Operation::Map, e))
    }
}

struct VirtualCard {
    render: bool,
    budget: Arc<gem::Budget>,
    prime: u32,
}
impl Node for VirtualCard {
    fn open(&self, _: u32) -> Result<Arc<dyn File>, i64> {
        Err(err(libc::EACCES))
    }
    fn open_by(&self, c: &Call, _flags: u32) -> Result<Arc<dyn File>, i64> {
        let cred = crate::identity::caller(c);
        if self.render {
            if !gem::can_import(cred.euid, &cred.sec.current) {
                return Err(err(libc::EACCES));
            }
        } else if !matches!(
            &*cred.sec.current,
            "u:r:hal_graphics_allocator_default:s0"
                | "u:r:surfaceflinger:s0"
                | "u:r:hal_graphics_composer_default:s0"
                | "u:r:system_server:s0"
                | "u:r:bootanim:s0"
        ) {
            return Err(err(libc::EACCES));
        }
        eprintln!(
            "appos-kernel: Guest DRM render={} opened by {}",
            self.render, cred.sec.current
        );
        Ok(Arc::new(Card {
            render: self.render,
            handles: Mutex::new(gem::Handles::new()),
            budget: self.budget.clone(),
            prime: self.prime,
        }))
    }
}

pub fn register(vfs: &Vfs) -> io::Result<()> {
    let attrs = NodeAttrs {
        path: "anon:openavm-linear".into(),
        link: Some("anon_inode:dmabuf".into()),
        mode: 0o600,
        rdev: 0,
        uid: 0,
        gid: 0,
        flags: NODE_F_SYNC,
        dev: crate::storage::DEVTMPFS_DEV,
        ino: 0x3d001,
        size: 0,
    };
    let private = |_: u32| -> Result<Arc<dyn File>, i64> { Err(err(libc::EACCES)) };
    let prime = vfs
        .register(&attrs, Arc::new(private))
        .map_err(|e| io::Error::other(format!("DRM PRIME: {e:?}")))?;
    let card = NodeAttrs {
        path: "/dev/dri/card0".into(),
        link: None,
        mode: libc::S_IFCHR | 0o666,
        rdev: vfs::mkdev(226, 0),
        uid: 0,
        gid: 1003,
        flags: 0,
        dev: crate::storage::DEVTMPFS_DEV,
        ino: 0x3d000,
        size: 0,
    };
    let budget = Arc::new(gem::Budget::default());
    vfs.register(
        &card,
        Arc::new(VirtualCard {
            render: false,
            budget: budget.clone(),
            prime,
        }),
    )
    .map_err(|e| io::Error::other(format!("DRM card: {e:?}")))?;
    let render = NodeAttrs {
        path: "/dev/dri/renderD128".into(),
        rdev: vfs::mkdev(226, 128),
        ino: 0x3d080,
        ..card
    };
    vfs.register(
        &render,
        Arc::new(VirtualCard {
            render: true,
            budget,
            prime,
        }),
    )
    .map_err(|e| io::Error::other(format!("DRM render: {e:?}")))?;
    Ok(())
}
