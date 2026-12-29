// SPDX-License-Identifier: AGPL-3.0-only
//! DP11.261030.003 libgui. All names and arguments come from the same
//! immutable parcel snapshot that AppOS will deliver to the remote peer.
use super::{
    BINDER_TYPE_BINDER, BINDER_TYPE_HANDLE, NodeKind, SIZE_FLAT, string16, u32_at, u64_at,
};

// getPhysicalDisplayIds returns EX_NONE, a vector length and int64 elements.
// Only a single physical ID confers access. Port zero can be a real ID.
// Neither an empty list nor a list of several displays selects a default.
pub(super) fn single_physical_id(reply: &[u8]) -> Option<u64> {
    if reply.len() != 16 || u32_at(reply, 0) != 0 || u32_at(reply, 4) != 1 {
        return None;
    }
    let id = u64_at(reply, 8);
    (id <= i64::MAX as u64).then_some(id)
}

fn composer_args(data: &[u8]) -> Option<&[u8]> {
    // Require the two String16 alignment bytes to be zero as well.
    if data.get(74..76) != Some(&[0, 0][..]) {
        return None;
    }
    string16(&data[12..], b"android.gui.ISurfaceComposer")
}

// getDesiredDisplayModeSpecs and getDisplayBrightnessSupport each
// take exactly one system-stable BpBinder and no trailing arguments.
// AppOS has already resolved this strong handle back to the issuer and
// matched the single grant for the current enumeration under its lock.
pub(super) fn token_request(data: &[u8]) -> bool {
    if data.get(8..12) != Some(&0x5359_5354u32.to_le_bytes()[..]) {
        return false;
    }
    let Some(args) = composer_args(data) else {
        return false;
    };
    args.len() == SIZE_FLAT + 4
        && u32_at(args, 0) == BINDER_TYPE_HANDLE
        && matches!(u32_at(args, 4), 0 | 0x13)
        && u32_at(args, 8) != 0
        && u32_at(args, 12) == 0
        && u64_at(args, 16) == 0
        && u32_at(args, SIZE_FLAT) == 0x0c
}

// AIDL writes bool as a single int32. For a native Binder exception the
// message is a String16 followed by an empty remote stack trace header.
// Do not mistake transport statuses or reply headers for exceptions.
pub(super) fn brightness_reply(data: &[u8]) -> bool {
    if data.len() < 8 || !data.len().is_multiple_of(4) {
        return false;
    }
    let status = u32_at(data, 0) as i32;
    if status == 0 {
        return data.len() == 8 && u32_at(data, 4) <= 1;
    }
    let units = u32_at(data, 4) as usize;
    if !(-9..=-1).contains(&status) || units > (data.len() - 8) / 2 {
        return false;
    }
    let end = 8 + 2 * units;
    let stack = (end + 2).next_multiple_of(4);
    let extra = if matches!(status, -8 | -9) { 4 } else { 0 };
    data.len() == stack + 4 + extra
        && data[end..stack + 4].iter().all(|b| *b == 0)
        && (status != -9 || u32_at(data, stack + 4) == 0)
}

// A successful DisplayModeSpecs contains the very same local display
// token, not a newly issued reference. The driver checks the sole object
// offset (12), node identity, flags, pointer and cookie against the call.
// Sizes include each AIDL size word but exclude the presence marker.
pub(super) fn mode_reply(data: &[u8]) -> bool {
    if !matches!(data.len(), 136 | 144 | 164 | 172)
        || u32_at(data, 0) != 0
        || u32_at(data, 4) != 1
        || u32_at(data, 8) as usize != data.len() - 8
        || u32_at(data, 12) != BINDER_TYPE_BINDER
        || u32_at(data, 36) != 0x0c
        || u32_at(data, 44) > 1
    {
        return false;
    }
    // Primary and app-request ranges, each containing physical and
    // render ranges. Preserve the Guest's min/max float values verbatim.
    for group in [48, 88] {
        if u32_at(data, group) != 1 || u32_at(data, group + 4) != 36 {
            return false;
        }
        for range in [group + 8, group + 24] {
            if u32_at(data, range) != 1 || u32_at(data, range + 4) != 12 {
                return false;
            }
        }
    }
    // Optional IdleScreenRefreshRateConfig (one int32), then optional
    // WorkDuration (three int64s). Neither can introduce further objects.
    let work = match u32_at(data, 128) {
        0 => 132,
        1 if data.len() >= 144 && u32_at(data, 132) == 8 => 140,
        _ => return false,
    };
    match u32_at(data, work) {
        0 => data.len() == work + 4,
        1 => data.len() == work + 32 && u32_at(data, work + 4) == 28,
        _ => false,
    }
}

