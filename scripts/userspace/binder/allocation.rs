// SPDX-License-Identifier: AGPL-3.0-only
//! AIDL allocate2 and IDisplayEventConnection.stealReceiveChannel.
//! The driver binds these values to the original synchronous call. Never
//! reread a guest address here, even when validating the FD offset table.
use super::{Role, allocator_request};
use appos_binder::uapi::{BINDER_TYPE_FD, u32_at, u64_at};
use appos_binder::{ALLOCATION_METADATA_SIZE, Allocation};

const REPLY_SIZE: usize = 236;
const MAGIC: u32 = 0xabcd_dcba;
const PAGE: u64 = 16384;

pub(super) fn request(data: &[u8]) -> Option<Allocation> {
    if !allocator_request(Role::SurfaceFlinger, 2, data) {
        return None;
    }
    let args = data.get(112..)?;
    (args.len() == 180).then(|| Allocation {
        width: u32_at(args, 140),
        height: u32_at(args, 144),
        format: u32_at(args, 152),
        usage: u64_at(args, 156),
    })
}

// AParcel_writeParcelFileDescriptor writes the presence marker and a
// zero communication-channel flag, then a 24-byte owned binder_fd_object.
fn descriptor(data: &[u8], at: usize) -> Option<u32> {
    if u32_at(data, at - 8) != 1 || u32_at(data, at - 4) != 0 {
        return None;
    }
    owned_fd(data, at)
}

fn owned_fd(data: &[u8], at: usize) -> Option<u32> {
    let fd = u32_at(data, at + 8);
    (u32_at(data, at) == BINDER_TYPE_FD
        && u32_at(data, at + 4) == 0
        && (3..=i32::MAX as u32).contains(&fd)
        && u32_at(data, at + 12) == 0
        && u64_at(data, at + 16) == 1)
        .then_some(fd)
}

// DP11.261030.003 libgui: successful Status, Parcelable present, then
// BitTube::writeToParcel uses writeDupFileDescriptor twice without the
// ParcelFileDescriptor marker words. The peer validates socket provenance.
pub(super) fn display_reply(data: &[u8], offsets: &[u8]) -> bool {
    data.len() == 56
        && offsets.len() == 16
        && u64_at(offsets, 0) == 8
        && u64_at(offsets, 8) == 32
        && u32_at(data, 0) == 0
        && u32_at(data, 4) == 1
        && matches!((owned_fd(data, 8), owned_fd(data, 32)), (Some(a), Some(b)) if a != b)
}

pub(super) fn reply(data: &[u8], offsets: &[u8]) -> Option<(Allocation, u64)> {
    // EX_NONE, AllocationResult, exactly one present NativeHandle, then
    // two ParcelFileDescriptors and 34 ints. Check every nested byte size.
    if data.len() != REPLY_SIZE
        || offsets.len() != 16
        || u64_at(offsets, 0) != 40
        || u64_at(offsets, 8) != 72
        || u32_at(data, 0) != 0
        || u32_at(data, 4) != 1
        || u32_at(data, 8) != 228
        || u32_at(data, 16) != 1
        || u32_at(data, 20) != 1
        || u32_at(data, 24) != 212
        || u32_at(data, 28) != 2
        || descriptor(data, 40)? == descriptor(data, 72)?
        || u32_at(data, 96) != 34
    {
        return None;
    }

    // cros_gralloc_handle starts with native_handle_t and five FD slots.
    // Only the three unused slots are part of the serialized int array.
    let ints = &data[100..];
    let word = |i: usize| u32_at(ints, i * 4);
    let width = word(16);
    let height = word(17);
    let format = word(26);
    let usage = u64_at(ints, 27 * 4);
    let (fourcc, bytes) = match format {
        1 => (*b"AB24", 4), // RGBA_8888
        2 => (*b"XB24", 4), // RGBX_8888
        4 => (*b"RG16", 2), // RGB_565
        5 => (*b"AR24", 4), // BGRA_8888
        _ => return None,
    };
    let pitch = word(3);
    let stride = word(25);
    if !(1..=1024).contains(&width)
        || !(1..=1024).contains(&height)
        || !(width..=1024).contains(&stride)
        || stride != u32_at(data, 12)
        || pitch != stride * bytes
        || ints[..12] != [0xff; 12]
        || word(7) != 0 // byte offset of the only plane
        || word(15) == 0 // minigbm assigns ids starting at one
        || word(18) != u32::from_le_bytes(fourcc)
        || word(19) != 0 // no tiling
        || u64_at(ints, 20 * 4) != 0 // DRM_FORMAT_MOD_LINEAR
        || word(24) != MAGIC
        || word(29) != 1 // one plane, plus the distinct metadata FD
        || u64_at(ints, 30 * 4) != ALLOCATION_METADATA_SIZE
    {
        return None;
    }
    let span = u64::from(pitch) * u64::from(height);
    let size = span.next_multiple_of(PAGE);
    let plane = u64::from(word(11));
    if (plane != span && plane != size) || u64_at(ints, 32 * 4) != size + ALLOCATION_METADATA_SIZE {
        return None;
    }
    Some((
        Allocation {
            width,
            height,
            format,
            usage,
        },
        size,
    ))
}

