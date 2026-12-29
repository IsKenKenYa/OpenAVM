// SPDX-License-Identifier: AGPL-3.0-only
//! Single Guest cgroup, fixed Android 17 netd.o. No Guest JIT code is executed.
use super::{
    Prog, Table, BPF_CGROUP_GETSOCKOPT, BPF_CGROUP_INET_SOCK_CREATE, BPF_MAP_TYPE_SK_STORAGE,
};
use crate::{
    channel::Call,
    identity,
    sockrec::{SockRec, State},
};
use sha2::{Digest, Sha256};
use std::os::fd::{AsRawFd, OwnedFd};
use std::sync::Arc;

pub(crate) const DROP_REASON: i32 = 0x0ad01d01;
pub(crate) const TCP_OPTION: i32 = 0x0ad01d01;
// SHA-256 of unrelocated cgroupsock/inet_create$5_10_t and {get,set}sockopt/prog$6_1_26q2.
const CREATE: &str = "af496a220368378505fa15c9a35c5981ad6b81bcef0cdde84a998d06968667b8";
const GET: &str = "82f21126f26d7d17b0d6125b0b1c0b2545bcd2ba9d5bd905a7d52b77b771cab8";
const SET: &str = "41e8940556ff82b9d39dcc2219d29a6f582bf0cd35ee98139d1b965f26830927";

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct Storage {
    target: (u64, u64),
    map: u32,
    data: [u64; 24],
}

#[repr(C)]
struct Inputs {
    netns: u64,
    pid_tid: u64,
    gid_uid: u64,
    cookie: u64,
    storage_id: u32,
    permission_id: u32,
    family: u32,
    kind: u32,
    protocol: u32,
    level: u32,
    pid_map: u32,
    netd_pid: u32,
    state: u32,
}
unsafe extern "C" {
    fn openavm_ubpf_socket(
        code: *const u8,
        size: u32,
        inputs: *const Inputs,
        permissions: *const u8,
        storage: *mut u64,
        out: *mut u64,
        len: i32,
    ) -> i32;
}

pub(crate) struct Hook {
    target: (u64, u64),
    prog: Arc<Prog>,
    map: u32,
    create: bool,
}

impl Table {
    pub(crate) fn socket_hook(&self, kind: u32) -> Result<Option<Hook>, i32> {
        let (size, offsets, digest, storage_index): (_, &[usize], _, _) = match kind {
            BPF_CGROUP_INET_SOCK_CREATE => (576, &[10, 50], CREATE, 0),
            BPF_CGROUP_GETSOCKOPT => (864, &[29, 51, 60, 95], GET, 1),
            super::BPF_CGROUP_SETSOCKOPT => (1632, &[53, 101, 133, 143, 177], SET, 3),
            _ => return Err(libc::EINVAL),
        };
        // AppOS has a single network namespace per instance. Reject ambiguous
        // chains and attachments instead of choosing an arbitrary program.
        let mut hooks = self.attachments.iter().filter(|((_, t), _)| *t == kind);
        let Some((&(target, _), attachment)) = hooks.next() else {
            return Ok(None);
        };
        let [prog] = &attachment.progs[..] else {
            return Err(libc::EOPNOTSUPP);
        };
        if hooks.next().is_some() {
            return Err(libc::EOPNOTSUPP);
        }
        let image = prog.image.get().ok_or(libc::EOPNOTSUPP)?;
        if image.translated.len() != size || image.maps.len() != offsets.len() {
            return Err(libc::EOPNOTSUPP);
        }
        let storage = &image.maps[storage_index];
        if storage.def.map_type != BPF_MAP_TYPE_SK_STORAGE
            || storage.def.value_size != 192
            || storage.def.key_size != 4
            || storage.def.max_entries != 0
        {
            return Err(libc::EOPNOTSUPP);
        }
        let mut original = image.translated.to_vec();
        for (i, (&word, map)) in offsets.iter().zip(&image.maps).enumerate() {
            let id = &mut original[word * 8 + 4..word * 8 + 8];
            if id != map.id.to_le_bytes()
                || (i >= storage_index && storage_index != 0 && map.id != storage.id)
            {
                return Err(libc::EINVAL);
            }
            id.fill(0);
        }
        if format!("{:x}", Sha256::digest(&original)) != digest {
            return Err(libc::EOPNOTSUPP);
        }
        Ok(Some(Hook {
            target,
            prog: prog.clone(),
            map: storage.id,
            create: kind == BPF_CGROUP_INET_SOCK_CREATE,
        }))
    }
}

