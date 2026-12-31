// SPDX-License-Identifier: AGPL-3.0-only
//! Bounded low-rate preview of the Guest display. No host display APIs.
#[path = "openavm_preview_frame.rs"]
mod frame;
#[path = "openavm_install.rs"]
mod install;
#[path = "openavm_stream.rs"]
mod stream;

use super::{put, Storage};
use crate::channel::Call;
use crate::shm::NodeAttrs;
use crate::vfs::{File, Node, OpenFile};
use appos_proto::NODE_F_SYNC;
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const REQUEST: &str = "cache/openavm-preview.request";
const SINK: &str = "/dev/openavm-preview";
const SCREEN: &str = "/system/bin/screencap";
// Fixed Guest-only command, no interpolation, external input or secure layers.
// Throttle at the producer. Stop on the first failure or on init's deadline.
const RC: &[u8] = br#"service openavm-preview /system/bin/sh -c "/system/bin/toybox sleep 4 && while /system/bin/screencap /dev/openavm-preview; do /system/bin/toybox sleep 0.65 || exit 1; done; exit 1"
    class late_start
    user shell
    group shell graphics
    seclabel u:r:shell:s0
    timeout_period 124
    oneshot
"#;

fn errno(e: io::Error) -> i32 {
    e.raw_os_error().unwrap_or(libc::EIO)
}

struct Request {
    id: String,
    trim_cached: bool,
    size: (usize, usize),
    rate: frame::Rate,
    deadline: Instant,
    remaining: usize,
    digest: Option<[u8; 32]>,
}

fn request() -> Result<Option<Request>, i32> {
    let owner = unsafe { libc::geteuid() };
    let cache = match fs::symlink_metadata("cache") {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(errno(e)),
    };
    if !cache.is_dir() || cache.uid() != owner {
        return Err(libc::EACCES);
    }
    let file = match OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW)
        .open(REQUEST)
    {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(errno(e)),
    };
    let meta = file.metadata().map_err(errno)?;
    if !meta.is_file()
        || meta.uid() != owner
        || meta.nlink() != 1
        || meta.mode() & 0o777 != 0o600
        || !(32..=35).contains(&meta.len())
    {
        return Err(libc::EACCES);
    }
    let mut bytes = Vec::with_capacity(36);
    file.take(36).read_to_end(&mut bytes).map_err(errno)?;
    if bytes.len() as u64 != meta.len() {
        return Err(libc::EINVAL);
    }
    let options = frame::options(&bytes).ok_or(libc::EINVAL)?;
    let id = options.id;
    // Consume only the private marker, even on a stale request. Never
    // overwrite or follow an existing output of the same name.
    fs::remove_file(REQUEST).map_err(errno)?;
    if !meta
        .modified()
        .map_err(errno)?
        .elapsed()
        .is_ok_and(|age| age <= Duration::from_secs(120))
    {
        return Err(libc::ETIMEDOUT);
    }
    match fs::symlink_metadata(format!("cache/openavm-preview-{id}.raw")) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(errno(e)),
        Ok(_) => return Err(libc::EEXIST),
    }
    Ok(Some(Request {
        id: id.to_owned(),
        trim_cached: options.trim,
        size: options.size,
        rate: options.rate,
        deadline: Instant::now() + Duration::from_secs(124),
        remaining: 192,
        digest: None,
    }))
}

struct Receiver(Arc<Mutex<Option<Request>>>);

impl Node for Receiver {
    fn open(&self, _: u32) -> Result<Arc<dyn File>, i64> {
        Err(-i64::from(libc::EACCES))
    }

