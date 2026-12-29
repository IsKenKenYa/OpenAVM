// SPDX-License-Identifier: AGPL-3.0-only
//! A Guest directory selects exactly one host-side image, without fallback.
pub const PRIMARY: &str = "no_backup/appos-guest";
pub const OTA: &str = "no_backup/appos-ota";

pub fn image(guest: &str, prepared: Option<&str>) -> Option<&'static str> {
    match (guest, prepared) {
        (PRIMARY, None) => Some("files/images/system-gsi.img"),
        (OTA, Some(id))
            if id.len() == 36
                && id.bytes().enumerate().all(|(i, c)| {
                    if matches!(i, 8 | 13 | 18 | 23) {
                        c == b'-'
                    } else {
                        c.is_ascii_hexdigit()
                    }
                }) =>
        {
            Some("no_backup/ota-images/ready/system.img")
        }
        _ => None,
    }
}

pub fn matches_receipt(text: &str, id: &str, bytes: u64, digest: &str) -> bool {
    let mut rows = text.lines();
    rows.next() == Some(id)
        && rows
            .next()
            .is_some_and(|s| s.len() == 64 && s.bytes().all(|c| c.is_ascii_hexdigit()))
        && rows.next() == Some(format!("system {bytes} {digest}").as_str())
        && rows.next().is_none()
}
