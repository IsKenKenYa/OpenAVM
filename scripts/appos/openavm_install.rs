// SPDX-License-Identifier: AGPL-3.0-only
//! User-confirmed APK import, scoped to the active Guest display.
#[path = "openavm_install_request.rs"]
mod request;

use super::super::{label, meta_set, put, Storage};
use crate::channel::Call;
use crate::shm::NodeAttrs;
use crate::vfs::{File, Node};
use appos_proto::NODE_F_SYNC;
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
const INSTALLED: &str = "/dev/openavm-install-ok";
const REJECTED: &str = "/dev/openavm-install-error";
const NO_LAUNCH: &str = "/dev/openavm-install-no-launch";
const FOREGROUND: &str = "/dev/openavm-install-foreground";

fn errno(e: io::Error) -> i32 {
    e.raw_os_error().unwrap_or(libc::EIO)
}

fn open_private(path: &str, max: u64) -> Result<(fs::File, fs::Metadata), i32> {
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW)
        .open(path)
        .map_err(errno)?;
    let stat = f.metadata().map_err(errno)?;
    if !stat.is_file()
        || stat.uid() != unsafe { libc::geteuid() }
        || stat.nlink() != 1
        || stat.mode() & 0o777 != 0o600
        || stat.len() == 0
        || stat.len() > max
    {
        return Err(libc::EACCES);
    }
    Ok((f, stat))
}

struct Staged {
    files: Vec<(String, fs::Metadata)>,
}

impl Drop for Staged {
    fn drop(&mut self) {
        for (path, inode) in &self.files {
            if fs::symlink_metadata(path)
                .is_ok_and(|m| m.dev() == inode.dev() && m.ino() == inode.ino())
            {
                if let Err(e) = fs::remove_file(path) {
                    eprintln!("appos-kernel: install cleanup errno={}", errno(e));
                }
            }
        }
    }
}

fn stage_file(dir: &str, part: &request::Part<'_>, index: usize) -> Result<Staged, i32> {
    let source = format!("cache/openavm-import-{}.apk", part.token);
    let (file, meta) = open_private(&source, request::LIMIT)?;
    if meta.len() != part.size {
        return Err(libc::EINVAL);
    }
    let path = format!("{dir}/etc/openavm-install-{index}.apk");
    let mut out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&path)
        .map_err(errno)?;
    let inode = out.metadata().map_err(errno)?;
    let staged = Staged {
        files: vec![(path.clone(), inode)],
    };
    let mut bytes = [0; 32 * 1024];
    let mut hash = Sha256::new();
    let mut input = file.take(part.size + 1);
    let mut copied = 0;
    loop {
        let len = input.read(&mut bytes).map_err(errno)?;
        if len == 0 {
            break;
        }
        copied += len as u64;
        hash.update(&bytes[..len]);
        out.write_all(&bytes[..len]).map_err(errno)?;
    }
    if copied != part.size || format!("{:x}", hash.finalize()) != part.digest {
        return Err(libc::EBADMSG);
    }
    drop(out);
    meta_set(&path, [libc::S_IFREG | 0o400, 2000, 2000, 0])?;
    label(&path, "vendor_configs_file")?;
    Ok(staged)
}

fn stage_files(dir: &str, apk: &request::Package<'_>) -> Result<Vec<Staged>, i32> {
    let mut staged = Vec::with_capacity(apk.parts.len() + 1);
    let mut list = String::new();
    for (index, part) in apk.parts.iter().enumerate() {
        let one = stage_file(dir, part, index)?;
        let name = match part.name {
            Some(name) => format!("split_{name}.apk"),
            None => "base.apk".to_owned(),
        };
        list.push_str(&format!(
            "{name} /vendor/etc/openavm-install-{index}.apk {}\n",
            part.size
        ));
        staged.push(one);
    }
    let path = format!("{dir}/etc/openavm-install.list");
    let mut out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&path)
        .map_err(errno)?;
    let inode = out.metadata().map_err(errno)?;
    let list_staged = Staged {
        files: vec![(path.clone(), inode)],
    };
    out.write_all(list.as_bytes()).map_err(errno)?;
    drop(out);
    meta_set(&path, [libc::S_IFREG | 0o400, 2000, 2000, 0])?;
    label(&path, "vendor_configs_file")?;
    staged.push(list_staged);
    Ok(staged)
}

struct Session {
    output: Arc<Mutex<Option<(fs::File, Vec<Staged>)>>>,
    command: Vec<u8>,
    deadline: Instant,
}

struct Endpoint {
    session: Arc<Session>,
    receipt: u8,
}

