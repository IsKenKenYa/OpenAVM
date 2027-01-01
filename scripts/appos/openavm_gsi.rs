// SPDX-License-Identifier: AGPL-3.0-only
//! Pinned SAF-imported system images. Keep AppOS's store writer, lock,
//! sync and atomic publication. No paths or descriptor facts from the CLI.
use crate::openavm_audit::{partitions, verified_inputs};
use appos_unpack::{
    apex, bad,
    ext4::Ext4,
    facts::{
        DiskFacts, DisksFacts, ExtraApexFact, LayoutFacts, PartitionFacts, RamdiskFacts,
        LAYOUT_FORMAT,
    },
    install,
    layout::Layout,
    store::{hex, Header, Store},
    Result, STORE_FORMAT,
};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File},
    io::{Read, Seek},
    os::unix::fs::MetadataExt,
    path::Path,
};
#[path = "stream_digest.rs"]
mod stream_digest;
use stream_digest::FileDigest;
#[path = "openavm_source.rs"]
pub(super) mod source;

const IMAGE_BYTES: u64 = 2_133_286_912;
const IMAGE: &str = "2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554";
const STORE: &str = "store-1";
// Independently generated off-device. The blob digest covers the sorted,
// fixed-length, lowercase SHA-256 filenames, including inactive source blobs.
struct Inventory {
    build: &'static str,
    apex_count: usize,
    index: (u64, &'static str),
    apex: (u64, &'static str),
    layout: (u64, &'static str),
    blobs: (usize, u64, &'static str),
}

const DP11: Inventory = Inventory {
    build: "DP11.261030.003",
    apex_count: 44,
    index: (
        1_697_941,
        "675eabd84f5f8273fa853dac560de5867b30f9b03b62a121edf95591e7e43e27",
    ),
    apex: (
        25_408,
        "897c43f420e79acb7ec3f9a771ed95ab40b819ae128eec5b90f821c2789a31ee",
    ),
    layout: (5686, appos_unpack::facts::OPENAVM_LAYOUT),
    blobs: (
        5567,
        239_569_327,
        "79123236f995ded1947c23da20aa1ef7361dc90443ca01439cbee470ba794b57",
    ),
};

const FRAMEWORK: Inventory = Inventory {
    build: partitions::FRAMEWORK_BUILD,
    apex_count: 39,
    index: (
        3_065_286,
        "b232553a2afd8b07ae22229e0c5d3c0abf16b44072b520b3369c7a665e8a7ce3",
    ),
    apex: (
        22_336,
        "d26b7b4851dc942a9870ef4671e13e956f662d6174b70cc41be9fd65c1b44b45",
    ),
    layout: (4961, appos_unpack::facts::OPENAVM_FRAMEWORK_LAYOUT),
    blobs: (
        9833,
        263_128_038,
        "c119ddf75f9cdf56bcfdeaa1269eea85dee0c7aa1a2b38d0ae2a7ede01ddacd2",
    ),
};

impl Inventory {
    fn header(&self) -> Header {
        Header {
            format: STORE_FORMAT,
            build: self.build.into(),
        }
    }
}

pub(super) fn regular(path: &Path, max: u64) -> Result<File> {
    let meta = fs::symlink_metadata(path)?;
    if !meta.is_file() || meta.nlink() != 1 || meta.len() > max {
        return Err(bad("unexpected OpenAVM store file"));
    }
    let file = File::open(path)?;
    let current = file.metadata()?;
    if current.ino() != meta.ino() || current.dev() != meta.dev() {
        return Err(bad("OpenAVM store file changed"));
    }
    Ok(file)
}

fn check_hash(digest: &mut FileDigest, mut file: File, expected: &str) -> Result<File> {
    if hex(&digest.sha256(&mut file)?) != expected {
        return Err(bad("OpenAVM GSI or store digest mismatch"));
    }
    file.rewind()?;
    Ok(file)
}

pub(super) fn verified_partition(path: &Path, bytes: u64, hash: &str) -> Result<File> {
    let file = regular(path, bytes)?;
    if file.metadata()?.len() != bytes {
        return Err(bad("partition length mismatch"));
    }
    check_hash(&mut FileDigest::new(), file, hash)
}

fn extract(mut image: File, dest: &Path) -> Result<()> {
    let mut store = Store::new(dest, DP11.header())?;
    Ext4::open(&mut image)?.extract(&mut store, "/", "system")?;
    let mut apex = Vec::new();
    let mut extra_apex = Vec::new();
    for m in apex::extract_facts(&mut store)? {
        if m.file.starts_with("/system/apex/") {
            apex.push(m);
        } else if m.file.starts_with("/system/system_ext/apex/") {
            extra_apex.push(ExtraApexFact {
                partition: "system_ext".into(),
                file: m.file,
                name: m.name,
                version: m.version,
            });
        } else {
            return Err(bad("unexpected GSI APEX origin"));
        }
    }
    if (apex.len(), extra_apex.len()) != (38, 6) {
        return Err(bad("incomplete GSI APEX inventory"));
    }
    store.finish()?;
    // The service reads a header plus zero entries for an absent first stage.
    store.write_index(Path::new("ramdisk.jsonl"), &Default::default())?;
    let sectors = IMAGE_BYTES / 512;
    let facts = LayoutFacts {
        format: LAYOUT_FORMAT,
        build_id: DP11.build.into(),
        api: 37,
        disks: DisksFacts {
            system: DiskFacts {
                sectors,
                gpt: vec![],
            },
            vendor: None,
            metadata: None,
        },
        partitions: vec![PartitionFacts {
            name: "system".into(),
            start: 0,
            sectors,
            fstype: "ext4".into(),
        }],
        mounts: vec![],
        apex,
        extra_apex,
        vbmeta: None,
        kernel_release: String::new(),
        kernel_banner: String::new(),
        kernel_config_release: String::new(),
        kernel_cmdline: None,
        ramdisk: RamdiskFacts {
            format: "absent".into(),
            entries: 0,
        },
    };
    facts.write(dest)?;
    Ok(())
}

fn verify(dest: &Path, reuse: bool, inventory: &Inventory) -> Result<()> {
    for item in fs::read_dir(dest)? {
        let item = item?;
        let name = item.file_name();
        // The native kernel verifies its own compiled-in supplements on
        // every load. They never enter the GSI index or blob inventory.
        if name == "extra" && item.file_type()?.is_dir() {
            continue;
        }
        if !matches!(
            name.to_str(),
            Some("layout.json" | "index.jsonl" | "apex.jsonl" | "ramdisk.jsonl" | "blobs")
        ) {
            return Err(bad("unexpected GSI store member"));
        }
    }
    let mut digest = FileDigest::new();
    for (name, (size, hash)) in [
        ("index.jsonl", inventory.index),
        ("apex.jsonl", inventory.apex),
        ("layout.json", inventory.layout),
    ] {
        check_hash(&mut digest, regular(&dest.join(name), size)?, hash)?;
    }
    LayoutFacts::load(&dest.join("layout.json"))?;
    let empty = format!("{}\n", inventory.header().line());
    check_hash(
        &mut digest,
        regular(&dest.join("ramdisk.jsonl"), 256)?,
        &hex(&Sha256::digest(empty.as_bytes())),
    )?;
    let dir = dest.join("blobs");
    if !fs::symlink_metadata(&dir)?.is_dir() {
        return Err(bad("invalid blob store"));
    }
    let mut names = Vec::new();
    for entry in fs::read_dir(&dir)? {
        let bucket = entry?;
        let prefix = bucket
            .file_name()
            .into_string()
            .map_err(|_| bad("invalid bucket name"))?;
        if !bucket.file_type()?.is_dir()
            || prefix.len() != 2
            || !prefix.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(bad("invalid blob bucket"));
        }
        let before = names.len();
        for entry in fs::read_dir(bucket.path())? {
            let blob = entry?;
            let name = blob
                .file_name()
                .into_string()
                .map_err(|_| bad("invalid blob name"))?;
            if names.len() >= inventory.blobs.0
                || name.len() != 64
                || !name.starts_with(&prefix)
                || !blob.file_type()?.is_file()
            {
                return Err(bad("unexpected GSI blob"));
            }
            // Store::blob already hashes the bytes it just extracted.
            if reuse {
                check_hash(
                    &mut digest,
                    regular(&blob.path(), inventory.blobs.1)?,
                    &name,
                )?;
            }
            names.push(name);
        }
        if before == names.len() {
            return Err(bad("empty GSI blob bucket"));
        }
    }
    names.sort_unstable();
    if names.len() != inventory.blobs.0
        || hex(&Sha256::digest(names.concat().as_bytes())) != inventory.blobs.2
    {
        return Err(bad("GSI blob inventory mismatch"));
    }
    Ok(())
}

pub fn run() -> Result<()> {
    let root = std::env::current_dir()?.canonicalize()?;
    let guest = std::env::var("APPOS_GUEST_DIR").map_err(|_| bad("missing Guest directory"))?;
    let prepared = std::env::var_os("OPENAVM_PREPARED_ID")
        .map(|id| id.into_string().map_err(|_| bad("invalid preparation ID")))
        .transpose()?;
    let image = source::image(&guest, prepared.as_deref())
        .ok_or_else(|| bad("unexpected Guest and image selection"))?;
    let layout = Layout::with_root(&root, &guest)?;
    let path = root.join(image);
    if root.file_name() != Some("org.openavm".as_ref())
        || path.canonicalize()? != path
        || layout.guest().canonicalize()? != layout.guest()
        || !layout.guest().is_dir()
    {
        return Err(bad(
            "expected OpenAVM app root and private staging directory",
        ));
    }
    let _lock = install::lock(&layout)?;
    let framework = guest == source::FRAMEWORK;
    let inventory = if framework { &FRAMEWORK } else { &DP11 };
    let mut receipt = String::new();
    let mut images = None;
    if let Some(id) = prepared {
        let dir = path
            .parent()
            .ok_or_else(|| bad("invalid preparation directory"))?;
        regular(&dir.join("verified.txt"), 2048)?
            .take(2049)
            .read_to_string(&mut receipt)?;
        if framework {
            if !source::matches_framework(&receipt, &id)
                || fs::read_dir(dir)?.count() != partitions::NAMES.len() + 1
            {
                return Err(bad("unexpected framework receipt"));
            }
            images = Some((dir, partitions::receipt(&receipt, &id)?));
        } else if !source::matches_receipt(&receipt, &id, IMAGE_BYTES, IMAGE)
            || fs::read_dir(dir)?.count() != 2
        {
            return Err(bad("unexpected prepared partition set"));
        }
    }
    let mut pointer = false;
    let mut stored = false;
    for entry in fs::read_dir(layout.guest())? {
        let item = entry?;
        let kind = item.file_type()?;
        match item.file_name().to_str() {
            Some("store.current") if kind.is_file() => {
                regular(&item.path(), 32)?;
                pointer = true;
            }
            Some(STORE) if kind.is_dir() => stored = true,
            // Mutable overlays belong to the service. Never touch them.
            Some("rw" | "tmpfs") if kind.is_dir() => {}
            _ => return Err(bad("unexpected AppOS guest directory contents")),
        }
    }
    if pointer && (!stored || layout.current()?.as_deref() != Some(STORE)) {
        return Err(bad("unexpected AppOS store pointer"));
    }
    let inputs = || match images {
        Some((dir, parts)) => verified_inputs(dir, parts),
        None => Ok(vec![(
            "system",
            verified_partition(&path, IMAGE_BYTES, IMAGE)?,
        )]),
    };
    let dest = layout.store(STORE);
    if stored {
        // Independent, read-only trees under the same AppOS install lock.
        // Recheck every source and blob before publishing the store pointer.
        let parallel = framework && std::thread::available_parallelism().is_ok_and(|n| n.get() > 1);
        verify_reuse(parallel, inputs, || verify(&dest, true, inventory))?;
    } else {
        let inputs = inputs()?;
        fs::create_dir(&dest)?;
        let prepare = || -> Result<()> {
            if framework {
                partitions::assemble(
                    inputs,
                    &dest,
                    partitions::MAX_OUTPUT,
                    partitions::Mode::Framework,
                )?;
            } else {
                let (_, image) = inputs
                    .into_iter()
                    .next()
                    .ok_or_else(|| bad("missing GSI"))?;
                extract(image, &dest)?;
            }
            verify(&dest, false, inventory)?;
            install::sync_tree(&dest, &mut |_, _, _| {})?;
            Ok(())
        };
        if let Err(error) = prepare() {
            // Only the unpublished directory created by this invocation.
            fs::remove_dir_all(&dest)?;
            return Err(error);
        }
    }
    if !pointer {
        install::switch(&layout, STORE)?;
    }
    println!(
        "OPENAVM_APPOS_STORE_V1 build={} apex={} created={}",
        inventory.build,
        inventory.apex_count,
        u8::from(!stored)
    );
    Ok(())
}

fn verify_reuse<T>(
    parallel: bool,
    inputs: impl FnOnce() -> Result<T>,
    store: impl Fn() -> Result<()> + Sync,
) -> Result<()> {
    use std::thread;
    thread::scope(|scope| {
        let worker = if parallel {
            thread::Builder::new()
                .spawn_scoped(scope, &store)
                .inspect_err(|e| eprintln!("appos-unpack: using serial verification: {e}"))
                .ok()
        } else {
            None
        };
        let checked = inputs();
        let Some(worker) = worker else {
            // Single CPU or no spare thread under the Android process budget.
            checked?;
            return store();
        };
        let blobs = worker
            .join()
            .map_err(|_| bad("store verification failed"))?;
        checked?;
        blobs
    })
}

#[cfg(test)]
mod reuse_tests {
    use super::*;

    #[test]
    fn both_inventories_are_required_on_reuse() -> Result<()> {
        for parallel in [false, true] {
            verify_reuse(parallel, || Ok(()), || Ok(()))?;
            let fail = || -> Result<()> { Err(bad("invalid input")) };
            assert!(verify_reuse(parallel, fail, || Ok(())).is_err());
            assert!(verify_reuse(parallel, || Ok(()), fail).is_err());
            assert!(verify_reuse(parallel, fail, fail).is_err());
        }
        Ok(())
    }
}
