// SPDX-License-Identifier: AGPL-3.0-only
//! Offline, host-only entry point. Takes raw images, never runs guest code.
#[path = "partitions/openavm_partitions.rs"]
mod partitions;

use appos_unpack::{bad, Result};
use std::{
    env,
    fs::{self, File},
    path::PathBuf,
};

fn main() -> Result<()> {
    let args: Vec<_> = env::args_os().skip(1).map(PathBuf::from).collect();
    use partitions::Mode;
    let (images, output, mode) = match args.as_slice() {
        [images, output] => (images, output, Mode::Inventory),
        [images, output, mode] if mode.as_os_str() == "--audit" => (images, output, Mode::Audit),
        [images, output, mode] if mode.as_os_str() == "--framework" => {
            (images, output, Mode::Framework)
        }
        _ => {
            return Err(bad(
                "usage: partition_probe <images> <new output directory> [--audit|--framework]",
            ))
        }
    };
    let mut inputs = Vec::new();
    for ent in fs::read_dir(images)? {
        let ent = ent?;
        let name = ent
            .file_name()
            .into_string()
            .map_err(|_| bad("file name"))?;
        let Some(base) = name.strip_suffix(".img") else {
            continue;
        };
        let part = partitions::NAMES
            .iter()
            .copied()
            .find(|n| *n == base)
            .ok_or_else(|| bad(format!("unexpected image: {name}")))?;
        if !ent.file_type()?.is_file() {
            return Err(bad("expected regular image"));
        }
        inputs.push((part, File::open(ent.path())?));
    }
    // Never overwrite a previous result. Keep partial files out of output.
    if output.try_exists()? {
        return Err(bad("output already exists"));
    }
    let staging = output.with_file_name(format!(".openavm-partitions-{}", std::process::id()));
    fs::create_dir(&staging)?;
    let result =
        partitions::assemble(inputs, &staging, partitions::MAX_OUTPUT, mode).and_then(|summary| {
            fs::rename(&staging, output)?;
            Ok(summary)
        });
    if result.is_err() {
        fs::remove_dir_all(&staging)?;
    }
    println!("{}", result?.report());
    Ok(())
}
