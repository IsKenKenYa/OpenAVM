//! The diagnostic node remains looper-only. The service node is shared by
//! verified Guest services. Each private hwbinder has no manager.
//! Guest addresses are never host pointers.
mod allocation;
mod display;
mod guest_cgroup;
mod guest_loop;
mod guest_meminfo;

use appos_binder::uapi::*;
use appos_binder::{
    Allocation, Caller, DisplayDecision, Driver, GuestFile, MAX_AREA, NodeKind, Opener, PollLevel,
    ProcId, Sleep, TransactionObject, Waker,
};
use std::cell::Cell;
use std::collections::BTreeMap;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex};

// Linux guest errno values, also used when exercising the adapter on Windows.
const EIO: i64 = -5;
const EPERM: i64 = -1;
const EBADF: i64 = -9;
const EFAULT: i64 = -14;
const EINVAL: i64 = -22;
const EMFILE: i64 = -24;
const EOPNOTSUPP: i64 = -95;

type Read = extern "C" fn(*mut c_void, u64, *mut u8, usize) -> i32;
type Write = extern "C" fn(*mut c_void, u64, *const u8, usize) -> i32;
type Notify = extern "C" fn(i64, i32) -> i32;
type Graphics = extern "C" fn(*mut c_void, i32, i32, u32, u64) -> i32;

// Callback ABI shared with binder.c. The callback must never wait on a Guest.
const LOWER: i32 = 0;
const RAISE: i32 = 1;
const ENTERED: i32 = 2;

struct Level {
    handle: i64,
    notify: Notify,
    failed: AtomicBool,
}

impl PollLevel for Level {
    fn raise(&self) {
        if (self.notify)(self.handle, RAISE) != 0 {
            self.failed.store(true, Ordering::Release);
        }
    }
}

impl Level {
    fn finish(&self, driver: &Driver, proc: ProcId, lower: bool) -> Result<(), i64> {
        if lower {
            if (self.notify)(self.handle, LOWER) != 0 {
                return Err(EIO);
            }
            // AppOS dropped its own lock before returning Ioctl. Re-check the
            // queue in case another sender arrived while the bit was high.
            driver.relevel(proc);
        }
        if self.failed.load(Ordering::Acquire) {
            return Err(EIO);
        }
        Ok(())
    }
}

#[derive(Clone, Copy)]
struct Identity {
    pid: i32,
    tid: i32,
    uid: u32,
    page: u64,
    role: Role,
}

#[derive(Clone, Copy, PartialEq)]
enum Role {
    Diagnostic,
    HwKeystore,
    HwSurfaceFlinger,
    HwSystemServer,
    Manager,
    Apexd,
    Keystore,
    KeyMint,
    Odsign,
    ApexSnapshot,
    SystemServer,
    SystemSuspend,
    SurfaceFlinger,
    Allocator,
    Composer,
}

impl Role {
    fn uses_broker(self) -> bool {
        !matches!(
            self,
            Self::Diagnostic | Self::HwKeystore | Self::HwSurfaceFlinger | Self::HwSystemServer
        )
    }

    fn context(self) -> &'static [u8] {
        match self {
            Self::Diagnostic => b"",
            Self::Manager => b"u:r:servicemanager:s0",
            Self::Apexd | Self::ApexSnapshot => b"u:r:apexd:s0",
            Self::Keystore | Self::HwKeystore => b"u:r:keystore:s0",
            Self::KeyMint => b"u:r:hal_keymint_system:s0",
            Self::Odsign => b"u:r:odsign:s0",
            Self::SystemServer | Self::HwSystemServer => b"u:r:system_server:s0",
            Self::SystemSuspend => b"u:r:system_suspend:s0",
            Self::SurfaceFlinger | Self::HwSurfaceFlinger => b"u:r:surfaceflinger:s0",
            Self::Allocator => b"u:r:hal_graphics_allocator_default:s0",
            Self::Composer => b"u:r:hal_graphics_composer_default:s0",
        }
    }
}

#[derive(Clone, Copy)]
struct Endpoint {
    proc: ProcId,
    id: Identity,
    role: Role,
    mapped: bool,
}

// Check the fixed String16 in the Android 17 AIDL request header. Never
// search argument bytes for an interface name. The driver keeps only the
// decision on the synchronous stack, independent of the sender's memory.
fn string16<'a>(data: &'a [u8], name: &[u8]) -> Option<&'a [u8]> {
    let size = 4 + 2 * (name.len() + 1);
    if data.len() < size || u32_at(data, 0) as usize != name.len() {
        return None;
    }
    let expected = name.iter().copied().chain([0]).flat_map(|c| [c, 0]);
    if !data[4..size].iter().copied().eq(expected) {
        return None;
    }
    data.get(size.next_multiple_of(4)..)
}

// Check the shape of a single Android 17 IServiceManager request. The
// original Guest manager applies service_contexts and SELinux add/find to
// the requested name and the driver-supplied sender SID.
fn server_request(code: u32, data: &[u8], object: TransactionObject<'_>) -> bool {
    let Some((name, tail)) = appos_binder::manager_request_fields(data) else {
        return false;
    };
    if !(2..=254).contains(&name.len())
        || !name
            .as_chunks::<2>()
            .0
            .iter()
            .all(|c| c[1] == 0 && (c[0].is_ascii_alphanumeric() || b"._-/".contains(&c[0])))
    {
        return false;
    }
    match (code, object) {
        // get/checkService, isDeclared and getDeclaredInstances.
        (1..=4 | 9 | 10, TransactionObject::None) => tail.is_empty(),
        // addService(name, strong local binder + stability, allowIsolated,
        // dumpPriority). The driver resolved the object's actual offset.
        (5, TransactionObject::LocalRequest { at }) => {
            at == data.len() - tail.len()
                && tail.len() == SIZE_FLAT + 12
                && u32_at(tail, SIZE_FLAT + 4) <= 1
        }
        _ => false,
    }
}

// Name and owner are both required: Guest UID 1000 covers several domains.
fn managed_service(data: &[u8]) -> Option<(Role, NodeKind)> {
    let (name, _) = appos_binder::manager_request_fields(data)?;
    [
        (
            "android.system.suspend.ISystemSuspend/default",
            Role::SystemSuspend,
            NodeKind::Suspend,
        ),
        ("suspend_control", Role::SystemSuspend, NodeKind::Control),
        (
            "suspend_control_internal",
            Role::SystemSuspend,
            NodeKind::Internal,
        ),
        ("SurfaceFlinger", Role::SurfaceFlinger, NodeKind::Flinger),
        (
            "SurfaceFlingerAIDL",
            Role::SurfaceFlinger,
            NodeKind::FlingerAidl,
        ),
        (
            "android.hardware.graphics.allocator.IAllocator/default",
            Role::Allocator,
            NodeKind::Allocator,
        ),
        (
            "android.hardware.graphics.composer3.IComposer/default",
            Role::Composer,
            NodeKind::Composer,
        ),
    ]
    .into_iter()
    .find_map(|(s, role, tag)| {
        name.iter()
            .copied()
            .eq(s.bytes().flat_map(|c| [c, 0]))
            .then_some((role, tag))
    })
}

