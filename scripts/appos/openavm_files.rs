// SPDX-License-Identifier: AGPL-3.0-only
//! Offline Download transfers. The host holds AppOsRuntime.exclusiveSession.
//! Reuse the kernel's file service for names, xattrs, limits and atomic import.
use crate::{fileio::Files, storecheck};
use appos_proto::{ctl, fileio as fio};
use appos_unpack::layout::{POINTER, POINTER_MAX};
use std::env;
use std::ffi::OsStr;
use std::fs::{self, File};
use std::io::{self, Error, Read, Seek, Write};
use std::os::fd::AsFd;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::process::ExitCode;

#[path = "openavm_source.rs"]
mod source;

fn invalid() -> Error {
    Error::from_raw_os_error(libc::EINVAL)
}

fn regular(path: &Path, limit: u64) -> io::Result<u64> {
    let st = fs::symlink_metadata(path)?;
    if !st.is_file() || st.nlink() != 1 || st.len() == 0 || st.len() > limit {
        return Err(invalid());
    }
    Ok(st.len())
}

fn volume(base: &Path, slot: &str, prepared: Option<&str>) -> io::Result<Files> {
    let image = source::image(slot, prepared).ok_or_else(invalid)?;
    // resolve_guest_dir validates up to four components at a time. Files::walk
    // expects the service to have checked the path to the volume itself.
    let resolve = |root: &Path, rel: &str| {
        storecheck::resolve_guest_dir(root, Some(OsStr::new(rel))).map_err(|_| invalid())
    };
    let image = resolve(base, image)?;
    let bytes = regular(&image, u64::MAX)?;
    if let Some(id) = prepared {
        let receipt = image.with_file_name("verified.txt");
        regular(&receipt, 2048)?;
        let text = fs::read_to_string(receipt)?;
        // Check the selected instance and receipt structure only. Image
        // authentication and build compatibility remain the boot loader's job.
        let digest = text
            .lines()
            .nth(2)
            .and_then(|s| s.rsplit(' ').next())
            .ok_or_else(invalid)?;
        let matches = if slot == source::FRAMEWORK {
            bytes == 977_903_616 && source::matches_framework(&text, id)
        } else {
            digest.len() == 64
                && digest.bytes().all(|b| b.is_ascii_hexdigit())
                && source::matches_receipt(&text, id, bytes, digest)
        };
        if !matches {
            return Err(invalid());
        }
    }
    let root = resolve(base, slot)?;
    regular(&root.join(POINTER), POINTER_MAX as u64)?;
    let store = storecheck::locate(&root)
        .map_err(|_| invalid())?
        .ok_or_else(invalid)?;
    if !fs::symlink_metadata(store)?.is_dir() {
        return Err(invalid());
    }
    let media = resolve(&root, "rw/data/media/0")?
        .into_os_string()
        .into_string()
        .map_err(|_| invalid())?;
    Ok(Files::new(Box::new(move || Some(media.clone()))))
}

fn listing(files: &Files) -> io::Result<ctl::Header> {
    let (mut entries, skipped, cut) = files
        .list(fio::IMPORT_DIR)
        .map_err(Error::from_raw_os_error)?;
    entries.retain(|e| {
        e.kind == fio::Kind::File
            && e.size <= fio::FILE_MAX
            && fio::check_import_name(&e.name).is_ok()
    });
    let mut h = fio::list_reply(1, fio::IMPORT_DIR, &entries, skipped);
    if cut {
        for (key, value) in &mut h.fields {
            if key == "more" {
                *value = ctl::Value::Bool(true);
            }
        }
    }
    Ok(h)
}

