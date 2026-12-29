// SPDX-License-Identifier: AGPL-3.0-only
//! Offline extraction from Cuttlefish 17174557. The Guest allocator and its
//! private libraries are verified separately from the two minigbm probe libraries.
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
const APEX: &str = "7bae03ebe472cd3a0073b2e0998e5a48944a16dea7b0c1a019df8719af414963";
const PAYLOAD: &str = "2f8afebd117379e9eb49584232b42ba3f26fa76d2725986e2a57b973c179d3ef";
const NOTICE: &str = "134f81e7b8030f54ae73334d6496e228ab3d5c1ad3d5b9f7dcac73b1b007d16f";
type Artifact = (&'static str, u64, &'static str);
const LIBRARIES: [Artifact; 2] = [
    (
        "/lib64/libminigbm_gralloc.so",
        135_064,
        "288e8b73a53f6ad0b8b2ef11f77567e6ae37d67c07c05cc57f1815d1efbec239",
    ),
    (
        "/lib64/libdrm.so",
        133_744,
        "eb6434bcea01fbb467e050ca89c6dd6b7eb67fc10e04bdb94f71d2da042bd9f7",
    ),
];
const ALLOCATOR: [Artifact; 3] = [
    (
        "/bin/hw/android.hardware.graphics.allocator-service.minigbm",
        69_072,
        "75601b94e8978667e5adcb712fc3216fe8bba58371f61bf6811e6b4dee79f698",
    ),
    (
        "/lib64/libminigbm_gralloc4_utils.so",
        68_632,
        "6d53aea2045966e7020cf4d0eb45981be412110b8b181fec5ce30dd81ae0d8d1",
    ),
    (
        "/lib64/android.hardware.graphics.allocator-V3-ndk.so",
        85_504,
        "a164f85076c60f7cd6bb94beb33870e30e0b731c133b3008c602d477ab0abc7a",
    ),
];

// DT_NEEDED closure after the Android 17 vendor -> system link and the three
// byte-identical libraries already staged from the SwiftShader APEX.
const ALLOCATOR_VENDOR: [Artifact; 10] = [
    (
        "/lib64/android.hardware.common-V2-ndk.so",
        51_624,
        "63f222fa90ea3c1634abe0a345fbcb9605e7ce3fdf6a9f980210b72f2a25e0be",
    ),
    (
        "/lib64/android.hardware.graphics.common-V7-ndk.so",
        51_992,
        "2dcdc2e9e3954e7f4861b0b9b303de8f03e9a1e5e68a48e2c5cf64ccf4f1188d",
    ),
    (
        "/lib64/android.hardware.graphics.common@1.0.so",
        35_296,
        "43a8d9ea11bd720a258232fd95cf0254f282d561511dfb1b5ae4d931eb71207c",
    ),
    (
        "/lib64/android.hardware.graphics.common@1.1.so",
        35_312,
        "71a3867f76b12e5497f7f7e2b507f888a2c7b1484822c039b38724431f551ed8",
    ),
    (
        "/lib64/android.hardware.graphics.common@1.2.so",
        35_344,
        "a05a66a04bf1cdcc6cff40feec14c7e248c9c3af4edc5e324ed44fe05580fa77",
    ),
    (
        "/lib64/android.hardware.graphics.mapper@4.0.so",
        169_432,
        "484696bd4f6e7f05e569d941bf6f5fba7fbd502c6669c657cdcae06536f494a1",
    ),
    (
        "/lib64/libdmabufheap.so",
        102_088,
        "a172306f15c7caa8354d02ef09a2ef99ba0cce72492700ff2eefa0d6d4bf6b39",
    ),
    (
        "/lib64/libgralloctypes.so",
        101_592,
        "cd40673618babbaf5057f2f721a51c5b8df5c51eb28ead32306a6a86747ab0ec",
    ),
    (
        "/lib64/libhidlbase.so",
        728_944,
        "14df186bf7124279346c41b7699622edc33bdfa5e6e2546068cbd5d957a40230",
    ),
    (
        "/lib64/libutils.so",
        168_872,
        "da129255aaf408946173dc5c12ec096d3dc913e3c9c95fd6d47c256b3b5cf35f",
    ),
];

