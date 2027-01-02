// SPDX-License-Identifier: AGPL-3.0-only
//! Materialize separate Android logical partitions with AppOS's actual VFS
//! store and APEX decoder. Never publish a boot pointer or follow a guest link.
#[path = "apex_fstype.rs"]
mod apex_fstype;

use appos_unpack::{
    apex, bad,
    erofs::Erofs,
    ext4::Ext4,
    facts, read_at,
    store::{Header, Store},
    unsupported, Result, STORE_FORMAT,
};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File},
    path::Path,
};

pub const NAMES: [&str; 6] = ["system", "system_ext", "product", "vendor", "odm", "mi_ext"];
pub const MAX_OUTPUT: u64 = 16 << 30;
pub const MAX_INPUT: u64 = 32 << 30;
pub const FRAMEWORK_BUILD: &str = "CP2A.260605.016";
const PRIMARY_ART: &str = "/system/apex/com.android.art.capex";
const COMPAT_ART: &str = "/system_ext/apex/com.android.art.compatible.apex";

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    Audit,
    #[cfg(not(target_os = "android"))]
    Inventory,
    Framework,
}
// The audit decodes these bytes to a bounded sink, separate from the limit
// on real disk writes. The normal extraction and boot stores are unchanged.
const MAX_STREAMED: u64 = 32 << 30;

#[cfg(any(test, target_os = "android"))]
pub fn receipt<'a>(text: &'a str, id: &str) -> Result<Vec<(&'static str, u64, &'a str)>> {
    let digest = |s: &str| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit());
    let mut lines = text.lines();
    if text.len() > 2048 || lines.next() != Some(id) || !lines.next().is_some_and(digest) {
        return Err(bad("unexpected extraction identity"));
    }
    let mut remaining = MAX_INPUT;
    let mut parts = Vec::new();
    for row in lines {
        let mut fields = row.split(' ');
        let first = fields.next().ok_or_else(|| bad("missing partition"))?;
        let name = NAMES
            .iter()
            .copied()
            .find(|n| *n == first)
            .ok_or_else(|| bad("unknown partition"))?;
        let size = fields
            .next()
            .and_then(|s| s.parse::<u64>().ok())
            .filter(|n| (4096..=remaining).contains(n))
            .ok_or_else(|| bad("invalid size"))?;
        let hash = fields
            .next()
            .filter(|s| digest(s))
            .ok_or_else(|| bad("invalid digest"))?;
        if fields.next().is_some() || parts.iter().any(|(n, _, _)| *n == name) {
            return Err(bad("duplicate or malformed partition"));
        }
        remaining -= size;
        parts.push((name, size, hash));
    }
    if !parts.iter().any(|(n, _, _)| *n == "system") {
        return Err(bad("no system partition"));
    }
    Ok(parts)
}

pub struct Summary {
    pub partitions: usize,
    pub erofs: usize,
    pub entries: usize,
    pub apex: usize,
    pub pending: usize,
    pub overlapping_libs: Option<usize>,
    pub api: u32,
    pub abi: String,
    pub build: String,
    pub duplicate_apex: usize,
    pub art_containers: usize,
    pub policy: bool,
    pub vintf: bool,
}

impl Summary {
    pub fn report(&self) -> String {
        format!(
            "OPENAVM_PARTITIONS_V3 partitions={} erofs={} entries={} apex={} pending={} api={} policy={} vintf={} overlaps={} abi={} build={} dups={} art={}",
            self.partitions, self.erofs, self.entries, self.apex, self.pending, self.api,
            u8::from(self.policy), u8::from(self.vintf),
            self.overlapping_libs.map_or_else(|| "na".into(), |n| n.to_string()),
            self.abi, self.build, self.duplicate_apex, self.art_containers,
        )
    }
}

fn mountpoint(store: &mut Store, name: &str) -> Result<String> {
    if name == "system" {
        return Ok("/".into());
    }
    let root = format!("/{name}");
    // An actual mount hides the fallback tree under an existing directory
    // (e.g. Android's /odm). Do not follow a mountpoint symlink or merge
    // stale children. Only discard entries in this unpublished guest index.
    if let Some(entry) = store.entries.get(&root) {
        let prefix = format!("{root}/");
        if entry.t != 'd' || entry.o != "system" {
            return Err(bad(format!("conflicting mount point {root}")));
        }
        let old = store.entries.len();
        store.entries.retain(|path, _| !path.starts_with(&prefix));
        eprintln!(
            "openavm: {root} hides {} fallback entries",
            old - store.entries.len()
        );
    }
    Ok(root)
}