// DP11.261030.003 android.system.suspend-V1-ndk.so: acquireWakeLock
// writes an AIDL byte (Parcel int32) followed by a bounded String16. Only
// a fresh returned node can subsequently accept the one-way release.
fn power_request(kind: NodeKind, code: u32, data: &[u8], oneway: bool) -> bool {
    // NDK AIBinder_associateClass obtains the descriptor from the real
    // remote Binder before either of these interfaces can be used.
    if code == u32::from_be_bytes(*b"_NTF") {
        return !oneway
            && data.is_empty()
            && matches!(kind, NodeKind::Suspend | NodeKind::WakeLock);
    }
    if code != 1 || data.get(8..12) != Some(&0x5359_5354u32.to_le_bytes()[..]) {
        return false;
    }
    match kind {
        NodeKind::Suspend if !oneway => {
            let Some(args) = string16(&data[12..], b"android.system.suspend.ISystemSuspend")
                .filter(|arg| arg.len() >= 8)
            else {
                return false;
            };
            let len = u32_at(args, 4) as usize;
            if u32_at(args, 0) > 1 || !(1..=256).contains(&len) {
                return false;
            }
            let end = 8 + 2 * len;
            args.len() == (end + 2).next_multiple_of(4)
                && args[end..end + 2] == [0, 0]
                && args[8..end].as_chunks::<2>().0.iter().all(|c| *c != [0, 0])
        }
        NodeKind::WakeLock if oneway => {
            string16(&data[12..], b"android.system.suspend.IWakeLock").is_some_and(<[u8]>::is_empty)
        }
        _ => false,
    }
}

// The Cuttlefish composer loads libui before publishing its own service.
// Match the entire IServiceManager parcel, including both String16 paddings.
// The in-process Mapper can be declared and APEX-queried, never acquired.
fn graphics_manager_query(role: Role, code: u32, data: &[u8]) -> bool {
    const TOKEN_END: usize = 12 + 4 + ("android.os.IServiceManager".len() + 1) * 2;
    let Some((name, tail)) = appos_binder::manager_request_fields(data) else {
        return false;
    };
    if !tail.is_empty()
        || data.get(TOKEN_END..TOKEN_END + 2) != Some(&[0, 0][..])
        || !data.ends_with(&[0, 0])
    {
        return false;
    }
    match (role, code) {
        (Role::Composer, 1..=4 | 9)
            if managed_service(data) == Some((Role::Allocator, NodeKind::Allocator)) =>
        {
            true
        }
        (Role::Composer, 9 | 11) | (Role::SurfaceFlinger, 11) => name
            .iter()
            .copied()
            .eq(b"mapper/minigbm".iter().flat_map(|&c| [c, 0])),
        _ => false,
    }
}

// Android BufferDescriptorInfo as serialized by Cuttlefish 17174557.
// Presence marker, sized parcelable, byte[128] name and no extra options.
fn allocator_descriptor(args: &[u8]) -> bool {
    args.len() == 176
        && u32_at(args, 0) == 1
        && u32_at(args, 4) == 172
        && u32_at(args, 8) == 128
        && u32_at(args, 172) == 0
}

fn linear_allocation(args: &[u8]) -> bool {
    if args.len() != 180 || !allocator_descriptor(&args[..176]) || u32_at(args, 176) != 1 {
        return false;
    }
    let name = &args[12..140];
    let Some(end) = name.iter().position(|&c| c == 0) else {
        return false;
    };
    // BufferUsage: only valid CPU access modes and the four display/GPU
    // flags. No protected, vendor, front-buffer, camera or encoder usages.
    const GRAPHICS: u64 = (1 << 8) | (1 << 9) | (1 << 11) | (1 << 12);
    let usage = u64_at(args, 156);
    name[..end].iter().all(|c| matches!(c, 0x20..=0x7e))
        && (1..=1024).contains(&u32_at(args, 140))
        && (1..=1024).contains(&u32_at(args, 144))
        && u32_at(args, 148) == 1
        // RGBA_8888, RGBX_8888, RGB_565, BGRA_8888 (guest-drm.c: 16/32 bpp).
        && matches!(u32_at(args, 152), 1 | 2 | 4 | 5)
        && usage != 0
        && usage & !(GRAPHICS | 0xff) == 0
        && matches!(usage & 0xf, 0 | 2 | 3)
        && matches!((usage >> 4) & 0xf, 0 | 2 | 3)
        && u64_at(args, 164) == 0
}

// Only SurfaceFlinger may request a single linear buffer. Matching the
// response to this descriptor is separate from general object permissions.
fn allocator_request(role: Role, code: u32, data: &[u8]) -> bool {
    if code == u32::from_be_bytes(*b"_NTF") {
        return data.is_empty();
    }
    if data.get(8..12) != Some(&0x5359_5354u32.to_le_bytes()[..]) {
        return false;
    }
    let Some(args) = string16(
        &data[12..],
        b"android.hardware.graphics.allocator.IAllocator",
    ) else {
        return false;
    };
    match code {
        2 => {
            role == Role::SurfaceFlinger
                && data.get(110..112) == Some(&[0, 0][..])
                && linear_allocation(args)
        }
        4 | 0xff_fffe | 0xff_ffff => args.is_empty(),
        3 => allocator_descriptor(args),
        _ => false,
    }
}

const COMPOSER: &[u8] = b"android.hardware.graphics.composer3.IComposer";
const COMPOSER_CLIENT: &[u8] = b"android.hardware.graphics.composer3.IComposerClient";
const COMPOSER_CALLBACK: &[u8] = b"android.hardware.graphics.composer3.IComposerCallback";

// Wire shapes verified against Cuttlefish 17174557 composer3-V5-ndk.
// Only startup and physical-display discovery are supported. Never admit
// a command buffer, a fence, an arbitrary Binder reference or vendor data.
fn composer_request(
    kind: NodeKind,
    code: u32,
    data: &[u8],
    object: TransactionObject<'_>,
    oneway: bool,
) -> bool {
    let token = match kind {
        NodeKind::Composer => COMPOSER,
        NodeKind::ComposerClient => COMPOSER_CLIENT,
        NodeKind::ComposerCallback => COMPOSER_CALLBACK,
        _ => return false,
    };
    let plain = object == TransactionObject::None;
    if code == u32::from_be_bytes(*b"_NTF") {
        return !oneway && plain && data.is_empty();
    }
    if data.get(8..12) != Some(&0x5359_5354u32.to_le_bytes()[..]) {
        return false;
    }
    let Some(args) = string16(&data[12..], token) else {
        return false;
    };
    let end = 12 + 4 + (token.len() + 1) * 2;
    if data[end..data.len() - args.len()].iter().any(|&b| b != 0) {
        return false;
    }
    if kind == NodeKind::ComposerClient && code == 27 {
        // registerCallback. One new, local strong object and its VINTF
        // stability word. The driver checks freshness before translation.
        return !oneway
            && args.len() == SIZE_FLAT + 4
            && u32_at(args, SIZE_FLAT) == 0x3f
            && object
                == TransactionObject::LocalRequest {
                    at: data.len() - args.len(),
                };
    }
    if !plain {
        return false;
    }
    match (kind, code, oneway) {
        (_, 0xff_fffe | 0xff_ffff, false) => args.is_empty(),
        // createClient and getCapabilities. Only createClient may receive a node.
        (NodeKind::Composer, 1 | 2, false) => args.is_empty(),
        (NodeKind::ComposerClient, 20 | 42 | 43, false) => args.is_empty(),
        (
            NodeKind::ComposerClient,
            6 | 7 | 10..=15 | 18 | 19 | 21 | 25 | 26 | 32 | 48 | 51,
            false,
        ) => args.len() == 8,
        (NodeKind::ComposerClient, 8, false) => args.len() == 4,
        (NodeKind::ComposerClient, 9 | 35, false) => args.len() == 16,
        (NodeKind::ComposerClient, 24 | 28 | 36 | 46, false) => args.len() == 12,
        // Guest-only caps for client-target slots, power mode and boolean controls.
        (NodeKind::ComposerClient, 34, false) => {
            args.len() == 12 && (1..=64).contains(&u32_at(args, 8))
        }
        (NodeKind::ComposerClient, 38, false) => args.len() == 12 && u32_at(args, 8) <= 4,
        (NodeKind::ComposerClient, 33 | 40 | 45, false) => args.len() == 12 && u32_at(args, 8) <= 1,
        // Both forms of onHotplug are synchronous. Permit connected and
        // disconnected events only. Refresh and vsync are one-way.
        (NodeKind::ComposerCallback, 1 | 8, false) => args.len() == 12 && u32_at(args, 8) <= 1,
        (NodeKind::ComposerCallback, 2 | 6, true) => args.len() == 8,
        (NodeKind::ComposerCallback, 4, true) => args.len() == 20,
        _ => false,
    }
}

