// SPDX-License-Identifier: AGPL-3.0-only
#[path = "../../../scripts/appos/openavm_source.rs"]
mod source;

use source::{image, matches_receipt, OTA, PRIMARY};

const ID: &str = "12345678-90ab-4def-8012-3456789abcde";

#[test]
fn guest_selects_one_fixed_source_without_fallback() {
    assert_eq!(image(PRIMARY, None), Some("files/images/system-gsi.img"));
    assert_eq!(
        image(OTA, Some(ID)),
        Some("no_backup/ota-images/ready/system.img")
    );
    assert!(image(OTA, None).is_none());
    assert!(image(PRIMARY, Some(ID)).is_none());
    assert!(image(OTA, Some("")).is_none());
    assert!(image("no_backup/../no_backup/appos-ota", Some(ID)).is_none());
}

#[test]
fn receipt_binds_a_single_pinned_partition_to_the_selected_extraction() {
    let hash = "a".repeat(64);
    let rows = format!("{ID}\n{hash}\nsystem 123 {hash}\n");
    assert!(matches_receipt(&rows, ID, 123, &hash));
    assert!(!matches_receipt(&rows, "other", 123, &hash));
    assert!(!matches_receipt(&rows, ID, 321, &hash));
    assert!(!matches_receipt(&rows, ID, 123, &"b".repeat(64)));
    assert!(!matches_receipt(
        &format!("{rows}product 42 {hash}\n"),
        ID,
        123,
        &hash
    ));
}
