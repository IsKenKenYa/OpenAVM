// SPDX-License-Identifier: AGPL-3.0-only
//! One read-only query per process against trusted, locally compiled Guest policy.
use openavm_policy::Database;
use std::fs::File;
use std::io::Read;
use std::process::ExitCode;

const MAX_BYTES: u64 = 32 * 1024 * 1024;

fn query() -> Result<Option<bool>, Box<dyn std::error::Error>> {
    let mut args = std::env::args_os().skip(1);
    let path = args.next().ok_or("expected policy path")?;
    let fields = args
        .map(|s| s.into_string().map_err(|_| "invalid UTF-8 argument"))
        .collect::<Result<Vec<_>, _>>()?;
    if !matches!(fields.len(), 0 | 4) {
        return Err("expected POLICY [SOURCE TARGET CLASS PERMISSION]".into());
    }
    let meta = std::fs::symlink_metadata(&path)?;
    if !meta.is_file() || !(20..=MAX_BYTES).contains(&meta.len()) {
        return Err("expected a regular policydb file up to 32 MiB".into());
    }
    let mut bytes = Vec::new();
    File::open(&path)?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 != meta.len() {
        return Err("policy length changed".into());
    }
    let db = Database::parse(&bytes)?;
    match fields.as_slice() {
        [] => Ok(None),
        [s, t, c, p] => Ok(Some(db.permits(s, t, c, p)?)),
        _ => Err("incomplete query".into()),
    }
}

fn main() -> ExitCode {
    match query() {
        Ok(Some(true)) => {
            println!("ALLOW");
            ExitCode::SUCCESS
        }
        Ok(Some(false)) => {
            println!("DENY");
            ExitCode::from(1)
        }
        Ok(None) => {
            println!("VALID");
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("Guest policy query: {e}");
            println!("INVALID");
            ExitCode::from(2)
        }
    }
}
