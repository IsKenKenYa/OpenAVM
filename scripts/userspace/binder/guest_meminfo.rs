// SPDX-License-Identifier: AGPL-3.0-only
//! One boot snapshot for the original framework's MemInfoReader. Never
//! forward a proc fd, the host text, or a path selected by the Guest.
use openavm_core::MemInfoSnapshot;
use std::io::Read;

// Match the Debug image's 2 GiB phone profile in openavm-userspace/stage.rs.
const BUDGET_KIB: u64 = 2 * 1024 * 1024;
const MAX_SOURCE: usize = 16 * 1024;

fn project(source: impl Read, out: &mut [u8]) -> std::io::Result<usize> {
    use std::io::ErrorKind::InvalidData;
    let mut input = String::new();
    source
        .take(MAX_SOURCE as u64 + 1)
        .read_to_string(&mut input)?;
    if input.len() > MAX_SOURCE {
        return Err(InvalidData.into());
    }
    let sample = MemInfoSnapshot::parse_proc_meminfo(&input, 0).map_err(|_| InvalidData)?;
    if sample.mem_total_kib == 0 || sample.mem_available_kib > sample.mem_total_kib {
        return Err(InvalidData.into());
    }
    let guest = sample
        .format_scaled_for_guest(BUDGET_KIB)
        .map_err(|_| InvalidData)?;
    out.get_mut(..guest.len())
        .ok_or(InvalidData)?
        .copy_from_slice(guest.as_bytes());
    Ok(guest.len())
}

/// # Safety
/// The runner supplies its own exclusive, writable buffer of `cap` bytes
/// before running the first Guest instruction in the newly forked child.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_server_memory_sample(out: *mut u8, cap: usize) -> i32 {
    if out.is_null() || cap == 0 || cap > 4095 {
        return -22;
    }
    // SAFETY: the C launcher owns this static buffer, never a Guest pointer.
    let out = unsafe { std::slice::from_raw_parts_mut(out, cap) };
    match std::fs::File::open("/proc/meminfo").and_then(|file| project(file, out)) {
        Ok(n) => n as i32,
        Err(_) => -5,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn framework_sees_bounded_aggregate_only() -> std::io::Result<()> {
        let src = b"MemTotal: 8388608 kB\nMemAvailable: 2097152 kB\nPrivate: 777 kB\n";
        let mut buf = [0; 512];
        let n = project(&src[..], &mut buf)?;
        let txt = std::str::from_utf8(&buf[..n]).map_err(std::io::Error::other)?;
        let guest = MemInfoSnapshot::parse_proc_meminfo(txt, 0).map_err(std::io::Error::other)?;
        assert_eq!(guest.mem_total_kib, BUDGET_KIB);
        assert_eq!(guest.mem_available_kib, BUDGET_KIB / 4);
        assert_eq!(txt.lines().count(), 7);
        assert!(!txt.contains("Private") && !txt.contains("8388608"));
        Ok(())
    }

    #[test]
    fn bad_snapshot_never_leaves_partial_results() {
        let mut buf = [1; 512];
        let valid = "MemTotal: 100 kB\nMemAvailable: 75 kB\n";
        for bad in [
            "",
            "MemTotal: 42\n",
            "MemTotal: 0\nMemAvailable: 0\n",
            "MemTotal: 1\nMemAvailable: 2\n",
            "MemTotal: bad\nMemAvailable: 1\n",
        ] {
            assert!(project(bad.as_bytes(), &mut buf).is_err());
        }
        assert!(project(valid.repeat(600).as_bytes(), &mut buf).is_err());
        assert!(project(valid.as_bytes(), &mut buf[..1]).is_err());
        assert_eq!(buf, [1; 512]);
    }
}
