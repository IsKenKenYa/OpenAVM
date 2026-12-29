// SPDX-License-Identifier: AGPL-3.0-only
//! The AppOS extractor and the active loop must agree on the payload type.
//! Both ext4 and EROFS superblocks begin 1024 bytes into a filesystem.
pub(super) fn matches(page: &[u8], requested: &str) -> bool {
    let Some(sb) = page.get(1024..) else {
        return false;
    };
    let erofs = sb.starts_with(&0xe0f5_e1e2u32.to_le_bytes());
    match requested {
        "erofs" => erofs,
        "ext4" => !erofs && sb.get(56..58) == Some(0xef53u16.to_le_bytes().as_slice()),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn requires_real_superblock_at_payload_offset() {
        let mut page = [0; 4096];
        assert!(!matches(&page, "erofs"));
        assert!(!matches(&page, "ext4"));
        page[1080..1082].copy_from_slice(&0xef53u16.to_le_bytes());
        assert!(matches(&page, "ext4"));
        assert!(!matches(&page, "erofs"));
        page[1024..1028].copy_from_slice(&0xe0f5_e1e2u32.to_le_bytes());
        assert!(!matches(&page, "ext4"));
        assert!(matches(&page, "erofs"));
        assert!(!matches(&page[1..], "erofs"));
        assert!(!matches(&page[..1027], "erofs"));
        assert!(!matches(&page, "unknown"));
    }
}
