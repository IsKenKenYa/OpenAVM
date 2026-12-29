//! Read-only APEX/CAPEX inventory for the approved Android 17 test image.
//! See apex_inventory/README.md. The optional Java helper never executes guest code.
use ext4_view::Ext4;
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::fs::File;
use std::io::{BufRead, BufReader, Cursor, Read, Seek, Write};
use std::path::Path;
use std::process::{Command, Stdio};
use zip::{CompressionMethod, ZipArchive};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const MAX_SIZE: u64 = 128 * 1024 * 1024;
const GSI: &str = "2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554";
const PROTOBUF_JAR: &str = "8540247fad9e06baefa8fb45eb313802d019f485f14300e0f9d6b556ed88e753";
const HEADER: &str = concat!(
    "path\tpackage_bytes\tpackage_sha256\toriginal_method\toriginal_offset\toriginal_compressed_bytes",
    "\tapex_bytes\tapex_sha256\tpayload_method\tpayload_offset\tpayload_bytes\tpayload_sha256",
    "\tfilesystem\tmodule\tversion\tbootstrap16\tvendor_bootstrap15",
    "\tregular_files\tregular_bytes\tsymlinks\tclasspaths\tinit_scripts\tzygote_inputs",
);

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|v| format!("{v:02x}")).collect()
}

fn sha256(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}

fn checked(path: &Path, expected: &str) -> Result<File> {
    let mut file = File::open(path)?;
    let mut digest = Sha256::new();
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        digest.update(&buf[..n]);
    }
    if hex(&digest.finalize()) != expected {
        return Err(format!("unexpected SHA-256 for {}", path.display()).into());
    }
    file.rewind()?;
    Ok(file)
}

fn paths(fs: &Ext4) -> Result<BTreeSet<String>> {
    let mut packages = BTreeSet::new();
    for partition in [
        "system",
        "system_ext",
        "product",
        "vendor",
        "odm",
        "system_dlkm",
        "vendor_dlkm",
        "odm_dlkm",
        "oem",
    ] {
        let dir = format!("/{partition}/apex");
        if !fs.exists(dir.as_str())? {
            continue;
        }
        for entry in fs.read_dir(dir.as_str())? {
            let entry = entry?;
            let name = entry.file_name();
            let name = name.as_str()?;
            if name.ends_with(".apex") || name.ends_with(".capex") {
                let path = format!("{dir}/{name}");
                if !fs
                    .symlink_metadata(path.as_str())?
                    .file_type()
                    .is_regular_file()
                {
                    return Err(format!("unexpected package type: {path}").into());
                }
                packages.insert(path);
            }
        }
    }
    Ok(packages)
}

#[derive(Debug)]
struct Member {
    method: &'static str,
    offset: u64,
    compressed: u64,
    size: u64,
}

fn member(bytes: &[u8], name: &str) -> Result<Member> {
    let mut archive = ZipArchive::new(Cursor::new(bytes))?;
    let file = archive.get_raw_by_raw_name(name.as_bytes())?;
    let method = match file.compression() {
        CompressionMethod::Stored if file.size() == file.compressed_size() => "stored",
        CompressionMethod::DEFLATE => "deflate",
        _ => return Err("unexpected ZIP compression".into()),
    };
    let offset = file.data_start().ok_or("missing ZIP offset")?;
    if file.encrypted()
        || !(1..=MAX_SIZE).contains(&file.size())
        || offset
            .checked_add(file.compressed_size())
            .is_none_or(|end| end > bytes.len() as u64)
    {
        return Err("invalid ZIP member".into());
    }
    Ok(Member {
        method,
        offset,
        compressed: file.compressed_size(),
        size: file.size(),
    })
}

fn filesystem(bytes: &[u8]) -> Result<&'static str> {
    let header = bytes.get(1024..2048).ok_or("truncated superblock")?;
    match (&header[56..58], &header[..4]) {
        ([0x53, 0xef], [0xe2, 0xe1, 0xf5, 0xe0]) => Err("ambiguous superblock".into()),
        ([0x53, 0xef], _) => Ok("ext4"),
        (_, [0xe2, 0xe1, 0xf5, 0xe0]) => Ok("erofs"),
        _ => Err("unknown payload filesystem".into()),
    }
}

