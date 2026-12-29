// SPDX-License-Identifier: AGPL-3.0-only
//! Host and debug device compatibility test and APEX staging for the pinned Android 17 system.img.
//! Use AppOS's image, APEX and blob store APIs directly. No guest code is run.
use appos_unpack::{
    apex,
    ext4::Ext4,
    store::{Header, Store},
    STORE_FORMAT,
};
use sha2::{Digest, Sha256};
use std::{
    env,
    fs::{self, File},
    io::{self, Seek},
    path::Path,
};

mod apex_stage;
use apex_stage::Stage;
#[cfg(target_os = "android")]
#[path = "../src/apexstore.rs"]
pub mod apexstore;

type ProbeResult = Result<(), Box<dyn std::error::Error>>;

#[cfg(not(target_os = "android"))]
fn main() -> ProbeResult {
    let mut args = env::args_os().skip(1);
    let image = File::open(args.next().ok_or("missing system.img")?)?;
    let dest = std::path::PathBuf::from(args.next().ok_or("missing new output directory")?);
    if args.next().is_some() {
        return Err("unexpected argument".into());
    }
    probe(image, &dest, None)
}

#[cfg(any(test, target_os = "android"))]
fn stage_args(args: &[std::ffi::OsString]) -> Result<Option<(&str, Stage)>, &'static str> {
    let (stage, value) = match args {
        [] => return Ok(None),
        [option, value] if option == "--stage-apex" => (Stage::Standard, value),
        [option, value] if option == "--stage-apex-graphics" => (Stage::Graphics, value),
        _ => return Err("unexpected arguments to OpenAVM image reader"),
    };
    let id = value
        .to_str()
        .filter(|id| apex_stage::run_id(id))
        .ok_or("invalid run ID")?;
    Ok(Some((id, stage)))
}

#[cfg(test)]
#[test]
fn graphics_requires_an_explicit_option_and_a_valid_run_id() {
    let id = "12345678-abcd-1234-abcd-1234567890ab";
    assert_eq!(stage_args(&[]), Ok(None));
    for (option, stage) in [
        ("--stage-apex", Stage::Standard),
        ("--stage-apex-graphics", Stage::Graphics),
    ] {
        assert_eq!(
            stage_args(&[option.into(), id.into()]),
            Ok(Some((id, stage)))
        );
        assert!(stage_args(&[option.into()]).is_err());
        assert!(stage_args(&[option.into(), "../".into()]).is_err());
        assert!(stage_args(&[option.into(), id.into(), "--stage-apex".into()]).is_err());
    }
    assert!(stage_args(&["--stage-apex-graphic".into(), id.into()]).is_err());
}

#[cfg(target_os = "android")]
fn main() -> ProbeResult {
    // The debug app and the standalone run-as probe both start in the app's
    // private data directory. Accept a run ID only, never a caller's path.
    let root = env::current_dir()?.canonicalize()?;
    if root.file_name() != Some("org.openavm".as_ref()) {
        return Err("expected OpenAVM debug application directory".into());
    }
    let input = root.join("files/images/system-gsi.img");
    let parent = root.join("no_backup");
    if input.canonicalize()? != input || parent.canonicalize()? != parent || !input.is_file() {
        return Err("expected the app's SAF-imported regular file and private staging area".into());
    }
    let args: Vec<_> = env::args_os().skip(1).collect();
    let staging = match stage_args(&args)? {
        None => None,
        Some((id, stage)) => {
            let dir = parent.join(format!("openavm-b-{id}"));
            apex_stage::check_root(&dir)?;
            Some((dir, stage))
        }
    };
    // With a run ID the caller also owns cleanup after cancellation or SIGKILL.
    let staging = staging.as_ref().map(|(dir, stage)| (dir.as_path(), *stage));
    let dir = staging
        .map_or(parent.as_path(), |(root, _)| root)
        .join(format!("openavm-index-{}", std::process::id()));
    fs::create_dir(&dir)?;
    let answer = File::open(input)
        .map_err(Into::into)
        .and_then(|image| probe(image, &dir.join("store"), staging));
    // Only the newly-created per-process directory contains disposable blobs.
    fs::remove_dir_all(&dir)?;
    answer?;
    if staging.is_some() {
        println!("OPENAVM_APEX_STAGE_V1 packages=44 added=38");
    } else {
        println!("OPENAVM_STORE_V1 verified=44 cleaned=1");
    }
    Ok(())
}