fn factory_apex(path: &str) -> bool {
    let Some((parent, _)) = path.rsplit_once('/') else {
        return false;
    };
    matches!(
        parent,
        "/system/apex"
            | "/system_ext/apex"
            | "/system/system_ext/apex"
            | "/product/apex"
            | "/system/product/apex"
            | "/vendor/apex"
            | "/odm/apex"
            | "/mi_ext/apex"
    )
}

// Device-specific HAL implementations may have the same manifest name. Without
// a device selection, keep all their containers but expand none of the group.
fn pending_hal(facts: &[facts::ExtraApexFact]) -> Result<BTreeSet<&str>> {
    let mut groups = BTreeMap::new();
    for fact in facts {
        if matches!(fact.partition.as_str(), "vendor" | "odm") {
            let (partition, files) = groups
                .entry(fact.name.as_str())
                .or_insert_with(|| (fact.partition.as_str(), Vec::new()));
            if *partition != fact.partition {
                return Err(bad("duplicate APEX name across partitions"));
            }
            files.push(fact.file.as_str());
        }
    }
    Ok(groups
        .into_values()
        .filter(|(_, files)| files.len() > 1)
        .flat_map(|(_, files)| files)
        .collect())
}

// Read the manifests from the payloads that linkerconfig would see. Their
// namespaces and active set are unknown at import time, so report overlaps
// without choosing an APEX or declaring a ROM unbootable.
fn framework_overlaps(store: &Store, modules: &[facts::ApexFact]) -> Result<Option<usize>> {
    let mut owners = BTreeMap::new();
    let mut budget = 16 << 20;
    let mut declarations = 0;
    for module in modules {
        if !module.file.starts_with("/system/")
            && !module.file.starts_with("/system_ext/")
            && !module.file.starts_with("/product/")
        {
            continue;
        }
        let path = format!("/apex/{}@{}/apex_manifest.pb", module.name, module.version);
        let Some(entry) = store.entries.get(&path) else {
            return Ok(None);
        };
        if entry.o != "apex" || entry.t != 'f' || entry.s > (1 << 20) || entry.s > budget {
            return Ok(None);
        }
        budget -= entry.s;
        let hash = entry
            .h
            .as_ref()
            .ok_or_else(|| bad("missing APEX metadata"))?;
        let mut file = File::open(store.blob_path(hash))?;
        let data = read_at(&mut file, 0, entry.s as usize)?;
        let id = apex::manifest_with_exports(&data, |lib| {
            declarations += 1;
            if lib.is_empty() || lib.len() > 255 || declarations > 65535 {
                return Err(bad("invalid APEX library list"));
            }
            let owner = owners.entry(lib.to_vec()).or_insert(Some(&module.name));
            if *owner != Some(&module.name) {
                *owner = None;
            }
            Ok(())
        })?;
        if id.name != module.name || id.version != module.version {
            return Err(bad("APEX payload identity mismatch"));
        }
    }
    Ok(Some(
        owners.values().filter(|owner| owner.is_none()).count(),
    ))
}

// scan_extra repeats containers outside /system/apex that extract_selected
// already expanded. Join both views by container path before counting names;
// otherwise one file is counted twice and positive images report duplicates.
fn unique_apex_modules<'a>(
    expanded: &'a [facts::ApexFact],
    extra: &'a [facts::ExtraApexFact],
) -> Vec<(&'a str, &'a str)> {
    let mut by_file: BTreeMap<&str, &str> = BTreeMap::new();
    for module in expanded {
        by_file.insert(module.file.as_str(), module.name.as_str());
    }
    for module in extra {
        by_file
            .entry(module.file.as_str())
            .or_insert(module.name.as_str());
    }
    by_file.into_iter().collect()
}

