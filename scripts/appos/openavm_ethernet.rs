// SPDX-License-Identifier: AGPL-3.0-only
//! Seed Android's own EthernetTracker before init, leaving existing settings intact.
use std::fs;
use std::io::{self, Read, Write};
use std::path::Path;

// Guest Linux inode types, independent of the unit test host.
const DIRECTORY: u32 = 0o040000;
const REGULAR: u32 = 0o100000;

// AOSP IpConfigStore v3, big-endian DataOutputStream with ASCII-only writeUTF.
// AppOS's virtual link, gateway and in-process DNS peer.
fn config() -> Vec<u8> {
    let mut bytes = 3u32.to_be_bytes().to_vec();
    let field = |out: &mut Vec<u8>, text: &str| {
        out.extend_from_slice(&(text.len() as u16).to_be_bytes());
        out.extend_from_slice(text.as_bytes());
    };
    for text in ["ipAssignment", "STATIC", "linkAddress", "10.0.2.15"] {
        field(&mut bytes, text);
    }
    bytes.extend_from_slice(&24u32.to_be_bytes());
    field(&mut bytes, "gateway");
    bytes.extend_from_slice(&0u32.to_be_bytes()); // default route
    bytes.extend_from_slice(&1u32.to_be_bytes()); // gateway present
    for text in [
        "10.0.2.2",
        "dns",
        "10.0.2.3",
        "proxySettings",
        "NONE",
        "id",
        "eth0",
        "eos",
    ] {
        field(&mut bytes, text);
    }
    bytes
}

fn errno(error: io::Error) -> i32 {
    error.raw_os_error().unwrap_or(libc::EIO)
}

// No Guest apps are active yet. Check each component, including the legacy
// fallback, without following links out of the instance.
fn directory(path: &Path) -> Result<bool, i32> {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => Ok(true),
        Ok(_) => Err(libc::ENOTDIR),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(errno(e)),
    }
}

pub(super) fn provision(
    root: &Path,
    metadata: impl Fn(&str, u32) -> Result<(), i32>,
) -> Result<(), i32> {
    let mut dir = root.to_path_buf();
    for name in [
        "rw",
        "data",
        "misc",
        "apexdata",
        "com.android.tethering",
        "misc",
        "ethernet",
    ] {
        dir.push(name);
        if !directory(&dir)? {
            fs::create_dir(&dir).map_err(errno)?;
            metadata(dir.to_str().ok_or(libc::EINVAL)?, DIRECTORY | 0o750)?;
        }
    }
    let path = dir.join("ipconfig.txt");
    let bytes = config();
    match fs::symlink_metadata(&path) {
        Ok(m) if m.is_file() && m.len() == bytes.len() as u64 => {
            let mut data = Vec::new();
            fs::File::open(&path)
                .map_err(errno)?
                .take(m.len() + 1)
                .read_to_end(&mut data)
                .map_err(errno)?;
            return if data == bytes {
                Ok(())
            } else {
                Err(libc::EEXIST)
            };
        }
        Ok(_) => return Err(libc::EEXIST),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(errno(e)),
    }
    let legacy = root.join("rw/data/misc/ethernet");
    if directory(&legacy)?
        && !legacy
            .join("ipconfig.txt")
            .symlink_metadata()
            .is_err_and(|e| e.kind() == io::ErrorKind::NotFound)
    {
        return Err(libc::EEXIST);
    }
    // A host app cannot assume hard links are allowed on /data. Guest init
    // only starts after this returns. Never truncate or follow a prior entry.
    let mut file = fs::File::create_new(&path).map_err(errno)?;
    let result = (|| {
        file.write_all(&bytes).map_err(errno)?;
        metadata(path.to_str().ok_or(libc::EINVAL)?, REGULAR | 0o600)?;
        file.sync_all().map_err(errno)
    })();
    if result.is_err() {
        drop(file);
        fs::remove_file(path).map_err(errno)?;
    }
    result
}
