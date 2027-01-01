// SPDX-License-Identifier: AGPL-3.0-only
//! A Guest directory selects exactly one host-side image, without fallback.
pub const PRIMARY: &str = "no_backup/appos-guest";
pub const OTA: &str = "no_backup/appos-ota";
pub const FRAMEWORK: &str = "no_backup/appos-framework";
const FRAMEWORK_ROWS: [&str; 7] = [
    "de73375aba5882874ace54d1870d1d885221d410e53df14318b042e7df4edb9f",
    "system 977903616 5fb004472674e139e77626ec790697aa273a6dcf82c8328488df32e429860aa5",
    "system_ext 816267264 d8bb9355630f2305ff4242bc9df1babd98c96d2f1053a5092b90277a169ae383",
    "product 5211504640 66a052246effd555f9b48313a2329c052c14872a3f5b942286fddc9bd13221fa",
    "vendor 590016512 5a7277b770617519e5ca4d9f3f4ae655902fb3bee5f1c078fc7b40203c9af2d2",
    "odm 5085470720 01081e5964ce32a2b23363c1ef45801a93a66dcb61cf978c10cb7b0685eea6d5",
    "mi_ext 175931392 15347fd83105c93fab38cec54b7ef3291d758197a3aa6bd41f534c985508bc6d",
];

pub fn image(guest: &str, prepared: Option<&str>) -> Option<&'static str> {
    match (guest, prepared) {
        (PRIMARY, None) => Some("files/images/system-gsi.img"),
        (OTA | FRAMEWORK, Some(id))
            if id.len() == 36
                && id.bytes().enumerate().all(|(i, c)| {
                    if matches!(i, 8 | 13 | 18 | 23) {
                        c == b'-'
                    } else {
                        c.is_ascii_hexdigit()
                    }
                }) =>
        {
            Some(if guest == FRAMEWORK {
                "no_backup/ota-framework/ready/system.img"
            } else {
                "no_backup/ota-images/ready/system.img"
            })
        }
        _ => None,
    }
}

pub fn matches_framework(text: &str, id: &str) -> bool {
    let mut rows = text.lines();
    rows.next() == Some(id) && rows.eq(FRAMEWORK_ROWS)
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn framework_slot_never_accepts_a_partial_or_foreign_receipt() {
        let id = "a7887b2d-f961-43ff-bc92-a44ed6a9c343";
        let receipt = format!("{id}\n{}\n", FRAMEWORK_ROWS.join("\n"));
        assert!(matches_framework(&receipt, id));
        assert_eq!(
            image(FRAMEWORK, Some(id)),
            Some("no_backup/ota-framework/ready/system.img")
        );
        assert_ne!(image(FRAMEWORK, Some(id)), image(OTA, Some(id)));
        assert_eq!(image(FRAMEWORK, None), None);
        assert_eq!(image(PRIMARY, Some(id)), None);
        assert!(!matches_framework(&receipt, "other"));
        assert!(!matches_framework(&(receipt.clone() + "extra\n"), id));
        for line in FRAMEWORK_ROWS {
            assert!(!matches_framework(&receipt.replace(line, ""), id));
        }
    }
}