// Pass exceptions and absent results to the original client unchanged.
// DisplayModeSpecs::readFromParcel calls readStrongBinder, so a present
// parcelable with an inline null token is not a valid object-free result.
pub(super) fn mode_empty_or_error(data: &[u8]) -> bool {
    data == [0; 8]
        || (data.len() >= 4 && data.len().is_multiple_of(4) && (u32_at(data, 0) as i32) < 0)
}

#[cfg(test)]
pub(super) fn mode_fixture(ptr: u64, cookie: u64) -> Vec<u8> {
    let mut data = vec![0u8; 136];
    data[4] = 1;
    data[8] = 128;
    data[12..16].copy_from_slice(&BINDER_TYPE_BINDER.to_le_bytes());
    data[20..28].copy_from_slice(&ptr.to_le_bytes());
    data[28..36].copy_from_slice(&cookie.to_le_bytes());
    data[36] = 12;
    for group in [48, 88] {
        data[group] = 1;
        data[group + 4] = 36;
        for range in [group + 8, group + 24] {
            data[range] = 1;
            data[range + 4] = 12;
            data[range + 8..range + 12].copy_from_slice(&30.0f32.to_le_bytes());
            data[range + 12..range + 16].copy_from_slice(&60.0f32.to_le_bytes());
        }
    }
    data
}