impl Node for Endpoint {
    fn open(&self, _: u32) -> Result<Arc<dyn File>, i64> {
        Err(-i64::from(libc::EACCES))
    }
    fn open_by(&self, call: &Call, flags: u32) -> Result<Arc<dyn File>, i64> {
        let cred = crate::identity::caller(call);
        let pid = call.proc().host_pid;
        let mut cmd = [0; request::CMDLINE_MAX];
        let session = &self.session;
        if Instant::now() > session.deadline
            || flags as i32 & libc::O_ACCMODE != libc::O_RDONLY
            || cred.uid != 2000
            || cred.euid != 2000
            || &*cred.sec.current != "u:r:shell:s0"
            || !fs::File::open(format!("/proc/{pid}/cmdline"))
                .and_then(|mut f| f.read(&mut cmd))
                .is_ok_and(|n| cmd[..n] == session.command[..])
        {
            eprintln!("appos-kernel: install refused writer");
            return Err(-i64::from(libc::EACCES));
        }
        // The shell opens exactly one node in the corresponding branch after
        // cmd returns. Never rely on shell stdout buffering or dup2 semantics.
        let (mut file, staged) = session
            .output
            .lock()
            .map_err(|_| -i64::from(libc::EIO))?
            .take()
            .ok_or(-i64::from(libc::EALREADY))?;
        drop(staged);
        file.write_all(&[self.receipt])
            .map_err(|e| -i64::from(errno(e)))?;
        eprintln!(
            "appos-kernel: install command success={}",
            self.receipt != b'0'
        );
        Ok(Arc::new(Receipt))
    }
}

struct Receipt;
impl File for Receipt {}

pub(super) fn stage(storage: &Storage, dir: &str, id: &str) -> Result<(), i32> {
    // id is the validated nonce of the claimed preview or active desktop renderer.
    let prefix = format!("cache/openavm-install-{id}");
    let ticket = format!("{prefix}.request");
    let (file, stat) = match open_private(&ticket, request::MAX_TICKET) {
        Err(libc::ENOENT) => return Ok(()),
        other => other?,
    };
    fs::remove_file(&ticket).map_err(errno)?;
    if !stat
        .modified()
        .map_err(errno)?
        .elapsed()
        .is_ok_and(|age| age <= Duration::from_secs(120))
    {
        return Err(libc::ETIMEDOUT);
    }
    let mut text = String::new();
    file.take(request::MAX_TICKET + 1)
        .read_to_string(&mut text)
        .map_err(errno)?;
    let apk = request::parse(&text).ok_or(libc::EINVAL)?;
    let staged = stage_files(dir, &apk)?;
    let command = apk.command();
    put(
        dir,
        "etc/openavm-install.sh",
        include_bytes!("openavm-install.sh"),
    )?;
    let rc = format!(
        r#"on property:sys.boot_completed=1
    start openavm-install

service openavm-install {command}
    class late_start
    user shell
    group shell
    seclabel u:r:shell:s0
    disabled
    oneshot
    timeout_period 75
"#
    );
    let output = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(format!("{prefix}.result"))
        .map_err(errno)?;
    let output = Arc::new(Mutex::new(Some((output, staged))));
    let deadline = Instant::now() + Duration::from_secs(120);
    let session = Arc::new(Session {
        output,
        command: request::cmdline(&command),
        deadline,
    });
    for (path, receipt, minor, ino) in [
        (INSTALLED, b'1', 20, 0x3d020),
        (REJECTED, b'0', 21, 0x3d021),
        (FOREGROUND, b'F', 24, 0x3d024),
        (NO_LAUNCH, b'N', 23, 0x3d023),
    ] {
        let attrs = NodeAttrs {
            path: path.into(),
            link: None,
            mode: libc::S_IFCHR | 0o400,
            rdev: crate::vfs::mkdev(240, minor),
            uid: 2000,
            gid: 2000,
            flags: NODE_F_SYNC,
            dev: crate::storage::DEVTMPFS_DEV,
            ino,
            size: 0,
        };
        let endpoint = Endpoint {
            session: session.clone(),
            receipt,
        };
        storage
            .vfs
            .register(&attrs, Arc::new(endpoint))
            .map_err(|_| libc::ENFILE)?;
    }
    // Only publish a complete service file after the receipt endpoint exists.
    put(dir, "etc/init/openavm-install.pending", rc.as_bytes())?;
    fs::rename(
        format!("{dir}/etc/init/openavm-install.pending"),
        format!("{dir}/etc/init/openavm-install.rc"),
    )
    .map_err(errno)?;
    let cleanup = Arc::clone(&session.output);
    let wait = deadline.saturating_duration_since(Instant::now());
    // If the service never opens a receipt (for example init times out), drop
    // the staged files and result handle at the same deadline as the endpoint.
    std::thread::spawn(move || {
        std::thread::sleep(wait);
        if let Ok(mut slot) = cleanup.lock() {
            drop(slot.take());
        }
    });
    eprintln!("appos-kernel: install verified");
    Ok(())
}