// Duplicate module names cannot both be activated. Count extra containers so a
// single-name group of two is one duplicate, not two. Device HAL alternatives
// that are deliberately left pending are included in the same count.
fn duplicate_apex_names(expanded: &[facts::ApexFact], extra: &[facts::ExtraApexFact]) -> usize {
    let mut counts: BTreeMap<&str, usize> = BTreeMap::new();
    for (_, name) in unique_apex_modules(expanded, extra) {
        *counts.entry(name).or_insert(0) += 1;
    }
    counts
        .values()
        .filter(|count| **count > 1)
        .map(|count| count - 1)
        .sum()
}

// CP2A ships two ART containers. The verified framework profile removes the
// old compatible one before expansion; the diagnostic inventory keeps both.
fn art_containers(expanded: &[facts::ApexFact], extra: &[facts::ExtraApexFact]) -> usize {
    let is_art = |name: &str, file: &str| {
        name == "com.android.art"
            || name.starts_with("com.android.art.")
            || file
                .rsplit('/')
                .next()
                .is_some_and(|leaf| leaf.starts_with("com.android.art"))
    };
    unique_apex_modules(expanded, extra)
        .iter()
        .filter(|(file, name)| is_art(name, file))
        .count()
}

// ABI is a system property hint, not proof that every ELF is executable.
// Missing or unusual values stay unknown instead of failing the file audit.
fn valid_abi(value: &str) -> Option<String> {
    let abi = value.trim();
    if abi.is_empty()
        || abi.len() > 32
        || !abi
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
    {
        None
    } else {
        Some(abi.to_string())
    }
}

fn system_abi(props: &str) -> String {
    facts::parse_build_prop_single(props, "ro.product.cpu.abi")
        .ok()
        .and_then(|value| valid_abi(&value))
        .or_else(|| {
            facts::parse_build_prop_single(props, "ro.product.cpu.abilist")
                .ok()
                .and_then(|list| list.split(',').next().and_then(valid_abi))
        })
        .unwrap_or_else(|| "na".into())
}

fn system_version(store: &Store) -> Result<(String, u32, String)> {
    let entry = store
        .entries
        .get("/system/build.prop")
        .filter(|e| e.t == 'f' && e.o == "system" && e.s <= 1024 * 1024)
        .ok_or_else(|| bad("missing regular /system/build.prop"))?;
    let path = store.blob_path(
        entry
            .h
            .as_ref()
            .ok_or_else(|| bad("missing system properties"))?,
    );
    if fs::metadata(&path)?.len() != entry.s {
        return Err(bad("system property file size"));
    }
    let props = fs::read_to_string(path)?;
    let build = facts::parse_build_prop_single(&props, "ro.build.id")?;
    let api = facts::parse_build_prop_single(&props, "ro.build.version.sdk")?
        .parse::<u32>()
        .map_err(|_| bad("system SDK"))?;
    if !facts::valid_build_id(&build) || !(1..=999).contains(&api) {
        return Err(bad("invalid system build"));
    }
    Ok((build, api, system_abi(&props)))
}

// The pinned framework contains two implementations with the same linker
// exports, init services and classpath. Select the API 37 implementation
// before scan_extra and payload expansion so apexd sees exactly that set.
// The original partitions and the diagnostic inventory always retain both.
fn select_framework_art(store: &mut Store) -> Result<()> {
    for (path, origin, hash) in [
        (
            PRIMARY_ART,
            "system",
            "675a6b7cbd53d34ff29378a5a8067b9cc35719bfd99a8daff6c2e9780ac4870b",
        ),
        (
            COMPAT_ART,
            "system_ext",
            "4cd5973a1ded1bf71fe70ea5481827f60ae754a8cd1eb55904c7f45f0ca01edc",
        ),
    ] {
        if !store
            .entries
            .get(path)
            .is_some_and(|e| e.t == 'f' && e.o == origin && e.h.as_deref() == Some(hash))
        {
            return Err(bad("unexpected framework ART pair"));
        }
    }
    store.entries.remove(COMPAT_ART);
    Ok(())
}