impl Opener for Identity {
    fn euid(&self) -> u32 {
        self.uid
    }

    fn requires_file_grant(&self) -> bool {
        true
    }

    fn allocation_request(&self, code: u32, data: &[u8], kind: NodeKind) -> Option<Allocation> {
        if self.role == Role::SurfaceFlinger && kind == NodeKind::Allocator && code == 2 {
            allocation::request(data)
        } else {
            None
        }
    }

    fn allocation_reply(&self, data: &[u8], offsets: &[u8]) -> Option<(Allocation, u64)> {
        if self.role == Role::Allocator {
            allocation::reply(data, offsets)
        } else {
            None
        }
    }

    fn display_channel_reply(&self, data: &[u8], offsets: &[u8]) -> bool {
        self.role == Role::SurfaceFlinger && allocation::display_reply(data, offsets)
    }

    fn single_physical_id(&self, reply: &[u8]) -> Option<u64> {
        if self.role == Role::SurfaceFlinger {
            display::single_physical_id(reply)
        } else {
            None
        }
    }

    fn display_mode_reply(&self, data: &[u8], token: bool) -> bool {
        self.role == Role::SurfaceFlinger
            && if token {
                display::mode_reply(data)
            } else {
                display::mode_empty_or_error(data)
            }
    }

    fn display_brightness_reply(&self, data: &[u8]) -> bool {
        self.role == Role::SurfaceFlinger && display::brightness_reply(data)
    }

    fn display_diagnostic(&self, decision: DisplayDecision) {
        if matches!(self.role, Role::SurfaceFlinger | Role::SystemServer) {
            DISPLAY_DECISION.set(Some(decision));
        }
    }

    fn permits_transaction(
        &self,
        receiver: &[u8],
        reply: bool,
        object: TransactionObject<'_>,
        oneway: bool,
    ) -> bool {
        // Authorize by the broker's sender role and the resolved owner's
        // immutable, NUL-terminated context, never a Parcel-supplied UID.
        let Some(to) = receiver.strip_suffix(&[0]) else {
            return false;
        };
        let plain = object == TransactionObject::None;
        match self.role {
            Role::Diagnostic | Role::HwKeystore | Role::HwSurfaceFlinger | Role::HwSystemServer => {
                false
            }
            Role::Manager if to == Role::SystemServer.context() => {
                reply
                    && matches!(
                        object,
                        TransactionObject::None
                            | TransactionObject::ApexService
                            | TransactionObject::RegisteredService
                    )
            }
            Role::Manager
                if to == Role::SurfaceFlinger.context() || to == Role::Composer.context() =>
            {
                reply && (plain || object == TransactionObject::RegisteredService)
            }
            Role::Manager
                if to == Role::SystemSuspend.context() || to == Role::Allocator.context() =>
            {
                reply && plain
            }
            Role::Manager if to == Role::Odsign.context() => {
                reply
                    && (plain
                        || matches!(object, TransactionObject::Relayed(owner)
                    if owner.strip_suffix(&[0]) == Some(Role::Keystore.context())))
            }
            Role::Manager => [Role::Apexd, Role::Keystore, Role::KeyMint]
                .iter()
                .any(|peer| to == peer.context()),
            Role::Odsign => {
                !reply
                    && !oneway
                    && plain
                    && (to == Role::Manager.context() || to == Role::Keystore.context())
            }
            Role::ApexSnapshot => !reply && !oneway && plain && to == Role::Manager.context(),
            Role::SystemSuspend | Role::SurfaceFlinger | Role::Allocator | Role::Composer
                if to == Role::Manager.context() =>
            {
                !reply
                    && !oneway
                    && (plain || matches!(object, TransactionObject::LocalRequest { .. }))
            }
            Role::SystemSuspend => {
                reply
                    && to == Role::SystemServer.context()
                    && (plain || matches!(object, TransactionObject::Local { fresh: true }))
            }
            Role::Allocator => {
                reply
                    && !oneway
                    && ((to == Role::SurfaceFlinger.context()
                        && (plain || object == TransactionObject::Allocation))
                        || (to == Role::Composer.context() && plain))
            }
            Role::SurfaceFlinger | Role::Composer if to == Role::Allocator.context() => {
                !reply && !oneway && plain
            }
            Role::Composer => {
                to == Role::SurfaceFlinger.context()
                    && (plain || (reply && object == TransactionObject::Local { fresh: true }))
            }
            Role::SurfaceFlinger if to == Role::Composer.context() => {
                !oneway
                    && (plain
                        || (!reply && matches!(object, TransactionObject::LocalRequest { .. })))
            }
            Role::SurfaceFlinger => {
                reply
                    && !oneway
                    && to == Role::SystemServer.context()
                    && matches!(
                        object,
                        TransactionObject::None
                            | TransactionObject::Local { fresh: true }
                            | TransactionObject::DisplayChannel
                            | TransactionObject::DisplayTokenReply
                    )
            }
            Role::SystemServer if to == Role::SystemSuspend.context() => !reply && plain,
            Role::SystemServer if to == Role::SurfaceFlinger.context() => {
                !reply && !oneway && (plain || object == TransactionObject::DisplayTokenRequest)
            }
            Role::SystemServer => {
                !reply
                    && !oneway
                    && ((to == Role::Manager.context()
                        && (plain || matches!(object, TransactionObject::LocalRequest { .. })))
                        || (to == Role::Apexd.context() && plain))
            }
            _ if to == Role::Manager.context() => true,
            Role::Keystore if to == Role::Odsign.context() => {
                reply && (plain || matches!(object, TransactionObject::Local { .. }))
            }
            Role::Keystore => {
                !reply
                    && plain
                    && (to == Role::Apexd.context() || (!oneway && to == Role::KeyMint.context()))
            }
            Role::Apexd => {
                reply
                    && plain
                    && (to == Role::Keystore.context() || to == Role::SystemServer.context())
            }
            Role::KeyMint => {
                reply
                    && to == Role::Keystore.context()
                    && (plain || matches!(object, TransactionObject::Local { fresh: true }))
            }
        }
    }