fn transfer() -> io::Result<()> {
    let base = env::current_dir()?;
    if base.file_name() != Some(OsStr::new("org.openavm")) {
        return Err(invalid());
    }
    let slot = env::var(storecheck::GUEST_DIR_ENV).map_err(|_| invalid())?;
    let prepared = env::var_os("OPENAVM_PREPARED_ID")
        .map(|v| v.into_string().map_err(|_| invalid()))
        .transpose()?;
    let files = volume(&base, &slot, prepared.as_deref())?;
    let args = env::args_os()
        .skip(2)
        .map(|v| v.into_string().map_err(|_| invalid()))
        .collect::<io::Result<Vec<_>>>()?;
    let mut out = io::stdout().lock();
    let reply = match args.as_slice() {
        [op] if op == "list" => listing(&files)?,
        [op, name] if op == "import" => {
            // A failed SAF read must not look like a successful EOF to Files.
            let mut src = File::from(io::stdin().as_fd().try_clone_to_owned()?);
            let st = src.metadata()?;
            if !st.is_file() || src.stream_position()? != 0 {
                return Err(invalid());
            }
            if st.len() > fio::FILE_MAX {
                return Err(Error::from_raw_os_error(libc::EFBIG));
            }
            if !files.begin_import() {
                return Err(Error::from_raw_os_error(libc::EBUSY));
            }
            let result = files.import(name, src.into());
            files.done_import();
            let (written, bytes) = result.map_err(Error::from_raw_os_error)?;
            fio::import_reply(1, &written, bytes)
        }
        [op, name] if op == "export" => {
            fio::check_import_name(name).map_err(|r| Error::from_raw_os_error(r.errno()))?;
            let path = format!("{}/{name}", fio::IMPORT_DIR);
            let (_, size, fd) = files.export(&path).map_err(Error::from_raw_os_error)?;
            if io::copy(&mut File::from(fd).take(size), &mut out)? != size {
                return Err(Error::from_raw_os_error(libc::EIO));
            }
            return out.flush();
        }
        _ => return Err(invalid()),
    };
    out.write_all(&ctl::encode_json(&reply.to_value()))?;
    out.flush()
}

pub fn run() -> ExitCode {
    match transfer() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!(
                "openavm-files: errno={}",
                e.raw_os_error().unwrap_or(libc::EIO)
            );
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn offline_download_requires_an_existing_slot_and_rejects_links() -> io::Result<()> {
        let base = env::temp_dir().join(format!("openavm-download-{}", std::process::id()));
        fs::create_dir(&base)?;
        let slot = base.join(source::PRIMARY);
        fs::create_dir_all(base.join("files/images"))?;
        fs::write(base.join("files/images/system-gsi.img"), b"test")?;
        assert!(volume(&base, source::PRIMARY, None).is_err());
        assert!(!slot.exists());
        fs::create_dir_all(slot.join("store-1"))?;
        fs::write(slot.join(POINTER), b"store-1\n")?;
        let dl = slot.join("rw/data/media/0/Download");
        fs::create_dir_all(dl.join("nested"))?;
        fs::write(dl.join("demo.txt"), b"one")?;
        fs::write(dl.join(".partial"), b"two")?;
        symlink("demo.txt", dl.join("link"))?;
        let files = volume(&base, source::PRIMARY, None)?;
        let (entries, more, _) = fio::parse_list_reply(&listing(&files)?).unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "demo.txt");
        assert!(!more);
        let (_, size, fd) = files
            .export("Download/demo.txt")
            .map_err(Error::from_raw_os_error)?;
        assert_eq!(size, 3);
        let mut bytes = Vec::new();
        File::from(fd).read_to_end(&mut bytes)?;
        assert_eq!(bytes, b"one");
        assert!(matches!(files.export("Download/link"), Err(libc::ELOOP)));
        fs::rename(slot.join("rw/data/media"), slot.join("rw/data/other"))?;
        symlink("other", slot.join("rw/data/media"))?;
        assert!(volume(&base, source::PRIMARY, None).is_err());
        fs::remove_dir_all(base)
    }

    #[test]
    fn offline_ota_must_match_the_picker_receipt() -> io::Result<()> {
        let base = env::temp_dir().join(format!("openavm-ota-download-{}", std::process::id()));
        fs::create_dir(&base)?;
        let id = "12345678-1234-1234-1234-123456789abc";
        let ready = base.join("no_backup/ota-images/ready");
        fs::create_dir_all(&ready)?;
        fs::write(ready.join("system.img"), b"test")?;
        let sha = "a".repeat(64);
        fs::write(
            ready.join("verified.txt"),
            format!("{id}\n{sha}\nsystem 4 {sha}\n"),
        )?;
        let slot = base.join(source::OTA);
        fs::create_dir_all(slot.join("store-1"))?;
        fs::create_dir_all(slot.join("rw/data/media/0/Download"))?;
        fs::write(slot.join(POINTER), b"store-1\n")?;
        assert!(listing(&volume(&base, source::OTA, Some(id))?).is_ok());
        assert!(volume(&base, source::OTA, None).is_err());
        assert!(volume(
            &base,
            source::OTA,
            Some("12345678-1234-1234-1234-123456789abd")
        )
        .is_err());
        fs::write(ready.join("system.img"), b"larger")?;
        assert!(volume(&base, source::OTA, Some(id)).is_err());
        fs::remove_dir_all(base)
    }
}