/// Only system backs the raw disk. The other framework partitions are already
/// projected into the index at their final paths. Vendor is the virtual device.
fn framework_layout(
    store: &Store,
    dir: &Path,
    bytes: u64,
    expanded: Vec<facts::ApexFact>,
    extra_apex: Vec<facts::ExtraApexFact>,
) -> Result<()> {
    let apex: Vec<_> = expanded
        .into_iter()
        .filter(|m| m.file.starts_with("/system/apex/"))
        .collect();
    if (apex.len(), extra_apex.len()) != (36, 3)
        || !apex
            .iter()
            .any(|m| m.file == PRIMARY_ART && m.name == "com.android.art" && m.version == 370399999)
    {
        return Err(bad("unexpected framework APEX set"));
    }
    let sectors = bytes / 512;
    let layout = facts::LayoutFacts {
        format: facts::LAYOUT_FORMAT,
        build_id: store.header.build.clone(),
        api: 37,
        disks: facts::DisksFacts {
            system: facts::DiskFacts {
                sectors,
                gpt: vec![],
            },
            vendor: None,
            metadata: None,
        },
        partitions: vec![facts::PartitionFacts {
            name: "system".into(),
            start: 0,
            sectors,
            fstype: "erofs".into(),
        }],
        mounts: vec![],
        apex,
        extra_apex,
        vbmeta: None,
        kernel_release: String::new(),
        kernel_banner: String::new(),
        kernel_config_release: String::new(),
        kernel_cmdline: None,
        ramdisk: facts::RamdiskFacts {
            format: "absent".into(),
            entries: 0,
        },
    };
    store.write_index(Path::new("ramdisk.jsonl"), &Default::default())?;
    #[cfg(target_os = "android")]
    layout.write(dir)?;
    #[cfg(not(target_os = "android"))]
    fs::write(dir.join("layout.json"), layout.to_json())?;
    Ok(())
}

