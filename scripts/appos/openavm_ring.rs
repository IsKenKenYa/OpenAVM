// SPDX-License-Identifier: AGPL-3.0-only
//! Read side of Android 17's isolated Guest network notification maps.
//! No Guest packet hook currently writes these rings. Keep their producer
//! state and records immutable, and never signal a pending event.
#[path = "openavm_ring_layout.rs"]
mod layout;

use super::{bpf, err, identity, BpfFd, Call, FdMode, Obj, PAGE};
use crate::openavm_shared::backing;
use crate::vfs::{Mapping, MmapReq};
use layout::Region;
use std::io;
use std::os::fd::OwnedFd;

// These names refer to Guest bpffs pins, never to paths for a host open.
pub(super) fn supported(path: &str, obj: &Obj) -> bool {
    let Obj::Map(map) = obj else { return false };
    map.def.map_type == bpf::BPF_MAP_TYPE_RINGBUF
        && map.def.map_flags == 0
        && layout::network_pin(path, map.def.max_entries)
}

// Per live object, shared across BPF_OBJ_GET and released with its table.
// Separate backing files keep a writable consumer from modifying records.
pub(super) struct Ring {
    consumer: OwnedFd,
    producer: OwnedFd,
    records: OwnedFd,
}

impl Ring {
    fn new(capacity: u32) -> io::Result<Self> {
        Ok(Self {
            consumer: backing(c"guest-consumer", PAGE, false)?,
            producer: backing(c"guest-producer", PAGE, true)?,
            records: backing(c"guest-records", capacity.into(), true)?,
        })
    }
}

fn failure(e: io::Error) -> i64 {
    err(e.raw_os_error().unwrap_or(libc::EIO))
}

pub(super) fn mmap(file: &BpfFd, call: &Call, req: &MmapReq) -> Result<Mapping, i64> {
    let Obj::Map(map) = &file.obj else {
        return Err(err(libc::ENODEV));
    };
    if map.def.map_type != bpf::BPF_MAP_TYPE_RINGBUF {
        return Err(err(libc::ENODEV));
    }
    let caller = identity::caller(call);
    if caller.euid != 1000
        || &*caller.sec.current != "u:r:system_server:s0"
        || file.mode != FdMode::ReadWrite
        || req.flags != libc::MAP_SHARED
        || ![libc::PROT_READ, libc::PROT_READ | libc::PROT_WRITE].contains(&req.prot)
    {
        return Err(err(libc::EACCES));
    }
    let cap = map.def.max_entries;
    let region = layout::region(
        cap,
        PAGE,
        req.off,
        req.len,
        req.prot & libc::PROT_WRITE != 0,
    )
    .ok_or(err(libc::EINVAL))?;
    let owner = file.owner.upgrade().ok_or(err(libc::ENXIO))?;
    let mut live = owner.live.lock().map_err(|_| err(libc::EIO))?;
    let entry = live.get_mut(&file.key).ok_or(err(libc::ENOENT))?;
    if !entry.pinned || !entry.network_ring {
        return Err(err(libc::ENODEV));
    }
    let ring = match &mut entry.ring {
        Some(ring) => ring,
        slot @ None => slot.insert(Ring::new(cap).map_err(failure)?),
    };
    let fd = match region {
        Region::Consumer => &ring.consumer,
        Region::Producer => &ring.producer,
        Region::Records => &ring.records,
    }
    .try_clone()
    .map_err(failure)?;
    if region == Region::Records {
        call.reply_mirror();
    }
    eprintln!("appos-kernel: Guest network ring capacity={cap} region={region:?}");
    Ok(Mapping {
        fd,
        off: 0,
        prot: req.prot,
        flags: req.flags,
        notify: false,
        dontfork: false,
    })
}
