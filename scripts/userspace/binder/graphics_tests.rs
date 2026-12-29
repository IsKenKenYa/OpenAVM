// SPDX-License-Identifier: AGPL-3.0-only
use super::*;

use std::cell::RefCell;

type Event = (i32, i32, u32, u64, bool);
thread_local! {
    static EVENTS: RefCell<Vec<Event>> = const { RefCell::new(Vec::new()) };
    static FAIL: Cell<Option<(i32, u32)>> = const { Cell::new(None) };
}

// No host files are used. The C peer's two ownership transfers are
// represented by distinct number spaces: 17/18 -> 57/58 -> 87/88.
extern "C" fn broker(opaque: *mut c_void, op: i32, fd: i32, index: u32, size: u64) -> i32 {
    EVENTS.with_borrow_mut(|v| v.push((op, fd, index, size, opaque.is_null())));
    if FAIL.get() == Some((op, index)) {
        return EMFILE as i32;
    }
    match op {
        TAKE => fd + 40,
        INSTALL => fd + 30,
        RELEASE | ROLLBACK => 0,
        _ => EINVAL as i32,
    }
}

fn events() -> Vec<Event> {
    EVENTS.take()
}

fn endpoint(role: Role, failed: Arc<AtomicBool>) -> Call {
    let mut call = Call::new(Identity {
        pid: 301,
        tid: 301,
        uid: 1000,
        page: 4096,
        role,
    });
    call.graphics = Some(GraphicsCall::new(broker, std::ptr::dangling_mut(), failed));
    call
}

#[test]
fn transfer_checks_order_pair_identity_sizes_and_direction() -> Result<(), i64> {
    let session = Arc::new(AtomicBool::new(false));
    let sender = endpoint(Role::Allocator, session.clone());
    let receiver = endpoint(Role::SurfaceFlinger, session.clone());
    assert!(sender.take_fd(17).is_err());
    for (fd, index, size) in [
        (2, 0, 16_384),
        (17, 0, 0),
        (17, 0, 16_385),
        (17, 0, 4_210_688),
        (18, 1, 11_372),
        (18, 2, 11_372),
    ] {
        assert!(sender.take_allocation_fd(fd, index, size).is_err());
    }
    assert!(receiver.take_allocation_fd(17, 0, 16_384).is_err());
    let unrelated: GuestFile = Box::new(1u8);
    assert!(receiver.install_fd(&unrelated).is_err());
    assert!(events().is_empty());
    let pixels = sender.take_allocation_fd(17, 0, 16_384)?;
    let metadata = sender.take_allocation_fd(18, 1, 11_372)?;
    let other = sender.take_allocation_fd(19, 0, 16_384)?;
    let wrong = sender.take_allocation_fd(20, 1, 11_372)?;
    let different = endpoint(Role::SurfaceFlinger, Arc::new(AtomicBool::new(false)));
    assert!(different.install_fd(&pixels).is_err());
    assert!(sender.install_fd(&pixels).is_err());
    assert!(receiver.install_fd(&metadata).is_err());
    assert_eq!(receiver.install_fd(&pixels), Ok(87));
    assert!(receiver.install_fd(&pixels).is_err());
    assert!(receiver.install_fd(&wrong).is_err());
    assert_eq!(receiver.install_fd(&metadata), Ok(88));
    receiver.close_fd(99);
    receiver.close_fd(87);
    receiver.close_fd(87);
    drop(receiver);
    drop((pixels, metadata, other, wrong));
    let log = events();
    assert_eq!(
        log.iter()
            .filter(|e| e.0 == ROLLBACK)
            .copied()
            .collect::<Vec<_>>(),
        [
            (ROLLBACK, 87, 0, 16_384, false),
            (ROLLBACK, 88, 1, 11_372, false)
        ]
    );
    assert_eq!(log.iter().filter(|e| e.0 == RELEASE && e.4).count(), 4);
    assert!(!session.load(Ordering::Acquire));
    Ok(())
}