fn pinned(input: impl Read, size: u64, digest: &str, name: &str) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    input.take(size + 1).read_to_end(&mut data)?;
    let hash: String = Sha256::digest(&data)
        .iter()
        .map(|v| format!("{v:02x}"))
        .collect();
    if data.len() as u64 != size || hash != digest {
        return Err(format!("Cuttlefish 17174557: unexpected size or SHA-256 for {name}").into());
    }
    Ok(data)
}

fn save(path: &Path, data: &[u8]) -> Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).open(path)?;
    file.write_all(data)?;
    Ok(())
}

fn extract_group(fs: &Ext4, dest: &Path, files: &[Artifact], manifest: &str) -> Result<()> {
    let mut hashes = String::new();
    for &(path, size, digest) in files {
        let (_, name) = path.rsplit_once('/').ok_or("invalid APEX member path")?;
        let bytes = pinned(fs.open(path)?, size, digest, path)?;
        save(&dest.join(name), &bytes)?;
        hashes.push_str(&format!("{digest}  {name}\n"));
    }
    save(&dest.join(manifest), hashes.as_bytes())
}

fn extract(source: File, dest: &Path) -> Result<()> {
    let package = pinned(source, 3_383_296, APEX, "com.google.cf.gralloc.apex")?;
    let mut zip = zip::ZipArchive::new(Cursor::new(package))?;
    let image = pinned(
        zip.by_name("apex_payload.img")?,
        3_264_512,
        PAYLOAD,
        "payload",
    )?;
    let notice = pinned(
        zip.by_name("assets/NOTICE.html.gz")?,
        70_488,
        NOTICE,
        "NOTICE",
    )?;
    let fs = Ext4::load(Box::new(image))?;
    extract_group(&fs, dest, &LIBRARIES, "libraries.sha256")?;
    extract_group(&fs, dest, &ALLOCATOR, "allocator.sha256")?;
    extract_group(&fs, dest, &ALLOCATOR_VENDOR, "allocator-vendor.sha256")?;
    save(&dest.join("NOTICE.html.gz"), &notice)
}

fn main() -> Result<()> {
    let mut args = env::args_os().skip(1);
    let (Some(source), Some(destination), None) = (args.next(), args.next(), args.next()) else {
        return Err("usage: extract_minigbm FILE.apex EMPTY_DIRECTORY".into());
    };
    let dest = Path::new(&destination);
    if dest.read_dir()?.next().is_some() {
        return Err("destination must be empty".into());
    }
    extract(File::open(source)?, dest)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_short_long_and_substituted_content() {
        let digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assert!(pinned(&b"abc"[..], 3, digest, "test").is_ok());
        for bytes in [&b"ab"[..], &b"abcd"[..], &b"abd"[..]] {
            assert!(pinned(bytes, 3, digest, "test").is_err());
        }
    }

    #[test]
    fn excludes_mapper_and_other_apex_files() {
        assert_eq!(
            LIBRARIES.map(|(name, _, _)| name),
            ["/lib64/libminigbm_gralloc.so", "/lib64/libdrm.so"]
        );
        assert_eq!(
            ALLOCATOR.map(|(path, _, _)| path),
            [
                "/bin/hw/android.hardware.graphics.allocator-service.minigbm",
                "/lib64/libminigbm_gralloc4_utils.so",
                "/lib64/android.hardware.graphics.allocator-V3-ndk.so"
            ]
        );
    }

    #[test]
    fn vendor_group_contains_only_private_dependencies() {
        let mut names = std::collections::BTreeSet::new();
        for (path, _, _) in ALLOCATOR_VENDOR {
            assert!(path.starts_with("/lib64/") && path.ends_with(".so"));
            assert!(names.insert(path));
            assert!(!LIBRARIES.iter().chain(&ALLOCATOR).any(|e| e.0 == path));
            assert!(!matches!(
                path,
                "/lib64/libbase.so" | "/lib64/libc++.so" | "/lib64/libcutils.so"
            ));
        }
    }
}
