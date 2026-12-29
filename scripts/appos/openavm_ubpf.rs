// SPDX-License-Identifier: AGPL-3.0-only
//! Translate only the Guest boot loaders' programs. Keep both images private,
//! non-executable, and owned by the AppOS program. No host kernel BPF objects.
use super::Map;
use std::sync::Arc;
#[path = "legacy_packet.rs"]
mod legacy_packet;

unsafe extern "C" {
    fn openavm_ubpf_translate(
        program: *const u8,
        bytes: u32,
        data: *mut u8,
        size: *mut usize,
    ) -> i32;
}

pub(crate) struct Image {
    pub(crate) translated: Box<[u8]>,
    pub(crate) arm64: Box<[u8]>,
    // Retain actual Guest maps independently of the loader's fd lifetime.
    pub(super) maps: Vec<Arc<Map>>,
}

// Resolve Linux BPF_PSEUDO_MAP_FD into an opaque per-instance handle, never
// a host pointer. Only the first word of a two-word immediate is an opcode.
fn relocate(bytes: &mut [u8], mut map_id: impl FnMut(u32) -> Result<u32, i64>) -> Result<(), i64> {
    if bytes.is_empty() || bytes.len() % 8 != 0 {
        return Err(-i64::from(libc::EINVAL));
    }
    let mut words = bytes.chunks_exact_mut(8);
    while let Some(w) = words.next() {
        // Only the adapter may use its private packet import.
        if w[0] == 0x85 && w[1] == 0 && w[4..] == 4096i32.to_le_bytes() {
            return Err(-i64::from(libc::EINVAL));
        }
        if w[0] != 0x18 {
            continue;
        }
        let upper = words.next().ok_or(-i64::from(libc::EINVAL))?;
        if upper[..4] != [0; 4] {
            return Err(-i64::from(libc::EINVAL));
        }
        match w[1] >> 4 {
            0 => continue,
            1 if upper[4..] == [0; 4] => {
                let fd = u32::from_le_bytes([w[4], w[5], w[6], w[7]]);
                let id = map_id(fd)?;
                w[1] &= 0x0f;
                w[4..].copy_from_slice(&id.to_le_bytes());
            }
            // libbpf's BPF_PSEUDO_FUNC in DP11 dscpPolicy@funcs.o. Its
            // relative target is resolved alongside local calls in lower().
            4 if w[2..4] == [0; 2] && upper[4..] == [0; 4] => continue,
            _ => return Err(-i64::from(libc::EOPNOTSUPP)),
        }
    }
    Ok(())
}

pub(crate) fn compile(
    insns: &[u8],
    mut resolve: impl FnMut(u32) -> Result<Arc<Map>, i64>,
) -> Result<Image, i64> {
    if insns.len() > 16384 * 8 {
        return Err(-i64::from(libc::E2BIG));
    }
    let mut translated = insns.to_vec();
    let mut maps = Vec::new();
    relocate(&mut translated, |fd| {
        let map = resolve(fd)?;
        let id = map.id;
        maps.push(map);
        Ok(id)
    })?;
    let translated = legacy_packet::lower(translated)?;
    let mut arm64 = vec![0u8; 16384 + 16 * translated.len()];
    let mut len = arm64.len();
    // SAFETY: the input is bounded and live for the call. The pinned backend
    // receives an exclusive output buffer and its capacity. No code is run.
    let status = unsafe {
        openavm_ubpf_translate(
            translated.as_ptr(),
            translated.len() as u32,
            arm64.as_mut_ptr(),
            &mut len,
        )
    };
    if status != 0 {
        return Err(-i64::from(status));
    }
    if len == 0 || len > arm64.len() || len % 4 != 0 {
        return Err(-i64::from(libc::EIO));
    }
    arm64.truncate(len);
    eprintln!(
        "appos-kernel: ubpf: translated={} arm64={} map_refs={}",
        translated.len(),
        len,
        maps.len()
    );
    Ok(Image {
        translated: translated.into_boxed_slice(),
        arm64: arm64.into_boxed_slice(),
        maps,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn map_relocation_preserves_destination_and_leaves_literal_alone() -> Result<(), i64> {
        let mut code = [
            0x18, 0x13, 0, 0, 7, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x18, 4, 0, 0, 8, 0, 0, 0, 0, 0,
            0, 0, 7, 0, 0, 0,
        ];
        let before = code;
        relocate(&mut code, |fd| {
            assert_eq!(fd, 7);
            Ok(0x102)
        })?;
        assert_eq!(code[..8], [0x18, 3, 0, 0, 2, 1, 0, 0]);
        assert_eq!(code[8..], before[8..]);
        Ok(())
    }

    #[test]
    fn map_relocation_rejects_missing_fd_and_malformed_immediates() {
        let mut code = [0x18, 0x11, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        for n in 0..16 {
            assert!(relocate(&mut code[..n], |_| Ok(1)).is_err());
        }
        assert_eq!(relocate(&mut code, |_| Err(-9)), Err(-9));
        code[8] = 0x95;
        assert!(relocate(&mut code, |_| Ok(1)).is_err());
        code[8] = 0;
        code[1] = 0x21;
        assert!(relocate(&mut code, |_| Ok(1)).is_err());
        code[1] = 0x42;
        code[12] = 1;
        assert!(relocate(&mut code, |_| Ok(1)).is_err());
        code[12] = 0;
        code[2] = 1;
        assert!(relocate(&mut code, |_| Ok(1)).is_err());
    }
}
