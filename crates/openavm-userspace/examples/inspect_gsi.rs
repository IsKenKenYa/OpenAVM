//! Read-only inspection. Optional second argument is a new staging directory for the approved fixture.
//! With a staging directory, append --apexd to include the standalone diagnostic inputs.
use std::{fs::File, path::Path};
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut args = std::env::args_os().skip(1);
    let image = args.next().ok_or("expected system.img")?;
    let dir = args.next();
    if dir.as_deref() == Some("--apexd".as_ref()) {
        return Err("expected a new directory before --apexd".into());
    }
    let prepare = match args.next() {
        None => openavm_userspace::prepare,
        Some(flag) if flag == "--apexd" && args.next().is_none() => {
            openavm_userspace::prepare_for_apexd_diagnostics
        }
        _ => return Err("expected system.img [new_directory [--apexd]]".into()),
    };
    println!("{:#?}", openavm_userspace::inspect(File::open(&image)?)?);
    if let Some(dir) = dir {
        println!("{:#?}", prepare(File::open(&image)?, Path::new(&dir))?);
    }
    Ok(())
}