    fn open_by(&self, call: &Call, flags: u32) -> Result<Arc<dyn File>, i64> {
        let cred = crate::identity::caller(call);
        let pid = call.proc().host_pid;
        let mut cmd = [0u8; 64];
        let expected = b"/system/bin/screencap\0/dev/openavm-preview\0";
        if flags as i32 & libc::O_ACCMODE != libc::O_WRONLY
            || cred.uid != 2000
            || cred.euid != 2000
            || &*cred.sec.current != "u:r:shell:s0"
            || !fs::File::open(format!("/proc/{pid}/cmdline"))
                .and_then(|mut f| f.read(&mut cmd))
                .is_ok_and(|n| &cmd[..n] == expected)
        {
            eprintln!("appos-kernel: preview refused unexpected writer");
            return Err(-i64::from(libc::EACCES));
        }
        let request = self
            .0
            .lock()
            .map_err(|_| -i64::from(libc::EIO))?
            .take()
            .ok_or(-i64::from(libc::EALREADY))?;
        if request.remaining == 0 || Instant::now() > request.deadline {
            eprintln!("appos-kernel: preview {} expired on open", request.id);
            return Err(-i64::from(libc::ETIMEDOUT));
        }
        Ok(Arc::new(Writer {
            pid,
            receiver: self.0.clone(),
            deadline: request.deadline,
            request: Mutex::new(Some(request)),
            frame: Mutex::new(frame::Frame::default()),
        }))
    }
}

struct Writer {
    pid: u32,
    receiver: Arc<Mutex<Option<Request>>>,
    deadline: Instant,
    request: Mutex<Option<Request>>,
    frame: Mutex<frame::Frame>,
}

impl File for Writer {
    fn write(&self, _: &OpenFile, call: &Call, pos: u64, data: &[u8]) -> Result<usize, i64> {
        if call.proc().host_pid != self.pid {
            return Err(-i64::from(libc::EACCES));
        }
        if Instant::now() > self.deadline {
            return Err(-i64::from(libc::ETIMEDOUT));
        }
        if !self
            .frame
            .lock()
            .map_err(|_| -i64::from(libc::EIO))?
            .push(pos, data)
        {
            return Err(-i64::from(libc::EINVAL));
        }
        Ok(data.len())
    }

    fn on_last_close(&self) {
        let Some(mut req) = self.request.lock().ok().and_then(|mut slot| slot.take()) else {
            eprintln!("appos-kernel: preview unavailable errno={}", libc::EIO);
            return;
        };
        let Ok(frame) = self.frame.lock() else {
            eprintln!("appos-kernel: preview {} failed lock", req.id);
            return;
        };
        let Some(([w, h, f, c], data)) = frame.complete() else {
            eprintln!(
                "appos-kernel: preview {} incomplete or unsupported frame",
                req.id
            );
            return;
        };
        if Instant::now() > req.deadline {
            eprintln!("appos-kernel: preview {} expired", req.id);
            return;
        }
        let digest: [u8; 32] = Sha256::digest(data).into();
        if req.digest != Some(digest) {
            if let Err(e) = publish(&req.id, data) {
                eprintln!("appos-kernel: preview {} failed errno={}", req.id, errno(e));
                return;
            }
            if req.digest.is_none() {
                eprintln!("appos-kernel: preview {} width={w} height={h} format={f} color={c} bytes={} sha256={:x}",
                    req.id, data.len(), Sha256::digest(data));
            }
            req.digest = Some(digest);
        }
        req.remaining -= 1;
        if let Ok(mut slot) = self.receiver.lock() {
            *slot = Some(req);
        }
    }
}

fn publish(id: &str, data: &[u8]) -> io::Result<()> {
    // Stage the complete image privately. Rename does not follow links. The
    // reader keeps the old inode for as long as needed to finish its copy.
    let name = format!("cache/openavm-preview-{id}.raw");
    let tmp = format!("{name}.part");
    let mut out = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(&tmp)?;
    let written = out.write_all(data);
    drop(out);
    written
        .and_then(|_| fs::rename(&tmp, name))
        .inspect_err(|_| {
            if let Err(e) = fs::remove_file(&tmp) {
                eprintln!("appos-kernel: preview {id} failed errno={}", errno(e));
            }
        })
}