#[test]
fn failed_cleanup_stops_further_descriptor_transfers() -> Result<(), i64> {
    for op in [ROLLBACK, RELEASE] {
        let session = Arc::new(AtomicBool::new(false));
        let sender = endpoint(Role::Allocator, session.clone());
        let receiver = endpoint(Role::SurfaceFlinger, session.clone());
        let pixels = sender.take_allocation_fd(17, 0, 16_384)?;
        let metadata = sender.take_allocation_fd(18, 1, 11_372)?;
        assert_eq!(receiver.install_fd(&pixels), Ok(87));
        assert_eq!(receiver.graphics.as_ref().ok_or(EIO)?.commit(), Err(EIO));
        FAIL.set(Some((op, 0)));
        drop(receiver);
        drop((pixels, metadata));
        FAIL.set(None);
        assert!(session.load(Ordering::Acquire));
        assert_eq!(sender.take_allocation_fd(19, 0, 16_384).err(), Some(EIO));
        let log = events();
        assert_eq!(log.len(), 6);
        assert!(log.contains(&(ROLLBACK, 87, 0, 16_384, false)));
        assert!(log.contains(&(RELEASE, 57, 0, 16_384, true)));
        assert!(log.contains(&(RELEASE, 58, 1, 11_372, true)));
    }
    Ok(())
}

#[test]
fn graphics_ioctl_rejects_other_service_roles_and_commands() -> Result<(), i64> {
    let _guard = SERVICES.lock().map_err(|_| EIO)?;
    let mut unrelated = Service::new(302, 1000, 11, None);
    let handle = unrelated.handle;
    let opaque = std::ptr::from_mut(&mut unrelated.mem).cast();
    for (cmd, cb, expected) in [
        (BINDER_WRITE_READ, Some(broker as Graphics), EPERM),
        (BINDER_WRITE_READ, None, EINVAL),
        (BINDER_VERSION, Some(broker as Graphics), EINVAL),
    ] {
        assert_eq!(
            openavm_binder_graphics_ioctl(
                handle,
                302,
                cmd,
                8,
                opaque,
                Some(read::<512>),
                Some(write::<512>),
                cb
            ),
            expected
        );
    }
    assert_eq!(openavm_binder_close(handle), 0);
    assert!(events().is_empty());
    Ok(())
}

extern "C" fn fail_header(opaque: *mut c_void, addr: u64, data: *const u8, size: usize) -> i32 {
    if addr == 8 && size == SIZE_BWR {
        return EFAULT as i32;
    }
    write::<512>(opaque, addr, data, size)
}

fn ioctl(peer: &mut Service, write_cb: Write) -> i64 {
    openavm_binder_graphics_ioctl(
        peer.handle,
        peer.id,
        BINDER_WRITE_READ,
        8,
        std::ptr::from_mut(&mut peer.mem).cast(),
        Some(read::<512>),
        Some(write_cb),
        Some(broker),
    )
}

fn command(peer: &mut Service, op: u32, tx: TxnData) -> i64 {
    let buf = [op.to_le_bytes().as_slice(), &tx.encode()].concat();
    peer.mem.transfer(&buf, op != BC_REPLY);
    ioctl(peer, write::<512>)
}

fn display_response() -> ([u8; 56], [u8; 16]) {
    let mut body = [0; 56];
    let mut offsets = [0; 16];
    body[4] = 1;
    for (index, at) in [8usize, 32].into_iter().enumerate() {
        body[at..at + 4].copy_from_slice(&BINDER_TYPE_FD.to_le_bytes());
        body[at + 8] = 17 + index as u8;
        body[at + 16] = 1;
        offsets[index * 8] = at as u8;
    }
    (body, offsets)
}

#[test]
fn display_channel_checks_every_object_and_offset_before_borrowing() {
    let (body, offsets) = display_response();
    assert!(allocation::display_reply(&body, &offsets));
    assert!(allocation::reply(&body, &offsets).is_none());
    let (allocation, allocation_offsets) = allocation::fixture();
    assert!(!allocation::display_reply(&allocation, &allocation_offsets));
    for len in 0..body.len() {
        assert!(!allocation::display_reply(&body[..len], &offsets));
    }
    for len in 0..offsets.len() {
        assert!(!allocation::display_reply(&body, &offsets[..len]));
        let mut wrong = offsets;
        wrong[len] ^= 1;
        assert!(!allocation::display_reply(&body, &wrong));
    }
    for at in 0..body.len() {
        if !matches!(at, 16..=19 | 40..=43) {
            let mut wrong = body;
            wrong[at] ^= 1;
            assert!(!allocation::display_reply(&wrong, &offsets), "byte {at}");
        }
    }
    for (at, duplicate) in [(16, 18), (40, 17)] {
        for fd in [0u32, 1, 2, duplicate, 0x8000_0000, u32::MAX] {
            let mut wrong = body;
            wrong[at..at + 4].copy_from_slice(&fd.to_le_bytes());
            assert!(!allocation::display_reply(&wrong, &offsets));
        }
    }
}

