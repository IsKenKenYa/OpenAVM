// SPDX-License-Identifier: AGPL-3.0-only
//! Host-side Android resolver for AppOS instances without a control app.
//! Only called by dns.rs after checking the instance gate, validating the
//! packet and acquiring one of the upstream DNS worker slots.

use appos_proto::dns as wire;
use std::os::fd::RawFd;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

// NDK r30 <android/multinetwork.h>, API 29+. No explicit network binding,
// private DNS bypass or alternate nameserver.
const NETWORK_UNSPECIFIED: u64 = 0;

#[link(name = "android")]
unsafe extern "C" {
    fn android_res_nsend(network: u64, msg: *const u8, len: usize, flags: u32) -> i32;
    fn android_res_nresult(fd: RawFd, rcode: *mut i32, answer: *mut u8, len: usize) -> i32;
    fn android_res_cancel(fd: RawFd);
}

fn wait_for_answer(fd: RawFd, started: Instant) -> Result<(), i32> {
    let timeout = Duration::from_millis(wire::TIMEOUT_MS);
    let mut event = libc::pollfd {
        fd,
        events: libc::POLLIN,
        revents: 0,
    };
    loop {
        let left = timeout.saturating_sub(started.elapsed());
        if left.is_zero() {
            return Err(libc::ETIMEDOUT);
        }
        let ms = left.as_millis().clamp(1, i32::MAX as u128) as i32;
        // SAFETY: one writable pollfd for the live query descriptor.
        let ready = unsafe { libc::poll(&mut event, 1, ms) };
        if ready < 0 {
            let error = super::errno();
            if error == libc::EINTR {
                continue;
            }
            return Err(error);
        }
        if ready == 0 {
            return Err(libc::ETIMEDOUT);
        }
        // A final reply may arrive with POLLHUP.
        return if event.revents & libc::POLLIN != 0 {
            Ok(())
        } else {
            Err(libc::EIO)
        };
    }
}

fn query(q: &[u8]) -> Result<(Vec<u8>, i32), i32> {
    let started = Instant::now();
    // SAFETY: the NDK submits the complete slice before returning.
    let fd = unsafe { android_res_nsend(NETWORK_UNSPECIFIED, q.as_ptr(), q.len(), 0) };
    if fd < 0 {
        return Err(fd.saturating_neg());
    }
    if let Err(error) = wait_for_answer(fd, started) {
        // SAFETY: cancel consumes this outstanding query instead of nresult.
        unsafe { android_res_cancel(fd) };
        return Err(error);
    }
    let mut answer = vec![0; wire::ANSWER_MAX];
    let mut rcode = 0;
    // SAFETY: the outputs are writable for the supplied lengths. The NDK
    // closes fd on both success and error, so it must not be closed again.
    let len = unsafe { android_res_nresult(fd, &mut rcode, answer.as_mut_ptr(), answer.len()) };
    if len < 0 {
        return Err(len.saturating_neg());
    }
    if len as usize > answer.len() {
        return Err(libc::EMSGSIZE);
    }
    answer.truncate(len as usize);
    Ok((answer, rcode))
}

pub(super) fn resolve(q: &[u8]) -> Result<Vec<u8>, i32> {
    static ANSWER: AtomicBool = AtomicBool::new(false);
    static FAILURE: AtomicBool = AtomicBool::new(false);
    let result = query(q);
    // Report NDK NOERROR only. Pass negative DNS replies (e.g. NXDOMAIN)
    // through unchanged. dns.rs still applies wire::fit_answer in all cases.
    if matches!(&result, Ok((a, 0)) if a.len() >= 12 && a[2] & 0x80 != 0) {
        if !ANSWER.swap(true, Ordering::Relaxed) {
            eprintln!("appos-kernel: openavm-dns: ndk-answer");
        }
    } else if !FAILURE.swap(true, Ordering::Relaxed) {
        eprintln!("appos-kernel: openavm-dns: ndk-failure");
    }
    result.map(|(answer, _)| answer)
}