    fn permits_request(
        &self,
        target: u32,
        code: u32,
        data: Option<&[u8]>,
        object: TransactionObject<'_>,
        (kind, physical_id): (NodeKind, Option<u64>),
        oneway: bool,
    ) -> bool {
        if !matches!(
            self.role,
            Role::ApexSnapshot
                | Role::SystemServer
                | Role::SystemSuspend
                | Role::SurfaceFlinger
                | Role::Allocator
                | Role::Composer
        ) {
            return true;
        }
        let Some(data) = data else { return false };
        if target != 0 {
            if matches!(
                kind,
                NodeKind::Composer | NodeKind::ComposerClient | NodeKind::ComposerCallback
            ) {
                let caller = if kind == NodeKind::ComposerCallback {
                    Role::Composer
                } else {
                    Role::SurfaceFlinger
                };
                return self.role == caller && composer_request(kind, code, data, object, oneway);
            }
            if kind == NodeKind::Allocator {
                return matches!(self.role, Role::SurfaceFlinger | Role::Composer)
                    && !oneway
                    && object == TransactionObject::None
                    && allocator_request(self.role, code, data);
            }
            if matches!(
                kind,
                NodeKind::FlingerAidl | NodeKind::DisplayEventConnection
            ) {
                if self.role != Role::SystemServer || oneway {
                    return false;
                }
                return match object {
                    TransactionObject::None => display::request(kind, code, data, physical_id),
                    TransactionObject::DisplayTokenRequest => {
                        kind == NodeKind::FlingerAidl
                            && matches!(code, 50 | 54)
                            && physical_id.is_some()
                            && display::token_request(data)
                    }
                    _ => false,
                };
            }
            if kind != NodeKind::Other {
                return self.role == Role::SystemServer
                    && object == TransactionObject::None
                    && power_request(kind, code, data, oneway);
            }
            // DP11.261030.003 IApexService.getActivePackages has no arguments.
            // Code 7 on handle zero would instead register a notification.
            return self.role == Role::SystemServer
                && code == 7
                && object == TransactionObject::None
                && data.get(8..12) == Some(&0x5359_5354u32.to_le_bytes()[..])
                && data
                    .get(12..)
                    .and_then(|arg| string16(arg, b"android.apex.IApexService"))
                    .is_some_and(<[u8]>::is_empty);
        }
        // libbinder pings handle zero while creating its context proxy.
        if code == 0x5f50_4e47 {
            return data.is_empty() && object == TransactionObject::None;
        }
        // DP11.261030.003 openDeclaredPassthroughHal checks isDeclared (9)
        // then updatableViaApex (11). Only this mapper gets the second
        // query. Its optional string reply grants no object or fd.
        if (self.role == Role::SurfaceFlinger && code == 11)
            || (self.role == Role::Composer && code != 5)
        {
            return !oneway
                && object == TransactionObject::None
                && graphics_manager_query(self.role, code, data);
        }
        if self.role == Role::SystemServer {
            // DP11.261030.003 IServiceManager.getServiceDebugInfo(). No
            // String16 service argument, callback, fd or returned handles.
            // The Guest service manager still applies service_manager:list.
            if code == 16 {
                return !oneway
                    && object == TransactionObject::None
                    && data.get(8..12) == Some(&0x5359_5354u32.to_le_bytes()[..])
                    && string16(&data[12..], b"android.os.IServiceManager")
                        .is_some_and(<[u8]>::is_empty)
                    && data.ends_with(&[0, 0]);
            }
            return server_request(code, data, object)
                && (code != 5 || managed_service(data).is_none());
        }
        if matches!(
            self.role,
            Role::SystemSuspend | Role::SurfaceFlinger | Role::Allocator | Role::Composer
        ) {
            return !oneway
                && server_request(code, data, object)
                && if code == 5 {
                    managed_service(data).is_some_and(|(owner, _)| owner == self.role)
                } else {
                    self.role == Role::SurfaceFlinger && object == TransactionObject::None
                };
        }
        (1..=4).contains(&code)
            && data
                .get(12..)
                .and_then(|arg| string16(arg, b"android.os.IServiceManager"))
                .and_then(|arg| string16(arg, b"vold"))
                .is_some_and(<[u8]>::is_empty)
    }

    fn accepts_transaction(&self, reply: bool, object: TransactionObject<'_>) -> bool {
        // The daemon and --snapshotde share a Guest SID, but only the daemon
        // accepts inbound calls. A snapshot lookup cannot receive handles.
        match self.role {
            Role::ApexSnapshot => reply && object == TransactionObject::None,
            Role::SystemServer => {
                reply
                    && matches!(
                        object,
                        TransactionObject::None
                            | TransactionObject::ApexService
                            | TransactionObject::RegisteredService
                            | TransactionObject::Local { fresh: true }
                            | TransactionObject::DisplayChannel
                            | TransactionObject::DisplayTokenReply
                    )
            }
            Role::SurfaceFlinger => {
                object == TransactionObject::None
                    || (!reply && object == TransactionObject::DisplayTokenRequest)
                    || (reply
                        && matches!(
                            object,
                            TransactionObject::RegisteredService
                                | TransactionObject::Allocation
                                | TransactionObject::Local { fresh: true }
                        ))
            }
            Role::Composer => {
                object == TransactionObject::None
                    || (reply && object == TransactionObject::RegisteredService)
                    || (!reply && matches!(object, TransactionObject::LocalRequest { .. }))
            }
            Role::SystemSuspend | Role::Allocator => object == TransactionObject::None,
            _ => true,
        }
    }

    fn expected_kind(&self, target: u32, code: u32, data: &[u8], kind: NodeKind) -> NodeKind {
        match (self.role, target, code) {
            (Role::SystemServer | Role::SurfaceFlinger | Role::Composer, 0, 1..=4)
            | (
                Role::SystemSuspend | Role::SurfaceFlinger | Role::Allocator | Role::Composer,
                0,
                5,
            ) => managed_service(data).map_or(NodeKind::Other, |(_, kind)| kind),
            (Role::SystemServer, _, 1) if kind == NodeKind::Suspend => NodeKind::WakeLock,
            (Role::SystemServer, _, 2) if kind == NodeKind::FlingerAidl => {
                NodeKind::DisplayEventConnection
            }
            (Role::SystemServer, _, 7) if kind == NodeKind::FlingerAidl => NodeKind::DisplayToken,
            (Role::SurfaceFlinger, _, 1) if kind == NodeKind::Composer => NodeKind::ComposerClient,
            (Role::SurfaceFlinger, _, 27) if kind == NodeKind::ComposerClient => {
                NodeKind::ComposerCallback
            }
            _ => NodeKind::Other,
        }
    }

    fn is_apex_daemon(&self) -> bool {
        self.role == Role::Apexd
    }

    fn allows_reply_object(&self, receiver: &[u8], code: u32, data: &[u8]) -> bool {
        let (Some(to), Some(token)) = (receiver.strip_suffix(&[0]), data.get(12..)) else {
            return false;
        };
        match self.role {
            Role::Composer if to == Role::Manager.context() && (1..=4).contains(&code) => {
                graphics_manager_query(self.role, code, data)
            }
            Role::SurfaceFlinger if to == Role::Manager.context() && (1..=4).contains(&code) => {
                matches!(
                    managed_service(data),
                    Some(
                        (Role::Allocator, NodeKind::Allocator)
                            | (Role::Composer, NodeKind::Composer)
                    )
                )
            }
            Role::SurfaceFlinger if to == Role::Composer.context() && code == 1 => {
                string16(token, COMPOSER).is_some_and(<[u8]>::is_empty)
            }
            Role::SystemServer if to == Role::Manager.context() && (1..=4).contains(&code) => {
                // Issued only for a checked, plain, synchronous lookup. The
                // driver must still resolve the reply's single strong handle.
                managed_service(data).is_some_and(|(owner, kind)| {
                    owner == Role::SystemSuspend || (kind == NodeKind::FlingerAidl && code == 2)
                }) || string16(token, b"android.os.IServiceManager")
                    .and_then(|arg| string16(arg, b"apexservice"))
                    .is_some_and(<[u8]>::is_empty)
            }
            Role::SystemServer if to == Role::SystemSuspend.context() => code == 1,
            Role::SystemServer if to == Role::SurfaceFlinger.context() => {
                // permits_request checked the exact layer or enumerated ID
                // before the driver considers this synchronous reply grant.
                matches!(code, 2 | 7) && string16(token, b"android.gui.ISurfaceComposer").is_some()
            }
            Role::Odsign if to == Role::Manager.context() && (1..=4).contains(&code) => {
                string16(token, b"android.os.IServiceManager")
                    .and_then(|arg| {
                        string16(arg, b"android.system.keystore2.IKeystoreService/default")
                    })
                    .is_some()
            }
            // getSecurityLevel, getKeyEntry and createOperation.
            Role::Odsign if to == Role::Keystore.context() => {
                (matches!(code, 1 | 2)
                    && string16(token, b"android.system.keystore2.IKeystoreService").is_some())
                    || (code == 1
                        && string16(token, b"android.system.keystore2.IKeystoreSecurityLevel")
                            .is_some())
            }
            // IKeyMintDevice.begin returns a new IKeyMintOperation.
            Role::Keystore if to == Role::KeyMint.context() && code == 10 => {
                string16(token, b"android.hardware.security.keymint.IKeyMintDevice").is_some()
            }
            _ => false,
        }
    }
}

