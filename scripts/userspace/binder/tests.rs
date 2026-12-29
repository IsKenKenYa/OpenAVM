use super::*;

#[path = "graphics_tests.rs"]
mod graphics;

struct Guest<const N: usize>([u8; N]);

impl<const N: usize> Guest<N> {
    fn ioctl(&mut self, handle: i64, cmd: u32, addr: u64) -> i64 {
        openavm_binder_ioctl(
            handle,
            cmd,
            addr,
            std::ptr::from_mut(self).cast(),
            Some(read::<N>),
            Some(write::<N>),
        )
    }
    fn service(&mut self, handle: i64, tid: i32, cmd: u32) -> i64 {
        openavm_binder_service_ioctl(
            handle,
            tid,
            cmd,
            8,
            std::ptr::from_mut(self).cast(),
            Some(read::<N>),
            Some(write::<N>),
        )
    }
}

extern "C" fn read<const N: usize>(
    opaque: *mut c_void,
    addr: u64,
    dst: *mut u8,
    len: usize,
) -> i32 {
    let start = addr as usize;
    // SAFETY: Guest::ioctl passes a live Guest for the duration of this callback.
    let guest = unsafe { &*opaque.cast::<Guest<N>>() };
    let Some(src) = guest.0.get(start..start.saturating_add(len)) else {
        return -14;
    };
    // SAFETY: Call::read_mem supplies a separate writable slice of len bytes.
    unsafe { std::ptr::copy_nonoverlapping(src.as_ptr(), dst, len) };
    0
}

extern "C" fn write<const N: usize>(
    opaque: *mut c_void,
    addr: u64,
    src: *const u8,
    len: usize,
) -> i32 {
    let start = addr as usize;
    // SAFETY: Guest::ioctl lends this Guest exclusively for synchronous copies.
    let guest = unsafe { &mut *opaque.cast::<Guest<N>>() };
    let Some(dst) = guest.0.get_mut(start..start.saturating_add(len)) else {
        return -14;
    };
    // SAFETY: Call::write_mem supplies a separate readable slice of len bytes.
    unsafe { std::ptr::copy_nonoverlapping(src, dst.as_mut_ptr(), len) };
    0
}

#[test]
fn android_bootstrap_and_private_manager() {
    let mut guest = Guest([0; 128]);
    let h = openavm_binder_open(4096, 7, 7, 1000);
    assert!(h > 0);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 8), 0);
    assert_eq!(u32_at(&guest.0, 8), 8);
    guest.0[8..12].copy_from_slice(&15u32.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_SET_MAX_THREADS, 8), 0);
    assert_eq!(guest.ioctl(h, BINDER_ENABLE_ONEWAY_SPAM_DETECTION, 8), 0);
    assert_eq!(openavm_binder_mmap(h, 0x10000, 1048576 - 8192, 1), 0);
    assert_eq!(guest.ioctl(h, BINDER_SET_CONTEXT_MGR_EXT, 120), EFAULT);
    guest.0[36..40].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_SET_CONTEXT_MGR_EXT, 32), 0);
    let h2 = openavm_binder_open(4096, 8, 8, 1000);
    assert_eq!(guest.ioctl(h2, BINDER_SET_CONTEXT_MGR, 8), -16);
    assert_eq!(openavm_binder_close(h), 0);
    assert_eq!(guest.ioctl(h2, BINDER_SET_CONTEXT_MGR, 8), 0);
    assert_eq!(openavm_binder_close(h2), 0);
    assert_eq!(openavm_binder_close(h2), EBADF);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 8), EBADF);
}

#[test]
fn mapping_and_guest_memory_are_checked() {
    assert_eq!(openavm_binder_open(8192, 9, 9, 1000), EINVAL);
    let h = openavm_binder_open(16384, 9, 9, 1000);
    assert!(h > 0);
    assert_eq!(openavm_binder_mmap(h, 4096, 16384, 1), EINVAL);
    assert_eq!(openavm_binder_mmap(h, 16384, 16384, 3), -1);
    assert_eq!(openavm_binder_mmap(h, 16384, 1048576 - 32768, 1), 0);
    assert_eq!(openavm_binder_mmap(h, 16384, 16384, 1), -16);
    let mut guest = Guest([0; 128]);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 127), EFAULT);
    assert_eq!(guest.ioctl(h, BINDER_SET_MAX_THREADS, u64::MAX), EFAULT);
    assert_eq!(guest.ioctl(h, BINDER_SET_MAX_THREADS, 0), EFAULT);
    assert_eq!(guest.ioctl(h, 0, 8), EOPNOTSUPP);
    assert_eq!(openavm_binder_close(h), 0);
}

#[test]
fn only_write_only_looper_commands_can_be_consumed() {
    let h = openavm_binder_open(4096, 10, 10, 1000);
    let mut guest = Guest([0; 128]);
    guest.0[8..16].copy_from_slice(&4u64.to_le_bytes());
    guest.0[24..32].copy_from_slice(&80u64.to_le_bytes());
    guest.0[80..84].copy_from_slice(&BC_TRANSACTION.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EOPNOTSUPP);
    assert_eq!(u64_at(&guest.0, 16), 0);
    guest.0[80..84].copy_from_slice(&BC_ENTER_LOOPER.to_le_bytes());
    guest.0[32..40].copy_from_slice(&8u64.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EOPNOTSUPP);
    guest.0[32..40].fill(0);
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), 0);
    assert_eq!(u64_at(&guest.0, 16), 4);
    assert_eq!(openavm_binder_close(h), 0);
}

#[test]
fn polling_requires_a_live_handle_and_a_successful_looper_command() {
    static ENTER: AtomicBool = AtomicBool::new(false);
    static READY: AtomicBool = AtomicBool::new(false);
    extern "C" fn notify(_: i64, action: i32) -> i32 {
        match action {
            ENTERED => ENTER.store(true, Ordering::Release),
            LOWER | RAISE => READY.store(action == RAISE, Ordering::Release),
            _ => return -1,
        }
        0
    }
    let h = openavm_binder_open(4096, 11, 11, 1000);
    assert_eq!(openavm_binder_subscribe(h, None), EINVAL);
    assert_eq!(openavm_binder_subscribe(h, Some(notify)), 0);
    assert_eq!(openavm_binder_subscribe(h, Some(notify)), EINVAL);
    let mut guest = Guest([0; 128]);
    guest.0[8..16].copy_from_slice(&4u64.to_le_bytes());
    guest.0[24..32].copy_from_slice(&80u64.to_le_bytes());
    guest.0[80..84].copy_from_slice(&BC_TRANSACTION.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EOPNOTSUPP);
    assert!(!ENTER.load(Ordering::Acquire));
    guest.0[80..84].copy_from_slice(&BC_ENTER_LOOPER.to_le_bytes());
    assert_eq!(
        openavm_binder_ioctl(
            h,
            BINDER_WRITE_READ,
            8,
            std::ptr::from_mut(&mut guest).cast(),
            Some(read::<128>),
            None,
        ),
        EFAULT
    );
    assert!(!ENTER.load(Ordering::Acquire));
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), 0);
    assert!(ENTER.load(Ordering::Acquire));
    // Exercise the adapter callback separately from AppOS's queue tests.
    assert_eq!(
        dispatch(|d| {
            d.levels.get(&h).ok_or(EBADF)?.raise();
            Ok(0)
        }),
        0
    );
    assert!(READY.load(Ordering::Acquire));
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 72), 0);
    assert!(!READY.load(Ordering::Acquire));
    assert_eq!(openavm_binder_close(h), 0);
    assert_eq!(openavm_binder_subscribe(h, Some(notify)), EBADF);
}

#[test]
fn read_only_idle_returns_eagain_without_consuming_a_command() {
    let h = openavm_binder_open(4096, 12, 12, 1000);
    let mut guest = Guest([0; 128]);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 72), 0);
    guest.0[32..40].copy_from_slice(&48u64.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EFAULT);
    guest.0[48..56].copy_from_slice(&80u64.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), -11);
    assert_eq!(u64_at(&guest.0, 40), 0);
    guest.0[32..40].copy_from_slice(&3u64.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EOPNOTSUPP);
    guest.0[32..40].copy_from_slice(&48u64.to_le_bytes());
    guest.0[48..56].copy_from_slice(&u64::MAX.to_le_bytes());
    assert_eq!(guest.ioctl(h, BINDER_WRITE_READ, 8), EFAULT);
    assert_eq!(openavm_binder_close(h), 0);
}

#[test]
fn broken_notifier_does_not_report_a_working_subscription() {
    extern "C" fn fail(_: i64, _: i32) -> i32 {
        -1
    }
    let h = openavm_binder_open(4096, 13, 13, 1000);
    assert_eq!(openavm_binder_subscribe(h, Some(fail)), 0);
    let mut guest = Guest([0; 128]);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 8), EIO);
    assert_eq!(openavm_binder_close(h), 0);
}

#[test]
fn service_region_clears_exactly_and_stops_after_a_write_error() {
    use appos_binder::BufferSpace;
    let mut bytes = vec![1u8; 9000];
    let failed = Arc::new(AtomicBool::new(false));
    {
        let mut region = Region {
            len: bytes.len(),
            failed: failed.clone(),
            store: |off: u64, data: &[u8]| {
                let start = off as usize;
                bytes[start..start + data.len()].copy_from_slice(data);
                Ok(())
            },
        };
        region.clear(1, 8998);
        assert!(!failed.load(Ordering::Acquire));
        region.write(8999, &[2, 2]);
        assert!(failed.load(Ordering::Acquire));
        region.write(0, &[3]);
    }
    assert_eq!((bytes[0], bytes[8999]), (1, 1));
    assert!(bytes[1..8999].iter().all(|v| *v == 0));
    let mut broken = Region {
        len: 4096,
        failed: Arc::new(AtomicBool::new(false)),
        store: |_: u64, _: &[u8]| Err(std::io::Error::other("simulated pwrite failure")),
    };
    broken.write(0, &[1]);
    assert!(broken.failed.load(Ordering::Acquire));
}

impl Guest<512> {
    fn transfer(&mut self, cmd: &[u8], receive: bool) {
        let fields = [
            cmd.len() as u64,
            0,
            64,
            if receive { 192 } else { 0 },
            0,
            256,
        ];
        for (chunk, word) in self.0[8..56].as_chunks_mut::<8>().0.iter_mut().zip(fields) {
            chunk.copy_from_slice(&word.to_le_bytes());
        }
        self.0[64..64 + cmd.len()].copy_from_slice(cmd);
    }

    fn received(&self, expected: u32) -> TxnData {
        let bytes = &self.0[256..256 + u64_at(&self.0, 40) as usize];
        assert_eq!(u32_at(bytes, 0), BR_NOOP);
        let mut pos = 4;
        loop {
            match u32_at(bytes, pos) {
                BR_TRANSACTION_COMPLETE => pos += 4,
                BR_INCREFS | BR_ACQUIRE => pos += 20,
                op => {
                    assert_eq!(op, expected);
                    return TxnData::decode(&bytes[pos + 4..]);
                }
            }
        }
    }
}

// All service tests share the broker's single service node and its role slots.
static SERVICES: Mutex<()> = Mutex::new(());

#[test]
fn private_hwbinder_devices_never_resolve_the_framework_manager() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    extern "C" fn notify(_: i64, action: i32) -> i32 {
        i32::from(!matches!(action, LOWER | RAISE))
    }
    for uid in [0, 1000, 9999] {
        assert_eq!(openavm_hwbinder_open(4096, 72, 72, uid), EPERM);
    }
    for uid in [0, 1017, 9999] {
        assert_eq!(openavm_flinger_hwbinder_open(4096, 74, 74, uid), EPERM);
        assert_eq!(openavm_server_hwbinder_open(4096, 76, 76, uid), EPERM);
    }
    assert_eq!(openavm_hwbinder_open(8192, 72, 72, 1017), EINVAL);
    assert_eq!(openavm_hwbinder_open(4096, 0, 72, 1017), EINVAL);
    let mut sm = Service::new(71, 1000, 1, None);
    assert_eq!(sm.mem.service(sm.handle, 71, BINDER_SET_CONTEXT_MGR), 0);
    for page in [4096, 16384] {
        let h = openavm_hwbinder_open(page, 72, 72, 1017);
        assert!(h > 0);
        assert_eq!(openavm_hwbinder_open(page, 73, 73, 1017), EPERM);
        let ks = Service::new(72, 1017, 3, None);
        let sf = openavm_flinger_hwbinder_open(page, 74, 74, 1000);
        assert!(sf > 0);
        assert_eq!(openavm_flinger_hwbinder_open(page, 75, 75, 1000), EPERM);
        let server = openavm_server_hwbinder_open(page, 76, 76, 1000);
        assert!(server > 0);
        assert_eq!(openavm_server_hwbinder_open(page, 77, 77, 1000), EPERM);
        for h in [server, sf, h] {
            let mut hw = Guest([0; 512]);
            assert_eq!(openavm_binder_subscribe(h, Some(notify)), 0);
            assert_eq!(hw.ioctl(h, BINDER_VERSION, 8), 0);
            assert_eq!(u32_at(&hw.0, 8), 8);
            assert_eq!(hw.service(h, 72, BINDER_VERSION), EPERM);
            assert_eq!(hw.ioctl(h, BINDER_WRITE_READ, 8), EINVAL);
            assert_eq!(
                dispatch(|d| map_service(d, h, 4096, 4096, |_, _| Ok(()))),
                EPERM
            );
            assert_eq!(openavm_binder_mmap(h, 16384, 16384, 1), 0);
            assert_eq!(hw.ioctl(h, BINDER_SET_CONTEXT_MGR, 8), EPERM);
            assert_eq!(hw.ioctl(h, BINDER_SET_CONTEXT_MGR_EXT, 8), EPERM);
            for (target, expected) in [(0, BR_DEAD_REPLY), (1, BR_FAILED_REPLY)] {
                let tx = TxnData {
                    target,
                    code: 0x5f50_4e47, // PING_TRANSACTION
                    ..TxnData::default()
                };
                hw.transfer(
                    &[BC_TRANSACTION.to_le_bytes().as_slice(), &tx.encode()].concat(),
                    true,
                );
                assert_eq!(hw.ioctl(h, BINDER_WRITE_READ, 8), 0);
                assert_eq!(u64_at(&hw.0, 40), 8);
                assert_eq!(u32_at(&hw.0, 256), BR_NOOP);
                assert_eq!(u32_at(&hw.0, 260), expected);
            }
            assert_eq!(openavm_binder_close(h), 0);
            assert_eq!(hw.ioctl(h, BINDER_VERSION, 8), EBADF);
        }
        assert_eq!(openavm_binder_close(ks.handle), 0);
    }
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn system_server_hwbinder_lifetime_is_separate_from_its_framework_handle() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut server = Service::new(76, 1000, 7, None);
    assert_eq!(openavm_server_hwbinder_open(4096, 76, 0, 1000), EINVAL);
    let hw = openavm_server_hwbinder_open(4096, 76, 78, 1000);
    assert!(hw > 0);
    assert_eq!(openavm_server_hwbinder_open(4096, 76, 79, 1000), EPERM);
    assert_eq!(server.mem.service(hw, 78, BINDER_VERSION), EPERM);
    assert_eq!(server.mem.ioctl(server.handle, BINDER_VERSION, 8), EPERM);
    assert_eq!(openavm_binder_close(hw), 0);
    assert_eq!(server.mem.service(server.handle, 76, BINDER_VERSION), 0);
    let reopened = openavm_server_hwbinder_open(4096, 76, 79, 1000);
    assert!(reopened > 0);
    assert_eq!(server.mem.ioctl(hw, BINDER_VERSION, 8), EBADF);
    assert_eq!(openavm_binder_close(server.handle), 0);
    assert_eq!(server.mem.ioctl(reopened, BINDER_VERSION, 8), 0);
    assert_eq!(openavm_binder_close(reopened), 0);
    Ok(())
}

