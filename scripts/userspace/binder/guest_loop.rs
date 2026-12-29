// SPDX-License-Identifier: AGPL-3.0-only
//! Per-runner Guest loop state, independent of Binder. No host loop device.
use appos_loop::blockabi::*;
use appos_loop::looptable::{Backing, LoopTable};
use std::sync::{LazyLock, Mutex};

const EIO: i32 = 5;
const ENXIO: i32 = 6;
const EBADF: i32 = 9;
const EFAULT: i32 = 14;
const EINVAL: i32 = 22;
const ENOTTY: i32 = 25;
const ENOSPC: i32 = 28;
const EOPNOTSUPP: i32 = 95;
// (outer archive bytes, payload bytes) from the same inventory as the C
// bridge, which also pins the inode and validates the exact range at mount.
const PACKAGES: [(u64, u64); 44] = include!("apex-packages.rs");
const COUNT: u32 = 2 * PACKAGES.len() as u32;

fn known_archive(size: u64) -> bool {
    PACKAGES.iter().any(|&(archive, _)| archive == size)
}
// Only the status/control ABI is exposed. Do not leave internal FDs in the
// interpreter's descriptor table or provide data access to the backing file.
type Table = LoopTable<()>;
static LOOPS: LazyLock<Mutex<Table>> = LazyLock::new(|| Mutex::new(Table::new(0)));

fn dispatch(op: impl FnOnce(&mut Table) -> Result<i32, i32> + std::panic::UnwindSafe) -> i32 {
    match std::panic::catch_unwind(|| {
        let mut table = LOOPS.lock().map_err(|_| EIO)?;
        op(&mut table)
    }) {
        Ok(Ok(value)) => value,
        Ok(Err(errno)) => -errno,
        Err(_) => -EIO,
    }
}