struct Wake(std::thread::Thread);
impl Waker for Wake {
    fn wake(&self) {
        self.0.unpark();
    }
}

const TAKE: i32 = 1;
const INSTALL: i32 = 2;
const ROLLBACK: i32 = 3;
const RELEASE: i32 = 4;

// ABI tag for a verified BitTube endpoint. It is never a valid file size
// for either half of a minigbm allocation. The driver grant selects the
// route, not the size of a Guest file.
const DISPLAY_ENDPOINT: u64 = 1;

#[derive(Clone, Copy, PartialEq, Eq)]
enum GraphicsRoute {
    Allocation,
    DisplayChannel,
}

// An AppOS GuestFile can outlive the sender's ioctl and can also be
// discarded on peer death. Only the broker-owned duplicate survives.
struct GraphicsFile {
    route: GraphicsRoute,
    fd: i32,
    first: i32,
    index: u32,
    size: u64,
    callback: Graphics,
    failed: Arc<AtomicBool>,
}

impl Drop for GraphicsFile {
    fn drop(&mut self) {
        if (self.callback)(
            std::ptr::null_mut(),
            RELEASE,
            self.fd,
            self.index,
            self.size,
        ) != 0
        {
            self.failed.store(true, Ordering::Release);
        }
    }
}

#[derive(Clone, Copy)]
struct Delivery {
    route: GraphicsRoute,
    broker: i32,
    guest: i32,
    size: u64,
}

// The broker and its opaque transaction pointer are borrowed only through
// this call. Keep installed references tentative until BOTH the translated
// read and BWR header have been copied out and the device is still live.
struct GraphicsCall {
    callback: Graphics,
    opaque: *mut c_void,
    failed: Arc<AtomicBool>,
    first: Cell<Option<(i32, i32, GraphicsRoute)>>,
    delivered: Cell<[Option<Delivery>; 2]>,
}

impl GraphicsCall {
    fn new(callback: Graphics, opaque: *mut c_void, failed: Arc<AtomicBool>) -> Self {
        Self {
            callback,
            opaque,
            failed,
            first: Cell::new(None),
            delivered: Cell::new([None; 2]),
        }
    }

    fn receive(&self, op: i32, fd: i32, index: u32, size: u64) -> Result<i32, i64> {
        if self.failed.load(Ordering::Acquire) {
            return Err(EIO);
        }
        match (self.callback)(self.opaque, op, fd, index, size) {
            new @ 3.. => Ok(new),
            errno @ -4095..=-1 => Err(i64::from(errno)),
            _ => Err(EIO),
        }
    }

    fn take(&self, route: GraphicsRoute, fd: i32, index: u32, size: u64) -> Result<GuestFile, i64> {
        // AppOS preflights the two offsets and matches the request before
        // either callback. Do not let the second FD stand alone if TAKE
        // for the first one failed. Never interpret a Guest fd locally.
        let previous = self.first.take();
        if fd < 3 {
            return Err(EBADF);
        }
        match (route, index) {
            (GraphicsRoute::Allocation, 0)
                if (16_384..=4_194_304).contains(&size) && size.is_multiple_of(16_384) => {}
            (GraphicsRoute::Allocation, 1) if size == appos_binder::ALLOCATION_METADATA_SIZE => {}
            (GraphicsRoute::DisplayChannel, 0 | 1) if size == DISPLAY_ENDPOINT => {}
            _ => return Err(EPERM),
        }
        match (index, previous) {
            (0, None) => {}
            (1, Some((source, _, kind))) if route == kind && source != fd => {}
            _ => return Err(EPERM),
        }
        let held = self.receive(TAKE, fd, index, size)?;
        let first = if let Some((_, prior, _)) = previous {
            if held == prior {
                // Only one owned descriptor exists. Its original owner
                // will close it, so never wrap it in a second owner.
                self.failed.store(true, Ordering::Release);
                return Err(EIO);
            }
            prior
        } else {
            self.first.set(Some((fd, held, route)));
            held
        };
        Ok(Box::new(GraphicsFile {
            route,
            fd: held,
            first,
            index,
            size,
            callback: self.callback,
            failed: self.failed.clone(),
        }))
    }

    fn install(&self, route: GraphicsRoute, file: &GuestFile) -> Result<i32, i64> {
        let file = file.downcast_ref::<GraphicsFile>().ok_or(EPERM)?;
        if file.route != route
            || !Arc::ptr_eq(&self.failed, &file.failed)
            || !std::ptr::fn_addr_eq(self.callback, file.callback)
        {
            return Err(EPERM);
        }
        let mut pair = self.delivered.get();
        match (file.index, pair) {
            (0, [None, None]) if file.first == file.fd => {}
            (1, [Some(first), None])
                if first.route == route && first.broker == file.first && file.fd != file.first => {}
            _ => return Err(EPERM),
        }
        let guest = self.receive(INSTALL, file.fd, file.index, file.size)?;
        if pair[0].is_some_and(|prior| prior.guest == guest) {
            self.failed.store(true, Ordering::Release);
            return Err(EIO);
        }
        pair[file.index as usize] = Some(Delivery {
            route,
            broker: file.fd,
            guest,
            size: file.size,
        });
        self.delivered.set(pair);
        Ok(guest)
    }

    fn rollback(&self, guest: i32) {
        let mut pair = self.delivered.get();
        for (index, slot) in pair.iter_mut().enumerate() {
            if let Some(file) = *slot
                && file.guest == guest
            {
                *slot = None;
                self.delivered.set(pair);
                if (self.callback)(self.opaque, ROLLBACK, guest, index as u32, file.size) != 0 {
                    self.failed.store(true, Ordering::Release);
                }
                return;
            }
        }
    }

    fn commit(&self) -> Result<(), i64> {
        match self.delivered.get() {
            [None, None] => Ok(()),
            [Some(_), Some(_)] => {
                self.delivered.set([None; 2]);
                Ok(())
            }
            _ => Err(EIO),
        }
    }
}

impl Drop for GraphicsCall {
    fn drop(&mut self) {
        for file in self.delivered.get().into_iter().rev().flatten() {
            self.rollback(file.guest);
        }
    }
}

struct Call {
    id: Identity,
    opaque: *mut c_void,
    read: Option<Read>,
    write: Option<Write>,
    graphics: Option<GraphicsCall>,
    transfer: Option<Transfer>,
    entered: Cell<bool>,
    write_failed: Cell<bool>,
}

struct Transfer {
    addr: u64,
    header: [u8; SIZE_BWR],
    start: u64,
    cmds: Vec<u8>,
}

impl Call {
    fn new(id: Identity) -> Self {
        Self {
            id,
            opaque: std::ptr::null_mut(),
            read: None,
            write: None,
            graphics: None,
            transfer: None,
            entered: Cell::new(false),
            write_failed: Cell::new(false),
        }
    }

