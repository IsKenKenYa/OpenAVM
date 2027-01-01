// SPDX-License-Identifier: AGPL-3.0-only
//! Private Android entry point, separate from install and both boot slots.
#[path = "openavm_partitions.rs"]
pub(crate) mod partitions;

use crate::openavm_gsi::{regular, source, verified_partition};
use appos_unpack::{bad, Result};
use std::{
    env,
    fs::{self, File},
    io::{ErrorKind, Read},
    os::unix::fs::MetadataExt,
    path::Path,
};

fn scan(dir: &Path, work: &Path) -> Result<partitions::Summary> {
    let id = env::var("OPENAVM_PREPARED_ID").map_err(|_| bad("missing extraction ID"))?;
    let limit = env::var("OPENAVM_AUDIT_LIMIT")
        .ok()
        .and_then(|s| s.parse::<u64>().ok())
        .filter(|n| ((512 << 20)..=partitions::MAX_OUTPUT).contains(n))
        .ok_or_else(|| bad("invalid output limit"))?;
    if source::image(source::OTA, Some(&id)).is_none() || dir.canonicalize()? != dir {
        return Err(bad("invalid extraction"));
    }
    let mut text = String::new();
    regular(&dir.join("verified.txt"), 2048)?
        .take(2049)
        .read_to_string(&mut text)?;
    let parts = partitions::receipt(&text, &id)?;
    if fs::read_dir(dir)?.count() != parts.len() + 1 {
        return Err(bad("unexpected files"));
    }
    partitions::assemble(
        verified_inputs(dir, parts)?,
        work,
        limit,
        partitions::Mode::Audit,
    )
}

pub(crate) fn verified_inputs(
    dir: &Path,
    parts: Vec<(&'static str, u64, &str)>,
) -> Result<Vec<(&'static str, File)>> {
    parts
        .into_iter()
        .map(|(name, bytes, digest)| {
            let file = verified_partition(&dir.join(format!("{name}.img")), bytes, digest)?;
            Ok((name, file))
        })
        .collect()
}

pub fn run() -> Result<()> {
    let base = env::current_dir()?.canonicalize()?;
    let root = match env::var_os("OPENAVM_AUDIT_FRAMEWORK").as_deref() {
        Some(v) if v == "1" => base.join("no_backup/ota-framework"),
        None => base.join("no_backup/ota-images"),
        _ => return Err(bad("unexpected audit slot")),
    };
    if base.file_name() != Some("org.openavm".as_ref()) || root.canonicalize()? != root {
        return Err(bad("unexpected app root"));
    }
    // A previous Android host may have died before its unpacker. Only the
    // holder of this separate process lock may clean or populate audit-work.
    let path = root.join("audit.lock");
    let lock = match File::create_new(&path) {
        Ok(f) => f,
        Err(e) if e.kind() == ErrorKind::AlreadyExists => regular(&path, 0)?,
        Err(e) => return Err(e),
    };
    lock.try_lock()
        .map_err(|_| bad("another unpacker is active"))?;
    let work = root.join("audit-work");
    match work.symlink_metadata() {
        Ok(meta) if meta.is_dir() && meta.dev() == lock.metadata()?.dev() => {
            fs::remove_dir_all(&work)?
        }
        Ok(_) => return Err(bad("invalid audit workspace")),
        Err(e) if e.kind() == ErrorKind::NotFound => (),
        Err(e) => return Err(e),
    }
    if env::var_os("OPENAVM_AUDIT_CLEAN").as_deref() == Some("1".as_ref()) {
        return Ok(());
    }
    // The host holds the store lock for the entire scan. No document or
    // command-line path is ever used to select the partition directory.
    let staged = env::var_os("OPENAVM_AUDIT_STAGED").as_deref() == Some("1".as_ref());
    fs::create_dir(&work)?;
    let result = scan(&root.join(if staged { "partial" } else { "ready" }), &work);
    fs::remove_dir_all(work)?;
    println!("{}", result?.report());
    Ok(())
}