pub(super) fn request(kind: NodeKind, code: u32, data: &[u8], physical_id: Option<u64>) -> bool {
    if data.get(8..12) != Some(&0x5359_5354u32.to_le_bytes()[..]) {
        return false;
    }
    if kind == NodeKind::DisplayEventConnection {
        return code == 1
            && string16(&data[12..], b"android.gui.IDisplayEventConnection")
                .is_some_and(<[u8]>::is_empty);
    }
    if kind != NodeKind::FlingerAidl {
        return false;
    }
    let Some(args) = composer_args(data) else {
        return false;
    };
    match code {
        // LocalDisplayAdapter requests event mask 7 for a null layer. The
        // null strong binder is inline and has no entry in the offsets table.
        2 => {
            args.len() == 4 + SIZE_FLAT + 4
                && u32_at(args, 0) == 7
                && u32_at(args, 4) == BINDER_TYPE_BINDER
                && matches!(u32_at(args, 8), 0 | 0x13)
                && args[12..].iter().all(|&b| b == 0)
        }
        // Physical display IDs, boot mode support, composition and overlays.
        6 | 19 | 34 | 78 => args.is_empty(),
        // getPhysicalDisplayToken, getStaticDisplayInfo and
        // getDynamicDisplayInfoFromId take exactly one long, never a handle.
        7 | 12 | 13 => args.len() == 8 && physical_id == Some(u64_at(args, 0)),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mode_specs_validate_nested_sizes_and_optional_tail_exactly() {
        for idle in [false, true] {
            for duration in [false, true] {
                let mut body = mode_fixture(0x5100, 0x5200);
                body[44] = 1;
                let mut headers = vec![
                    0, 4, 8, 12, 36, 44, 48, 52, 56, 60, 72, 76, 88, 92, 96, 100, 112, 116, 128,
                ];
                body.truncate(128);
                body.extend_from_slice(&u32::from(idle).to_le_bytes());
                if idle {
                    headers.push(body.len());
                    body.extend_from_slice(&8u32.to_le_bytes());
                    body.extend_from_slice(&1000u32.to_le_bytes());
                }
                headers.push(body.len());
                body.extend_from_slice(&u32::from(duration).to_le_bytes());
                if duration {
                    headers.push(body.len());
                    body.extend_from_slice(&28u32.to_le_bytes());
                    body.extend_from_slice(&[0x12; 24]);
                }
                let size = body.len() as u32 - 8;
                body[8..12].copy_from_slice(&size.to_le_bytes());
                assert!(mode_reply(&body));
                assert!(!mode_empty_or_error(&body));
                for at in headers {
                    body[at] ^= 2;
                    assert!(!mode_reply(&body), "malformed header at {at}");
                    body[at] ^= 2;
                }
                for len in 0..body.len() {
                    assert!(!mode_reply(&body[..len]));
                }
                body.extend_from_slice(&[0; 8]);
                body[8] += 8;
                assert!(!mode_reply(&body));
            }
        }
    }

    #[test]
    fn mode_without_object_requires_absence_or_exception() {
        let mut body = mode_fixture(0, 0);
        body[36] = 0;
        assert!(!mode_empty_or_error(&body));
        assert!(!mode_reply(&body));
        for len in 0..=12 {
            assert_eq!(mode_empty_or_error(&[0; 12][..len]), len == 8);
        }
        assert!(!mode_empty_or_error(&1i32.to_le_bytes()));
        assert!(mode_empty_or_error(&(-1i32).to_le_bytes()));
        assert!(mode_empty_or_error(&[255; 16]));
        assert!(!mode_empty_or_error(&[255; 7]));
    }

    #[test]
    fn brightness_reply_requires_a_canonical_bool_or_native_status() {
        let mut buf = [0u8; 20];
        for n in 0..=buf.len() {
            assert_eq!(brightness_reply(&buf[..n]), n == 8);
        }
        buf[4] = 1;
        assert!(brightness_reply(&buf[..8]));
        buf[4] = 2;
        assert!(!brightness_reply(&buf[..8]));
        buf[..4].copy_from_slice(&(-1i32).to_le_bytes());
        buf[8..10].copy_from_slice(b"x\0");
        assert!(!brightness_reply(&buf[..4]));
        assert!(brightness_reply(&buf));
        buf[8 + 4] = 1;
        assert!(!brightness_reply(&buf));
        buf[4..16].fill(0);
        buf[..4].copy_from_slice(&(-8i32).to_le_bytes());
        buf[16] = 7;
        assert!(brightness_reply(&buf));
        assert!(!brightness_reply(&buf[..16]));
        buf[..4].copy_from_slice(&(-128i32).to_le_bytes());
        assert!(!brightness_reply(&buf[..16]));
    }

    #[test]
    fn only_one_physical_display_in_a_complete_success_reply_can_be_selected() {
        let mut reply = [0u8; 24];
        for id in [0, 0x401c_1234_5678_90ab, i64::MAX as u64] {
            reply[4..8].copy_from_slice(&1u32.to_le_bytes());
            reply[8..16].copy_from_slice(&id.to_le_bytes());
            for n in 0..=reply.len() {
                assert_eq!(single_physical_id(&reply[..n]), (n == 16).then_some(id));
            }
        }
        for n in 0..8 {
            reply[n] ^= 1;
            assert_eq!(single_physical_id(&reply[..16]), None);
            reply[n] ^= 1;
        }
        reply[15] |= 0x80;
        assert_eq!(single_physical_id(&reply[..16]), None);
        reply[15] &= 0x7f;
        reply[4] = 2;
        assert_eq!(single_physical_id(&reply), None);
        reply[4] = 0;
        assert_eq!(single_physical_id(&reply[..8]), None);
    }

    #[test]
    fn query_uses_the_entire_id_and_cannot_address_an_unrelated_node() {
        let mut data = [0u8; 88];
        data[8..12].copy_from_slice(&0x5359_5354u32.to_le_bytes());
        let name = b"android.gui.ISurfaceComposer";
        data[12] = name.len() as u8;
        for (index, byte) in name.iter().enumerate() {
            data[16 + 2 * index] = *byte;
        }
        let node = NodeKind::FlingerAidl;
        for id in [0u64, 0x401c_1234_5678_90ab] {
            data[76..84].copy_from_slice(&id.to_le_bytes());
            for code in [7, 12, 13] {
                assert!(request(node, code, &data[..84], Some(id)));
                assert!(!request(node, code, &data[..84], None));
                assert!(!request(node, code, &data[..84], Some(id ^ (1 << 48))));
                assert!(!request(NodeKind::Flinger, code, &data[..84], Some(id)));
                assert!(!request(node, code, &data[..80], Some(id)));
                assert!(!request(node, code, &data, Some(id)));
            }
            for code in [6, 8, 9, 10, 11, 14, 50, 54] {
                assert!(!request(node, code, &data[..84], Some(id)));
            }
        }
    }
}