    // Snapshot both guest buffers so nothing can substitute a transaction after
    // validation. AOSP setupPolling sends a standalone BC_ENTER_LOOPER and
    // subsequently listens for commands on the driver's own readiness queue.
    fn check_transfer(&mut self, arg: u64, role: Role) -> Result<(), i64> {
        let mut bwr = [0; SIZE_BWR];
        self.read_mem(arg, &mut bwr)?;
        let write_size = u64_at(&bwr, 0);
        let consumed = u64_at(&bwr, 8);
        let write_addr = u64_at(&bwr, 16);
        let read_size = u64_at(&bwr, 24);
        let received = u64_at(&bwr, 32);
        if role == Role::Diagnostic
            && !(consumed == 0
                && received == 0
                && ((write_size == 0 && (4..=1_048_576).contains(&read_size))
                    || (write_size == 4 && read_size == 0)))
        {
            return Err(EOPNOTSUPP);
        }
        if write_size > MAX_AREA as u64
            || read_size > MAX_AREA as u64
            || consumed > write_size
            || received > read_size
            || (read_size != 0 && read_size < 4)
        {
            return Err(EINVAL);
        }
        if read_size != 0 {
            let buffer = u64_at(&bwr, 40);
            if buffer == 0 || buffer.checked_add(read_size).is_none() {
                return Err(EFAULT);
            }
        }
        // A nonblocking read can return EAGAIN after delivering a write.
        // Only copy and submit the tail the driver did not consume.
        if write_size != 0 && (write_addr == 0 || write_addr.checked_add(write_size).is_none()) {
            return Err(EFAULT);
        }
        let start = write_addr + consumed;
        let mut cmds = vec![0; (write_size - consumed) as usize];
        self.read_mem(start, &mut cmds)?;
        if role == Role::Diagnostic
            && !cmds.is_empty()
            && !matches!(
                u32_at(&cmds, 0),
                BC_ENTER_LOOPER | BC_REGISTER_LOOPER | BC_EXIT_LOOPER
            )
        {
            return Err(EOPNOTSUPP);
        }
        self.transfer = Some(Transfer {
            addr: arg,
            header: bwr,
            start,
            cmds,
        });
        Ok(())
    }
}

impl Caller for Call {
    fn pid(&self) -> i32 {
        self.id.pid
    }
    fn tid(&self) -> i32 {
        self.id.tid
    }
    fn euid(&self) -> u32 {
        self.id.uid
    }
    fn read_mem(&self, addr: u64, out: &mut [u8]) -> Result<(), i64> {
        if out.is_empty() {
            return Ok(());
        }
        if let Some(t) = &self.transfer
            && addr == t.addr
            && out.len() == SIZE_BWR
        {
            out.copy_from_slice(&t.header);
            return Ok(());
        }
        let read = self.read.ok_or(EFAULT)?;
        if addr == 0
            || addr.checked_add(out.len() as u64).is_none()
            || read(self.opaque, addr, out.as_mut_ptr(), out.len()) != 0
        {
            return Err(EFAULT);
        }
        Ok(())
    }
    fn read_mem_short(&self, addr: u64, out: &mut [u8]) -> usize {
        if let Some(t) = &self.transfer
            && let Some(idx) = addr.checked_sub(t.start)
            && let Some(cmds) = t.cmds.get(idx as usize..)
        {
            let count = cmds.len().min(out.len());
            out[..count].copy_from_slice(&cmds[..count]);
            return count;
        }
        0
    }
    fn write_mem(&self, addr: u64, data: &[u8]) -> Result<(), i64> {
        if addr == 0
            || addr.checked_add(data.len() as u64).is_none()
            || self
                .write
                .is_none_or(|write| write(self.opaque, addr, data.as_ptr(), data.len()) != 0)
        {
            self.write_failed.set(true);
            return Err(EFAULT);
        }
        // A queued driver error can stop a write with ret=0 and zero consumed.
        // Acknowledge only a BC_ENTER_LOOPER the driver actually consumed.
        if let Some(t) = &self.transfer
            && t.addr == addr
            && t.cmds == BC_ENTER_LOOPER.to_le_bytes()
            && data.len() == SIZE_BWR
            && u64_at(data, 8) == u64_at(&t.header, 0)
        {
            self.entered.set(true);
        }
        Ok(())
    }
    // setupPolling waits outside the driver, in the Guest's epoll loop.
    fn sleep(&self) -> Sleep {
        Sleep::Interrupted
    }
    fn waker(&self) -> Arc<dyn Waker> {
        Arc::new(Wake(std::thread::current()))
    }
    fn take_fd(&self, _: i32) -> Result<GuestFile, i64> {
        Err(EOPNOTSUPP)
    }
    fn take_allocation_fd(&self, fd: i32, index: u32, size: u64) -> Result<GuestFile, i64> {
        if self.id.role != Role::Allocator {
            return Err(EPERM);
        }
        self.graphics
            .as_ref()
            .ok_or(EOPNOTSUPP)?
            .take(GraphicsRoute::Allocation, fd, index, size)
    }
    fn take_display_channel_fd(&self, fd: i32, index: u32) -> Result<GuestFile, i64> {
        if self.id.role != Role::SurfaceFlinger {
            return Err(EPERM);
        }
        self.graphics.as_ref().ok_or(EOPNOTSUPP)?.take(
            GraphicsRoute::DisplayChannel,
            fd,
            index,
            DISPLAY_ENDPOINT,
        )
    }
    fn install_fd(&self, file: &GuestFile) -> Result<i32, i64> {
        let route = match self.id.role {
            Role::SurfaceFlinger => GraphicsRoute::Allocation,
            Role::SystemServer => GraphicsRoute::DisplayChannel,
            _ => return Err(EPERM),
        };
        self.graphics
            .as_ref()
            .ok_or(EOPNOTSUPP)?
            .install(route, file)
    }
    fn close_fd(&self, fd: i32) {
        if let Some(graphics) = &self.graphics {
            graphics.rollback(fd);
        }
    }
}

struct Device {
    driver: Arc<Driver>,
    node: usize,
    service_node: usize,
    hwbinder_node: usize,
    flinger_hwbinder_node: usize,
    server_hwbinder_node: usize,
    failed: Arc<AtomicBool>,
    next: i64,
    opened: BTreeMap<i64, Endpoint>,
    levels: BTreeMap<i64, Arc<Level>>,
}

static DEVICE: LazyLock<Mutex<Device>> = LazyLock::new(|| {
    let driver = Driver::new();
    let node = driver.add_device();
    let service_node = driver.add_device();
    let hwbinder_node = driver.add_device();
    let flinger_hwbinder_node = driver.add_device();
    let server_hwbinder_node = driver.add_device();
    Mutex::new(Device {
        driver,
        node,
        service_node,
        hwbinder_node,
        flinger_hwbinder_node,
        server_hwbinder_node,
        failed: Arc::new(AtomicBool::new(false)),
        next: 1,
        opened: BTreeMap::new(),
        levels: BTreeMap::new(),
    })
});