fn prepare(storage: &Storage, dir: &str) -> Result<(), i32> {
    let Some(req) = request()? else {
        return Ok(());
    };
    for (path, sha) in [
        (
            SCREEN,
            "fcf06315a3d1e469c2e6c5f565e56419a4cc05cc6114a42cd0fcdde599e05b20",
        ),
        (
            "/system/bin/sh",
            "92b44b338dde6c0dacff996d3ad38966612edf2fb6708b6c0d40d5375009b939",
        ),
        (
            "/system/bin/toybox",
            "ceb581da4d8ee19832bacf8f25114776aac6d2c5120a7dcdd86dbde06bfba6bf",
        ),
    ] {
        let bytes = storage.image_file(path).ok_or(libc::ENOENT)?;
        if format!("{:x}", Sha256::digest(&bytes)) != sha {
            return Err(libc::EACCES);
        }
    }
    let id = req.id.clone();
    let trim_cached = req.trim_cached;
    let size = req.size;
    let rate = req.rate;
    if size != (1024, 768) {
        // Per-boot defaults only. Do not write the Guest user's settings.
        let (w, h) = size;
        let density = match w.min(h) {
            512 => 220,
            640 => 280,
            _ => 240,
        };
        let settings = format!(
            r#"<display-settings>
    <config identifier="1"/>
    <display name="port:0" forcedWidth="{w}" forcedHeight="{h}" forcedDensity="{density}"/>
</display-settings>
"#
        );
        put(dir, "etc/display_settings.xml", settings.as_bytes())?;
    }
    let attrs = NodeAttrs {
        path: SINK.into(),
        link: None,
        mode: libc::S_IFCHR | 0o200,
        rdev: crate::vfs::mkdev(240, 19),
        uid: 2000,
        gid: 2000,
        flags: NODE_F_SYNC,
        dev: crate::storage::DEVTMPFS_DEV,
        ino: 0x3d019,
        size: 0,
    };
    eprintln!("appos-kernel: preview {} requested", req.id);
    storage
        .vfs
        .register(&attrs, Arc::new(Receiver(Arc::new(Mutex::new(Some(req))))))
        .map_err(|_| libc::ENFILE)?;
    let rc = match stream::prepare(storage, size, rate) {
        Ok(rc) => rc,
        Err(code) => {
            eprintln!("appos-kernel: stream unavailable errno={code}");
            RC.to_vec()
        }
    };
    put(dir, "etc/init/openavm-preview.rc", &rc)?;
    if trim_cached {
        // Explicit opt-in for just this boot. Let the Guest's own AMS decide
        // which processes are cached, once, without changing persisted settings.
        const TRIM: &[u8] = br#"on property:sys.boot_completed=1
    start openavm-trim

service openavm-trim /system/bin/sh -c "/system/bin/toybox sleep 10 && exec /system/bin/cmd activity kill-all"
    user shell
    group shell
    seclabel u:r:shell:s0
    disabled
    oneshot
    timeout_period 30
"#;
        let cmd = storage.image_file("/system/bin/cmd").ok_or(libc::ENOENT)?;
        if format!("{:x}", Sha256::digest(&cmd))
            != "8308f0fcc4c011d91a6975034bde5cd080b69e65346f43a7f6ceaabe01ea6dfe"
        {
            return Err(libc::EACCES);
        }
        put(dir, "etc/init/openavm-trim.rc", TRIM)?;
    }
    stage_install(storage, dir, &id);
    Ok(())
}

// A direct desktop has its own unique renderer nonce and no bitmap preview.
pub(super) fn stage_install(storage: &Storage, dir: &str, id: &str) {
    if let Err(code) = install::stage(storage, dir, id) {
        eprintln!("appos-kernel: install unavailable errno={code}");
    }
}

pub(super) fn stage(storage: &Storage, dir: &str) {
    if let Err(code) = prepare(storage, dir) {
        eprintln!("appos-kernel: preview unavailable errno={code}");
    }
}
