// SPDX-License-Identifier: AGPL-3.0-only
//! Bind the GSI's non-secure VirtualDisplay to the authenticated AppOS socket.
#[path = "openavm_stream_frame.rs"]
mod frames;

use super::{errno, Storage};
use crate::channel::Call;
use crate::shm::NodeAttrs;
use crate::vfs::{File, Node, OpenFile};
use appos_proto::NODE_F_SYNC;
use sha2::{Digest, Sha256};
use std::fs;
use std::io::{Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::net::{UnixDatagram, UnixStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const SCREEN: &str = "/system/bin/screenrecord";
const SHA: &str = "1ffdb1c9fc16b680aa733e80020c7b951ba54511721b77f142e8c1bfcb865a48";
const SINK: &str = "/dev/openavm-display";
// Replace the startup shell, keeping the same PID and non-secure recording.
// Vendor init can observe init.svc.vendor.*. On shutdown Android init stops
// sending property events and clears pending actions before stopping services.
const SERVICE: &str = r#"service vendor.openavm-preview /system/bin/sh -c "/system/bin/toybox sleep 5 || exit 1; exec @RECORDER@"
    class late_start
    user shell
    group shell graphics
    seclabel u:r:shell:s0
    oneshot

on property:init.svc.vendor.openavm-preview=stopped
    start vendor.openavm-fallback

service vendor.openavm-fallback /system/bin/sh -c "while /system/bin/screencap /dev/openavm-preview; do /system/bin/toybox sleep 0.65 || exit 1; done; exit 1"
    class late_start
    user shell
    group shell graphics
    seclabel u:r:shell:s0
    disabled
    timeout_period 124
    oneshot
"#;

pub(super) fn prepare(
    storage: &Storage,
    size: (usize, usize),
    rate: super::frame::Rate,
) -> Result<Vec<u8>, i32> {
    let layout = frames::Layout::new(size.0, size.1).ok_or(libc::EINVAL)?;
    // Use a single fixed command for init and for matching the writer's argv.
    // Dimensions come exclusively from the validated layout, never a string.
    let command = format!(
        "{SCREEN} --output-format=frames --size={}x{} --time-limit=0 {SINK}",
        layout.width(),
        layout.height()
    );
    let (stream, buffers) = crate::gfxhost::input_only::display().ok_or(libc::ENOTCONN)?;
    let binary = storage.image_file(SCREEN).ok_or(libc::ENOENT)?;
    if format!("{:x}", Sha256::digest(&binary)) != SHA {
        return Err(libc::EACCES);
    }
    let socket = stream.try_clone().map_err(errno)?;
    buffers
        .set_read_timeout(Some(Duration::from_millis(900)))
        .map_err(errno)?;
    buffers
        .set_write_timeout(Some(Duration::from_millis(350)))
        .map_err(errno)?;
    socket
        .set_write_timeout(Some(Duration::from_millis(350)))
        .map_err(errno)?;
    let device = Device {
        layout,
        interval: rate.interval(),
        argv: format!("{}\0", command.replace(' ', "\0")).into_bytes(),
        stream: Mutex::new(Some(socket)),
        buffers,
        deadline: Instant::now() + Duration::from_secs(124),
    };
    let attrs = NodeAttrs {
        path: SINK.into(),
        link: None,
        mode: libc::S_IFCHR | 0o200,
        rdev: crate::vfs::mkdev(240, 22),
        uid: 2000,
        gid: 2000,
        flags: NODE_F_SYNC,
        dev: crate::storage::DEVTMPFS_DEV,
        ino: 0x3d022,
        size: 0,
    };
    storage
        .vfs
        .register(&attrs, Arc::new(device))
        .map_err(|_| libc::ENFILE)?;
    if rate == super::frame::Rate::Display {
        eprintln!("appos-kernel: stream cap=display");
    } else {
        eprintln!("appos-kernel: stream cap fps={}", rate as u32);
    }
    eprintln!("appos-kernel: stream ready");
    Ok(SERVICE.replace("@RECORDER@", &command).into_bytes())
}

struct Device {
    buffers: &'static UnixDatagram,
    layout: frames::Layout,
    interval: Duration,
    argv: Vec<u8>,
    stream: Mutex<Option<UnixStream>>,
    deadline: Instant,
}

impl Node for Device {
    fn open(&self, _: u32) -> Result<Arc<dyn File>, i64> {
        Err(-i64::from(libc::EACCES))
    }

    fn open_by(&self, call: &Call, flags: u32) -> Result<Arc<dyn File>, i64> {
        let cred = crate::identity::caller(call);
        let pid = call.proc().host_pid;
        let mut cmd = [0; 256];
        if Instant::now() > self.deadline
            || flags as i32 & libc::O_ACCMODE != libc::O_WRONLY
            || cred.uid != 2000
            || cred.euid != 2000
            || &*cred.sec.current != "u:r:shell:s0"
            || !fs::File::open(format!("/proc/{pid}/cmdline"))
                .and_then(|mut f| f.read(&mut cmd))
                .is_ok_and(|n| cmd[..n] == self.argv)
        {
            eprintln!("appos-kernel: stream refused writer");
            return Err(-i64::from(libc::EACCES));
        }
        let stream = self
            .stream
            .lock()
            .map_err(|_| -i64::from(libc::EIO))?
            .take()
            .ok_or(-i64::from(libc::EALREADY))?;
        let layout = self.layout;
        let mut packet = [0u8; 16];
        let header = [layout.width() as u32, layout.height() as u32, 2, 1];
        for (chunk, value) in packet[..16].chunks_exact_mut(4).zip(header) {
            chunk.copy_from_slice(&value.to_le_bytes());
        }
        eprintln!("appos-kernel: stream opened");
        Ok(Arc::new(Capture {
            pid,
            state: Mutex::new(State {
                offset: 0,
                frames: frames::Frames::new(layout),
                output: Output {
                    layout,
                    stream,
                    packet,
                    buffers: self.buffers,
                    fallback: Vec::new(),
                    sent: 0,
                    next: Instant::now(),
                    interval: self.interval,
                },
                failed: false,
            }),
        }))
    }
}

struct Capture {
    pid: u32,
    state: Mutex<State>,
}

struct State {
    offset: u64,
    frames: frames::Frames,
    output: Output,
    failed: bool,
}

struct Output {
    layout: frames::Layout,
    stream: UnixStream,
    packet: [u8; 16],
    buffers: &'static UnixDatagram,
    fallback: Vec<u8>,
    next: Instant,
    interval: Duration,
    sent: u32,
}

unsafe extern "C" {
    fn openavm_lock_display(
        fd: i32,
        width: u32,
        height: u32,
        handle: *mut *mut libc::c_void,
        pixels: *mut *mut u8,
    ) -> i32;
    fn openavm_unlock_display(handle: *mut libc::c_void) -> i32;
}

impl Output {
    // One outstanding request, one ImageWriter-owned slot. Only the original
    // authenticated peer can send a handle. Never expose it to the Guest.
    fn shared(&self, rgb: &[u8]) -> Result<bool, i32> {
        let mut request = [0; 2];
        match self.buffers.recv(&mut request).map_err(errno)? {
            1 if request[0] == 0 => return Ok(false),
            1 if request[0] == 1 => (),
            _ => return Err(libc::EPROTO),
        }
        let mut handle = std::ptr::null_mut();
        let mut pixels = std::ptr::null_mut();
        // SAFETY: both outputs are live. The NDK checks the imported layout
        // against the fixed profile before granting an exclusive CPU write.
        let result = unsafe {
            openavm_lock_display(
                self.buffers.as_raw_fd(),
                self.layout.width() as u32,
                self.layout.height() as u32,
                &mut handle,
                &mut pixels,
            )
        };
        if result != 0 {
            eprintln!("appos-kernel: display import failed status={result}");
            self.buffers.send(&[0]).map_err(errno)?;
            return Ok(false);
        }
        // SAFETY: a successful lock owns exactly these packed RGBA rows.
        // Unlock is synchronous and releases the imported reference once.
        let written = !pixels.is_null()
            && frames::rgba(self.layout, rgb, unsafe {
                std::slice::from_raw_parts_mut(pixels, self.layout.rgba_bytes())
            });
        if unsafe { openavm_unlock_display(handle) } != 0 || !written {
            return Err(libc::EIO);
        }
        let status = if rgb.iter().all(|&b| b == 0) { 2 } else { 1 };
        self.buffers.send(&[status]).map_err(errno)?;
        Ok(true)
    }

    fn send(&mut self, rgb: &[u8]) -> Result<(), i32> {
        // Bound the producer without losing the final frame of a gesture.
        if !self.interval.is_zero() {
            let pause = self.next.saturating_duration_since(Instant::now());
            if !pause.is_zero() {
                std::thread::sleep(pause);
            }
        }
        let now = Instant::now();
        self.next = now + self.interval;
        self.stream.write_all(&self.packet).map_err(errno)?;
        if !self.shared(rgb)? {
            self.fallback.resize(self.layout.rgba_bytes(), 0);
            if !frames::rgba(self.layout, rgb, &mut self.fallback) {
                return Err(libc::EINVAL);
            }
            let mut tail = &self.fallback[..];
            while !tail.is_empty() {
                if now.elapsed() > Duration::from_millis(700) {
                    return Err(libc::ETIMEDOUT);
                }
                let n = self.stream.write(tail).map_err(errno)?;
                if n == 0 {
                    return Err(libc::EPIPE);
                }
                tail = &tail[n..];
            }
        }
        self.sent += 1;
        if self.sent == 1 {
            eprintln!("appos-kernel: stream first frame");
        }
        Ok(())
    }
}

impl File for Capture {
    fn write(&self, _: &OpenFile, call: &Call, pos: u64, data: &[u8]) -> Result<usize, i64> {
        if call.proc().host_pid != self.pid {
            return Err(-i64::from(libc::EACCES));
        }
        let mut state = self.state.lock().map_err(|_| -i64::from(libc::EIO))?;
        if state.failed || pos != state.offset {
            state.failed = true;
            return Err(-i64::from(libc::EIO));
        }
        let State { frames, output, .. } = &mut *state;
        if let Err(code) = frames.push(data, |rgb| output.send(rgb)) {
            state.failed = true;
            eprintln!("appos-kernel: stream failed errno={code}");
            return Err(-i64::from(code));
        }
        state.offset = state
            .offset
            .checked_add(data.len() as u64)
            .ok_or(-i64::from(libc::EOVERFLOW))?;
        Ok(data.len())
    }

    fn on_last_close(&self) {
        if let Ok(state) = self.state.lock() {
            // EOF tells the foreground controller that a live display was lost.
            // If no frame was accepted, keep input available for screencap.
            if state.output.sent != 0 {
                if let Err(e) = state.output.stream.shutdown(std::net::Shutdown::Write) {
                    eprintln!("appos-kernel: stream failed errno={}", errno(e));
                }
            }
            eprintln!("appos-kernel: stream closed frames={}", state.output.sent);
        }
    }
}