// No unwinding into C. Treat a poisoned instance as unavailable, never as success.
fn dispatch(f: impl FnOnce(&mut Device) -> Result<i64, i64> + std::panic::UnwindSafe) -> i64 {
    match std::panic::catch_unwind(|| {
        let mut device = DEVICE.lock().map_err(|_| EIO)?;
        f(&mut device)
    }) {
        Ok(Ok(v) | Err(v)) => v,
        Err(_) => EIO,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_open(page_size: u32, pid: i32, tid: i32, euid: u32) -> i64 {
    open(page_size, pid, tid, euid, Role::Diagnostic)
}

/// The local runner verifies the keystore2 executable and Guest domain.
/// AppOS resolves handle zero on this device only. With no hwservicemanager
/// the actual transaction returns BR_DEAD_REPLY, never a framework handle.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_hwbinder_open(page_size: u32, pid: i32, tid: i32, euid: u32) -> i64 {
    if euid != 1017 {
        return EPERM;
    }
    open(page_size, pid, tid, euid, Role::HwKeystore)
}

/// Private, managerless hwbinder for the verified Guest compositor. This
/// device cannot route to Keystore, the framework or any host HAL.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_flinger_hwbinder_open(
    page_size: u32,
    pid: i32,
    tid: i32,
    euid: u32,
) -> i64 {
    if euid != 1000 {
        return EPERM;
    }
    open(page_size, pid, tid, euid, Role::HwSurfaceFlinger)
}

/// Only the verified system_server child can reach this entry point in
/// the runner. It shares UID 1000 with SurfaceFlinger on separate devices.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_server_hwbinder_open(
    page_size: u32,
    pid: i32,
    tid: i32,
    euid: u32,
) -> i64 {
    if euid != 1000 {
        return EPERM;
    }
    open(page_size, pid, tid, euid, Role::HwSystemServer)
}

/// The broker has already verified the source process and its Guest domain.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_service_open(
    page_size: u32,
    pid: i32,
    tid: i32,
    uid: u32,
    role: i32,
) -> i64 {
    let role = match (role, uid) {
        (1, 1000) => Role::Manager,
        (2, 0) => Role::Apexd,
        (3, 1017) => Role::Keystore,
        (4, 9999) => Role::KeyMint,
        (5, 0) => Role::Odsign,
        (6, 0) => Role::ApexSnapshot,
        (7, 1000) => Role::SystemServer,
        (8, 1000) => Role::SystemSuspend,
        (9, 1000) => Role::SurfaceFlinger,
        (10, 1000) => Role::Allocator,
        (11, 1000) => Role::Composer,
        _ => return EPERM,
    };
    open(page_size, pid, tid, uid, role)
}

impl Device {
    // A nonblocking sender has no sleeping AppOS thread to wake. AppOS
    // automatically raises a looper on directed work, but the reply to a
    // normal client thread also needs to wake the broker-side poller.
    fn relevel_clients(&self) {
        for handle in self.levels.keys() {
            if let Some(peer) = self.opened.get(handle)
                && matches!(
                    peer.role,
                    Role::Apexd
                        | Role::Keystore
                        | Role::KeyMint
                        | Role::Odsign
                        | Role::ApexSnapshot
                        | Role::SystemServer
                        | Role::SystemSuspend
                        | Role::SurfaceFlinger
                        | Role::Allocator
                        | Role::Composer
                )
            {
                self.driver.relevel(peer.proc);
            }
        }
    }

    fn check_session(&self, role: Role) -> Result<(), i64> {
        if role.uses_broker() && self.failed.load(Ordering::Acquire) {
            return Err(EIO);
        }
        Ok(())
    }
}

fn open(page_size: u32, pid: i32, tid: i32, euid: u32, role: Role) -> i64 {
    dispatch(|d| {
        d.check_session(role)?;
        if !matches!(page_size, 4096 | 16384) || pid <= 0 || tid <= 0 {
            return Err(EINVAL);
        }
        if d.opened.len() >= 16 {
            return Err(EMFILE);
        }
        let id = Identity {
            page: page_size.into(),
            pid,
            tid,
            uid: euid,
            role,
        };
        let handle = d.next;
        d.next = handle.checked_add(1).ok_or(EMFILE)?;
        let node = match role {
            Role::Diagnostic => d.node,
            Role::HwKeystore | Role::HwSurfaceFlinger | Role::HwSystemServer => {
                if d.opened.values().any(|peer| peer.role == role) {
                    return Err(EPERM);
                }
                if role == Role::HwKeystore {
                    d.hwbinder_node
                } else if role == Role::HwSystemServer {
                    d.server_hwbinder_node
                } else {
                    d.flinger_hwbinder_node
                }
            }
            _ => {
                if d.opened.values().any(|peer| {
                    peer.role.uses_broker()
                        && (peer.id.page != id.page || peer.id.pid == pid || peer.role == role)
                }) {
                    return Err(EPERM);
                }
                d.service_node
            }
        };
        let proc = d
            .driver
            .open(node, &Call::new(id), Arc::new(id), role.context());
        d.opened.insert(
            handle,
            Endpoint {
                proc,
                id,
                role,
                mapped: false,
            },
        );
        Ok(handle)
    })
}

/// Install once at open, before any Guest ioctl. Release the driver first on
/// close so that no callback can address a recycled notification descriptor.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_subscribe(handle: i64, notify: Option<Notify>) -> i64 {
    dispatch(|d| {
        let endpoint = d.opened.get(&handle).ok_or(EBADF)?;
        d.check_session(endpoint.role)?;
        if d.levels.contains_key(&handle) {
            return Err(EINVAL);
        }
        let level = Arc::new(Level {
            handle,
            notify: notify.ok_or(EINVAL)?,
            failed: AtomicBool::new(false),
        });
        d.driver.set_level(endpoint.proc, level.clone());
        d.levels.insert(handle, level);
        Ok(0)
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_close(handle: i64) -> i64 {
    dispatch(|d| {
        let endpoint = d.opened.remove(&handle).ok_or(EBADF)?;
        d.driver.release(endpoint.proc);
        d.levels.remove(&handle);
        if endpoint.role.uses_broker() {
            d.relevel_clients();
        }
        Ok(0)
    })
}

/// The runner supplies the guest's read-only mapping. The driver keeps a private
/// area until close. Transaction delivery is disabled until these share storage.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_mmap(handle: i64, base: u64, len: u64, prot: i32) -> i64 {
    dispatch(|d| {
        let &Endpoint { proc, id, role, .. } = d.opened.get(&handle).ok_or(EBADF)?;
        if role.uses_broker() {
            return Err(EPERM);
        }
        if base == 0 || !base.is_multiple_of(id.page) || len == 0 || len > MAX_AREA as u64 {
            return Err(EINVAL);
        }
        let size = len.next_multiple_of(id.page);
        base.checked_add(size).ok_or(EINVAL)?;
        let size = d.driver.check_mmap(proc, &Call::new(id), size, prot)?;
        if prot != 1 {
            return Err(EOPNOTSUPP);
        }
        d.driver.map_area(proc, Box::new(vec![0_u8; size]), size);
        d.driver.area_mapped(proc, base);
        d.opened.get_mut(&handle).ok_or(EBADF)?.mapped = true;
        Ok(0)
    })
}

// BufferSpace cannot report write errors to AppOS. A failed or out-of-range
// write permanently disables the service node, including work already queued.
#[cfg(any(unix, test))]
struct Region<F> {
    len: usize,
    failed: Arc<AtomicBool>,
    store: F,
}

#[cfg(any(unix, test))]
impl<F: FnMut(u64, &[u8]) -> std::io::Result<()> + Send> appos_binder::BufferSpace for Region<F> {
    fn write(&mut self, off: usize, data: &[u8]) {
        if self.failed.load(Ordering::Acquire) {
            return;
        }
        if off.checked_add(data.len()).is_none_or(|end| end > self.len)
            || (self.store)(off as u64, data).is_err()
        {
            self.failed.store(true, Ordering::Release);
        }
    }

    fn clear(&mut self, mut off: usize, mut len: usize) {
        static ZERO: [u8; 4096] = [0; 4096];
        if off.checked_add(len).is_none_or(|end| end > self.len) {
            self.failed.store(true, Ordering::Release);
            return;
        }
        while len != 0 && !self.failed.load(Ordering::Acquire) {
            let n = ZERO.len().min(len);
            self.write(off, &ZERO[..n]);
            off += n;
            len -= n;
        }
    }
}

#[cfg(any(unix, test))]
fn map_service<F>(d: &mut Device, handle: i64, base: u64, len: u64, store: F) -> Result<i64, i64>
where
    F: FnMut(u64, &[u8]) -> std::io::Result<()> + Send + 'static,
{
    let endpoint = *d.opened.get(&handle).ok_or(EBADF)?;
    if !endpoint.role.uses_broker() {
        return Err(EPERM);
    }
    d.check_session(endpoint.role)?;
    let page = endpoint.id.page;
    if base == 0
        || !base.is_multiple_of(page)
        || len == 0
        || len > MAX_AREA as u64
        || !len.is_multiple_of(page)
        || base.checked_add(len).is_none()
    {
        return Err(EINVAL);
    }
    let proc = endpoint.proc;
    let size = d.driver.check_mmap(proc, &Call::new(endpoint.id), len, 1)?;
    let area = Region {
        len: size,
        failed: d.failed.clone(),
        store,
    };
    d.driver.map_area(proc, Box::new(area), size);
    d.driver.area_mapped(proc, base);
    d.opened.get_mut(&handle).ok_or(EBADF)?.mapped = true;
    Ok(0)
}

/// # Safety
/// C lends an unlinked, app-owned, non-append O_RDWR fd for this call.
/// The Guest only sees the separate read-only mapping at base.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn openavm_binder_service_mmap(
    handle: i64,
    base: u64,
    len: u64,
    fd: i32,
) -> i64 {
    #[cfg(unix)]
    {
        use std::fs::File;
        use std::os::fd::BorrowedFd;
        use std::os::unix::fs::{FileExt, MetadataExt};
        if fd < 0 {
            return EBADF;
        }
        dispatch(|d| {
            // SAFETY: the caller keeps fd live through this call. Region
            // owns a separate descriptor until the driver drops the area.
            let borrowed = unsafe { BorrowedFd::borrow_raw(fd) };
            let file = File::from(borrowed.try_clone_to_owned().map_err(|_| EMFILE)?);
            let meta = file.metadata().map_err(|_| EBADF)?;
            if !meta.is_file() || meta.nlink() != 0 || meta.len() != len {
                return Err(EINVAL);
            }
            map_service(d, handle, base, len, move |off, data| {
                file.write_all_at(data, off)
            })
        })
    }
    #[cfg(not(unix))]
    {
        let _ = (handle, base, len, fd);
        EOPNOTSUPP
    }
}

