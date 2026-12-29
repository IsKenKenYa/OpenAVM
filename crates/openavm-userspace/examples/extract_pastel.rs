// SPDX-License-Identifier: AGPL-3.0-only
//! Offline extraction of the AOSP Cuttlefish ARM64 Vulkan HAL and its private dependencies.
//! The fixed outer digest covers all offsets and lengths before ZIP or ext4 parsing.
use ext4_view::Ext4;
use sha2::{Digest, Sha256};
use std::{
    env,
    error::Error,
    fs::{File, OpenOptions},
    io::{Cursor, Read, Write},
    path::Path,
};

type Result<T> = std::result::Result<T, Box<dyn Error>>;
const APEX_HASH: &str = "f481230be7ed4e6796d0cb7367c13be6d8af0a276af00b992d59ac8228a6bfeb";
const HAL_HASH: &str = "8d19a185aaec32ffe4f9657a08db2652e857718d3a7380a0407f213337ccef35";

fn sha256(input: &[u8]) -> String {
    Sha256::digest(input)
        .iter()
        .map(|v| format!("{v:02x}"))
        .collect()
}

fn read_pinned(mut input: impl Read, len: u64, digest: &str) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    input.by_ref().take(len + 1).read_to_end(&mut data)?;
    if data.len() as u64 != len || sha256(&data) != digest {
        return Err("unexpected Cuttlefish 17174557 file length or SHA-256".into());
    }
    Ok(data)
}

fn save(path: &Path, data: &[u8]) -> Result<()> {
    let mut out = OpenOptions::new().write(true).create_new(true).open(path)?;
    out.write_all(data)?;
    Ok(())
}

fn main() -> Result<()> {
    let mut args = env::args_os().skip(1);
    let (Some(source), Some(destination), None) = (args.next(), args.next(), args.next()) else {
        return Err("usage: extract_pastel FILE.apex EMPTY_DIRECTORY".into());
    };
    let dest = Path::new(&destination);
    let package = read_pinned(File::open(source)?, 35_336_192, APEX_HASH)?;
    let mut zip = zip::ZipArchive::new(Cursor::new(package))?;
    let mut payload = Vec::new();
    zip.by_name("apex_payload.img")?.read_to_end(&mut payload)?;
    let fs = Ext4::load(Box::new(payload))?;
    let file = fs.read("/lib64/hw/vulkan.pastel.so")?;
    let hal = read_pinned(file.as_slice(), 28_672_328, HAL_HASH)?;
    let mut notice = Vec::new();
    zip.by_name("assets/NOTICE.html.gz")?
        .read_to_end(&mut notice)?;
    save(&dest.join("NOTICE.html.gz"), &notice)?;
    save(&dest.join("vulkan.pastel.so"), &hal)?;
    let mut manifest = format!("{HAL_HASH}  vulkan.pastel.so\n");
    // The GSI's isolated sphal namespace does not share libhardware or libc++.
    // Keep their private dependency closure on the vendor side of that boundary.
    for name in ["libbase.so", "libc++.so", "libcutils.so", "libhardware.so"] {
        let file = fs.read(format!("/lib64/{name}").as_str())?;
        save(&dest.join(name), &file)?;
        manifest.push_str(&format!("{}  {name}\n", sha256(&file)));
    }
    save(&dest.join("swiftshader.sha256"), manifest.as_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_wrong_size_or_digest_before_parsing() {
        let expected = sha256(b"ok");
        assert!(read_pinned(&b"ok"[..], 2, &expected).is_ok());
        for bad in [&b"o"[..], &b"ok!"[..], &b"no"[..]] {
            assert!(read_pinned(bad, 2, &expected).is_err());
        }
    }
}