// Count regular directory entries, never follow payload links into other partitions.
fn ext4_summary(payload: &[u8]) -> Result<String> {
    let fs = Ext4::load(Box::new(payload.to_vec()))?;
    let mut directories = vec![String::from("/")];
    let mut files = 0;
    let mut bytes = 0u64;
    let mut links = 0;
    let mut classpaths = BTreeSet::new();
    let mut scripts = BTreeSet::new();
    let mut inputs = BTreeSet::new();
    while let Some(dir) = directories.pop() {
        for entry in fs.read_dir(dir.as_str())? {
            let entry = entry?;
            let name = entry.file_name();
            let name = name.as_str()?;
            if matches!(name, "." | "..") {
                continue;
            }
            let path = format!("{}/{name}", dir.trim_end_matches('/'));
            let meta = fs.symlink_metadata(path.as_str())?;
            if meta.is_symlink() {
                links += 1;
            } else if meta.is_dir() {
                directories.push(path);
            } else if meta.file_type().is_regular_file() {
                files += 1;
                bytes = bytes
                    .checked_add(meta.len())
                    .ok_or("payload bytes overflow")?;
                if dir == "/etc/classpaths" && name.ends_with(".pb") {
                    classpaths.insert(name.to_owned());
                } else if dir == "/etc" && name.ends_with(".rc") {
                    scripts.insert(name.to_owned());
                } else if (dir == "/javalib" && name.ends_with(".jar"))
                    || matches!(
                        path.as_str(),
                        "/bin/derive_classpath"
                            | "/bin/derive_sdk"
                            | "/bin/art_boot"
                            | "/bin/dalvikvm64"
                            | "/bin/dex2oat64"
                            | "/lib64/libart.so"
                    )
                {
                    inputs.insert(path);
                }
            } else {
                return Err(format!("unexpected payload entry: {path}").into());
            }
        }
    }
    let list = |set: BTreeSet<String>| set.into_iter().collect::<Vec<_>>().join(",");
    Ok(format!(
        "{files}\t{bytes}\t{links}\t{}\t{}\t{}",
        list(classpaths),
        list(scripts),
        list(inputs)
    ))
}

struct Decoder {
    input: std::process::ChildStdin,
    output: BufReader<std::process::ChildStdout>,
}

impl Decoder {
    fn decode(&mut self, bytes: &[u8], expected_inner: u64) -> Result<(String, Vec<u8>)> {
        self.input
            .write_all(&u32::try_from(bytes.len())?.to_be_bytes())?;
        self.input.write_all(bytes)?;
        self.input.flush()?;
        let mut meta = String::new();
        self.output.by_ref().take(512).read_line(&mut meta)?;
        let fields = meta.strip_suffix('\n').ok_or("incomplete decoder reply")?;
        let (length, manifest) = fields.split_once('\t').ok_or("missing manifest")?;
        if length.parse::<u64>()? != expected_inner || manifest.split('\t').count() != 4 {
            return Err("inconsistent CAPEX metadata".into());
        }
        let mut inner = vec![0; usize::try_from(expected_inner)?];
        self.output.read_exact(&mut inner)?;
        Ok((manifest.to_owned(), inner))
    }
}

fn row(path: &str, bytes: &[u8], decoder: Option<&mut Decoder>) -> Result<String> {
    let mut result = format!("{path}\t{}\t{}", bytes.len(), sha256(bytes));
    let mut expected = 0;
    if path.ends_with(".capex") {
        let m = member(bytes, "original_apex")?;
        expected = m.size;
        result.push_str(&format!("\t{}\t{}\t{}", m.method, m.offset, m.compressed));
        if decoder.is_none() {
            return Ok(format!("{result}\t{expected}{}", "\t-".repeat(16)));
        }
    } else {
        result.push_str("\t-\t-\t-");
    }
    let (manifest, inner) = match decoder {
        Some(d) => d.decode(bytes, expected)?,
        None => ("-\t-\t-\t-".to_owned(), Vec::new()),
    };
    let apex = if inner.is_empty() { bytes } else { &inner };
    let m = member(apex, "apex_payload.img")?;
    if m.method != "stored" {
        return Err("compressed payload image".into());
    }
    let payload = &apex[m.offset as usize..(m.offset + m.size) as usize];
    let fs = filesystem(payload)?;
    let summary = if fs == "ext4" {
        ext4_summary(payload)?
    } else {
        "-\t-\t-\t-\t-\t-".to_owned()
    };
    Ok(format!(
        "{result}\t{}\t{}\t{}\t{}\t{}\t{}\t{fs}\t{manifest}\t{summary}",
        apex.len(),
        sha256(apex),
        m.method,
        m.offset,
        m.size,
        sha256(payload)
    ))
}