/// The callbacks copy exactly len bytes from/to guest memory and return zero
/// on success. They must not retain the pointers or reenter this adapter.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_ioctl(
    handle: i64,
    cmd: u32,
    arg: u64,
    opaque: *mut c_void,
    read: Option<Read>,
    write: Option<Write>,
) -> i64 {
    ioctl(handle, None, cmd, arg, opaque, (read, write), None)
}

// One closed enum per broker thread. No I/O or callbacks under the driver
// lock. The broker may take the final decision once after the ioctl returns.
thread_local! {
    static DISPLAY_DECISION: Cell<Option<DisplayDecision>> = const { Cell::new(None) };
}

#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_take_display_diagnostic() -> i32 {
    DISPLAY_DECISION.take().map_or(0, |d| d as i32)
}

#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_service_ioctl(
    handle: i64,
    tid: i32,
    cmd: u32,
    arg: u64,
    opaque: *mut c_void,
    read: Option<Read>,
    write: Option<Write>,
) -> i64 {
    DISPLAY_DECISION.set(None);
    if tid <= 0 {
        return EINVAL;
    }
    ioctl(handle, Some(tid), cmd, arg, opaque, (read, write), None)
}

/// Remote graphics BWR only. TAKE and INSTALL return a new descriptor;
/// ROLLBACK and RELEASE return zero. RELEASE is called with null opaque and
/// may run after this call. No callback may reenter this adapter.
#[unsafe(no_mangle)]
pub extern "C" fn openavm_binder_graphics_ioctl(
    handle: i64,
    tid: i32,
    cmd: u32,
    arg: u64,
    opaque: *mut c_void,
    read: Option<Read>,
    write: Option<Write>,
    graphics: Option<Graphics>,
) -> i64 {
    DISPLAY_DECISION.set(None);
    if tid <= 0
        || cmd != BINDER_WRITE_READ
        || opaque.is_null()
        || read.is_none()
        || write.is_none()
        || graphics.is_none()
    {
        return EINVAL;
    }
    ioctl(handle, Some(tid), cmd, arg, opaque, (read, write), graphics)
}

fn ioctl(
    handle: i64,
    tid: Option<i32>,
    cmd: u32,
    arg: u64,
    opaque: *mut c_void,
    (read, write): (Option<Read>, Option<Write>),
    graphics: Option<Graphics>,
) -> i64 {
    dispatch(|d| {
        let &Endpoint {
            proc,
            mut id,
            role,
            mapped,
        } = d.opened.get(&handle).ok_or(EBADF)?;
        if tid.is_some() != role.uses_broker() {
            return Err(EPERM);
        }
        if graphics.is_some()
            && !matches!(
                role,
                Role::Allocator | Role::SurfaceFlinger | Role::SystemServer
            )
        {
            return Err(EPERM);
        }
        d.check_session(role)?;
        if let Some(tid) = tid {
            id.tid = tid;
        }
        if role != Role::Diagnostic {
            if role != Role::Manager
                && matches!(cmd, BINDER_SET_CONTEXT_MGR | BINDER_SET_CONTEXT_MGR_EXT)
            {
                return Err(EPERM);
            }
            if !mapped
                && matches!(
                    cmd,
                    BINDER_WRITE_READ | BINDER_SET_CONTEXT_MGR | BINDER_SET_CONTEXT_MGR_EXT
                )
            {
                return Err(EINVAL);
            }
        }
        let mut call = Call {
            opaque,
            read,
            write,
            graphics: graphics.map(|cb| GraphicsCall::new(cb, opaque, d.failed.clone())),
            ..Call::new(id)
        };
        match cmd {
            BINDER_VERSION
            | BINDER_SET_MAX_THREADS
            | BINDER_ENABLE_ONEWAY_SPAM_DETECTION
            | BINDER_SET_CONTEXT_MGR
            | BINDER_SET_CONTEXT_MGR_EXT
            | BINDER_THREAD_EXIT
            | BINDER_GET_NODE_DEBUG_INFO
            | BINDER_GET_NODE_INFO_FOR_REF
            | BINDER_GET_EXTENDED_ERROR => {}
            BINDER_WRITE_READ => call.check_transfer(arg, role)?,
            _ => return Err(EOPNOTSUPP),
        }
        let result = d.driver.ioctl(proc, &call, cmd, arg, true);
        d.check_session(role)?;
        if role.uses_broker() && matches!(cmd, BINDER_WRITE_READ | BINDER_THREAD_EXIT) {
            d.relevel_clients();
        }
        if let Some(level) = d.levels.get(&handle) {
            level.finish(&d.driver, proc, result.lower)?;
            if matches!(role, Role::Diagnostic | Role::Manager)
                && result.ret == 0
                && call.entered.get()
                && (level.notify)(handle, ENTERED) != 0
            {
                return Err(EIO);
            }
        }
        if call.write_failed.get() {
            return Err(EFAULT);
        }
        if result.ret == 0
            && let Some(graphics) = &call.graphics
        {
            graphics.commit()?;
        }
        Ok(result.ret)
    })
}

#[cfg(test)]
mod tests;