#[test]
fn display_channel_does_not_mix_with_allocations_or_cross_sessions() -> Result<(), i64> {
    let session = Arc::new(AtomicBool::new(false));
    let alloc = endpoint(Role::Allocator, session.clone());
    let sf = endpoint(Role::SurfaceFlinger, session.clone());
    let server = endpoint(Role::SystemServer, session.clone());
    let other = endpoint(Role::SystemServer, Arc::new(AtomicBool::new(false)));
    assert!(alloc.take_display_channel_fd(17, 0).is_err());
    assert!(server.take_display_channel_fd(17, 0).is_err());
    assert!(alloc.take_allocation_fd(17, 0, DISPLAY_ENDPOINT).is_err());
    assert!(sf.take_display_channel_fd(2, 0).is_err());
    assert!(sf.take_display_channel_fd(18, 1).is_err());
    assert!(sf.take_display_channel_fd(17, 2).is_err());
    assert!(events().is_empty());
    let pixels = alloc.take_allocation_fd(21, 0, 16_384)?;
    let metadata = alloc.take_allocation_fd(22, 1, 11_372)?;
    let receive = sf.take_display_channel_fd(17, 0)?;
    let send = sf.take_display_channel_fd(18, 1)?;
    assert!(server.install_fd(&pixels).is_err());
    assert!(sf.install_fd(&receive).is_err());
    assert!(other.install_fd(&receive).is_err());
    assert!(server.install_fd(&send).is_err());
    assert_eq!(server.install_fd(&receive), Ok(87));
    assert!(server.install_fd(&metadata).is_err());
    FAIL.set(Some((INSTALL, 1)));
    assert_eq!(server.install_fd(&send), Err(EMFILE));
    FAIL.set(None);
    drop(server);
    drop((receive, send, pixels, metadata));
    let log = events();
    assert_eq!(log.iter().filter(|e| e.0 == ROLLBACK).count(), 1);
    assert!(log.contains(&(ROLLBACK, 87, 0, 1, false)));
    assert!(log.contains(&(RELEASE, 57, 0, 1, true)));
    assert!(log.contains(&(RELEASE, 58, 1, 1, true)));
    assert!(!session.load(Ordering::Acquire));
    Ok(())
}

// Exercise the actual call stack, newly published IDisplayEventConnection
// node and translated offsets with the same ABI used by libgui.
pub(super) fn check_display_route(
    server: &mut Service,
    sf: &mut Service,
    handle: u64,
) -> Result<(), i64> {
    let mut call = server.aidl(handle, 1, &["android.gui.IDisplayEventConnection"]);
    call.flags = TF_ACCEPT_FDS;
    assert_eq!(command(server, BC_TRANSACTION, call), -11);
    let req = sf.read(BR_TRANSACTION);
    assert_eq!((req.code, req.sender_pid), (1, server.id));
    let (mut body, offsets) = display_response();
    sf.mem.0[144..200].copy_from_slice(&body);
    sf.mem.0[480..496].copy_from_slice(&offsets);
    let response = TxnData {
        buffer: 144,
        data_size: 56,
        offsets: 480,
        offsets_size: 16,
        ..TxnData::default()
    };
    assert_eq!(command(sf, BC_REPLY, response), 0);
    server.mem.transfer(&[], true);
    assert_eq!(ioctl(server, write::<512>), 0);
    let received = server.mem.received(BR_REPLY);
    let base = (received.buffer - 4096) as usize;
    let area = server.area.lock().map_err(|_| EIO)?;
    assert_eq!((received.data_size, received.offsets_size), (56, 16));
    body[16] = 87;
    body[40] = 88;
    assert_eq!(area[base..base + 56], body);
    let log = events();
    assert_eq!(log.len(), 6);
    assert_eq!(log[0], (TAKE, 17, 0, 1, false));
    assert_eq!(log[1], (TAKE, 18, 1, 1, false));
    assert_eq!(log[2], (INSTALL, 57, 0, 1, false));
    assert_eq!(log[3], (INSTALL, 58, 1, 1, false));
    assert!(log.contains(&(RELEASE, 57, 0, 1, true)));
    assert!(log.contains(&(RELEASE, 58, 1, 1, true)));
    Ok(())
}

