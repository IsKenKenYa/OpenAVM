// SPDX-License-Identifier: AGPL-3.0-only
//! A small supplement from the signed kernel. Never accept an external path,
//! shadow a GSI entry or add to the immutable image's blob inventory.
use super::{Entry, Kind, Store};
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
// Only the Windows test harness lacks Unix modes, O_NOFOLLOW and nlink.
// Keep these checks in every deployment and in Unix tests.
#[cfg(not(all(test, windows)))]
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

const KEYMINT: &str = "/system/bin/openavm-keymint";
const CP2A_KEYMINT: &[u8] = include_bytes!("openavm_vendor/openavm-keymint-cp2a");
const CP2A_DISPLAY: (&str, &[u8], u32, &str) = (
    "/system/etc/init/openavm-display.rc",
    include_bytes!("openavm_vendor/openavm-display.rc"),
    0o644,
    "system_file",
);
const FILES: &[(&str, &[u8], u32, &str)] = &[
    (
        KEYMINT,
        include_bytes!("openavm_vendor/openavm-keymint"),
        0o755,
        "hal_keymint_system_exec",
    ),
    (
        "/system/etc/init/openavm-keymint.rc",
        include_bytes!("openavm_vendor/openavm-keymint.rc"),
        0o644,
        "system_file",
    ),
    (
        "/system/etc/vintf/manifest/openavm-keymint.xml",
        include_bytes!("openavm_vendor/openavm-keymint.xml"),
        0o644,
        "system_file",
    ),
];

fn directory(path: &Path) -> io::Result<()> {
    match fs::create_dir(path) {
        Err(e)
            if e.kind() == io::ErrorKind::AlreadyExists && fs::symlink_metadata(path)?.is_dir() =>
        {
            Ok(())
        }
        result => result,
    }
}