impl Hook {
    pub(crate) fn run(
        &self,
        call: &Call,
        rec: &mut SockRec,
        fd: Option<&OwnedFd>,
        level: i32,
        len: i32,
        value: u8,
    ) -> Result<u64, i32> {
        let _read = call.inst().bpf.readers.enter().map_err(|_| libc::EIO)?;
        let image = self.prog.image.get().ok_or(libc::EOPNOTSUPP)?;
        let cred = identity::caller(call);
        let pid = call.inst().identity.h2g(i64::from(call.proc().host_pid)) as u32;
        let mut input = Inputs {
            netns: u64::from(call.inst().gen) + 1,
            pid_tid: u64::from(pid) << 32 | u64::from(call.tid()),
            gid_uid: u64::from(cred.gid) << 32 | u64::from(cred.uid),
            cookie: 0,
            storage_id: self.map,
            permission_id: 0,
            family: u32::from(rec.family),
            kind: rec.sock_type as u32,
            protocol: rec.protocol as u32,
            level: level as u32,
            pid_map: 0,
            netd_pid: 0,
            state: match rec.state {
                State::Fresh | State::Bound => 7,
                State::Listening => 10,
                State::Connecting => 2,
                State::Connected => 1,
            },
        };
        let mut output = u64::from(value);
        let mut fresh = Storage {
            target: self.target,
            map: self.map,
            data: [0; 24],
        };
        let mut permissions = None;
        let (storage, out) = if self.create {
            let socket = fd.ok_or(libc::EBADF)?;
            let mut size = 8u32;
            // SAFETY: SO_COOKIE reads only the supplied AppOS stand-in fd. Both outputs are live.
            let r = unsafe {
                libc::getsockopt(
                    socket.as_raw_fd(),
                    libc::SOL_SOCKET,
                    57,
                    (&mut input.cookie as *mut u64).cast(),
                    &mut size,
                )
            };
            if r != 0 || size != 8 {
                return Err(libc::EIO);
            }
            let map = &image.maps[1];
            if map.def.key_size != 4 || map.def.value_size != 1024 {
                return Err(libc::EOPNOTSUPP);
            }
            input.permission_id = map.id;
            match map.lookup(&(cred.uid / 1152).to_ne_bytes(), 0) {
                Ok(bytes) if bytes.len() == 1024 => permissions = Some(bytes),
                Err(libc::ENOENT) => (),
                Err(e) => return Err(e),
                _ => return Err(libc::EIO),
            }
            (fresh.data.as_mut_ptr(), std::ptr::null_mut())
        } else {
            if level == libc::IPPROTO_TCP {
                let map = &image.maps[0];
                if map.def.key_size != 4 || map.def.value_size != 4 {
                    return Err(libc::EOPNOTSUPP);
                }
                input.pid_map = map.id;
                input.netd_pid = match map.lookup(&0u32.to_ne_bytes(), 0) {
                    Ok(bytes) => u32::from_ne_bytes(bytes.try_into().map_err(|_| libc::EIO)?),
                    Err(libc::ENOENT) => 0,
                    Err(e) => return Err(e),
                };
            }
            let data = rec
                .android_storage
                .as_mut()
                .filter(|s| s.map == self.map && s.target == self.target)
                .map_or(std::ptr::null_mut(), |s| s.data.as_mut_ptr());
            (data, &mut output as *mut u64)
        };
        // SAFETY: the checked program and optional 1024-byte permission entry are
        // immutable for this call. Storage and output are disjoint exclusive buffers.
        let rc = unsafe {
            openavm_ubpf_socket(
                image.translated.as_ptr(),
                image.translated.len() as u32,
                &input,
                permissions
                    .as_ref()
                    .map_or(std::ptr::null(), |p| p.as_ptr()),
                storage,
                out,
                len,
            )
        };
        if rc != 0 {
            return Err(rc);
        }
        if self.create {
            rec.android_storage = Some(fresh);
        }
        Ok(output)
    }
}