#[derive(PartialEq, Eq, Clone, Copy)]
enum Mode {
    RequestMismatch,
    NoFdGrant,
    MissingOffsets,
    TakeFailure,
    InstallFailure,
    CopyoutFailure,
    Success,
}

// Reuse the real manager publication and translated handles in the enclosing
// test. The driver has to match the reply to the in-flight request itself.
pub(super) fn check_allocation_route(
    sf: &mut Service,
    hal: &mut Service,
    handle: u64,
) -> Result<(), i64> {
    for mode in [
        Mode::RequestMismatch,
        Mode::NoFdGrant,
        Mode::MissingOffsets,
        Mode::TakeFailure,
        Mode::InstallFailure,
        Mode::CopyoutFailure,
        Mode::Success,
    ] {
        let mut call = sf.allocate2(handle);
        match mode {
            Mode::RequestMismatch => {
                let at = call.buffer as usize + 112 + 140;
                sf.mem.0[at..at + 4].copy_from_slice(&32u32.to_le_bytes());
            }
            Mode::NoFdGrant => call.flags = 0,
            _ => {}
        }
        assert_eq!(command(sf, BC_TRANSACTION, call), -11);
        let req = hal.read(BR_TRANSACTION);
        assert_eq!((req.code, req.sender_pid), (2, sf.id));
        let (body, offsets) = allocation::fixture();
        hal.mem.0[144..380].copy_from_slice(&body);
        hal.mem.0[480..496].copy_from_slice(&offsets);
        let response = TxnData {
            buffer: 144,
            data_size: 236,
            offsets: 480,
            offsets_size: if mode == Mode::MissingOffsets { 0 } else { 16 },
            ..TxnData::default()
        };
        FAIL.set(match mode {
            Mode::TakeFailure => Some((TAKE, 1)),
            Mode::InstallFailure => Some((INSTALL, 1)),
            _ => None,
        });
        assert_eq!(command(hal, BC_REPLY, response), 0);
        sf.mem.transfer(&[], true);
        let ret = ioctl(
            sf,
            if mode == Mode::CopyoutFailure {
                fail_header
            } else {
                write::<512>
            },
        );
        FAIL.set(None);
        let log = events();
        if mode == Mode::CopyoutFailure {
            assert_eq!(ret, EFAULT);
        } else {
            assert_eq!(ret, 0);
            if mode != Mode::Success {
                assert_eq!(u32_at(&sf.mem.0, 264), BR_FAILED_REPLY);
            }
        }
        if matches!(
            mode,
            Mode::RequestMismatch | Mode::NoFdGrant | Mode::MissingOffsets
        ) {
            assert!(log.is_empty());
            continue;
        }
        assert_eq!(log[0], (TAKE, 17, 0, 16_384, false));
        assert_eq!(log[1], (TAKE, 18, 1, 11_372, false));
        let releases = log
            .iter()
            .filter(|e| e.0 == RELEASE)
            .copied()
            .collect::<Vec<_>>();
        assert!(releases.contains(&(RELEASE, 57, 0, 16_384, true)));
        if mode == Mode::TakeFailure {
            assert_eq!(log.len(), 3);
            continue;
        }
        assert!(releases.contains(&(RELEASE, 58, 1, 11_372, true)));
        assert_eq!(releases.len(), 2);
        assert_eq!(log[2], (INSTALL, 57, 0, 16_384, false));
        assert_eq!(log[3], (INSTALL, 58, 1, 11_372, false));
        if mode == Mode::InstallFailure {
            assert_eq!(log.len(), 7);
            assert!(log.contains(&(ROLLBACK, 87, 0, 16_384, false)));
        } else if mode == Mode::CopyoutFailure {
            assert_eq!(log.len(), 8);
            assert!(log.contains(&(ROLLBACK, 87, 0, 16_384, false)));
            assert!(log.contains(&(ROLLBACK, 88, 1, 11_372, false)));
        } else {
            assert_eq!(log.len(), 6);
            let received = sf.mem.received(BR_REPLY);
            let base = (received.buffer - 4096) as usize;
            let area = sf.area.lock().map_err(|_| EIO)?;
            assert_eq!((received.data_size, received.offsets_size), (236, 16));
            let mut translated = body;
            translated[48..52].copy_from_slice(&87i32.to_le_bytes());
            translated[80..84].copy_from_slice(&88i32.to_le_bytes());
            assert_eq!(area[base..base + 236], translated);
        }
    }
    Ok(())
}