fn publish(base: &Path, bytes: &[u8]) -> io::Result<String> {
    let digest = format!("{:x}", Sha256::digest(bytes));
    let parent = base.join(&digest[..2]);
    directory(&parent)?;
    let path = parent.join(&digest);
    if !path.try_exists()? {
        // A partial write never becomes visible as the content-addressed file.
        let tmp = parent.join(format!(".{}-{}", digest, std::process::id()));
        let mut options = OpenOptions::new();
        #[cfg(not(all(test, windows)))]
        options.mode(0o400);
        let mut file = options.create_new(true).write(true).open(&tmp)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        fs::rename(tmp, &path)?;
    }
    let mut options = OpenOptions::new();
    #[cfg(not(all(test, windows)))]
    options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    let file = options.read(true).open(path)?;
    let meta = file.metadata()?;
    #[cfg(not(all(test, windows)))]
    if meta.nlink() != 1 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    if !meta.is_file() || meta.len() != bytes.len() as u64 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut actual = Vec::with_capacity(bytes.len());
    file.take(meta.len() + 1).read_to_end(&mut actual)?;
    if actual != bytes {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(digest)
}

impl Store {
    pub(crate) fn add_openavm_files(&mut self, framework: bool) -> io::Result<()> {
        // The device interface is v5 on both builds, but the provider links
        // against a different NDK AIDL SONAME on each. Never mix the two.
        if framework && CP2A_KEYMINT.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "CP2A KeyMint unavailable",
            ));
        }
        let base = self.dir.join("extra");
        directory(&base)?;
        let mut ino = self.entries.values().map(|e| e.ino).max().unwrap_or(1);
        let files = FILES.iter().copied().chain(framework.then_some(CP2A_DISPLAY));
        for (path, bytes, mode, label) in files {
            let bytes = if framework && path == KEYMINT {
                CP2A_KEYMINT
            } else {
                bytes
            };
            let (parent, _) = path.rsplit_once('/').ok_or(io::ErrorKind::InvalidInput)?;
            if self.entries.contains_key(path)
                || !self
                    .entries
                    .get(parent)
                    .is_some_and(|e| e.kind == Kind::Dir && !e.payload)
            {
                return Err(io::ErrorKind::InvalidData.into());
            }
            ino = ino.checked_add(1).ok_or(io::ErrorKind::InvalidData)?;
            let entry = Entry {
                kind: Kind::File,
                mode,
                uid: 0,
                gid: 0,
                size: bytes.len() as u64,
                ino,
                target: publish(&base, bytes)?,
                payload: false,
                xattrs: vec![(
                    "security.selinux".into(),
                    format!("u:object_r:{label}:s0\0").into_bytes(),
                )],
            };
            self.entries.insert(path.into(), entry);
            self.extra.insert(path);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use appos_proto::{IENTRY_F_EXTRA, IENTRY_F_PAYLOAD, IENTRY_SIZE};
    use std::path::PathBuf;

    struct Fixture(PathBuf);

    impl Fixture {
        fn new(name: &str) -> io::Result<Self> {
            let dir =
                std::env::temp_dir().join(format!("openavm-extra-{}-{name}", std::process::id()));
            fs::create_dir(&dir)?;
            let fixture = Self(dir);
            let mut index = super::super::tests::INDEX.to_owned();
            for parent in [
                "/system/bin",
                "/system/etc/init",
                "/system/etc/vintf/manifest",
            ] {
                index += &format!(
                    "{{\"p\":\"{parent}\",\"t\":\"d\",\"m\":493,\"u\":0,\"g\":0,\"s\":4096,\"o\":\"system\"}}\n"
                );
            }
            fs::write(fixture.0.join("index.jsonl"), index)?;
            fs::write(fixture.0.join("apex.jsonl"), super::super::tests::APEX)?;
            Ok(fixture)
        }

        fn load(&self) -> io::Result<Store> {
            let mut store = Store::load(&self.0)?;
            store.add_openavm_files(false)?;
            Ok(store)
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            fs::remove_dir_all(&self.0).unwrap();
        }
    }

    #[test]
    fn framework_keymint_is_never_substituted_by_the_gsi_binary() -> io::Result<()> {
        let fixture = Fixture::new("framework")?;
        let mut store = Store::load(&fixture.0)?;
        let result = store.add_openavm_files(true);
        if CP2A_KEYMINT.is_empty() {
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::Unsupported);
            assert!(store.extra.is_empty());
            return Ok(());
        }
        result?;
        let digest = format!("{:x}", Sha256::digest(CP2A_KEYMINT));
        assert_eq!(store.entry(KEYMINT).unwrap().target, digest);
        assert_ne!(CP2A_KEYMINT, FILES[0].1);
        assert_eq!(store.extra.len(), FILES.len() + 1);
        assert!(store.entry(CP2A_DISPLAY.0).is_some());
        assert!(fixture.load()?.entry(CP2A_DISPLAY.0).is_none());
        Ok(())
    }

    #[test]
    fn supplements_merge_into_guest_index_only() -> io::Result<()> {
        let fixture = Fixture::new("merged")?;
        let original = Store::load(&fixture.0)?;
        let store = fixture.load()?;
        let index = store.index_bytes();
        assert_eq!(store.entries.len(), original.entries.len() + 3);
        assert_eq!(store.extra.len(), 3);
        let mut ino = original.entries.values().map(|e| e.ino).max().unwrap();
        for &(path, bytes, ..) in FILES {
            let (mode, label) = match path {
                "/system/bin/openavm-keymint" => (0o755, "hal_keymint_system_exec"),
                "/system/etc/init/openavm-keymint.rc"
                | "/system/etc/vintf/manifest/openavm-keymint.xml" => (0o644, "system_file"),
                _ => panic!("unexpected supplemental file {path}"),
            };
            let entry = store.entry(path).unwrap();
            let (dir, name) = path.rsplit_once('/').unwrap();
            assert!(store.children(dir, false).any(|pair| pair == (name, entry)));
            assert!(store.children(dir, true).next().is_none());
            ino += 1;
            assert_eq!(
                (entry.kind, entry.mode, entry.uid, entry.gid, entry.ino),
                (Kind::File, mode, 0, 0, ino)
            );
            assert_eq!(
                entry.xattrs,
                [(
                    "security.selinux".into(),
                    format!("u:object_r:{label}:s0\0").into_bytes()
                )]
            );
            assert_eq!(entry.size, bytes.len() as u64);
            let hash = format!("{:x}", Sha256::digest(bytes));
            assert_eq!(entry.target, hash);
            let blob = format!("{}/extra/{}/{hash}", fixture.0.display(), &hash[..2]);
            assert_eq!(fs::read(&blob)?, bytes);
            assert_eq!(store.path_of_blob(&blob), Some(path));
        }
        // Check the serialized flags used by the shim, including existing APEX rows.
        for (i, (path, entry)) in store.entries.iter().enumerate() {
            let off = 32 + i * IENTRY_SIZE + 24;
            let flags = u32::from_le_bytes(index[off..off + 4].try_into().unwrap());
            if let Some(old) = original.entry(path) {
                assert_eq!(entry, old);
                assert_eq!(flags, if old.payload { IENTRY_F_PAYLOAD } else { 0 });
            } else {
                assert_eq!(flags, IENTRY_F_EXTRA);
            }
        }
        assert!(!fixture.0.join("blobs").exists());
        assert_eq!(Store::load(&fixture.0)?.entries, original.entries);
        assert_eq!(fixture.load()?.index_bytes(), index);
        Ok(())
    }

    #[test]
    fn rejects_shadowing_and_invalid_parents() -> io::Result<()> {
        let fixture = Fixture::new("conflict")?;
        for &(path, ..) in FILES {
            let mut store = Store::load(&fixture.0)?;
            let original = store.entry("/").unwrap().clone();
            store.entries.insert(path.into(), original.clone());
            assert_eq!(
                store.add_openavm_files(false).unwrap_err().kind(),
                io::ErrorKind::InvalidData
            );
            assert_eq!(store.entry(path), Some(&original));
        }
        for invalid in ["missing", "payload", "link", "overflow"] {
            let mut store = Store::load(&fixture.0)?;
            let bin = store.entries.get_mut("/system/bin").unwrap();
            match invalid {
                "payload" => bin.payload = true,
                "link" => bin.kind = Kind::Link,
                "overflow" => bin.ino = u64::MAX,
                _ => {
                    store.entries.remove("/system/bin");
                }
            }
            assert_eq!(
                store.add_openavm_files(false).unwrap_err().kind(),
                io::ErrorKind::InvalidData
            );
        }
        Ok(())
    }

    #[test]
    fn partial_write_is_never_published_or_reused() -> io::Result<()> {
        let fixture = Fixture::new("partial")?;
        let hash = format!("{:x}", Sha256::digest(FILES[0].1));
        let dir = fixture.0.join("extra").join(&hash[..2]);
        fs::create_dir_all(&dir)?;
        let tmp = dir.join(format!(".{hash}-{}", std::process::id()));
        fs::write(&tmp, b"partial")?;
        assert!(matches!(fixture.load(), Err(e) if e.kind() == io::ErrorKind::AlreadyExists));
        assert!(!dir.join(hash).exists());
        assert_eq!(fs::read(tmp)?, b"partial");
        Ok(())
    }

    #[test]
    fn refuses_corrupt_cached_bytes_even_at_expected_size() -> io::Result<()> {
        let fixture = Fixture::new("corrupt")?;
        let store = fixture.load()?;
        for &(path, bytes, ..) in FILES {
            let hash = &store.entry(path).unwrap().target;
            let file = fixture.0.join("extra").join(&hash[..2]).join(hash);
            for bad in [Vec::new(), vec![0; bytes.len()]] {
                fs::remove_file(&file)?;
                fs::write(&file, &bad)?;
                assert!(matches!(fixture.load(), Err(e) if e.kind() == io::ErrorKind::InvalidData));
                assert_eq!(fs::read(&file)?, bad);
            }
            fs::remove_file(file)?;
            fixture.load()?;
        }
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn refuses_symlink_and_hardlink_to_valid_bytes() -> io::Result<()> {
        let fixture = Fixture::new("links")?;
        let store = fixture.load()?;
        let hash = &store.entry(FILES[0].0).unwrap().target;
        let file = fixture.0.join("extra").join(&hash[..2]).join(hash);
        let other = fixture.0.join("other");
        fs::rename(&file, &other)?;
        std::os::unix::fs::symlink(&other, &file)?;
        assert!(fixture.load().is_err());
        fs::remove_file(&file)?;
        fs::hard_link(&other, &file)?;
        assert!(matches!(fixture.load(), Err(e) if e.kind() == io::ErrorKind::InvalidData));
        Ok(())
    }
}