fn probe(mut image: File, dest: &Path, staging: Option<(&Path, Stage)>) -> ProbeResult {
    if image.metadata()?.len() != 2_133_286_912 {
        return Err("unrecognized system.img length".into());
    }
    let mut digest = Sha256::new();
    io::copy(&mut image, &mut digest)?;
    if format!("{:x}", digest.finalize())
        != "2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554"
    {
        return Err("unrecognized system.img SHA-256".into());
    }
    image.rewind()?;
    fs::create_dir(dest)?;
    let mut store = Store::new(
        dest,
        Header {
            format: STORE_FORMAT,
            build: "DP11.261030.003".into(),
        },
    )?;
    Ext4::open(&mut image)?.extract(&mut store, "/", "system")?;
    println!("system entries={}", store.entries.len());
    let modules = apex::extract_facts(&mut store)?;
    let system = modules
        .iter()
        .filter(|m| m.file.starts_with("/system/apex/"))
        .count();
    let extra = modules
        .iter()
        // GSI /system_ext points to system/system_ext. The upstream index
        // retains its real path and intentionally doesn't follow guest links.
        .filter(|m| m.file.starts_with("/system/system_ext/apex/"))
        .count();
    let labels = store
        .entries
        .values()
        .filter(|e| e.x.contains_key("security.selinux"))
        .count();
    println!(
        "system={system} system_ext={extra} entries={} selinux_xattrs={labels}",
        store.entries.len()
    );
    if (system, extra, modules.len()) != (38, 6, 44) {
        return Err("incomplete APEX set".into());
    }
    if labels != store.entries.len() {
        return Err("incomplete security.selinux metadata".into());
    }
    for path in [
        "/system/bin/init",
        "/system/bin/apexd",
        "/system/bin/keystore2",
        "/system/bin/app_process64",
        "/apex/com.android.art@374399999/bin/dalvikvm64",
    ] {
        let entry = store
            .entries
            .get(path)
            .ok_or_else(|| format!("missing {path}"))?;
        println!(
            "{path} type={} mode={:o} selinux={:?}",
            entry.t,
            entry.m,
            entry
                .x
                .get("security.selinux")
                .map(|v| String::from_utf8_lossy(v))
        );
    }
    store.finish()?;
    // Independent host inventory verified all 44 source, active and payload
    // hashes. Pin the entire deterministic AppOS indexes, including xattrs.
    for (name, expected) in [
        (
            "apex.jsonl",
            "897c43f420e79acb7ec3f9a771ed95ab40b819ae128eec5b90f821c2789a31ee",
        ),
        (
            "index.jsonl",
            "675eabd84f5f8273fa853dac560de5867b30f9b03b62a121edf95591e7e43e27",
        ),
    ] {
        let mut hash = Sha256::new();
        io::copy(&mut File::open(dest.join(name))?, &mut hash)?;
        let actual = format!("{:x}", hash.finalize());
        println!("{name} sha256={actual}");
        if actual != expected {
            return Err(format!("unexpected AppOS index: {name}").into());
        }
    }
    let stage = staging.map_or(Stage::Standard, |(_, stage)| stage);
    let plan = apex_stage::plan(&store, &modules, stage)?;
    // Host verification checks both input sets against this same pinned store.
    #[cfg(not(target_os = "android"))]
    {
        let graphics = apex_stage::plan(&store, &modules, Stage::Graphics)?;
        if !graphics.keys().eq(plan.keys()) {
            return Err("graphics changed the APEX payload plan".into());
        }
        println!("Validated standard and graphics boot inputs against the same index");
    }
    println!("Validated {} additional APEX payload entries", plan.len());
    #[cfg(target_os = "android")]
    {
        let reader = read_service_store(&store, &modules)?;
        if let Some((root, _)) = staging {
            apex_stage::publish(root, &store, &reader, &modules, plan, stage)?;
        }
    }
    if staging.is_none() {
        println!("Offline store only. No APEX activation or boot tested.");
    }
    Ok(())
}

// Open the verified store with AppOS's own service reader. A suffix match
// from identify() by itself is not an integrity check. Compare both the
// descriptor and the real source and active blobs against the pinned index.
#[cfg(target_os = "android")]
fn read_service_store(
    store: &Store,
    modules: &[appos_unpack::facts::ApexFact],
) -> Result<apexstore::Store, Box<dyn std::error::Error>> {
    let reader = apexstore::Store::load(&store.root)?;
    for (path, input) in &store.entries {
        let got = reader
            .entry(path)
            .ok_or_else(|| format!("missing entry {path}"))?;
        if got.uid != input.u
            || got.gid != input.g
            || got.mode != u32::from(input.m)
            || got.size != input.s
            || got.payload != (input.o == "apex")
            || got.xattrs.len() != input.x.len()
            || got.xattrs.iter().any(|(k, v)| input.x.get(k) != Some(v))
        {
            return Err(format!("service metadata mismatch {path}").into());
        }
    }
    let mut seen = std::collections::BTreeSet::new();
    for m in modules {
        let src = reader.entry(&m.file).ok_or("missing source")?;
        let desc = reader.identify(&src.target).ok_or("unknown source hash")?;
        if desc.source != m.file
            || desc.source_h != src.target
            || desc.id != format!("{}@{}", m.name, m.version)
            || desc.payload_off != 16384
            || desc.payload_size == 0
            || !reader
                .entry(&desc.root)
                .is_some_and(|e| e.payload && e.kind == apexstore::Kind::Dir)
        {
            return Err(format!("service APEX mismatch {}", m.name).into());
        }
        for hash in [&desc.source_h, &desc.active_h] {
            if seen.insert(hash) {
                let mut check = Sha256::new();
                io::copy(&mut File::open(store.blob_path(hash))?, &mut check)?;
                if format!("{:x}", check.finalize()) != *hash {
                    return Err(format!("blob mismatch {}", m.name).into());
                }
            }
        }
    }
    let index = reader.index_bytes();
    if seen.len() != 72
        || index.get(..4) != Some((store.entries.len() as u32).to_le_bytes().as_slice())
    {
        return Err("unexpected service index or blob count".into());
    }
    println!(
        "service entries={} blobs={} index_bytes={}",
        store.entries.len(),
        seen.len(),
        index.len()
    );
    Ok(reader)
}