#[cfg(test)]
pub(super) fn fixture() -> ([u8; REPLY_SIZE], [u8; 16]) {
    let mut data = [0; REPLY_SIZE];
    for (off, val) in [
        (4, 1u32),
        (8, 228),
        (12, 64),
        (16, 1),
        (20, 1),
        (24, 212),
        (28, 2),
        (32, 1),
        (40, BINDER_TYPE_FD),
        (48, 17),
        (56, 1),
        (64, 1),
        (72, BINDER_TYPE_FD),
        (80, 18),
        (88, 1),
        (96, 34),
        (112, 256),
        (144, 16384),
        (160, 1),
        (164, 64),
        (168, 64),
        (172, u32::from_le_bytes(*b"AB24")),
        (196, MAGIC),
        (200, 64),
        (204, 1),
        (208, 0x300),
        (216, 1),
        (220, 11372),
        (228, 16384 + 11372),
    ] {
        data[off..off + 4].copy_from_slice(&val.to_le_bytes());
    }
    data[100..112].fill(0xff);
    let mut offsets = [0; 16];
    offsets[..8].copy_from_slice(&40u64.to_le_bytes());
    offsets[8..].copy_from_slice(&72u64.to_le_bytes());
    (data, offsets)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn allocation_result_matches_both_surfaceflinger_buffer_sizes() {
        for (width, height, usage) in [(1024u32, 768u32, 0x1a00u32), (384, 384, 0x300)] {
            let (mut data, offsets) = fixture();
            let size = width * height * 4;
            for (at, val) in [
                (12, width),
                (112, width * 4),
                (144, size),
                (164, width),
                (168, height),
                (200, width),
                (208, usage),
                (228, size + 11372),
            ] {
                data[at..at + 4].copy_from_slice(&val.to_le_bytes());
            }
            assert!(reply(&data, &offsets).is_some_and(|(a, bytes)| (
                a.width, a.height, a.format, a.usage, bytes
            ) == (
                width,
                height,
                1,
                u64::from(usage),
                u64::from(size)
            )));
        }
    }

    #[test]
    fn allocation_result_rejects_truncation_and_unrelated_fds() {
        let (data, offsets) = fixture();
        assert!(matches!(
            reply(&data, &offsets),
            Some((
                Allocation {
                    width: 64,
                    height: 64,
                    format: 1,
                    usage: 0x300,
                },
                16384
            ))
        ));
        for len in 0..data.len() {
            assert!(reply(&data[..len], &offsets).is_none());
        }
        for len in 0..offsets.len() {
            assert!(reply(&data, &offsets[..len]).is_none());
        }
        for i in 0..16 {
            let mut wrong = offsets;
            wrong[i] ^= 1;
            assert!(reply(&data, &wrong).is_none());
        }
        for at in [
            0, 4, 8, 12, 16, 20, 24, 28, 32, 36, 40, 44, 52, 56, 60, 64, 68, 72, 76, 84, 88, 92,
            96, 100, 104, 108, 112, 128, 144, 160, 164, 168, 172, 176, 180, 184, 196, 200, 204,
            216, 220, 224, 228, 232,
        ] {
            let mut bad = data;
            bad[at] ^= 1;
            assert!(reply(&bad, &offsets).is_none(), "mutated byte {at}");
        }
        for fd in [0u32, 1, 2, 17, u32::MAX] {
            let mut bad = data;
            bad[80..84].copy_from_slice(&fd.to_le_bytes());
            assert!(reply(&bad, &offsets).is_none());
        }
    }
}