fn inventory(fs: &Ext4, mut decoder: Option<&mut Decoder>) -> Result<Vec<String>> {
    let mut rows = Vec::new();
    for path in paths(fs)? {
        let file = fs.open(path.as_str())?;
        let size = file.metadata().len();
        if !(1..=MAX_SIZE).contains(&size) {
            return Err(format!("invalid package size: {path}").into());
        }
        let mut data = Vec::with_capacity(size as usize);
        file.take(size).read_to_end(&mut data)?;
        if data.len() as u64 != size {
            return Err(format!("truncated package: {path}").into());
        }
        let record =
            row(&path, &data, decoder.as_deref_mut()).map_err(|e| format!("{path}: {e}"))?;
        rows.push(record);
    }
    Ok(rows)
}

fn main() -> Result<()> {
    let mut args = std::env::args_os().skip(1);
    let image = args
        .next()
        .ok_or("expected system.img [protobuf-java-3.25.5.jar]")?;
    let jar = args.next();
    if args.next().is_some() {
        return Err("unexpected argument".into());
    }
    let fs = Ext4::load(Box::new(checked(Path::new(&image), GSI)?))?;
    let rows = if let Some(jar) = jar {
        checked(Path::new(&jar), PROTOBUF_JAR)?;
        let helper =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("examples/apex_inventory/Decode.java");
        let mut child = Command::new("java")
            .arg("--class-path")
            .arg(jar)
            .arg(helper)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()?;
        let result = {
            let mut decoder = Decoder {
                input: child.stdin.take().ok_or("missing decoder stdin")?,
                output: BufReader::new(child.stdout.take().ok_or("missing decoder stdout")?),
            };
            inventory(&fs, Some(&mut decoder))
        };
        let status = child.wait()?;
        let rows = result?;
        if !status.success() {
            return Err(format!("decoder failed: {status}").into());
        }
        rows
    } else {
        inventory(&fs, None)?
    };
    println!("{HEADER}");
    for row in rows {
        println!("{row}");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use zip::{ZipWriter, write::SimpleFileOptions};

    fn stored(name: &str, bytes: &[u8]) -> Result<Vec<u8>> {
        let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        zip.start_file(name, options)?;
        zip.write_all(bytes)?;
        Ok(zip.finish()?.into_inner())
    }

    #[test]
    fn separates_filesystem_magic_from_validation() -> Result<()> {
        let mut bytes = vec![0; 2048];
        assert!(filesystem(&bytes[..2047]).is_err());
        assert!(filesystem(&bytes).is_err());
        bytes[1080..1082].copy_from_slice(&0xef53u16.to_le_bytes());
        assert_eq!(filesystem(&bytes)?, "ext4");
        assert!(ext4_summary(&bytes).is_err());
        bytes[1024..1028].copy_from_slice(&0xe0f5e1e2u32.to_le_bytes());
        assert!(filesystem(&bytes).is_err());
        bytes[1080..1082].fill(0);
        assert_eq!(filesystem(&bytes)?, "erofs");
        Ok(())
    }

    #[test]
    fn capex_without_decoder_has_no_inner_evidence() -> Result<()> {
        let bytes = stored("original_apex", b"opaque")?;
        let output = row("sample.capex", &bytes, None)?;
        let fields: Vec<_> = output.split('\t').collect();
        assert_eq!(fields.len(), HEADER.split('\t').count());
        assert_eq!(fields[2], sha256(&bytes));
        assert_eq!(fields[3], "stored");
        assert_eq!(&fields[5..7], &["6", "6"]);
        assert!(fields[7..].iter().all(|v| *v == "-"));
        Ok(())
    }

    #[test]
    fn direct_payload_has_independent_offset_and_hash() -> Result<()> {
        let mut payload = vec![0; 2048];
        payload[1024..1028].copy_from_slice(&0xe0f5e1e2u32.to_le_bytes());
        let bytes = stored("apex_payload.img", &payload)?;
        let output = row("sample.apex", &bytes, None)?;
        let fields: Vec<_> = output.split('\t').collect();
        assert_eq!(fields.len(), HEADER.split('\t').count());
        assert_eq!(fields[2], fields[7]);
        let offset: usize = fields[9].parse()?;
        assert_eq!(&bytes[offset..offset + payload.len()], payload);
        assert_eq!(fields[11], sha256(&payload));
        assert_eq!(fields[12], "erofs");
        assert!(fields[13..].iter().all(|v| *v == "-"));
        Ok(())
    }

    #[test]
    fn rejects_misnamed_empty_and_truncated_packages() -> Result<()> {
        let bytes = stored("apex_payload.img", &[0; 2048])?;
        assert!(row("sample.capex", &bytes, None).is_err());
        assert!(member(&bytes[..128], "apex_payload.img").is_err());
        let empty = stored("original_apex", &[])?;
        assert!(row("sample.capex", &empty, None).is_err());
        Ok(())
    }
}