fn mapped_area(handle: i64) -> Arc<Mutex<Vec<u8>>> {
    let bytes = Arc::new(Mutex::new(vec![0; 4096]));
    let dst = bytes.clone();
    assert_eq!(
        dispatch(|d| map_service(d, handle, 4096, 4096, move |off, data| {
            let mut area = dst.lock().map_err(|_| std::io::Error::other("lock"))?;
            area[off as usize..off as usize + data.len()].copy_from_slice(data);
            Ok(())
        })),
        0
    );
    bytes
}

#[test]
fn service_roles_cannot_use_the_diagnostic_node_or_unmapped_transactions() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    for (uid, role) in [
        (0, 1),
        (1000, 2),
        (1000, 0),
        (0, 3),
        (1000, 3),
        (1017, 1),
        (1017, 2),
        (0, 4),
        (1000, 4),
        (1017, 4),
        (1017, 5),
        (9999, 1),
        (9999, 2),
        (9999, 3),
        (9999, 5),
        (0, 7),
        (1017, 7),
        (9999, 7),
        (0, 8),
        (1017, 8),
        (0, 9),
        (1017, 9),
        (0, 10),
        (1017, 10),
        (9999, 10),
        (0, 11),
        (1017, 11),
        (9999, 11),
        (1000, 12),
    ] {
        assert_eq!(openavm_binder_service_open(4096, 14, 14, uid, role), EPERM);
    }
    let h = openavm_binder_service_open(4096, 14, 14, 0, 2);
    assert_eq!(openavm_binder_service_open(4096, 14, 15, 0, 2), EPERM);
    assert_eq!(openavm_binder_service_open(4096, 14, 14, 1017, 3), EPERM);
    assert_eq!(openavm_binder_service_open(16384, 16, 16, 1017, 3), EPERM);
    let keystore = openavm_binder_service_open(4096, 16, 16, 1017, 3);
    assert!(keystore > 0);
    assert_eq!(openavm_binder_service_open(4096, 17, 17, 1017, 3), EPERM);
    assert_eq!(openavm_binder_service_open(4096, 16, 16, 9999, 4), EPERM);
    let keymint = openavm_binder_service_open(4096, 17, 17, 9999, 4);
    assert!(keymint > 0);
    assert_eq!(openavm_binder_service_open(4096, 18, 18, 9999, 4), EPERM);
    let diagnostic = openavm_binder_open(4096, 15, 15, 0);
    assert!(h > 0 && diagnostic > 0);
    let mut guest = Guest([0; 512]);
    assert_eq!(guest.ioctl(h, BINDER_VERSION, 8), EPERM);
    assert_eq!(guest.service(diagnostic, 15, BINDER_VERSION), EPERM);
    assert_eq!(guest.service(h, 14, BINDER_VERSION), 0);
    assert_eq!(guest.service(h, 0, BINDER_VERSION), EINVAL);
    assert_eq!(guest.service(h, 14, BINDER_SET_CONTEXT_MGR_EXT), EPERM);
    assert_eq!(guest.service(h, 14, BINDER_SET_CONTEXT_MGR), EPERM);
    assert_eq!(
        guest.service(keystore, 16, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    assert_eq!(guest.service(keystore, 16, BINDER_SET_CONTEXT_MGR), EPERM);
    assert_eq!(guest.ioctl(keystore, BINDER_VERSION, 8), EPERM);
    assert_eq!(
        guest.service(keymint, 17, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    assert_eq!(guest.service(keymint, 17, BINDER_SET_CONTEXT_MGR), EPERM);
    assert_eq!(guest.ioctl(keymint, BINDER_VERSION, 8), EPERM);
    assert_eq!(guest.service(h, 14, BINDER_FREEZE), EOPNOTSUPP);
    guest.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(guest.service(h, 14, BINDER_WRITE_READ), EINVAL);
    assert_eq!(guest.service(keystore, 16, BINDER_WRITE_READ), EINVAL);
    assert_eq!(guest.service(keymint, 17, BINDER_WRITE_READ), EINVAL);
    assert_eq!(openavm_binder_mmap(h, 4096, 4096, 1), EPERM);
    let map = |handle, base, len| dispatch(|d| map_service(d, handle, base, len, |_, _| Ok(())));
    assert_eq!(map(diagnostic, 4096, 4096), EPERM);
    for (base, len) in [
        (0, 4096),
        (1, 4096),
        (4096, 0),
        (4096, 4097),
        (4096, MAX_AREA as u64 + 4096),
        (u64::MAX - 4095, 4096),
    ] {
        assert_eq!(map(h, base, len), EINVAL);
    }
    assert_eq!(map(h, 4096, 4096), 0);
    assert_eq!(map(h, 4096, 4096), -16);
    guest.0[16..24].copy_from_slice(&8u64.to_le_bytes());
    assert_eq!(guest.service(h, 14, BINDER_WRITE_READ), EINVAL);
    assert_eq!(openavm_binder_close(diagnostic), 0);
    assert_eq!(openavm_binder_close(keymint), 0);
    assert_eq!(openavm_binder_close(keystore), 0);
    assert_eq!(openavm_binder_close(h), 0);
    assert_eq!(guest.service(h, 14, BINDER_VERSION), EBADF);
    Ok(())
}

#[test]
fn service_transaction_delivers_context_then_retries_only_the_read() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    static ENTER: AtomicBool = AtomicBool::new(false);
    static READY: AtomicBool = AtomicBool::new(false);
    static CLIENT_READY: AtomicBool = AtomicBool::new(false);
    extern "C" fn notify_client(_: i64, action: i32) -> i32 {
        CLIENT_READY.store(action == RAISE, Ordering::Release);
        0
    }
    extern "C" fn notify(_: i64, action: i32) -> i32 {
        match action {
            ENTERED => ENTER.store(true, Ordering::Release),
            LOWER | RAISE => READY.store(action == RAISE, Ordering::Release),
            _ => return -1,
        }
        0
    }
    let manager = openavm_binder_service_open(4096, 31, 31, 1000, 1);
    let client = openavm_binder_service_open(4096, 32, 32, 0, 2);
    assert!(manager > 0 && client > 0);
    assert_eq!(openavm_binder_subscribe(manager, Some(notify)), 0);
    assert_eq!(openavm_binder_subscribe(client, Some(notify_client)), 0);
    let received = mapped_area(manager);
    let reply = mapped_area(client);
    let mut sm = Guest([0; 512]);
    let mut app = Guest([0; 512]);
    sm.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(sm.service(manager, 31, BINDER_SET_CONTEXT_MGR_EXT), 0);
    sm.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.service(manager, 31, BINDER_WRITE_READ), 0);
    assert!(ENTER.load(Ordering::Acquire));
    assert_eq!(app.service(client, 42, BINDER_VERSION), 0);
    let tx = TxnData {
        code: 7,
        data_size: 3,
        buffer: 200,
        ..TxnData::default()
    };
    let command = |op: u32| [op.to_le_bytes().as_slice(), &tx.encode()].concat();
    app.0[200..203].copy_from_slice(b"rpc");
    app.transfer(&command(BC_TRANSACTION), true);
    assert_eq!(app.service(client, 42, BINDER_WRITE_READ), -11);
    assert_eq!(u64_at(&app.0, 16), 68);
    assert_eq!(u64_at(&app.0, 40), 0);
    assert!(READY.load(Ordering::Acquire));
    sm.transfer(&[], true);
    assert_eq!(sm.service(manager, 31, BINDER_WRITE_READ), 0);
    assert_eq!(u32_at(&sm.0, 260), BR_TRANSACTION_SEC_CTX);
    let request = TxnData::decode(&sm.0[264..328]);
    assert_eq!(
        (request.sender_pid, request.sender_euid, request.code),
        (32, 0, 7)
    );
    {
        let map = received.lock().map_err(|_| EIO)?;
        let start = (request.buffer - 4096) as usize;
        assert_eq!(&map[start..start + 3], b"rpc");
        let ctx = (u64_at(&sm.0, 328) - 4096) as usize;
        let label = b"u:r:apexd:s0\0";
        assert_eq!(&map[ctx..ctx + label.len()], label);
    }
    sm.0[200..203].copy_from_slice(b"ack");
    sm.transfer(&command(BC_REPLY), false);
    assert!(!CLIENT_READY.load(Ordering::Acquire));
    assert_eq!(sm.service(manager, 31, BINDER_WRITE_READ), 0);
    assert!(CLIENT_READY.load(Ordering::Acquire));
    // Retrying the same BWR must skip the already committed transaction.
    app.0[64..132].fill(0xff);
    assert_eq!(app.service(client, 42, BINDER_WRITE_READ), 0);
    assert!(!CLIENT_READY.load(Ordering::Acquire));
    assert_eq!(u32_at(&app.0, 260), BR_TRANSACTION_COMPLETE);
    assert_eq!(u32_at(&app.0, 264), BR_REPLY);
    let response = TxnData::decode(&app.0[268..332]);
    let offset = (response.buffer - 4096) as usize;
    assert_eq!(&reply.lock().map_err(|_| EIO)?[offset..offset + 3], b"ack");
    assert_eq!(openavm_binder_close(client), 0);
    assert_eq!(openavm_binder_close(manager), 0);
    Ok(())
}

struct Service {
    id: i32,
    handle: i64,
    mem: Guest<512>,
    area: Arc<Mutex<Vec<u8>>>,
}

impl Service {
    fn new(id: i32, uid: u32, role: i32, notify: Option<Notify>) -> Self {
        let handle = openavm_binder_service_open(4096, id, id, uid, role);
        assert!(handle > 0);
        if notify.is_some() {
            assert_eq!(openavm_binder_subscribe(handle, notify), 0);
        }
        let mut mem = Guest([0; 512]);
        assert_eq!(mem.service(handle, id, BINDER_VERSION), 0);
        Self {
            id,
            handle,
            mem,
            area: mapped_area(handle),
        }
    }

    fn io(&mut self) -> i64 {
        self.mem.service(self.handle, self.id, BINDER_WRITE_READ)
    }

    fn send(&mut self, op: u32, tx: TxnData) -> i64 {
        let mut bytes = [op.to_le_bytes().as_slice(), &tx.encode()].concat();
        if op == BC_TRANSACTION_SG {
            bytes.extend_from_slice(&0u64.to_le_bytes());
        }
        self.mem.transfer(&bytes, op != BC_REPLY);
        self.io()
    }

    fn read(&mut self, op: u32) -> TxnData {
        // Completion of a reply containing a local object may be accompanied
        // by its strong and weak reference notifications, before process work.
        for _ in 0..3 {
            self.mem.transfer(&[], true);
            assert_eq!(self.io(), 0);
            let len = u64_at(&self.mem.0, 40) as usize;
            let bytes = &self.mem.0[256..256 + len];
            assert_eq!(u32_at(bytes, 0), BR_NOOP);
            let mut pos = 4;
            while pos < len {
                match u32_at(bytes, pos) {
                    BR_TRANSACTION_COMPLETE => pos += 4,
                    BR_INCREFS | BR_ACQUIRE => pos += 20,
                    _ => return self.mem.received(op),
                }
            }
            assert_eq!(pos, len);
        }
        panic!("missing Binder transaction after reply notifications");
    }

    fn object(&mut self, handle: Option<u64>) -> TxnData {
        let ty = if handle.is_some() {
            BINDER_TYPE_HANDLE
        } else {
            BINDER_TYPE_BINDER
        };
        self.mem.0[200..240].fill(0);
        self.mem.0[200..204].copy_from_slice(&ty.to_le_bytes());
        self.mem.0[208..216].copy_from_slice(&handle.unwrap_or(0x5100).to_le_bytes());
        if handle.is_none() {
            self.mem.0[216..224].copy_from_slice(&0x5200u64.to_le_bytes());
        }
        TxnData {
            buffer: 200,
            data_size: SIZE_FLAT as u64,
            offsets: 232,
            offsets_size: 8,
            ..TxnData::default()
        }
    }

    fn translated(&self, tx: TxnData) -> Result<u64, i64> {
        self.translated_at(tx, 0)
    }

    fn translated_at(&self, tx: TxnData, offset: usize) -> Result<u64, i64> {
        let area = self.area.lock().map_err(|_| EIO)?;
        assert_eq!(
            (tx.data_size, tx.offsets_size),
            ((SIZE_FLAT + offset) as u64, 8)
        );
        assert_eq!(u64_at(&area, (tx.offsets - 4096) as usize), offset as u64);
        let start = (tx.buffer - 4096) as usize + offset;
        let data = &area[start..start + SIZE_FLAT];
        assert_eq!(u32_at(data, 0), BINDER_TYPE_HANDLE);
        assert_ne!(u64_at(data, 8), 0);
        assert_eq!(u64_at(data, 16), 0);
        Ok(u64_at(data, 8))
    }

    fn denied(&mut self, op: u32, tx: TxnData) {
        assert_eq!(self.send(op, tx), 0);
        assert_eq!(u32_at(&self.mem.0, 260), BR_FAILED_REPLY);
        assert_eq!(
            self.mem
                .service(self.handle, self.id, BINDER_GET_EXTENDED_ERROR),
            0
        );
        assert_eq!(u32_at(&self.mem.0, 16) as i32, EPERM as i32);
    }

    fn publish(&mut self, sm: &mut Service, uid: u32, label: &[u8]) -> Result<u64, i64> {
        let object = self.object(None);
        assert_eq!(self.send(BC_TRANSACTION, object), -11);
        let request = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!((request.sender_pid, request.sender_euid), (self.id, uid));
        let end = 256 + u64_at(&sm.mem.0, 40) as usize;
        let ctx = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
        assert_eq!(
            &sm.area.lock().map_err(|_| EIO)?[ctx..ctx + label.len()],
            label
        );
        let reference = sm.translated(request)?;
        assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(self.io(), 0);
        assert_eq!(self.mem.received(BR_REPLY).sender_euid, 1000);
        Ok(reference)
    }

    fn lookup(&mut self, sm: &mut Service, reference: u64) -> Result<u64, i64> {
        assert_eq!(self.send(BC_TRANSACTION, TxnData::default()), -11);
        assert_eq!(sm.read(BR_TRANSACTION_SEC_CTX).sender_pid, self.id);
        let transfer = sm.object(Some(reference));
        assert_eq!(sm.send(BC_REPLY, transfer), 0);
        assert_eq!(self.io(), 0);
        self.translated(self.mem.received(BR_REPLY))
    }

    fn aidl(&mut self, target: u64, code: u32, names: &[&str]) -> TxnData {
        let mut buf = vec![0; 8];
        buf.extend_from_slice(&0x5359_5354u32.to_le_bytes());
        for name in names {
            buf.extend_from_slice(&(name.len() as u32).to_le_bytes());
            for unit in name.encode_utf16().chain([0]) {
                buf.extend_from_slice(&unit.to_le_bytes());
            }
            buf.resize(buf.len().next_multiple_of(4), 0);
        }
        self.mem.0[144..144 + buf.len()].copy_from_slice(&buf);
        TxnData {
            target,
            code,
            buffer: 144,
            data_size: buf.len() as u64,
            ..TxnData::default()
        }
    }

    fn aidl_object(&mut self, handle: Option<u64>) -> TxnData {
        let mut tx = self.object(handle);
        tx.buffer -= 4;
        tx.data_size += 4;
        self.mem.0[196..200].fill(0);
        self.mem.0[232..240].copy_from_slice(&4u64.to_le_bytes());
        tx
    }

    fn create_display_connection(&mut self, target: u64) -> TxnData {
        let mut tx = self.aidl(target, 2, &["android.gui.ISurfaceComposer"]);
        assert_eq!(tx.data_size, 76);
        let at = (tx.buffer + tx.data_size) as usize;
        let args = &mut self.mem.0[at..at + 32];
        args.fill(0);
        args[..4].copy_from_slice(&7u32.to_le_bytes());
        args[4..8].copy_from_slice(&BINDER_TYPE_BINDER.to_le_bytes());
        args[8..12].copy_from_slice(&0x13u32.to_le_bytes());
        tx.data_size += args.len() as u64;
        tx.flags = TF_ACCEPT_FDS;
        tx
    }

    fn display_by_id(&mut self, target: u64, code: u32, id: u64) -> TxnData {
        let mut tx = self.aidl(target, code, &["android.gui.ISurfaceComposer"]);
        let at = (tx.buffer + tx.data_size) as usize;
        self.mem.0[at..at + 8].copy_from_slice(&id.to_le_bytes());
        tx.data_size += 8;
        tx
    }

    fn display_specs(&mut self, target: u64, token: u64) -> TxnData {
        let mut tx = self.aidl(target, 50, &["android.gui.ISurfaceComposer"]);
        let at = (tx.buffer + tx.data_size) as usize;
        let obj = &mut self.mem.0[at..at + SIZE_FLAT + 4];
        obj.fill(0);
        obj[..4].copy_from_slice(&BINDER_TYPE_HANDLE.to_le_bytes());
        obj[4] = 0x13;
        obj[8..16].copy_from_slice(&token.to_le_bytes());
        obj[SIZE_FLAT] = 12;
        self.mem.0[480..488].copy_from_slice(&tx.data_size.to_le_bytes());
        tx.offsets = 480;
        tx.offsets_size = 8;
        tx.data_size += (SIZE_FLAT + 4) as u64;
        tx.flags = TF_ACCEPT_FDS;
        tx
    }

    fn brightness_support(&mut self, target: u64, token: u64) -> TxnData {
        let mut call = self.display_specs(target, token);
        call.code = 54;
        call
    }

    fn allocate2(&mut self, target: u64) -> TxnData {
        let mut tx = self.aidl(
            target,
            2,
            &["android.hardware.graphics.allocator.IAllocator"],
        );
        assert_eq!(tx.data_size, 112);
        let at = (tx.buffer + tx.data_size) as usize;
        let args = linear_args();
        self.mem.0[at..at + args.len()].copy_from_slice(&args);
        tx.data_size += args.len() as u64;
        tx.flags = TF_ACCEPT_FDS;
        tx
    }

    fn add_service(&mut self) -> TxnData {
        self.add_named_service("activity", 0x5100)
    }

    fn add_named_service(&mut self, name: &str, ptr: u64) -> TxnData {
        let mut tx = self.aidl(0, 5, &["android.os.IServiceManager", name]);
        let at = (tx.buffer + tx.data_size) as usize;
        let obj = &mut self.mem.0[at..at + SIZE_FLAT + 12];
        obj.fill(0);
        obj[..4].copy_from_slice(&BINDER_TYPE_BINDER.to_le_bytes());
        obj[8..16].copy_from_slice(&ptr.to_le_bytes());
        obj[16..24].copy_from_slice(&0x5200u64.to_le_bytes());
        tx.offsets = 480;
        tx.offsets_size = 8;
        self.mem.0[480..488].copy_from_slice(&tx.data_size.to_le_bytes());
        tx.data_size += SIZE_FLAT as u64 + 12;
        tx
    }
}

#[test]
fn accepting_fds_does_not_turn_a_service_lookup_into_a_buffer_channel() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(171, 1000, 1, None);
    let mut server = Service::new(172, 1000, 7, None);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    for name in [
        "SurfaceFlingerAIDL",
        "apexservice",
        "android.system.suspend.ISystemSuspend/default",
    ] {
        // Even lookups that can receive a Binder handle must reject a file
        // at the same parcel offset. No real host descriptor is used.
        let mut call = server.aidl(0, 2, &["android.os.IServiceManager", name]);
        call.flags = TF_ACCEPT_FDS;
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(None);
        let at = (reply.buffer + u64_at(&sm.mem.0, reply.offsets as usize)) as usize;
        sm.mem.0[at..at + SIZE_FLAT].fill(0);
        sm.mem.0[at..at + 4].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
        // A rejected reply must not poison the next plain lookup.
        let plain = server.aidl(0, 2, &["android.os.IServiceManager", name]);
        assert_eq!(server.send(BC_TRANSACTION, plain), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(server.io(), 0);
        server.mem.received(BR_REPLY);
    }
    assert_eq!(openavm_binder_close(server.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn mapper_apex_query_is_plain_synchronous_and_graphics_only() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(201, 1000, 1, None);
    let mut sf = Service::new(202, 1000, 9, None);
    let mut server = Service::new(203, 1000, 7, None);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let mgr = "android.os.IServiceManager";
    let name = "mapper/minigbm";
    let forged = server.aidl(0, 11, &[mgr, name]);
    server.denied(BC_TRANSACTION, forged);
    for names in [
        &[mgr, "mapper/minigbmX"][..],
        &[mgr, "mapper/default"],
        &["other", name],
        &[mgr, name, ""],
    ] {
        let wrong = sf.aidl(0, 11, names);
        sf.denied(BC_TRANSACTION, wrong);
    }
    let mut oneway = sf.aidl(0, 11, &[mgr, name]);
    oneway.flags = TF_ONE_WAY;
    sf.denied(BC_TRANSACTION, oneway);
    // SYST, both String16 terminators and both alignment paddings.
    for at in [8, 68, 70, 104, 106] {
        let bad = sf.aidl(0, 11, &[mgr, name]);
        sf.mem.0[bad.buffer as usize + at] ^= 1;
        sf.denied(BC_TRANSACTION, bad);
    }
    for code in [9, 11] {
        let call = sf.aidl(0, code, &[mgr, name]);
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        let request = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!((request.sender_pid, request.code), (sf.id, code));
        // EX_NONE followed by isDeclared=true or absent optional APEX name.
        sm.mem.0[144..148].fill(0);
        sm.mem.0[148..152].copy_from_slice(&(if code == 9 { 1i32 } else { -1 }).to_le_bytes());
        let reply = TxnData {
            buffer: 144,
            data_size: 8,
            ..TxnData::default()
        };
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(sf.io(), 0);
        let received = sf.mem.received(BR_REPLY);
        let at = (received.buffer - 4096) as usize;
        assert_eq!(received.data_size, 8);
        assert_eq!(
            &sf.area.lock().map_err(|_| EIO)?[at..at + 8],
            &sm.mem.0[144..152]
        );
    }
    for h in [sf.handle, server.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

fn linear_args() -> [u8; 180] {
    let mut args = [0; 180];
    for (at, v) in [
        (0, 1u32),
        (4, 172),
        (8, 128),
        (140, 64),
        (144, 64),
        (148, 1),
        (152, 1),
        (156, 0x300),
        (176, 1),
    ] {
        args[at..at + 4].copy_from_slice(&v.to_le_bytes());
    }
    args[12..15].copy_from_slice(b"RGB");
    args
}

#[test]
fn allocate2_only_accepts_one_bounded_unprotected_linear_descriptor() {
    let args = linear_args();
    for n in 0..args.len() {
        assert!(!linear_allocation(&args[..n]));
    }
    assert!(!linear_allocation(&[&args[..], &[0; 4]].concat()));
    for (at, v) in [
        (0, 0u32),
        (4, 168),
        (4, 176),
        (8, 129),
        (140, 0),
        (140, 1025),
        (144, 0),
        (144, 1025),
        (144, u32::MAX),
        (148, 0),
        (148, 2),
        (152, 0),
        (152, 3),
        (152, 22),
        (156, 0),
        (156, 0x101),
        (156, 0x110),
        (156, 0x4100),
        (156, 0x80000000),
        (160, 1),
        (164, 1),
        (168, 1),
        (172, 1),
        (176, 0),
        (176, 2),
    ] {
        let mut bad = args;
        bad[at..at + 4].copy_from_slice(&v.to_le_bytes());
        assert!(!linear_allocation(&bad), "offset {at} allowed {v}");
    }
    let mut bad = args;
    bad[12..140].fill(b'X');
    assert!(!linear_allocation(&bad));
    bad[12] = 0x80;
    bad[139] = 0;
    assert!(!linear_allocation(&bad));
    for (format, usage) in [(1u32, 0x33u32), (2, 0x100), (4, 0x900), (5, 0x1300)] {
        let mut valid = args;
        valid[140..144].copy_from_slice(&1024u32.to_le_bytes());
        valid[152..156].copy_from_slice(&format.to_le_bytes());
        valid[156..160].copy_from_slice(&usage.to_le_bytes());
        assert!(linear_allocation(&valid));
    }
}

#[test]
fn allocator_is_only_available_to_graphics_clients_after_strict_void_publication() -> Result<(), i64>
{
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(191, 1000, 1, None);
    let mut sf = Service::new(192, 1000, 9, None);
    let mut hal = Service::new(193, 1000, 10, None);
    let mut server = Service::new(194, 1000, 7, None);
    assert_eq!(openavm_binder_service_open(4096, 195, 195, 1000, 10), EPERM);
    assert_eq!(
        hal.mem
            .service(hal.handle, hal.id, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);

    let mgr = "android.os.IServiceManager";
    let name = "android.hardware.graphics.allocator.IAllocator/default";
    for peer in [&mut sf, &mut server] {
        let forged = peer.add_named_service(name, 0x5200);
        peer.denied(BC_TRANSACTION, forged);
    }
    let wrong = hal.add_named_service("SurfaceFlingerAIDL", 0x5300);
    hal.denied(BC_TRANSACTION, wrong);
    let lookup = hal.aidl(0, 2, &[mgr, name]);
    hal.denied(BC_TRANSACTION, lookup);
    let mut refs = Vec::new();
    for (ptr, status, size) in [(0x5400, -1i32, 4), (0x5500, 0, 8), (0x5600, 0, 4)] {
        let call = hal.add_named_service(name, ptr);
        assert_eq!(hal.send(BC_TRANSACTION, call), -11);
        let mut req = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!(
            (req.sender_pid, req.sender_euid, req.code),
            (hal.id, 1000, 5)
        );
        let end = 256 + u64_at(&sm.mem.0, 40) as usize;
        let ctx = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
        let label = b"u:r:hal_graphics_allocator_default:s0\0";
        assert_eq!(
            &sm.area.lock().map_err(|_| EIO)?[ctx..ctx + label.len()],
            label
        );
        req.data_size -= 12;
        refs.push(sm.translated_at(req, call.data_size as usize - SIZE_FLAT - 12)?);
        sm.mem.0[144..152].fill(0);
        sm.mem.0[144..148].copy_from_slice(&status.to_le_bytes());
        let reply = TxnData {
            data_size: size,
            buffer: 144,
            ..TxnData::default()
        };
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(hal.io(), 0);
        hal.mem.received(BR_REPLY);
    }
    // The vendor domain allows manager replies only, not reverse calls.
    sm.mem.transfer(&[], true);
    assert_eq!(sm.io(), 0);
    assert_eq!(u32_at(&sm.mem.0, 260), BR_TRANSACTION_COMPLETE);
    let reverse = sm.aidl(
        refs[2],
        4,
        &["android.hardware.graphics.allocator.IAllocator"],
    );
    sm.denied(BC_TRANSACTION, reverse);
    for (client, code, query, index) in [
        (false, 2, name, 2),
        (true, 2, name, 0),
        (true, 2, name, 1),
        (true, 9, name, 2),
        (true, 11, "mapper/minigbm", 2),
        (true, 2, "display", 2),
    ] {
        let peer = if client { &mut sf } else { &mut server };
        let call = peer.aidl(0, code, &[mgr, query]);
        assert_eq!(peer.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(Some(refs[index]));
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(peer.io(), 0);
        assert_eq!(u32_at(&peer.mem.0, 264), BR_FAILED_REPLY);
    }
    let call = sf.aidl(0, 2, &[mgr, name]);
    assert_eq!(sf.send(BC_TRANSACTION, call), -11);
    sm.read(BR_TRANSACTION_SEC_CTX);
    let reply = sm.aidl_object(Some(refs[2]));
    assert_eq!(sm.send(BC_REPLY, reply), 0);
    assert_eq!(sf.io(), 0);
    let handle = sf.translated_at(sf.mem.received(BR_REPLY), 4)?;
    let iface = "android.hardware.graphics.allocator.IAllocator";
    for code in [1, 2, 3, 5, 6, 11] {
        let invalid = sf.aidl(handle, code, &[iface]);
        sf.denied(BC_TRANSACTION, invalid);
    }
    let wrong = sf.aidl(handle, 4, &["other"]);
    sf.denied(BC_TRANSACTION, wrong);
    let mut oneway = sf.aidl(handle, 4, &[iface]);
    oneway.flags = TF_ONE_WAY;
    sf.denied(BC_TRANSACTION, oneway);
    hal.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(hal.io(), 0);
    for code in [u32::from_be_bytes(*b"_NTF"), 0xff_ffff, 0xff_fffe, 4, 3] {
        let mut call = sf.aidl(handle, code, &[iface]);
        if code == u32::from_be_bytes(*b"_NTF") {
            call.data_size = 0;
        } else if code == 3 {
            let at = (call.buffer + call.data_size) as usize;
            let args = &mut sf.mem.0[at..at + 176];
            args.fill(0);
            args[..4].copy_from_slice(&1u32.to_le_bytes());
            args[4..8].copy_from_slice(&172u32.to_le_bytes());
            args[8..12].copy_from_slice(&128u32.to_le_bytes());
            call.data_size += 176;
        }
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        let req = hal.read(BR_TRANSACTION);
        assert_eq!(
            (req.target, req.sender_pid, req.code),
            (0x5600, sf.id, code)
        );
        assert_eq!(hal.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(sf.io(), 0);
        sf.mem.received(BR_REPLY);
    }
    let mut asynchronous = sf.allocate2(handle);
    asynchronous.flags |= TF_ONE_WAY;
    sf.denied(BC_TRANSACTION, asynchronous);
    let wrong_target = sf.allocate2(0);
    sf.denied(BC_TRANSACTION, wrong_target);
    for at in [8, 16, 110, 111] {
        let corrupt = sf.allocate2(handle);
        sf.mem.0[corrupt.buffer as usize + at] ^= 1;
        sf.denied(BC_TRANSACTION, corrupt);
    }
    // TF_ACCEPT_FDS alone cannot authorize a binder or an arbitrary FD.
    for object in [Some(BINDER_TYPE_BINDER), Some(BINDER_TYPE_FD), None] {
        let call = sf.allocate2(handle);
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        let req = hal.read(BR_TRANSACTION);
        assert_eq!(
            (req.sender_pid, req.target, req.code, req.data_size),
            (sf.id, 0x5600, 2, 292)
        );
        if let Some(ty) = object {
            let reply = hal.aidl_object(None);
            hal.mem.0[200..204].copy_from_slice(&ty.to_le_bytes());
            assert_eq!(hal.send(BC_REPLY, reply), 0);
            assert_eq!(sf.io(), 0);
            assert_eq!(u32_at(&sf.mem.0, 264), BR_FAILED_REPLY);
        } else {
            hal.mem.0[144..148].copy_from_slice(&(-8i32).to_le_bytes());
            let exception = TxnData {
                data_size: 4,
                buffer: 144,
                ..TxnData::default()
            };
            assert_eq!(hal.send(BC_REPLY, exception), 0);
            sf.read(BR_REPLY);
        }
    }
    graphics::check_allocation_route(&mut sf, &mut hal, handle)?;
    for h in [hal.handle, sf.handle, server.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

#[test]
fn composer_before_registration_can_resolve_only_allocator_and_mapper() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(231, 1000, 1, None);
    let mut hwc = Service::new(232, 1000, 11, None);
    let mut hal = Service::new(233, 1000, 10, None);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    for peer in [&mut sm, &mut hal] {
        peer.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
        assert_eq!(peer.io(), 0);
    }
    let mgr = "android.os.IServiceManager";
    let mapper = "mapper/minigbm";
    let name = "android.hardware.graphics.allocator.IAllocator/default";
    let iface = "android.hardware.graphics.allocator.IAllocator";
    let register = hal.add_named_service(name, 0x6600);
    assert_eq!(hal.send(BC_TRANSACTION, register), -11);
    let mut add = sm.read(BR_TRANSACTION_SEC_CTX);
    add.data_size -= 12;
    let reference = sm.translated_at(add, add.data_size as usize - SIZE_FLAT)?;
    sm.mem.0[144..148].fill(0);
    let ok = TxnData {
        buffer: 144,
        data_size: 4,
        ..TxnData::default()
    };
    assert_eq!(sm.send(BC_REPLY, ok), 0);
    hal.read(BR_REPLY);
    for (code, query) in [
        (9, "android.hardware.graphics.allocator.IAllocator/other"),
        (1, "SurfaceFlinger"),
        (2, "android.hardware.graphics.composer3.IComposer/default"),
        (2, mapper),
        (9, "mapper/default"),
        (11, "mapper/minigbmX"),
        (11, name),
        (7, name),
        (10, name),
    ] {
        let call = hwc.aidl(0, code, &[mgr, query]);
        hwc.denied(BC_TRANSACTION, call);
    }
    for (code, query) in [(9, name), (9, mapper), (11, mapper)] {
        let extra = hwc.aidl(0, code, &[mgr, query, ""]);
        hwc.denied(BC_TRANSACTION, extra);
        let mut asynchronous = hwc.aidl(0, code, &[mgr, query]);
        asynchronous.flags = TF_ONE_WAY;
        hwc.denied(BC_TRANSACTION, asynchronous);
        let corrupt = hwc.aidl(0, code, &[mgr, query]);
        hwc.mem.0[corrupt.buffer as usize + 70] ^= 1;
        hwc.denied(BC_TRANSACTION, corrupt);
        for inject in [true, false] {
            let call = hwc.aidl(0, code, &[mgr, query]);
            assert_eq!(hwc.send(BC_TRANSACTION, call), -11);
            let req = sm.read(BR_TRANSACTION_SEC_CTX);
            assert_eq!((req.sender_pid, req.code), (hwc.id, code));
            let reply = if inject {
                sm.aidl_object(Some(reference))
            } else {
                ok
            };
            assert_eq!(sm.send(BC_REPLY, reply), 0);
            assert_eq!(hwc.io(), 0);
            if inject {
                assert_eq!(u32_at(&hwc.mem.0, 264), BR_FAILED_REPLY);
            } else {
                hwc.mem.received(BR_REPLY);
            }
        }
    }
    let lookup = hwc.aidl(0, 2, &[mgr, name]);
    assert_eq!(hwc.send(BC_TRANSACTION, lookup), -11);
    sm.read(BR_TRANSACTION_SEC_CTX);
    let reply = sm.aidl_object(Some(reference));
    assert_eq!(sm.send(BC_REPLY, reply), 0);
    let received = hwc.read(BR_REPLY);
    let allocator = hwc.translated_at(received, 4)?;
    let wrong_role = hwc.allocate2(allocator);
    hwc.denied(BC_TRANSACTION, wrong_role);
    for code in [1, 2, 3, 5] {
        let invalid = hwc.aidl(allocator, code, &[iface]);
        hwc.denied(BC_TRANSACTION, invalid);
    }
    for code in [u32::from_be_bytes(*b"_NTF"), 0xff_ffff, 4] {
        let mut call = hwc.aidl(allocator, code, &[iface]);
        if code == u32::from_be_bytes(*b"_NTF") {
            call.data_size = 0;
        }
        assert_eq!(hwc.send(BC_TRANSACTION, call), -11);
        let request = hal.read(BR_TRANSACTION);
        assert_eq!(
            (request.sender_pid, request.target, request.code),
            (hwc.id, 0x6600, code)
        );
        assert_eq!(hal.send(BC_REPLY, TxnData::default()), 0);
        hwc.read(BR_REPLY);
    }
    for h in [hal.handle, hwc.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

#[test]
fn composer_rejects_bad_descriptors_payloads_and_object_offsets() {
    let request = |token: &[u8], size: usize| {
        let mut data = vec![0; 8];
        data.extend_from_slice(&0x5359_5354u32.to_le_bytes());
        data.extend_from_slice(&(token.len() as u32).to_le_bytes());
        data.extend(token.iter().copied().chain([0]).flat_map(|ch| [ch, 0]));
        data.resize(data.len().next_multiple_of(4) + size, 0);
        data
    };
    let plain = TransactionObject::None;
    let client = NodeKind::ComposerClient;
    let callback = NodeKind::ComposerCallback;
    for (kind, token, code, size, oneway) in [
        (NodeKind::Composer, COMPOSER, 1, 0, false),
        (NodeKind::Composer, COMPOSER, 2, 0, false),
        (client, COMPOSER_CLIENT, 46, 12, false),
        (client, COMPOSER_CLIENT, 13, 8, false),
        (client, COMPOSER_CLIENT, 40, 12, false),
        (callback, COMPOSER_CALLBACK, 1, 12, false),
        (callback, COMPOSER_CALLBACK, 8, 12, false),
        (callback, COMPOSER_CALLBACK, 2, 8, true),
        (callback, COMPOSER_CALLBACK, 4, 20, true),
    ] {
        let mut data = request(token, size);
        assert!(composer_request(kind, code, &data, plain, oneway));
        assert!(!composer_request(kind, code, &data, plain, !oneway));
        assert!(!composer_request(
            kind,
            code,
            &data,
            TransactionObject::Other,
            oneway
        ));
        for end in 0..data.len() {
            assert!(!composer_request(kind, code, &data[..end], plain, oneway));
        }
        data[8] ^= 1;
        assert!(!composer_request(kind, code, &data, plain, oneway));
        data[8] ^= 1;
        data.push(0);
        assert!(!composer_request(kind, code, &data, plain, oneway));
    }
    for kind in [client, callback, NodeKind::Composer] {
        let descriptor = u32::from_be_bytes(*b"_NTF");
        assert!(composer_request(kind, descriptor, &[], plain, false));
        assert!(!composer_request(kind, descriptor, &[], plain, true));
    }
    let mut register = request(COMPOSER_CLIENT, SIZE_FLAT + 4);
    let at = register.len() - SIZE_FLAT - 4;
    let local = TransactionObject::LocalRequest { at };
    assert!(!composer_request(client, 27, &register, local, false));
    register[at + SIZE_FLAT] = 0x3f;
    assert!(composer_request(client, 27, &register, local, false));
    assert!(!composer_request(client, 27, &register, local, true));
    assert!(!composer_request(client, 27, &register, plain, false));
    assert!(!composer_request(
        client,
        27,
        &register,
        TransactionObject::LocalRequest { at: at - 4 },
        false
    ));
    let mut hotplug = request(COMPOSER_CALLBACK, 12);
    let end = hotplug.len();
    hotplug[end - 4] = 2;
    assert!(!composer_request(callback, 8, &hotplug, plain, false));
    for code in [1, 2, 5, 23, 39] {
        assert!(!composer_request(
            client,
            code,
            &request(COMPOSER_CLIENT, 12),
            plain,
            false
        ));
    }
}

#[test]
fn composer_client_is_fresh_and_callback_accepts_nested_hotplug() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(221, 1000, 1, None);
    let mut sf = Service::new(222, 1000, 9, None);
    let mut hwc = Service::new(223, 1000, 11, None);
    let mut server = Service::new(224, 1000, 7, None);
    assert_eq!(openavm_binder_service_open(4096, 225, 225, 1000, 11), EPERM);
    assert_eq!(
        hwc.mem
            .service(hwc.handle, hwc.id, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    for peer in [&mut sm, &mut hwc, &mut sf] {
        peer.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
        assert_eq!(peer.io(), 0);
    }
    let name = "android.hardware.graphics.composer3.IComposer/default";
    let mgr = "android.os.IServiceManager";
    let composer = "android.hardware.graphics.composer3.IComposer";
    let client = "android.hardware.graphics.composer3.IComposerClient";
    let callback = "android.hardware.graphics.composer3.IComposerCallback";
    let wrong = hwc.add_named_service("SurfaceFlingerAIDL", 0x5400);
    hwc.denied(BC_TRANSACTION, wrong);
    let wrong = server.add_named_service(name, 0x5400);
    server.denied(BC_TRANSACTION, wrong);
    let registration = hwc.add_named_service(name, 0x5400);
    assert_eq!(hwc.send(BC_TRANSACTION, registration), -11);
    let mut add = sm.read(BR_TRANSACTION_SEC_CTX);
    assert_eq!(
        (add.sender_pid, add.sender_euid, add.code),
        (hwc.id, 1000, 5)
    );
    let end = 256 + u64_at(&sm.mem.0, 40) as usize;
    let sid = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
    let label = b"u:r:hal_graphics_composer_default:s0\0";
    assert_eq!(
        &sm.area.lock().map_err(|_| EIO)?[sid..sid + label.len()],
        label
    );
    add.data_size -= 12;
    let reference = sm.translated_at(add, add.data_size as usize - SIZE_FLAT)?;
    let ok = TxnData {
        buffer: 144,
        data_size: 4,
        ..TxnData::default()
    };
    sm.mem.0[144..148].fill(0);
    assert_eq!(sm.send(BC_REPLY, ok), 0);
    hwc.read(BR_REPLY);
    for peer in [&mut server, &mut sf] {
        let call = peer.aidl(0, 2, &[mgr, name]);
        assert_eq!(peer.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(Some(reference));
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(peer.io(), 0);
    }
    assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    let service = sf.translated_at(sf.mem.received(BR_REPLY), 4)?;
    let wrong_target = sf.allocate2(service);
    sf.denied(BC_TRANSACTION, wrong_target);
    let wrong = sf.aidl(service, 20, &[client]);
    sf.denied(BC_TRANSACTION, wrong);
    // No object on getCapabilities, no recycled service node as a client,
    // and no missing stability marker or nonzero status for createClient.
    for (code, ptr, stability, status) in [
        (2, 0x5100u64, 63u32, 0i32),
        (1, 0x5400, 63, 0),
        (1, 0x5100, 0, 0),
        (1, 0x5100, 63, -1),
        (1, 0x5100, 63, 0),
    ] {
        let call = sf.aidl(service, code, &[composer]);
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        assert_eq!(hwc.read(BR_TRANSACTION).target, 0x5400);
        let mut reply = hwc.aidl_object(None);
        hwc.mem.0[196..200].copy_from_slice(&status.to_le_bytes());
        hwc.mem.0[208..216].copy_from_slice(&ptr.to_le_bytes());
        hwc.mem.0[224..228].copy_from_slice(&stability.to_le_bytes());
        reply.data_size += 4;
        assert_eq!(hwc.send(BC_REPLY, reply), 0);
        assert_eq!(sf.io(), 0);
        if (code, ptr, stability, status) != (1, 0x5100, 63, 0) {
            assert_eq!(u32_at(&sf.mem.0, 264), BR_FAILED_REPLY);
        }
    }
    let mut created = sf.mem.received(BR_REPLY);
    created.data_size -= 4;
    let connection = sf.translated_at(created, 4)?;
    let wrong = sf.aidl(connection, 1, &[composer]);
    sf.denied(BC_TRANSACTION, wrong);
    let register = |sf: &mut Service, hwc: &mut Service, ptr: u64| {
        let mut register = sf.aidl(connection, 27, &[client]);
        let start = (register.buffer + register.data_size) as usize;
        let object = &mut sf.mem.0[start..start + SIZE_FLAT + 4];
        object.fill(0);
        object[..4].copy_from_slice(&BINDER_TYPE_BINDER.to_le_bytes());
        object[8..16].copy_from_slice(&ptr.to_le_bytes());
        object[16..24].copy_from_slice(&0x5900u64.to_le_bytes());
        object[SIZE_FLAT] = 63;
        sf.mem.0[480..488].copy_from_slice(&register.data_size.to_le_bytes());
        register.offsets = 480;
        register.offsets_size = 8;
        register.data_size += SIZE_FLAT as u64 + 4;
        assert_eq!(sf.send(BC_TRANSACTION, register), -11);
        let mut req = hwc.read(BR_TRANSACTION);
        assert_eq!((req.target, req.sender_pid, req.code), (0x5100, sf.id, 27));
        req.data_size -= 4;
        hwc.translated_at(req, req.data_size as usize - SIZE_FLAT)
    };
    let hotplug = |hwc: &mut Service, cb| {
        let mut hotplug = hwc.aidl(cb, 8, &[callback]);
        let pos = (hotplug.buffer + hotplug.data_size) as usize;
        hwc.mem.0[pos..pos + 12].fill(0);
        hotplug.data_size += 12;
        hotplug
    };
    // If registration fails, the capability needed during the nested
    // handshake must not remain callable, even though the ref is still live.
    let refused = register(&mut sf, &mut hwc, 0x5700)?;
    hwc.mem.0[144..148].copy_from_slice(&(-1i32).to_le_bytes());
    assert_eq!(hwc.send(BC_REPLY, ok), 0);
    sf.read(BR_REPLY);
    hwc.mem.transfer(&[], true);
    assert_eq!(hwc.io(), 0);
    assert_eq!(u32_at(&hwc.mem.0, 260), BR_TRANSACTION_COMPLETE);
    let stale = hotplug(&mut hwc, refused);
    hwc.denied(BC_TRANSACTION, stale);
    let cb = register(&mut sf, &mut hwc, 0x5800)?;
    let event = hotplug(&mut hwc, cb);
    assert_eq!(hwc.send(BC_TRANSACTION, event), -11);
    let nested = sf.read(BR_TRANSACTION);
    assert_eq!(
        (nested.target, nested.sender_pid, nested.code),
        (0x5800, hwc.id, 8)
    );
    sf.mem.0[144..148].fill(0);
    assert_eq!(sf.send(BC_REPLY, ok), 0);
    hwc.read(BR_REPLY);
    hwc.mem.0[144..148].fill(0);
    assert_eq!(hwc.send(BC_REPLY, ok), 0);
    sf.read(BR_REPLY);
    let mut display = sf.aidl(connection, 13, &[client]);
    let pos = (display.buffer + display.data_size) as usize;
    sf.mem.0[pos..pos + 8].fill(0);
    display.data_size += 8;
    assert_eq!(sf.send(BC_TRANSACTION, display), -11);
    assert_eq!(hwc.read(BR_TRANSACTION).target, 0x5100);
    assert_eq!(hwc.send(BC_REPLY, ok), 0);
    sf.read(BR_REPLY);
    for h in [hwc.handle, sf.handle, server.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

#[test]
fn display_event_registration_requires_an_inline_null_layer_and_exact_token() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut server = Service::new(284, 1000, 7, None);
    let call = server.create_display_connection(1);
    let args = &mut server.mem.0[call.buffer as usize..(call.buffer + call.data_size) as usize];
    for n in 0..args.len() {
        assert!(!display::request(
            NodeKind::FlingerAidl,
            2,
            &args[..n],
            None
        ));
    }
    for flags in [0u8, 0x13] {
        args[84] = flags;
        assert!(display::request(NodeKind::FlingerAidl, 2, args, None));
        for n in 8..args.len() {
            args[n] ^= 1;
            assert!(!display::request(NodeKind::FlingerAidl, 2, args, None));
            args[n] ^= 1;
        }
    }
    assert!(!display::request(NodeKind::Flinger, 2, args, None));
    assert!(!display::request(
        NodeKind::DisplayEventConnection,
        2,
        args,
        None
    ));
    assert_eq!(openavm_binder_close(server.handle), 0);
    Ok(())
}

fn check_physical_queries(server: &mut Service, sf: &mut Service, handle: u64) -> Result<(), i64> {
    let enumerate = |server: &mut Service, sf: &mut Service, ids: &[u64]| -> Result<(), i64> {
        let call = server.aidl(handle, 6, &["android.gui.ISurfaceComposer"]);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        assert_eq!(sf.read(BR_TRANSACTION).code, 6);
        let mut raw = vec![0u8; 4];
        raw.extend_from_slice(&(ids.len() as u32).to_le_bytes());
        for id in ids {
            raw.extend_from_slice(&id.to_le_bytes());
        }
        sf.mem.0[144..144 + raw.len()].copy_from_slice(&raw);
        let reply = TxnData {
            data_size: raw.len() as u64,
            buffer: 144,
            ..TxnData::default()
        };
        assert_eq!(sf.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        let actual = server.mem.received(BR_REPLY);
        let at = (actual.buffer - 4096) as usize;
        assert_eq!(
            (actual.data_size, actual.offsets_size),
            (reply.data_size, 0)
        );
        assert_eq!(
            &server.area.lock().map_err(|_| EIO)?[at..at + raw.len()],
            raw.as_slice()
        );
        Ok(())
    };
    let id = 0x401c_1234_5678_90abu64;
    for code in [7, 12, 13] {
        let call = server.display_by_id(handle, code, id);
        server.denied(BC_TRANSACTION, call);
    }
    enumerate(server, sf, &[id])?;
    enumerate(server, sf, &[id])?;
    for code in [7, 12, 13] {
        let call = server.display_by_id(handle, code, id ^ (1 << 48));
        server.denied(BC_TRANSACTION, call);
    }
    for (code, ptr) in [(7, 0x5300u64), (12, 0x5a00), (7, 0x5a00)] {
        let call = server.display_by_id(handle, code, id);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        let req = sf.read(BR_TRANSACTION);
        assert_eq!((req.target, req.code, req.data_size), (0x5300, code, 84));
        let mut reply = sf.aidl_object(None);
        sf.mem.0[208..216].copy_from_slice(&ptr.to_le_bytes());
        sf.mem.0[224..228].copy_from_slice(&12u32.to_le_bytes());
        reply.data_size += 4;
        assert_eq!(sf.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        if (code, ptr) != (7, 0x5a00) {
            assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
        }
    }
    let mut returned = server.mem.received(BR_REPLY);
    returned.data_size -= 4;
    let token = server.translated_at(returned, 4)?;
    let call = server.aidl(token, 6, &["android.gui.ISurfaceComposer"]);
    server.denied(BC_TRANSACTION, call);
    let call = server.aidl(token, 1, &["android.gui.IDisplayEventConnection"]);
    server.denied(BC_TRANSACTION, call);
    for code in [12, 13] {
        let call = server.display_by_id(handle, code, id);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        assert_eq!(sf.read(BR_TRANSACTION).code, code);
        assert_eq!(sf.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(server.io(), 0);
        server.mem.received(BR_REPLY);
    }
    // Only the issuing service can accept the token. Method 54 additionally
    // needs a successful method 50 reply containing the original token.
    let early = server.brightness_support(handle, token);
    server.denied(BC_TRANSACTION, early);
    for (target, arg) in [(0, token), (token, token), (handle, handle)] {
        let call = server.display_specs(target, arg);
        server.denied(BC_TRANSACTION, call);
    }
    let mut call = server.display_specs(handle, token);
    call.flags |= TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    let mut call = server.display_specs(handle, token);
    call.offsets_size = 0;
    server.denied(BC_TRANSACTION, call);
    for offset in [8, 74, 80, 88, 92, 100] {
        let call = server.display_specs(handle, token);
        server.mem.0[call.buffer as usize + offset] ^= 1;
        server.denied(BC_TRANSACTION, call);
    }
    let check_denial = |server: &mut Service, call: TxnData, reason: DisplayDecision| {
        assert_eq!(server.send(BC_TRANSACTION, call), 0);
        assert_eq!(u32_at(&server.mem.0, 260), BR_FAILED_REPLY);
        assert_eq!(openavm_binder_take_display_diagnostic(), reason as i32);
        assert_eq!(openavm_binder_take_display_diagnostic(), 0);
    };
    let wrong = server.display_specs(handle, handle);
    check_denial(server, wrong, DisplayDecision::WrongNode);
    let unknown = server.display_specs(handle, 0x7fff_ffff);
    check_denial(server, unknown, DisplayDecision::UnknownHandle);
    let mut missing = server.display_specs(handle, token);
    missing.offsets_size = 0;
    check_denial(server, missing, DisplayDecision::Envelope);
    let corrupt = server.display_specs(handle, token);
    server.mem.0[corrupt.buffer as usize + 100] ^= 1;
    check_denial(server, corrupt, DisplayDecision::Denied);
    let call = server.display_specs(handle, token);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    assert_eq!(
        openavm_binder_take_display_diagnostic(),
        DisplayDecision::Sent as i32
    );
    let req = sf.read(BR_TRANSACTION);
    assert_eq!((req.target, req.code, req.offsets_size), (0x5300, 50, 8));
    {
        let area = sf.area.lock().map_err(|_| EIO)?;
        assert_eq!(u64_at(&area, (req.offsets - 4096) as usize), 76);
        let at = (req.buffer - 4096) as usize + 76;
        assert_eq!(u32_at(&area, at), BINDER_TYPE_BINDER);
        assert_eq!(u64_at(&area, at + 8), 0x5a00);
        assert_eq!(u64_at(&area, at + 16), 0x5200);
    }
    // DisplayModeSpecs returns its original local token at offset 12.
    // The client must recover the very same handle, not a new capability.
    let send_modes = |sf: &mut Service, bytes: &[u8]| {
        sf.mem.0[144..144 + bytes.len()].copy_from_slice(bytes);
        sf.mem.0[480..488].copy_from_slice(&12u64.to_le_bytes());
        sf.send(
            BC_REPLY,
            TxnData {
                buffer: 144,
                data_size: bytes.len() as u64,
                offsets: 480,
                offsets_size: 8,
                ..TxnData::default()
            },
        )
    };
    let modes = display::mode_fixture(0x5a00, 0x5200);
    assert_eq!(send_modes(sf, &modes), 0);
    assert_eq!(
        openavm_binder_take_display_diagnostic(),
        DisplayDecision::Replied as i32
    );
    assert_eq!(server.io(), 0);
    let reply = server.mem.received(BR_REPLY);
    assert_eq!((reply.data_size, reply.offsets_size), (136, 8));
    {
        let area = server.area.lock().map_err(|_| EIO)?;
        let start = (reply.buffer - 4096) as usize;
        let data = &area[start..start + modes.len()];
        assert_eq!(u64_at(&area, (reply.offsets - 4096) as usize), 12);
        assert_eq!(u32_at(data, 12), BINDER_TYPE_HANDLE);
        assert_eq!(u64_at(data, 20), token);
        assert_eq!(u64_at(data, 28), 0);
        assert_eq!(&data[36..], &modes[36..]);
    }
    let replay = server.display_specs(handle, token);
    check_denial(server, replay, DisplayDecision::MissingGrant);
    for (target, arg) in [(0, token), (token, token), (handle, handle)] {
        let call = server.brightness_support(target, arg);
        server.denied(BC_TRANSACTION, call);
    }
    let mut call = server.brightness_support(handle, token);
    call.flags |= TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    let corrupt = server.brightness_support(handle, token);
    server.mem.0[corrupt.buffer as usize + 100] ^= 1;
    server.denied(BC_TRANSACTION, corrupt);
    let call = server.brightness_support(handle, token);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    let req = sf.read(BR_TRANSACTION);
    assert_eq!((req.target, req.code, req.offsets_size), (0x5300, 54, 8));
    {
        let area = sf.area.lock().map_err(|_| EIO)?;
        let at = (req.buffer - 4096) as usize + 76;
        assert_eq!(u32_at(&area, at), BINDER_TYPE_BINDER);
        assert_eq!(u64_at(&area, at + 8), 0x5a00);
    }
    let raw = [0, 0, 0, 0, 1, 0, 0, 0];
    sf.mem.0[144..152].copy_from_slice(&raw);
    let reply = TxnData {
        buffer: 144,
        data_size: 8,
        ..TxnData::default()
    };
    assert_eq!(sf.send(BC_REPLY, reply), 0);
    assert_eq!(server.io(), 0);
    let ret = server.mem.received(BR_REPLY);
    assert_eq!((ret.data_size, ret.offsets_size), (8, 0));
    let at = (ret.buffer - 4096) as usize;
    assert_eq!(&server.area.lock().map_err(|_| EIO)?[at..at + 8], &raw);
    let replay = server.brightness_support(handle, token);
    server.denied(BC_TRANSACTION, replay);

    let acquire = |server: &mut Service, sf: &mut Service, ptr: u64| -> Result<u64, i64> {
        let call = server.display_by_id(handle, 7, id);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        assert_eq!(sf.read(BR_TRANSACTION).code, 7);
        let mut reply = sf.aidl_object(None);
        sf.mem.0[208..216].copy_from_slice(&ptr.to_le_bytes());
        sf.mem.0[224..228].copy_from_slice(&12u32.to_le_bytes());
        reply.data_size += 4;
        assert_eq!(sf.send(BC_REPLY, reply), 0);
        assert_eq!(
            openavm_binder_take_display_diagnostic(),
            DisplayDecision::Issued as i32
        );
        assert_eq!(server.io(), 0);
        let mut ret = server.mem.received(BR_REPLY);
        ret.data_size -= 4;
        server.translated_at(ret, 4)
    };
    for (ptr, changed, cookie) in [(0x6100, 0x5a00, 0x5200), (0x6200, 0x6200, 0x5201)] {
        let current = acquire(server, sf, ptr)?;
        let call = server.display_specs(handle, current);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        assert_eq!(sf.read(BR_TRANSACTION).code, 50);
        assert_eq!(send_modes(sf, &display::mode_fixture(changed, cookie)), 0);
        assert_eq!(server.io(), 0);
        assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
        let call = server.brightness_support(handle, current);
        server.denied(BC_TRANSACTION, call);
    }
    let first = acquire(server, sf, 0x5b00)?;
    let second = acquire(server, sf, 0x5c00)?;
    let stale = server.display_specs(handle, first);
    server.denied(BC_TRANSACTION, stale);
    let call = server.display_specs(handle, second);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    assert_eq!(sf.read(BR_TRANSACTION).code, 50);
    assert_eq!(send_modes(sf, &display::mode_fixture(0x5c00, 0x5200)), 0);
    assert_eq!(server.io(), 0);
    server.mem.received(BR_REPLY);
    enumerate(server, sf, &[id])?;
    let stale = server.brightness_support(handle, second);
    server.denied(BC_TRANSACTION, stale);
    let stale = server.display_specs(handle, second);
    server.denied(BC_TRANSACTION, stale);
    let third = acquire(server, sf, 0x5d00)?;
    let call = server.display_specs(handle, third);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    assert_eq!(sf.read(BR_TRANSACTION).code, 50);
    assert_eq!(send_modes(sf, &display::mode_fixture(0x5d00, 0x5200)), 0);
    assert_eq!(server.io(), 0);
    server.mem.received(BR_REPLY);
    let call = server.brightness_support(handle, third);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    assert_eq!(sf.read(BR_TRANSACTION).code, 54);
    // Even a valid mode-spec parcel carries a forbidden object here.
    assert_eq!(send_modes(sf, &display::mode_fixture(0x5d00, 0x5200)), 0);
    assert_eq!(server.io(), 0);
    assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    let replay = server.brightness_support(handle, third);
    server.denied(BC_TRANSACTION, replay);
    for ids in [&[][..], &[id, id], &[0]] {
        enumerate(server, sf, &[id])?;
        enumerate(server, sf, ids)?;
        for code in [7, 12, 13] {
            let call = server.display_by_id(handle, code, id);
            server.denied(BC_TRANSACTION, call);
        }
    }
    Ok(())
}

#[test]
fn surfaceflinger_registration_and_composition_query_are_node_scoped() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(181, 1000, 1, None);
    let mut sf = Service::new(182, 1000, 9, None);
    let mut server = Service::new(183, 1000, 7, None);
    assert_eq!(openavm_binder_service_open(4096, 184, 184, 1000, 9), EPERM);
    assert_eq!(
        sf.mem.service(sf.handle, 182, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, 181, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);

    let mgr = "android.os.IServiceManager";
    let hal = "android.hardware.graphics.composer3.IComposer/default";
    let aidl = "SurfaceFlingerAIDL";
    let legacy = "SurfaceFlinger";
    for name in [
        "display",
        "power",
        hal,
        "suspend_control",
        "SurfaceFlingerAIDLx",
    ] {
        let call = sf.add_named_service(name, 0x5100);
        sf.denied(BC_TRANSACTION, call);
    }
    for name in [aidl, legacy] {
        let call = server.add_named_service(name, 0x5100);
        server.denied(BC_TRANSACTION, call);
    }
    for code in [2, 4, 9, 10] {
        let call = sf.aidl(0, code, &[mgr, hal]);
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        let req = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!(
            (req.sender_pid, req.sender_euid, req.code),
            (182, 1000, code)
        );
        assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(sf.io(), 0);
        sf.mem.received(BR_REPLY);
    }
    let mut refs = Vec::new();
    for (name, ptr, status) in [
        (aidl, 0x5100, -1i32),
        (legacy, 0x5200, 0),
        (aidl, 0x5300, 0),
    ] {
        let call = sf.add_named_service(name, ptr);
        assert_eq!(sf.send(BC_TRANSACTION, call), -11);
        let mut req = sm.read(BR_TRANSACTION_SEC_CTX);
        let end = 256 + u64_at(&sm.mem.0, 40) as usize;
        let ctx = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
        let label = b"u:r:surfaceflinger:s0\0";
        assert_eq!(
            &sm.area.lock().map_err(|_| EIO)?[ctx..ctx + label.len()],
            label
        );
        req.data_size -= 12;
        refs.push(sm.translated_at(req, call.data_size as usize - SIZE_FLAT - 12)?);
        sm.mem.0[144..148].copy_from_slice(&status.to_le_bytes());
        let reply = TxnData {
            data_size: 4,
            buffer: 144,
            ..TxnData::default()
        };
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(sf.io(), 0);
        sf.mem.received(BR_REPLY);
    }
    let reuse = sf.add_named_service(aidl, 0x5200);
    sf.denied(BC_TRANSACTION, reuse);
    for (name, code, idx) in [
        (aidl, 2, 0),
        (aidl, 2, 1),
        (legacy, 2, 1),
        (aidl, 9, 2),
        ("suspend_control", 2, 2),
    ] {
        let call = server.aidl(0, code, &[mgr, name]);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(Some(refs[idx]));
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    }
    let call = server.aidl(0, 2, &[mgr, aidl]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    sm.read(BR_TRANSACTION_SEC_CTX);
    let reply = sm.aidl_object(Some(refs[2]));
    assert_eq!(sm.send(BC_REPLY, reply), 0);
    assert_eq!(server.io(), 0);
    let handle = server.translated_at(server.mem.received(BR_REPLY), 4)?;
    let iface = "android.gui.ISurfaceComposer";
    for (code, names) in [
        (33, &[iface][..]),
        (34, &["bad.token"]),
        (34, &[iface, "extra"]),
        (7, &["android.apex.IApexService"]),
    ] {
        let call = server.aidl(handle, code, names);
        server.denied(BC_TRANSACTION, call);
    }
    let mut call = server.aidl(handle, 34, &[iface]);
    call.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    sf.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sf.io(), 0);
    let call = server.aidl(handle, 34, &[iface]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    let req = sf.read(BR_TRANSACTION);
    assert_eq!(
        (req.target, req.sender_pid, req.code, req.data_size),
        (0x5300, 183, 34, 76)
    );
    for (slot, word) in sf.mem.0[144..172]
        .as_chunks_mut::<4>()
        .0
        .iter_mut()
        .zip([0u32, 1, 20, 21, 22, 23, 24])
    {
        slot.copy_from_slice(&word.to_le_bytes());
    }
    let reply = TxnData {
        data_size: 28,
        buffer: 144,
        ..TxnData::default()
    };
    assert_eq!(sf.send(BC_REPLY, reply), 0);
    assert_eq!(server.io(), 0);
    let actual = server.mem.received(BR_REPLY);
    assert_eq!((actual.data_size, actual.offsets_size), (28, 0));
    let at = (actual.buffer - 4096) as usize;
    assert_eq!(
        &server.area.lock().map_err(|_| EIO)?[at..at + 28],
        &sf.mem.0[144..172]
    );
    let event = "android.gui.IDisplayEventConnection";
    for (code, token) in [(1, event), (2, iface), (78, event)] {
        let call = server.aidl(handle, code, &[token]);
        server.denied(BC_TRANSACTION, call);
    }
    let mut call = server.create_display_connection(handle);
    call.flags |= TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    for code in [19, 78, 6] {
        let call = server.aidl(handle, code, &[iface]);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        assert_eq!(sf.read(BR_TRANSACTION).code, code);
        assert_eq!(sf.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(server.io(), 0);
        server.mem.received(BR_REPLY);
    }
    // Only createDisplayEventConnection can return a new system-stable
    // local node. Reject both service reuse and an object on a plain query.
    for (code, ptr, stability, status) in [
        (6, 0x5900u64, 12u32, 0i32),
        (2, 0x5300, 12, 0),
        (2, 0x5900, 63, 0),
        (2, 0x5900, 12, -1),
        (2, 0x5900, 12, 0),
    ] {
        let call = if code == 2 {
            server.create_display_connection(handle)
        } else {
            server.aidl(handle, code, &[iface])
        };
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        let req = sf.read(BR_TRANSACTION);
        assert_eq!((req.target, req.code), (0x5300, code));
        let mut reply = sf.aidl_object(None);
        sf.mem.0[196..200].copy_from_slice(&status.to_le_bytes());
        sf.mem.0[208..216].copy_from_slice(&ptr.to_le_bytes());
        sf.mem.0[224..228].copy_from_slice(&stability.to_le_bytes());
        reply.data_size += 4;
        assert_eq!(sf.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        if (code, ptr, stability, status) != (2, 0x5900, 12, 0) {
            assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
        }
    }
    let mut created = server.mem.received(BR_REPLY);
    created.data_size -= 4;
    let connection = server.translated_at(created, 4)?;
    for (code, token) in [(1, iface), (2, event), (34, iface)] {
        let call = server.aidl(connection, code, &[token]);
        server.denied(BC_TRANSACTION, call);
    }
    let call = server.aidl(connection, 1, &[event]);
    server.denied(BC_TRANSACTION, call);
    graphics::check_display_route(&mut server, &mut sf, connection)?;
    // A consumed receive channel cannot be stolen again.
    let mut call = server.aidl(connection, 1, &[event]);
    call.flags = TF_ACCEPT_FDS;
    server.denied(BC_TRANSACTION, call);
    check_physical_queries(&mut server, &mut sf, handle)?;
    for h in [sf.handle, server.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

#[test]
fn suspend_services_bind_to_successful_registrations_and_single_use_locks() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(161, 1000, 1, None);
    let mut server = Service::new(162, 1000, 7, None);
    let mut suspend = Service::new(163, 1000, 8, None);
    assert_eq!(openavm_binder_service_open(4096, 164, 164, 1000, 8), EPERM);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let mgr = "android.os.IServiceManager";
    let hal = "android.system.suspend.ISystemSuspend/default";
    let call = suspend.add_service();
    suspend.denied(BC_TRANSACTION, call);
    let call = server.add_named_service(hal, 0x5400);
    server.denied(BC_TRANSACTION, call);
    let call = server.aidl(0, 7, &[mgr, hal]);
    server.denied(BC_TRANSACTION, call);
    let mut refs = Vec::new();
    for (name, ptr, status) in [
        (hal, 0x5400, -1i32),
        (hal, 0x5500, 0),
        ("suspend_control", 0x5600, 0),
        ("suspend_control_internal", 0x5700, 0),
    ] {
        let call = suspend.add_named_service(name, ptr);
        let at = call.data_size as usize - SIZE_FLAT - 12;
        assert_eq!(suspend.send(BC_TRANSACTION, call), -11);
        let mut req = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!((req.sender_pid, req.sender_euid), (163, 1000));
        req.data_size -= 12; // skip the stability and addService arguments
        refs.push(sm.translated_at(req, at)?);
        sm.mem.0[144..148].copy_from_slice(&status.to_le_bytes());
        let reply = TxnData {
            data_size: 4,
            buffer: 144,
            ..TxnData::default()
        };
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(suspend.io(), 0);
        suspend.mem.received(BR_REPLY);
    }
    let call = suspend.add_named_service("suspend_control", 0x5500);
    suspend.denied(BC_TRANSACTION, call);
    for (name, index) in [
        (hal, 0),
        (hal, 2),
        ("suspend_control", 3),
        ("apexservice", 1),
    ] {
        let call = server.aidl(0, 2, &[mgr, name]);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(Some(refs[index]));
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    }
    let mut targets = Vec::new();
    for (name, handle) in [hal, "suspend_control", "suspend_control_internal"]
        .into_iter()
        .zip(&refs[1..])
    {
        let call = server.aidl(0, 2, &[mgr, name]);
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let reply = sm.aidl_object(Some(*handle));
        assert_eq!(sm.send(BC_REPLY, reply), 0);
        assert_eq!(server.io(), 0);
        targets.push(server.translated_at(server.mem.received(BR_REPLY), 4)?);
    }

    suspend.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(suspend.io(), 0);
    let iface = "android.system.suspend.ISystemSuspend";
    let lock = "android.system.suspend.IWakeLock";
    let descriptor = |peer: &mut Service, service: &mut Service, target, ptr, name: &str| {
        let query = TxnData {
            target,
            code: u32::from_be_bytes(*b"_NTF"),
            ..TxnData::default()
        };
        assert_eq!(peer.send(BC_TRANSACTION, query), -11);
        let req = service.read(BR_TRANSACTION);
        assert_eq!((req.target, req.data_size), (ptr, 0));
        let mut reply = service.aidl(0, 0, &[name]);
        // INTERFACE_TRANSACTION returns just a String16, no RPC header.
        reply.buffer += 12;
        reply.data_size -= 12;
        assert_eq!(service.send(BC_REPLY, reply), 0);
        assert_eq!(peer.io(), 0);
        assert_eq!(peer.mem.received(BR_REPLY).data_size, reply.data_size);
    };
    descriptor(&mut server, &mut suspend, targets[0], 0x5500, iface);
    let acquire = |peer: &mut Service, target| {
        let mut call = peer.aidl(target, 1, &[iface]);
        let start = (call.buffer + call.data_size) as usize;
        // PARTIAL + String16("xyz")
        peer.mem.0[start..start + 16]
            .copy_from_slice(&[0, 0, 0, 0, 3, 0, 0, 0, 120, 0, 121, 0, 122, 0, 0, 0]);
        call.data_size += 16;
        call
    };
    let call = acquire(&mut server, targets[1]);
    server.denied(BC_TRANSACTION, call);
    let mut call = acquire(&mut server, targets[0]);
    call.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    let mut call = acquire(&mut server, targets[0]);
    call.data_size -= 4;
    server.denied(BC_TRANSACTION, call);
    let call = acquire(&mut server, targets[0]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    assert_eq!(suspend.read(BR_TRANSACTION).target, 0x5500);
    let reply = suspend.aidl_object(None);
    assert_eq!(suspend.send(BC_REPLY, reply), 0);
    assert_eq!(server.io(), 0);
    let wake = server.translated_at(server.mem.received(BR_REPLY), 4)?;
    descriptor(&mut server, &mut suspend, wake, 0x5100, lock);
    let call = server.aidl(wake, 1, &[lock]);
    server.denied(BC_TRANSACTION, call);
    let mut call = server.aidl(wake, 1, &[lock]);
    call.flags = TF_ONE_WAY;
    assert_eq!(server.send(BC_TRANSACTION, call), 0);
    assert_eq!(suspend.read(BR_TRANSACTION).target, 0x5100);
    let mut call = server.aidl(wake, 1, &[lock]);
    call.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    for h in [suspend.handle, server.handle, sm.handle] {
        assert_eq!(openavm_binder_close(h), 0);
    }
    Ok(())
}

#[test]
fn ndk_power_descriptor_probes_are_empty_synchronous_and_node_scoped() {
    let query = u32::from_be_bytes(*b"_NTF");
    for kind in [NodeKind::Suspend, NodeKind::WakeLock] {
        assert!(power_request(kind, query, &[], false));
        assert!(!power_request(kind, query, &[], true));
        assert!(!power_request(kind, query, &[0], false));
    }
    for kind in [
        NodeKind::Control,
        NodeKind::Internal,
        NodeKind::Other,
        NodeKind::Released,
    ] {
        assert!(!power_request(kind, query, &[], false));
    }
}

#[test]
fn system_server_queries_only_the_registered_apex_daemon_for_active_packages() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(141, 1000, 1, None);
    let mut server = Service::new(142, 1000, 7, None);
    let mut apex = Service::new(143, 0, 2, None);
    let mut ks = Service::new(144, 1017, 3, None);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let reference = apex.publish(&mut sm, 0, b"u:r:apexd:s0\0")?;
    let foreign = ks.publish(&mut sm, 1017, b"u:r:keystore:s0\0")?;
    let manager = "android.os.IServiceManager";
    let name = "apexservice";
    let interface = "android.apex.IApexService";
    for (code, service, handle) in [
        (4, "apexserviceX", Some(reference)),
        (4, "protolog", Some(reference)),
        (9, name, Some(reference)),
        (4, name, Some(foreign)),
        (4, name, None),
    ] {
        let query = server.aidl(0, code, &[manager, service]);
        assert_eq!(server.send(BC_TRANSACTION, query), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let object = sm.aidl_object(handle);
        assert_eq!(sm.send(BC_REPLY, object), 0);
        assert_eq!(server.io(), 0);
        assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    }
    let mut target = 0;
    for code in 1..=4 {
        let query = server.aidl(0, code, &[manager, name]);
        assert_eq!(server.send(BC_TRANSACTION, query), -11);
        sm.read(BR_TRANSACTION_SEC_CTX);
        let object = sm.aidl_object(Some(reference));
        assert_eq!(sm.send(BC_REPLY, object), 0);
        assert_eq!(server.io(), 0);
        target = server.translated_at(server.mem.received(BR_REPLY), 4)?;
    }
    for (handle, code, names) in [
        (0, 7, &[manager, name][..]),
        (0, 7, &[interface]),
        (target, 6, &[interface]),
        (target, 7, &[interface, "extra"]),
        (target, 7, &["wrong.Interface"]),
        (target, 4, &[manager, name]),
    ] {
        let call = server.aidl(handle, code, names);
        server.denied(BC_TRANSACTION, call);
    }
    let malformed = server.aidl(target, 7, &[interface]);
    server.mem.0[malformed.buffer as usize + 8] = 0;
    server.denied(BC_TRANSACTION, malformed);
    let mut call = server.aidl(target, 7, &[interface]);
    call.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, call);
    apex.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(apex.io(), 0);
    let call = server.aidl(target, 7, &[interface]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    let request = apex.read(BR_TRANSACTION);
    assert_eq!(
        (request.sender_pid, request.sender_euid, request.code),
        (142, 1000, 7)
    );
    let object = apex.aidl_object(None);
    assert_eq!(apex.send(BC_REPLY, object), 0);
    assert_eq!(server.io(), 0);
    assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    let call = server.aidl(target, 7, &[interface]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    apex.read(BR_TRANSACTION);
    assert_eq!(apex.send(BC_REPLY, TxnData::default()), 0);
    assert_eq!(server.io(), 0);
    server.mem.received(BR_REPLY);
    assert_eq!(openavm_binder_close(ks.handle), 0);
    assert_eq!(openavm_binder_close(apex.handle), 0);
    assert_eq!(openavm_binder_close(server.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn system_server_uses_only_checked_manager_requests_and_its_own_context() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(121, 1000, 1, None);
    assert_eq!(openavm_binder_service_open(4096, 121, 122, 1000, 7), EPERM);
    let mut server = Service::new(122, 1000, 7, None);
    assert_eq!(openavm_binder_service_open(4096, 123, 123, 1000, 7), EPERM);
    assert_eq!(server.mem.ioctl(server.handle, BINDER_VERSION, 8), EPERM);
    for cmd in [BINDER_SET_CONTEXT_MGR, BINDER_SET_CONTEXT_MGR_EXT] {
        assert_eq!(server.mem.service(server.handle, server.id, cmd), EPERM);
    }
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, sm.id, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let manager = "android.os.IServiceManager";
    for (code, names) in [
        (16, &[manager, "activity"][..]),
        (16, &["wrong.Interface"]),
        (17, &[manager]),
        (4, &["wrong.Interface", "activity"][..]),
        (4, &[manager, ""]),
        (4, &[manager, "bad\0name"]),
        (4, &[manager, "activity", "extra"]),
        (5, &[manager, "activity"]),
        (7, &[manager, "activity"]),
    ] {
        let call = server.aidl(0, code, names);
        server.denied(BC_TRANSACTION, call);
    }
    let wrong_header = server.aidl(0, 4, &[manager, "activity"]);
    server.mem.0[wrong_header.buffer as usize + 8] = 0;
    server.denied(BC_TRANSACTION, wrong_header);
    let debug = server.aidl(0, 16, &[manager]);
    server.mem.0[(debug.buffer + debug.data_size - 1) as usize] = 1;
    server.denied(BC_TRANSACTION, debug);
    let mut debug = server.aidl(0, 16, &[manager]);
    debug.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, debug);
    let debug = server.aidl(0, 16, &[manager]);
    assert_eq!(server.send(BC_TRANSACTION, debug), -11);
    let req = sm.read(BR_TRANSACTION_SEC_CTX);
    assert_eq!((req.code, req.data_size, req.offsets_size), (16, 72, 0));
    assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
    assert_eq!(server.io(), 0);
    server.mem.received(BR_REPLY);
    let mut add = server.add_service();
    add.flags = TF_ONE_WAY;
    server.denied(BC_TRANSACTION, add);
    let mut add = server.add_service();
    add.data_size -= 4;
    server.denied(BC_TRANSACTION, add);
    let add = server.add_service();
    let pos = (add.buffer + u64_at(&server.mem.0, 480)) as usize;
    server.mem.0[pos..pos + 4].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
    server.denied(BC_TRANSACTION_SG, add);
    for code in [0x5f50_4e47, 1, 2, 3, 4, 9, 10] {
        let call = if code == 0x5f50_4e47 {
            TxnData {
                code,
                ..TxnData::default()
            }
        } else {
            server.aidl(0, code, &[manager, "activity"])
        };
        assert_eq!(server.send(BC_TRANSACTION, call), -11);
        let req = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!(
            (req.sender_pid, req.sender_euid, req.code),
            (122, 1000, code)
        );
        assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
        assert_eq!(server.io(), 0);
        server.mem.received(BR_REPLY);
    }
    let mut add = server.add_service();
    add.sender_pid = sm.id;
    add.sender_euid = 0;
    assert_eq!(server.send(BC_TRANSACTION_SG, add), -11);
    let req = sm.read(BR_TRANSACTION_SEC_CTX);
    assert_eq!((req.sender_pid, req.sender_euid, req.code), (122, 1000, 5));
    let end = 256 + u64_at(&sm.mem.0, 40) as usize;
    let ctx = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
    let label = b"u:r:system_server:s0\0";
    let reference = {
        let area = sm.area.lock().map_err(|_| EIO)?;
        assert_eq!(&area[ctx..ctx + label.len()], label);
        let at = (req.buffer - 4096 + u64_at(&area, (req.offsets - 4096) as usize)) as usize;
        assert_eq!(u32_at(&area, at), BINDER_TYPE_HANDLE);
        u64_at(&area, at + 8)
    };
    assert_ne!(reference, 0);
    assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
    assert_eq!(server.io(), 0);
    server.mem.received(BR_REPLY);
    sm.mem.transfer(&[], true);
    assert_eq!(sm.io(), 0);
    assert_eq!(u32_at(&sm.mem.0, 260), BR_TRANSACTION_COMPLETE);
    sm.denied(
        BC_TRANSACTION,
        TxnData {
            target: reference,
            ..TxnData::default()
        },
    );
    let call = server.aidl(0, 4, &[manager, "activity"]);
    assert_eq!(server.send(BC_TRANSACTION, call), -11);
    sm.read(BR_TRANSACTION_SEC_CTX);
    let object = sm.aidl_object(Some(reference));
    assert_eq!(sm.send(BC_REPLY, object), 0);
    assert_eq!(server.io(), 0);
    assert_eq!(u32_at(&server.mem.0, 264), BR_FAILED_REPLY);
    assert_eq!(openavm_binder_close(server.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn snapshotde_can_only_ping_the_manager_and_lookup_vold_without_objects() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(101, 1000, 1, None);
    let mut apex = Service::new(102, 0, 2, None);
    assert_eq!(openavm_binder_service_open(4096, 102, 102, 0, 6), EPERM);
    assert_eq!(openavm_binder_service_open(4096, 103, 103, 1000, 6), EPERM);
    let mut helper = Service::new(103, 0, 6, None);
    assert_eq!(openavm_binder_service_open(4096, 104, 104, 0, 6), EPERM);
    assert_eq!(
        helper
            .mem
            .service(helper.handle, helper.id, BINDER_SET_CONTEXT_MGR),
        EPERM
    );
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(
        sm.mem.service(sm.handle, 101, BINDER_SET_CONTEXT_MGR_EXT),
        0
    );
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let reference = apex.publish(&mut sm, 0, b"u:r:apexd:s0\0")?;
    let ping = TxnData {
        code: 0x5f50_4e47,
        ..TxnData::default()
    };
    assert_eq!(helper.send(BC_TRANSACTION, ping), -11);
    assert_eq!(sm.read(BR_TRANSACTION_SEC_CTX).sender_pid, 103);
    assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
    assert_eq!(helper.io(), 0);
    helper.mem.received(BR_REPLY);
    let manager = "android.os.IServiceManager";
    for (code, names) in [
        (5, &[manager, "vold"][..]),
        (4, &[manager, "vold2"]),
        (4, &[manager, "apexservice"]),
        (4, &["wrong.Interface", "vold"]),
        (4, &[manager, "vold", "extra"]),
        (ping.code, &[manager, "vold"]),
    ] {
        let call = helper.aidl(0, code, names);
        helper.denied(BC_TRANSACTION, call);
    }
    let request = helper.aidl(0, 4, &[manager, "vold"]);
    helper.denied(
        BC_TRANSACTION,
        TxnData {
            flags: TF_ONE_WAY,
            ..request
        },
    );
    let object = helper.object(None);
    helper.denied(BC_TRANSACTION, object);
    helper.mem.0[200..204].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
    helper.denied(BC_TRANSACTION_SG, object);
    for code in [2, 4] {
        let call = helper.aidl(0, code, &[manager, "vold"]);
        assert_eq!(helper.send(BC_TRANSACTION, call), -11);
        assert_eq!(sm.read(BR_TRANSACTION_SEC_CTX).sender_pid, 103);
        if code == 2 {
            let reply = sm.aidl_object(Some(reference));
            assert_eq!(sm.send(BC_REPLY, reply), 0);
            assert_eq!(helper.io(), 0);
            assert_eq!(u32_at(&helper.mem.0, 264), BR_FAILED_REPLY);
        } else {
            assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
            assert_eq!(helper.io(), 0);
            assert_eq!(helper.mem.received(BR_REPLY).offsets_size, 0);
        }
    }
    assert_eq!(openavm_binder_close(helper.handle), 0);
    assert_eq!(helper.io(), EBADF);
    assert_eq!(apex.mem.service(apex.handle, apex.id, BINDER_VERSION), 0);
    assert_eq!(openavm_binder_close(apex.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn odsign_and_apex_cannot_exchange_keystore_privileges() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(81, 1000, 1, None);
    let mut apex = Service::new(82, 0, 2, None);
    let mut ks = Service::new(83, 1017, 3, None);
    assert_eq!(openavm_binder_service_open(4096, 82, 82, 0, 5), EPERM);
    let mut od = Service::new(84, 0, 5, None);
    assert_eq!(openavm_binder_service_open(4096, 85, 85, 0, 5), EPERM);
    assert_eq!(
        od.mem.service(od.handle, od.id, BINDER_SET_CONTEXT_MGR_EXT),
        EPERM
    );
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(sm.mem.service(sm.handle, 81, BINDER_SET_CONTEXT_MGR_EXT), 0);
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let ks_ref = ks.publish(&mut sm, 1017, b"u:r:keystore:s0\0")?;
    let apex_ref = apex.publish(&mut sm, 0, b"u:r:apexd:s0\0")?;
    let from_apex = apex.lookup(&mut sm, ks_ref)?;
    apex.denied(
        BC_TRANSACTION,
        TxnData {
            target: from_apex,
            sender_pid: od.id,
            ..TxnData::default()
        },
    );
    let registration = od.object(None);
    od.denied(BC_TRANSACTION, registration);
    let names = [
        "android.os.IServiceManager",
        "android.system.keystore2.IKeystoreService/default",
    ];
    for reference in [apex_ref, ks_ref] {
        let lookup = od.aidl(0, 4, &names);
        assert_eq!(od.send(BC_TRANSACTION, lookup), -11);
        let query = sm.read(BR_TRANSACTION_SEC_CTX);
        assert_eq!((query.sender_pid, query.sender_euid), (84, 0));
        let end = 256 + u64_at(&sm.mem.0, 40) as usize;
        let ctx = (u64_at(&sm.mem.0, end - 8) - 4096) as usize;
        let label = b"u:r:odsign:s0\0";
        assert_eq!(
            &sm.area.lock().map_err(|_| EIO)?[ctx..ctx + label.len()],
            label
        );
        let object = sm.aidl_object(Some(reference));
        assert_eq!(sm.send(BC_REPLY, object), 0);
        assert_eq!(od.io(), 0);
        if reference == apex_ref {
            assert_eq!(u32_at(&od.mem.0, 264), BR_FAILED_REPLY);
        }
    }
    let target = od.translated_at(od.mem.received(BR_REPLY), 4)?;
    let object = TxnData {
        target,
        ..od.object(None)
    };
    od.denied(BC_TRANSACTION, object);
    od.mem.0[200..204].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
    od.denied(BC_TRANSACTION_SG, object);
    od.denied(
        BC_TRANSACTION,
        TxnData {
            target,
            flags: TF_ONE_WAY,
            ..TxnData::default()
        },
    );
    ks.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(ks.io(), 0);
    let names = ["android.system.keystore2.IKeystoreService"];
    let request = od.aidl(target, 1, &names);
    assert_eq!(od.send(BC_TRANSACTION, request), -11);
    let txn = ks.read(BR_TRANSACTION);
    assert_eq!((txn.sender_pid, txn.sender_euid), (84, 0));
    let level = ks.aidl_object(None);
    ks.mem.0[208..216].copy_from_slice(&0x5300u64.to_le_bytes());
    assert_eq!(ks.send(BC_REPLY, level), 0);
    assert_eq!(od.io(), 0);
    let level = od.translated_at(od.mem.received(BR_REPLY), 4)?;
    assert_ne!(target, level);
    let request = od.aidl(
        level,
        1,
        &["android.system.keystore2.IKeystoreSecurityLevel"],
    );
    assert_eq!(od.send(BC_TRANSACTION, request), -11);
    ks.read(BR_TRANSACTION);
    assert_eq!(openavm_binder_close(ks.handle), 0);
    assert_eq!(od.io(), 0);
    assert_eq!(u32_at(&od.mem.0, 264), BR_DEAD_REPLY);
    assert_eq!(openavm_binder_close(od.handle), 0);
    assert_eq!(od.io(), EBADF);
    assert_eq!(openavm_binder_close(apex.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn only_keymint_begin_can_reply_with_a_new_strong_operation() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut sm = Service::new(91, 1000, 1, None);
    let mut ks = Service::new(92, 1017, 3, None);
    let mut km = Service::new(93, 9999, 4, None);
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(sm.mem.service(sm.handle, 91, BINDER_SET_CONTEXT_MGR_EXT), 0);
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);
    let reference = km.publish(&mut sm, 9999, b"u:r:hal_keymint_system:s0\0")?;
    let target = ks.lookup(&mut sm, reference)?;
    km.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(km.io(), 0);
    let device = "android.hardware.security.keymint.IKeyMintDevice";
    for (name, code, ptr, accepted) in [
        (device, 1, 0x5700u64, false),
        ("other.interface", 10, 0x5700, false),
        (device, 10, 0x5100, false),
        (device, 10, 0x5700, true),
        (device, 10, 0x5700, false),
    ] {
        let request = ks.aidl(target, code, &[name]);
        assert_eq!(ks.send(BC_TRANSACTION, request), -11);
        km.read(BR_TRANSACTION);
        let mut object = km.aidl_object(None);
        object.code = 10; // a reply cannot supply its own authorization
        km.mem.0[208..216].copy_from_slice(&ptr.to_le_bytes());
        assert_eq!(km.send(BC_REPLY, object), 0);
        assert_eq!(ks.io(), 0);
        if accepted {
            let handle = ks.translated_at(ks.mem.received(BR_REPLY), 4)?;
            assert_ne!(handle, target);
        } else {
            assert_eq!(u32_at(&ks.mem.0, 264), BR_FAILED_REPLY);
        }
    }
    assert_eq!(openavm_binder_close(km.handle), 0);
    assert_eq!(openavm_binder_close(ks.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn keymint_and_keystore_keep_distinct_binder_rights() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    static KS_READY: AtomicBool = AtomicBool::new(false);
    static KM_READY: AtomicBool = AtomicBool::new(false);
    extern "C" fn notify_ks(_: i64, action: i32) -> i32 {
        KS_READY.store(action == RAISE, Ordering::Release);
        i32::from(!matches!(action, LOWER | RAISE))
    }
    extern "C" fn notify_km(_: i64, action: i32) -> i32 {
        KM_READY.store(action == RAISE, Ordering::Release);
        i32::from(!matches!(action, LOWER | RAISE))
    }
    let mut sm = Service::new(61, 1000, 1, None);
    let mut apex = Service::new(62, 0, 2, None);
    let mut ks = Service::new(63, 1017, 3, Some(notify_ks));
    let mut km = Service::new(64, 9999, 4, Some(notify_km));
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(sm.mem.service(sm.handle, 61, BINDER_SET_CONTEXT_MGR_EXT), 0);
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);

    let km_ref = km.publish(&mut sm, 9999, b"u:r:hal_keymint_system:s0\0")?;
    let ks_ref = ks.publish(&mut sm, 1017, b"u:r:keystore:s0\0")?;
    assert_ne!(km_ref, ks_ref);
    let request = TxnData {
        target: ks.lookup(&mut sm, km_ref)?,
        code: 1,
        ..TxnData::default()
    };
    // A relayed handle grants neither a reverse call nor access from apexd.
    let to_ks = km.lookup(&mut sm, ks_ref)?;
    let from_apex = apex.lookup(&mut sm, km_ref)?;
    km.denied(
        BC_TRANSACTION,
        TxnData {
            target: to_ks,
            ..request
        },
    );
    apex.denied(
        BC_TRANSACTION,
        TxnData {
            target: from_apex,
            sender_euid: 1017,
            sender_pid: ks.id,
            ..request
        },
    );
    ks.denied(
        BC_TRANSACTION_SG,
        TxnData {
            flags: TF_ONE_WAY,
            ..request
        },
    );
    let object = TxnData {
        target: request.target,
        ..ks.object(None)
    };
    ks.denied(BC_TRANSACTION, object);
    ks.mem.0[200..204].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
    ks.denied(BC_TRANSACTION_SG, object);

    km.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(km.io(), 0);
    assert_eq!(ks.send(BC_TRANSACTION, request), -11);
    assert!(KM_READY.load(Ordering::Acquire));
    let call = km.read(BR_TRANSACTION);
    assert_eq!(
        (call.sender_pid, call.sender_euid, call.code),
        (63, 1017, 1)
    );
    assert_eq!(km.send(BC_REPLY, TxnData::default()), 0);
    assert!(KS_READY.load(Ordering::Acquire));
    assert_eq!(ks.io(), 0);
    assert_eq!(ks.mem.received(BR_REPLY).sender_euid, 9999);
    assert!(!KS_READY.load(Ordering::Acquire));

    // An object in a reply must fail, even on an authorized synchronous call.
    assert_eq!(ks.send(BC_TRANSACTION, request), -11);
    km.read(BR_TRANSACTION);
    let unexpected = km.object(None);
    assert_eq!(km.send(BC_REPLY, unexpected), 0);
    assert_eq!(ks.io(), 0);
    assert_eq!(u32_at(&ks.mem.0, 264), BR_FAILED_REPLY);
    assert_eq!(ks.send(BC_TRANSACTION, request), -11);
    km.read(BR_TRANSACTION);
    assert_eq!(openavm_binder_close(km.handle), 0);
    assert!(KS_READY.load(Ordering::Acquire));
    assert_eq!(ks.io(), 0);
    assert_eq!(u32_at(&ks.mem.0, 264), BR_DEAD_REPLY);
    assert_eq!(openavm_binder_close(ks.handle), 0);
    assert_eq!(openavm_binder_close(apex.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}

#[test]
fn relayed_service_handles_obey_the_resolved_peers_policy() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    static KS_READY: AtomicBool = AtomicBool::new(false);
    static APEX_READY: AtomicBool = AtomicBool::new(false);
    extern "C" fn notify_ks(_: i64, action: i32) -> i32 {
        KS_READY.store(action == RAISE, Ordering::Release);
        i32::from(!matches!(action, LOWER | RAISE))
    }
    extern "C" fn notify_apex(_: i64, action: i32) -> i32 {
        APEX_READY.store(action == RAISE, Ordering::Release);
        i32::from(!matches!(action, LOWER | RAISE))
    }
    let mut sm = Service::new(51, 1000, 1, None);
    let mut apex = Service::new(52, 0, 2, Some(notify_apex));
    let mut ks = Service::new(53, 1017, 3, Some(notify_ks));
    sm.mem.0[12..16].copy_from_slice(&FLAT_BINDER_FLAG_TXN_SECURITY_CTX.to_le_bytes());
    assert_eq!(sm.mem.service(sm.handle, 51, BINDER_SET_CONTEXT_MGR_EXT), 0);
    sm.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(sm.io(), 0);

    // Two outstanding calls with identical Guest pointers and separate objects.
    let a = apex.object(None);
    let k = ks.object(None);
    assert_eq!(apex.send(BC_TRANSACTION, a), -11);
    assert_eq!(ks.send(BC_TRANSACTION, k), -11);
    let request = sm.read(BR_TRANSACTION_SEC_CTX);
    assert_eq!((request.sender_pid, request.sender_euid), (52, 0));
    let a_ref = sm.translated(request)?;
    assert_eq!(sm.send(BC_REPLY, TxnData::default()), 0);
    assert!(APEX_READY.load(Ordering::Acquire));
    assert!(!KS_READY.load(Ordering::Acquire));
    assert_eq!(apex.io(), 0);
    assert_eq!(apex.mem.received(BR_REPLY).sender_euid, 1000);

    // Pass each service's handle through the manager to the other process.
    assert_eq!(apex.send(BC_TRANSACTION, TxnData::default()), -11);
    let request = sm.read(BR_TRANSACTION_SEC_CTX);
    assert_eq!((request.sender_pid, request.sender_euid), (53, 1017));
    let ctx = (u64_at(&sm.mem.0, 256 + u64_at(&sm.mem.0, 40) as usize - 8) - 4096) as usize;
    let label = b"u:r:keystore:s0\0";
    assert_eq!(
        &sm.area.lock().map_err(|_| EIO)?[ctx..ctx + label.len()],
        label
    );
    let k_ref = sm.translated(request)?;
    assert_ne!(k_ref, a_ref);
    let relay = sm.object(Some(a_ref));
    assert_eq!(sm.send(BC_REPLY, relay), 0);
    assert!(KS_READY.load(Ordering::Acquire));
    assert!(!APEX_READY.load(Ordering::Acquire));
    assert_eq!(ks.io(), 0);
    let to_apex = ks.translated(ks.mem.received(BR_REPLY))?;
    assert_eq!(sm.read(BR_TRANSACTION_SEC_CTX).sender_pid, 52);
    let relay = sm.object(Some(k_ref));
    assert_eq!(sm.send(BC_REPLY, relay), 0);
    assert_eq!(apex.io(), 0);
    let to_ks = apex.translated(apex.mem.received(BR_REPLY))?;

    // Forged identity fields, SG and oneway must not bypass the resolved UID.
    apex.denied(
        BC_TRANSACTION,
        TxnData {
            target: to_ks,
            sender_euid: 1000,
            ..TxnData::default()
        },
    );
    apex.denied(
        BC_TRANSACTION_SG,
        TxnData {
            target: to_ks,
            flags: TF_ONE_WAY,
            ..TxnData::default()
        },
    );
    ks.denied(
        BC_TRANSACTION,
        TxnData {
            target: to_apex,
            ..k
        },
    );
    ks.denied(
        BC_TRANSACTION_SG,
        TxnData {
            target: to_apex,
            flags: TF_ONE_WAY,
            ..k
        },
    );
    apex.mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false);
    assert_eq!(apex.io(), 0);
    let call = TxnData {
        target: to_apex,
        code: 9,
        ..TxnData::default()
    };
    assert_eq!(ks.send(BC_TRANSACTION, call), -11);
    assert!(APEX_READY.load(Ordering::Acquire));
    let received = apex.read(BR_TRANSACTION);
    assert_eq!(
        (received.target, received.cookie, received.code),
        (0x5100, 0x5200, 9)
    );
    assert_eq!((received.sender_pid, received.sender_euid), (53, 1017));
    assert_eq!(apex.send(BC_REPLY, TxnData::default()), 0);
    assert_eq!(ks.io(), 0);
    assert_eq!(ks.mem.received(BR_REPLY).sender_euid, 0);

    // A reply cannot smuggle an object back. Losing the callee in a later
    // transaction must also wake its non-looper caller.
    assert_eq!(ks.send(BC_TRANSACTION, call), -11);
    apex.read(BR_TRANSACTION);
    assert_eq!(apex.send(BC_REPLY, a), 0);
    assert_eq!(ks.io(), 0);
    assert_eq!(u32_at(&ks.mem.0, 264), BR_FAILED_REPLY);
    assert_eq!(ks.send(BC_TRANSACTION, call), -11);
    apex.read(BR_TRANSACTION);
    assert_eq!(openavm_binder_close(apex.handle), 0);
    assert!(KS_READY.load(Ordering::Acquire));
    assert_eq!(ks.io(), 0);
    assert_eq!(u32_at(&ks.mem.0, 264), BR_DEAD_REPLY);
    assert_eq!(openavm_binder_close(ks.handle), 0);
    assert_eq!(openavm_binder_close(sm.handle), 0);
    Ok(())
}