/// Caller exclusively owns the empty working directory. Publication requires
/// separate verification against independently generated inventory digests.
pub fn assemble(
    mut images: Vec<(&str, File)>,
    dir: &Path,
    budget: u64,
    mode: Mode,
) -> Result<Summary> {
    if images.is_empty()
        || images.len() > NAMES.len()
        || !dir.is_dir()
        || fs::read_dir(dir)?.next().is_some()
        || !(1..=MAX_OUTPUT).contains(&budget)
    {
        return Err(bad("invalid partition set, output or limit"));
    }
    images.sort_by_key(|(name, _)| NAMES.iter().position(|n| n == name));
    if images[0].0 != "system" || images.windows(2).any(|pair| pair[0].0 == pair[1].0) {
        return Err(bad("unknown, missing or duplicate partition"));
    }
    let mut total = 0u64;
    for (name, file) in &images {
        let meta = file.metadata()?;
        if !NAMES.contains(name)
            || !meta.is_file()
            || meta.len() < 4096
            || meta.len() > MAX_INPUT - total
        {
            return Err(bad("unexpected partition type or size"));
        }
        total += meta.len();
    }
    let system_bytes = images[0].1.metadata()?.len();
    if mode == Mode::Framework {
        if images.len() != NAMES.len() {
            return Err(bad("incomplete framework partition set"));
        }
        images.retain(|(name, _)| !matches!(*name, "vendor" | "odm"));
    }
    let partitions = images.len();
    let mut store = Store::new(
        dir,
        Header {
            format: STORE_FORMAT,
            build: String::new(),
        },
    )?;
    store.limit_output(budget);
    if mode == Mode::Audit {
        store.audit_files(MAX_STREAMED);
    }
    let mut erofs = 0;
    for (name, mut input) in images {
        let mount = mountpoint(&mut store, name)?;
        let page = read_at(&mut input, 0, 4096)?;
        if apex_fstype::matches(&page, "erofs") {
            Erofs::open(&mut input)?.extract(&mut store, &mount, name)?;
            erofs += 1;
        } else if apex_fstype::matches(&page, "ext4") {
            Ext4::open(&mut input)?.extract(&mut store, &mount, name)?;
        } else {
            return Err(unsupported(format!("unknown filesystem for {name}")));
        }
        if !store
            .entries
            .get(&mount)
            .is_some_and(|e| e.t == 'd' && e.o == name)
        {
            return Err(bad("missing partition root directory"));
        }
        eprintln!(
            "openavm: read {name} at {mount}, {} total entries",
            store.entries.len()
        );
    }
    let (build, api, abi) = system_version(&store)?;
    store.header.build = build.clone();
    if mode == Mode::Framework {
        if api != 37 || store.header.build != FRAMEWORK_BUILD || erofs != partitions {
            return Err(bad("unexpected framework build"));
        }
        select_framework_art(&mut store)?;
    }
    let extra = apex::scan_extra(&store)?;
    let pending = pending_hal(&extra)?;
    let expanded = apex::extract_selected(&mut store, |path| {
        factory_apex(path) && !pending.contains(path)
    })?;
    let names: BTreeSet<_> = expanded.iter().map(|item| item.name.as_str()).collect();
    if extra
        .iter()
        .any(|item| pending.contains(item.file.as_str()) && names.contains(item.name.as_str()))
    {
        return Err(bad("duplicate APEX name across partitions"));
    }
    let overlapping_libs = framework_overlaps(&store, &expanded)?;
    let duplicate_apex = duplicate_apex_names(&expanded, &extra);
    let art_containers = art_containers(&expanded, &extra);
    let apex = expanded.len();
    if mode == Mode::Framework {
        if !pending.is_empty() || overlapping_libs != Some(0) || apex != 39 {
            return Err(bad("inconsistent framework library providers"));
        }
        framework_layout(&store, dir, system_bytes, expanded, extra.clone())?;
    }
    if mode != Mode::Audit {
        store.finish()?;
    }
    let has_file = |path: &str| {
        store
            .entries
            .get(path)
            .is_some_and(|e| e.o == "system" && e.t == 'f' && e.s > 0)
    };
    Ok(Summary {
        partitions,
        erofs,
        entries: store.entries.len(),
        apex,
        pending: pending.len(),
        overlapping_libs,
        api,
        abi,
        build,
        duplicate_apex,
        art_containers,
        policy: has_file("/system/etc/selinux/plat_sepolicy.cil"),
        vintf: has_file("/system/etc/vintf/manifest.xml"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use appos_unpack::store::Entry;

    #[test]
    fn select_art_only_after_verifying_both_sources() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("openavm-art-{}", std::process::id()));
        fs::create_dir(&dir)?;
        let mut store = Store::new(
            &dir,
            Header {
                format: STORE_FORMAT,
                build: FRAMEWORK_BUILD.into(),
            },
        )?;
        let mut primary = Entry::new(PRIMARY_ART.into(), 0o100644, 0, 0, 1, "system")?;
        primary.h = Some("675a6b7cbd53d34ff29378a5a8067b9cc35719bfd99a8daff6c2e9780ac4870b".into());
        store.entries.insert(PRIMARY_ART.into(), primary);
        let compat = Entry::new(COMPAT_ART.into(), 0o100644, 0, 0, 1, "system_ext")?;
        store.entries.insert(COMPAT_ART.into(), compat);
        assert!(select_framework_art(&mut store).is_err());
        assert_eq!(store.entries.len(), 2);
        store
            .entries
            .get_mut(COMPAT_ART)
            .ok_or_else(|| bad("compat entry"))?
            .h = Some("4cd5973a1ded1bf71fe70ea5481827f60ae754a8cd1eb55904c7f45f0ca01edc".into());
        select_framework_art(&mut store)?;
        assert!(store.entries.contains_key(PRIMARY_ART));
        assert!(!store.entries.contains_key(COMPAT_ART));
        fs::remove_dir_all(dir)?;
        Ok(())
    }

    #[test]
    fn count_distinct_framework_exports_by_module() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("openavm-exports-{}", std::process::id()));
        fs::create_dir(&dir)?;
        let mut store = Store::new(
            &dir,
            Header {
                format: STORE_FORMAT,
                build: "TEST".into(),
            },
        )?;
        let mut modules = Vec::new();
        for (name, partition, expected) in [
            ("a", "system", 0),
            ("b", "vendor", 0),
            ("c", "system_ext", 1),
            ("d", "product", 1),
        ] {
            let mut data = vec![0x0a, 1, name.as_bytes()[0], 0x10, 1];
            // Two declarations of one provided library and a required one.
            data.extend_from_slice(b"\x3a\x04a.so\x3a\x04a.so\x42\x04b.so");
            let path = format!("/apex/{name}@1/apex_manifest.pb");
            let mut entry = Entry::new(path, 0o100644, 0, 0, data.len() as u64, "apex")?;
            entry.h = Some(store.blob(|writer| writer.write_all(&data))?);
            store.insert(entry)?;
            modules.push(facts::ApexFact {
                file: format!("/{partition}/apex/{name}.apex"),
                name: name.into(),
                version: 1,
            });
            assert_eq!(framework_overlaps(&store, &modules)?, Some(expected));
        }
        store.entries.remove("/apex/a@1/apex_manifest.pb");
        assert_eq!(framework_overlaps(&store, &modules)?, None);
        fs::remove_dir_all(dir)
    }

    #[test]
    fn bind_all_inputs_before_opening_files() -> Result<()> {
        let hash = "f".repeat(64);
        let text = format!("id\n{hash}\nproduct 8192 {hash}\nsystem 4096 {hash}\n");
        assert_eq!(receipt(&text, "id")?.len(), 2);
        assert!(receipt(&text, "stale").is_err());
        for extra in ["../system", "boot", "product", "vendor/other"] {
            assert!(receipt(&format!("{text}{extra} 4096 {hash}\n"), "id").is_err());
        }
        assert!(receipt(&text.replace("system", "system_ext"), "id").is_err());
        assert!(receipt(&text.replace("8192", &MAX_INPUT.to_string()), "id").is_err());
        assert!(receipt(&text.replace("4096", "0"), "id").is_err());
        assert!(receipt(&text.replace(&hash, "not-a-digest"), "id").is_err());
        Ok(())
    }

    #[test]
    fn reject_aliases_and_hide_only_mounted_children() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("openavm-mount-{}", std::process::id()));
        fs::create_dir(&dir)?;
        let mut store = Store::new(
            &dir,
            Header {
                format: STORE_FORMAT,
                build: "TEST".into(),
            },
        )?;
        assert_eq!(mountpoint(&mut store, "system")?, "/");
        store.insert(Entry::new("/product".into(), 0o120777, 0, 0, 0, "system")?)?;
        assert!(mountpoint(&mut store, "product").is_err());
        store.insert(Entry::new("/vendor".into(), 0o40755, 0, 0, 0, "system")?)?;
        store.insert(Entry::new(
            "/vendor_dlkm".into(),
            0o40755,
            0,
            0,
            0,
            "system",
        )?)?;
        assert_eq!(mountpoint(&mut store, "vendor")?, "/vendor");
        store.insert(Entry::new(
            "/vendor/bin".into(),
            0o40755,
            0,
            0,
            0,
            "system",
        )?)?;
        assert_eq!(mountpoint(&mut store, "vendor")?, "/vendor");
        assert!(!store.entries.contains_key("/vendor/bin"));
        assert!(store.entries.contains_key("/vendor_dlkm"));
        fs::remove_dir_all(dir)
    }

    #[test]
    fn defer_all_hal_alternatives_by_manifest_but_no_other_duplicates() -> Result<()> {
        let item = |partition: &str, name: &str, file: &str| facts::ExtraApexFact {
            partition: partition.into(),
            file: format!("/{partition}/apex/{file}.apex"),
            name: name.into(),
            version: 1,
        };
        let mut facts = vec![
            item("vendor", "gatekeeper", "hw"),
            item("vendor", "gatekeeper", "sw"),
            item("vendor", "audio", "audio"),
            item("odm", "camera", "one"),
            item("odm", "camera", "two"),
            item("product", "app", "one"),
            item("product", "app", "two"),
        ];
        let pending = pending_hal(&facts)?;
        assert_eq!(pending.len(), 4);
        for i in [0, 1, 3, 4] {
            assert!(pending.contains(facts[i].file.as_str()));
        }
        facts.push(item("odm", "gatekeeper", "other"));
        assert!(pending_hal(&facts).is_err());
        Ok(())
    }

    #[test]
    fn include_only_factory_locations() {
        for name in NAMES {
            assert!(factory_apex(&format!("/{name}/apex/module.apex")));
        }
        assert!(factory_apex("/system/system_ext/apex/module.apex"));
        assert!(!factory_apex("/data/apex/module.apex"));
        assert!(!factory_apex("/system/apex/backup/module.apex"));
    }

    #[test]
    fn count_duplicate_apex_names_and_art_containers() {
        let item = |partition: &str, name: &str, file: &str| facts::ApexFact {
            file: format!("/{partition}/apex/{file}"),
            name: name.into(),
            version: 1,
        };
        let expanded = vec![
            item("system", "com.android.art", "com.android.art.capex"),
            item(
                "system_ext",
                "com.android.art.compatible",
                "com.android.art.compatible.apex",
            ),
            item("product", "com.example", "example.apex"),
        ];
        let extra = vec![facts::ExtraApexFact {
            partition: "vendor".into(),
            file: "/vendor/apex/com.example.apex".into(),
            name: "com.example".into(),
            version: 1,
        }];
        assert_eq!(art_containers(&expanded, &extra), 2);
        assert_eq!(duplicate_apex_names(&expanded, &extra), 1);
        let unique = vec![item("system", "com.android.art", "com.android.art.capex")];
        assert_eq!(art_containers(&unique, &[]), 1);
        assert_eq!(duplicate_apex_names(&unique, &[]), 0);
        // scan_extra repeats containers outside /system/apex. The same file
        // must not count as a second module or a second ART container.
        let repeated_art = vec![item(
            "system_ext",
            "com.android.art.compatible",
            "com.android.art.compatible.apex",
        )];
        let repeated_extra = vec![facts::ExtraApexFact {
            partition: "system_ext".into(),
            file: "/system_ext/apex/com.android.art.compatible.apex".into(),
            name: "com.android.art.compatible".into(),
            version: 1,
        }];
        assert_eq!(art_containers(&repeated_art, &repeated_extra), 1);
        assert_eq!(duplicate_apex_names(&repeated_art, &repeated_extra), 0);
        // A whole repeated set must stay at zero duplicates, not six.
        let repeated_set: Vec<_> = (0..6)
            .map(|i| {
                item(
                    "system_ext",
                    &format!("com.example{i}"),
                    &format!("com.example{i}.apex"),
                )
            })
            .collect();
        let repeated_set_extra: Vec<_> = (0..6)
            .map(|i| facts::ExtraApexFact {
                partition: "system_ext".into(),
                file: format!("/system_ext/apex/com.example{i}.apex"),
                name: format!("com.example{i}"),
                version: 1,
            })
            .collect();
        assert_eq!(duplicate_apex_names(&repeated_set, &repeated_set_extra), 0);
        // CP2A has two ART containers; scan_extra repeating one stays at two.
        let art_pair = vec![
            item("system", "com.android.art", "com.android.art.capex"),
            item(
                "system_ext",
                "com.android.art.compatible",
                "com.android.art.compatible.apex",
            ),
        ];
        assert_eq!(art_containers(&art_pair, &repeated_extra), 2);
        assert_eq!(duplicate_apex_names(&art_pair, &repeated_extra), 0);
        let repeated_other = vec![item("product", "com.example", "example.apex")];
        let repeated_other_extra = vec![facts::ExtraApexFact {
            partition: "product".into(),
            file: "/product/apex/example.apex".into(),
            name: "com.example".into(),
            version: 1,
        }];
        assert_eq!(
            duplicate_apex_names(&repeated_other, &repeated_other_extra),
            0
        );
    }

    #[test]
    fn abi_prefers_the_single_value_and_keeps_unknown_safe() {
        assert_eq!(system_abi("ro.product.cpu.abi=arm64-v8a\n"), "arm64-v8a");
        assert_eq!(
            system_abi("ro.product.cpu.abilist=arm64-v8a,armeabi-v7a\n"),
            "arm64-v8a"
        );
        assert_eq!(system_abi("ro.product.cpu.abi=x86_64\n"), "x86_64");
        assert_eq!(
            system_abi("ro.product.cpu.abi=arm64-v8a\nro.product.cpu.abilist=x86_64\n"),
            "arm64-v8a"
        );
        assert_eq!(system_abi(""), "na");
        assert_eq!(system_abi("ro.product.cpu.abi=bad value\n"), "na");
        assert_eq!(
            system_abi(
                "ro.product.cpu.abi=bad value\nro.product.cpu.abilist=arm64-v8a,armeabi-v7a\n"
            ),
            "arm64-v8a"
        );
        assert_eq!(
            system_abi(&format!("ro.product.cpu.abi={}\n", "a".repeat(33))),
            "na"
        );
    }
}