fn control(table: &mut Table, request: u64, arg: i32) -> Result<i32, i32> {
    match request {
        LOOP_CTL_ADD => {
            if arg >= COUNT as i32 || (arg < 0 && (0..COUNT).all(|id| table.exists(id))) {
                return Err(ENOSPC);
            }
            Ok(table.ctl_add(i64::from(arg))? as i32)
        }
        LOOP_CTL_REMOVE => table.ctl_remove(i64::from(arg)).map(|_| 0),
        LOOP_CTL_GET_FREE => {
            if (0..COUNT).all(|id| table.bound(id).is_some()) {
                return Err(ENOSPC);
            }
            Ok(table.ctl_get_free().0 as i32)
        }
        _ => Err(ENOTTY),
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_loop_ctl(request: u32, arg: i32) -> i32 {
    dispatch(|table| control(table, request.into(), arg))
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_loop_exists(id: u32) -> i32 {
    dispatch(|table| Ok(i32::from(table.exists(id))))
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_loop_open(id: u32) -> i32 {
    dispatch(|table| table.open(id).map(|_| 0))
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_loop_close(id: u32) -> i32 {
    dispatch(|table| {
        if table.openers(id) == 0 {
            return Err(EBADF);
        }
        table.release(id);
        Ok(0)
    })
}

#[cfg(unix)]
fn apex_backing(fd: i32) -> Result<Backing<()>, i32> {
    use std::fs::File;
    use std::os::fd::BorrowedFd;
    use std::os::unix::fs::MetadataExt;
    if fd < 0 {
        return Err(EBADF);
    }
    // SAFETY: guest-loop.c pins a checked, read-only duplicate throughout
    // this call. None of the descriptor numbers in the Guest bytes are used.
    let borrowed = unsafe { BorrowedFd::borrow_raw(fd) };
    let stat = borrowed
        .try_clone_to_owned()
        .and_then(|owned| File::from(owned).metadata())
        .map_err(|e| e.raw_os_error().unwrap_or(EIO))?;
    if !stat.is_file()
        || stat.mode() & 0o222 != 0
        || stat.nlink() != 1
        || !known_archive(stat.len())
    {
        return Err(EINVAL);
    }
    Ok(Backing {
        file: (),
        dev: stat.dev(),
        ino: stat.ino(),
        rdev: stat.rdev(),
        size: stat.len(),
        mode: stat.mode(),
        writable: false,
        direct: false,
    })
}

#[cfg(not(unix))]
fn apex_backing(fd: i32) -> Result<Backing<()>, i32> {
    Err(if fd < 0 { EBADF } else { EOPNOTSUPP })
}

fn check_info(info: &LoopInfo64, backing: &Backing<()>) -> Result<(), i32> {
    if backing.writable || backing.mode & 0o222 != 0 || !known_archive(backing.size) {
        return Err(EINVAL);
    }
    if backing.direct || info.flags & LO_FLAGS_DIRECT_IO != 0 {
        return Err(EOPNOTSUPP);
    }
    // Never let the size of a larger module authorize a smaller one's range.
    let available = backing.size.checked_sub(info.offset).ok_or(EINVAL)?;
    if available < 512 || (info.sizelimit != 0 && !(512..=available).contains(&info.sizelimit)) {
        return Err(EINVAL);
    }
    Ok(())
}

fn ioctl(
    table: &mut Table,
    id: u32,
    request: u64,
    arg: u64,
    bytes: &mut [u8],
    backing: Option<Backing<()>>,
) -> Result<i32, i32> {
    if table.openers(id) == 0 {
        return Err(EBADF);
    }
    let expected = match request {
        LOOP_SET_FD | LOOP_CLR_FD | LOOP_SET_BLOCK_SIZE => 0,
        LOOP_CONFIGURE => LoopConfig::SIZE,
        LOOP_GET_STATUS64 | LOOP_SET_STATUS64 => LoopInfo64::SIZE,
        BLKGETSIZE64 | BLKGETSIZE => 8,
        BLKROGET | BLKSSZGET => 4,
        _ => return Err(ENOTTY),
    };
    if bytes.len() != expected {
        return Err(EINVAL);
    }
    match request {
        LOOP_CONFIGURE | LOOP_SET_FD => {
            let config = if request == LOOP_CONFIGURE {
                LoopConfig::decode(bytes).ok_or(EINVAL)?
            } else {
                LoopConfig {
                    fd: arg as u32,
                    block_size: 0,
                    info: LoopInfo64::zeroed(),
                }
            };
            let backing = backing.ok_or(EBADF)?;
            check_info(&config.info, &backing)?;
            table
                .configure(id, backing, &config, false)
                .map_err(|(e, _)| e)?;
        }
        LOOP_CLR_FD => {
            table.clr_fd(id)?;
        }
        LOOP_SET_BLOCK_SIZE => table.set_block_size(id, arg)?,
        LOOP_SET_STATUS64 => {
            let info = LoopInfo64::decode(bytes).ok_or(EINVAL)?;
            check_info(&info, &table.bound(id).ok_or(ENXIO)?.backing)?;
            table.set_status(id, &info)?;
        }
        LOOP_GET_STATUS64 => bytes.copy_from_slice(&table.get_status(id)?.encode()),
        _ => {
            let dev = table.bound(id).ok_or(ENXIO)?;
            match request {
                BLKGETSIZE64 => bytes.copy_from_slice(&dev.size().to_le_bytes()),
                BLKGETSIZE => bytes.copy_from_slice(&(dev.size() / 512).to_le_bytes()),
                BLKROGET => bytes.copy_from_slice(&u32::from(dev.read_only()).to_le_bytes()),
                BLKSSZGET => bytes.copy_from_slice(&dev.block_size.to_le_bytes()),
                _ => return Err(ENOTTY),
            }
        }
    }
    Ok(0)
}

/// # Safety
/// Non-null buffers must cover len exclusive local bytes until return. A
/// nonnegative fd must be the live duplicate verified by guest-loop.c.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_loop_ioctl(
    id: u32,
    request: u32,
    arg: u64,
    bytes: *mut u8,
    len: usize,
    fd: i32,
) -> i32 {
    dispatch(|table| {
        let request = u64::from(request);
        let bytes = if len == 0 {
            &mut []
        } else if bytes.is_null() || len > LoopConfig::SIZE {
            return Err(EFAULT);
        } else {
            // SAFETY: local copy owned exclusively by the synchronous C shim.
            unsafe { std::slice::from_raw_parts_mut(bytes, len) }
        };
        let backing = if matches!(request, LOOP_SET_FD | LOOP_CONFIGURE) {
            Some(apex_backing(fd)?)
        } else if fd != -1 {
            return Err(EBADF);
        } else {
            None
        };
        ioctl(table, id, request, arg, bytes, backing)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const RUNTIME_SIZE: u64 = 13_438_976;
    const TZDATA_SIZE: u64 = 974_848;

    fn runtime_sample() -> Backing<()> {
        Backing {
            file: (),
            dev: 43,
            ino: 51,
            rdev: 0,
            size: RUNTIME_SIZE,
            mode: 0o100400,
            writable: false,
            direct: false,
        }
    }

    #[test]
    fn ffi_control_lifetime_and_invalid_inputs() {
        let ctl = |request: u64, arg| avm_loop_ctl(request as u32, arg);
        assert_eq!(avm_loop_exists(0), 0);
        assert_eq!(avm_loop_open(0), -ENXIO);
        assert_eq!(ctl(LOOP_CTL_GET_FREE, 0), 0);
        assert_eq!(ctl(LOOP_CTL_ADD, 0), -17);
        for id in 1..COUNT as i32 {
            assert_eq!(ctl(LOOP_CTL_ADD, -1), id);
        }
        assert_eq!(ctl(LOOP_CTL_ADD, -1), -ENOSPC);
        assert_eq!(ctl(LOOP_CTL_ADD, COUNT as i32), -ENOSPC);
        assert_eq!(avm_loop_exists(COUNT), 0);
        for id in 2..COUNT as i32 {
            assert_eq!(ctl(LOOP_CTL_REMOVE, id), 0);
        }
        assert_eq!(avm_loop_open(1), 0);
        assert_eq!(ctl(LOOP_CTL_REMOVE, 1), -16);
        // SAFETY: null is rejected on input and no live descriptor is passed.
        unsafe {
            assert_eq!(
                avm_loop_ioctl(
                    1,
                    LOOP_GET_STATUS64 as u32,
                    0,
                    std::ptr::null_mut(),
                    232,
                    -1
                ),
                -EFAULT
            );
            assert_eq!(
                avm_loop_ioctl(1, LOOP_SET_FD as u32, 0, std::ptr::null_mut(), 0, -1),
                -EBADF
            );
        }
        assert_eq!(avm_loop_close(1), 0);
        assert_eq!(avm_loop_close(1), -EBADF);
        assert_eq!(ctl(LOOP_CTL_REMOVE, 1), 0);
        assert_eq!(ctl(LOOP_CTL_REMOVE, 0), 0);
        assert_eq!(ctl(LOOP_CTL_REMOVE, 0), -19);
        assert_eq!(ctl(0, 0), -ENOTTY);
    }

    #[test]
    fn configure_exposes_only_the_read_only_apex_range() {
        let mut table = Table::new(1);
        assert_eq!(table.open(0), Ok(()));
        let mut info = LoopInfo64::zeroed();
        info.offset = 4096;
        info.sizelimit = 8192;
        info.flags = LO_FLAGS_AUTOCLEAR;
        let mut config = LoopConfig {
            fd: 99,
            block_size: 4096,
            info,
        }
        .encode();
        assert_eq!(
            ioctl(
                &mut table,
                0,
                LOOP_CONFIGURE,
                0,
                &mut config,
                Some(runtime_sample())
            ),
            Ok(0)
        );
        let mut status = [0; LoopInfo64::SIZE];
        assert_eq!(
            ioctl(&mut table, 0, LOOP_GET_STATUS64, 0, &mut status, None),
            Ok(0)
        );
        let Some(info) = LoopInfo64::decode(&status) else {
            panic!("invalid status")
        };
        assert_eq!(
            (info.device, info.inode, info.offset, info.sizelimit),
            (43, 51, 4096, 8192)
        );
        assert_ne!(info.flags & LO_FLAGS_READ_ONLY, 0);
        for (cmd, expected) in [(BLKROGET, 1), (BLKSSZGET, 4096)] {
            let mut out = [0; 4];
            assert_eq!(ioctl(&mut table, 0, cmd, 0, &mut out, None), Ok(0));
            assert_eq!(u32::from_le_bytes(out), expected);
        }
        for (cmd, expected) in [(BLKGETSIZE, 16), (BLKGETSIZE64, 8192)] {
            let mut out = [0; 8];
            assert_eq!(ioctl(&mut table, 0, cmd, 0, &mut out, None), Ok(0));
            assert_eq!(u64::from_le_bytes(out), expected);
        }
        assert!(table.release(0).is_some());
        assert!(table.bound(0).is_none());
    }

    #[test]
    fn legacy_bind_and_deferred_clear_never_exceed_slot_limit() {
        let mut table = Table::new(0);
        for id in 0..COUNT {
            assert_eq!(control(&mut table, LOOP_CTL_GET_FREE, 0), Ok(id as i32));
            assert_eq!(table.open(id), Ok(()));
            assert_eq!(
                ioctl(
                    &mut table,
                    id,
                    LOOP_SET_FD,
                    0,
                    &mut [],
                    Some(runtime_sample())
                ),
                Ok(0)
            );
        }
        assert_eq!(control(&mut table, LOOP_CTL_GET_FREE, 0), Err(ENOSPC));
        assert_eq!(table.ids(), (0..COUNT).collect::<Vec<_>>());
        let mut info = LoopInfo64::zeroed();
        info.offset = 4096;
        assert_eq!(
            ioctl(
                &mut table,
                1,
                LOOP_SET_STATUS64,
                0,
                &mut info.encode(),
                None
            ),
            Ok(0)
        );
        assert_eq!(
            ioctl(&mut table, 1, LOOP_SET_BLOCK_SIZE, 4096, &mut [], None),
            Ok(0)
        );
        assert_eq!(
            table.bound(1).map(|d| (d.size(), d.read_only())),
            Some((RUNTIME_SIZE - 4096, true))
        );
        assert_eq!(table.open(1), Ok(()));
        assert_eq!(ioctl(&mut table, 1, LOOP_CLR_FD, 0, &mut [], None), Ok(0));
        assert!(table.release(1).is_none());
        assert!(table.release(1).is_some());
        assert_eq!(control(&mut table, LOOP_CTL_GET_FREE, 0), Ok(1));
    }

    #[test]
    fn preallocated_devices_validate_each_payload_against_its_own_archive() {
        let mut table = Table::new(COUNT);
        assert!(PACKAGES.contains(&(RUNTIME_SIZE, 13_328_384)));
        assert!(PACKAGES.contains(&(74_539_008, 74_321_920))); // virt, EROFS
        for (id, (size, length)) in (0..).zip(PACKAGES) {
            let mut backing = runtime_sample();
            backing.size = size;
            backing.ino += u64::from(id);
            let mut info = LoopInfo64::zeroed();
            info.offset = 16_384;
            info.sizelimit = length;
            let mut config = LoopConfig {
                fd: 55,
                block_size: 4096,
                info,
            }
            .encode();
            assert_eq!(table.open(id), Ok(()));
            assert_eq!(
                ioctl(
                    &mut table,
                    id,
                    LOOP_CONFIGURE,
                    0,
                    &mut config,
                    Some(backing)
                ),
                Ok(0)
            );
        }
        for (id, (size, length)) in (0..).zip(PACKAGES) {
            let mut status = LoopInfo64::zeroed();
            status.offset = 16_384;
            status.sizelimit = size - status.offset + 1;
            assert_eq!(
                ioctl(
                    &mut table,
                    id,
                    LOOP_SET_STATUS64,
                    0,
                    &mut status.encode(),
                    None
                ),
                Err(EINVAL)
            );
            assert_eq!(
                table
                    .bound(id)
                    .map(|d| (d.backing.ino, d.size(), d.read_only())),
                Some((51 + u64::from(id), length, true))
            );
        }
    }

    #[test]
    fn invalid_backing_and_oversize_config_leave_the_device_free() {
        let mut table = Table::new(1);
        assert_eq!(table.open(0), Ok(()));
        let mut info = LoopInfo64::zeroed();
        info.offset = 16_384;
        info.sizelimit = 13_328_384;
        let mut config = LoopConfig {
            fd: 12,
            block_size: 4096,
            info,
        }
        .encode();
        for backing in [
            Backing {
                size: TZDATA_SIZE,
                ..runtime_sample()
            },
            Backing {
                size: RUNTIME_SIZE + 1,
                ..runtime_sample()
            },
            Backing {
                mode: 0o100600,
                ..runtime_sample()
            },
            Backing {
                writable: true,
                ..runtime_sample()
            },
        ] {
            assert_eq!(
                ioctl(&mut table, 0, LOOP_CONFIGURE, 0, &mut config, Some(backing)),
                Err(EINVAL)
            );
            assert!(table.bound(0).is_none());
        }
    }

    #[test]
    fn malformed_status_never_replaces_the_existing_range() {
        let mut table = Table::new(1);
        assert_eq!(
            ioctl(&mut table, 0, LOOP_GET_STATUS64, 0, &mut [0; 232], None),
            Err(EBADF)
        );
        assert_eq!(table.open(0), Ok(()));
        assert_eq!(
            ioctl(&mut table, 0, LOOP_GET_STATUS64, 0, &mut [0; 232], None),
            Err(ENXIO)
        );
        assert_eq!(
            ioctl(
                &mut table,
                0,
                LOOP_CONFIGURE,
                0,
                &mut [0; 303],
                Some(runtime_sample())
            ),
            Err(EINVAL)
        );
        assert_eq!(
            ioctl(
                &mut table,
                0,
                LOOP_SET_FD,
                0,
                &mut [],
                Some(runtime_sample())
            ),
            Ok(0)
        );
        let mut info = LoopInfo64::zeroed();
        for offset in [RUNTIME_SIZE - 511, RUNTIME_SIZE + 1, u64::MAX] {
            info.offset = offset;
            assert_eq!(
                ioctl(
                    &mut table,
                    0,
                    LOOP_SET_STATUS64,
                    0,
                    &mut info.encode(),
                    None
                ),
                Err(EINVAL)
            );
        }
        info.offset = 4096;
        info.sizelimit = RUNTIME_SIZE;
        assert_eq!(
            ioctl(
                &mut table,
                0,
                LOOP_SET_STATUS64,
                0,
                &mut info.encode(),
                None
            ),
            Err(EINVAL)
        );
        assert_eq!(
            ioctl(&mut table, 0, LOOP_SET_BLOCK_SIZE, 513, &mut [], None),
            Err(EINVAL)
        );
        assert_eq!(
            ioctl(&mut table, 0, BLKROSET, 0, &mut [], None),
            Err(ENOTTY)
        );
        assert_eq!(
            table.bound(0).map(|d| (d.size(), d.block_size)),
            Some((RUNTIME_SIZE, 512))
        );
    }
}
