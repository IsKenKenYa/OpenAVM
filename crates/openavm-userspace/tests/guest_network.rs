// SPDX-License-Identifier: AGPL-3.0-only
#[path = "../../../scripts/appos/openavm_ethernet.rs"]
mod ethernet;
#[path = "../../../scripts/appos/openavm_outbound.rs"]
mod outbound;

use std::fs;
use std::io;
use std::path::Path;

const FILE: &str = "rw/data/misc/apexdata/com.android.tethering/misc/ethernet/ipconfig.txt";

fn instance(name: &str, test: impl FnOnce(&Path) -> io::Result<()>) -> io::Result<()> {
    let dir = std::env::temp_dir().join(format!("openavm-net-{}-{name}", std::process::id()));
    fs::create_dir(&dir)?;
    let result = test(&dir);
    fs::remove_dir_all(dir)?;
    result
}

#[test]
fn static_ethernet_config_is_repeatable_and_keeps_user_edits() -> io::Result<()> {
    instance("static", |root| {
        assert_eq!(ethernet::provision(root, |_, _| Ok(())), Ok(()));
        let path = root.join(FILE);
        let bytes = fs::read(&path)?;
        assert_eq!(
            bytes,
            b"\0\0\0\x03\0\x0cipAssignment\0\x06STATIC\0\x0blinkAddress\0\x0910.0.2.15\0\0\0\x18\
            \0\x07gateway\0\0\0\0\0\0\0\x01\0\x0810.0.2.2\0\x03dns\0\x0810.0.2.3\
            \0\x0dproxySettings\0\x04NONE\0\x02id\0\x04eth0\0\x03eos"
        );
        assert_eq!(ethernet::provision(root, |_, _| Err(libc::EIO)), Ok(()));
        let edited = vec![42; bytes.len()];
        fs::write(&path, &edited)?;
        assert_eq!(ethernet::provision(root, |_, _| Ok(())), Err(libc::EEXIST));
        assert_eq!(fs::read(path)?, edited);
        Ok(())
    })
}

#[test]
fn legacy_network_and_failed_publication_are_safe() -> io::Result<()> {
    instance("legacy", |root| {
        let legacy = root.join("rw/data/misc/ethernet");
        fs::create_dir_all(&legacy)?;
        let old = legacy.join("ipconfig.txt");
        fs::write(&old, b"custom")?;
        assert_eq!(ethernet::provision(root, |_, _| Ok(())), Err(libc::EEXIST));
        assert_eq!(fs::read(&old)?, b"custom");
        fs::remove_file(old)?;
        assert_eq!(
            ethernet::provision(root, |_, _| Err(libc::EIO)),
            Err(libc::EIO)
        );
        assert!(!root.join(FILE).exists());
        assert_eq!(ethernet::provision(root, |_, _| Ok(())), Ok(()));
        Ok(())
    })
}
