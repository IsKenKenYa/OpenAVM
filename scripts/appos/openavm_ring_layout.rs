// SPDX-License-Identifier: AGPL-3.0-only
//! Mapping requests used by the Android 17 Guest's BPF ring reader.

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub(super) enum Region {
    Consumer,
    Producer,
    Records,
}

pub(super) fn network_pin(path: &str, capacity: u32) -> bool {
    matches!(
        (path.rsplit('/').next(), capacity),
        (Some("map_netd_local_net_note_op_ringbuf"), 4096)
            | (Some("map_netd_loopback_access_ringbuf"), 8192)
            | (Some("map_netd_tcp_metrics_ringbuf"), 8192)
    )
}

pub(super) fn region(
    capacity: u32,
    page: u64,
    off: u64,
    len: u64,
    writable: bool,
) -> Option<Region> {
    let size = u64::from(capacity);
    if !matches!(page, 4096 | 16384)
        || !size.is_power_of_two()
        || !(page..=16 << 20).contains(&size)
    {
        return None;
    }
    // The two cursor mappings can arrive with their original u64 length
    // or rounded up to a page. The records occupy a double mapping.
    let cursor = len == 8 || len == page;
    match (off, writable) {
        (0, true) if cursor => Some(Region::Consumer),
        (_, false) if off == page && cursor => Some(Region::Producer),
        (_, false) if off == 2 * page && len == 2 * size => Some(Region::Records),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::{network_pin, region, Region::*};

    #[test]
    fn check_final_pin_after_rename_and_require_exact_capacity() {
        let local = "netd_shared/map_netd_local_net_note_op_ringbuf";
        let loopback = "netd_shared/map_netd_loopback_access_ringbuf";
        assert!(network_pin(local, 4096));
        assert!(network_pin(loopback, 8192));
        assert!(network_pin("netd_shared/map_netd_tcp_metrics_ringbuf", 8192));
        assert!(!network_pin("netd_shared/map_netd_tcp_metrics_ringbuf", 4096));
        assert!(!network_pin(local, 8192));
        assert!(!network_pin(loopback, 4096));
        for invalid in [
            "netd_shared/tmp",
            "map_bpfMemEvents_ams_rb",
            "map_netd_test_ringbuf",
        ] {
            assert!(!network_pin(invalid, 4096));
        }
    }

    #[test]
    fn cursor_lengths_and_rights() {
        for page in [4096, 16384] {
            for len in [8, page] {
                assert_eq!(region(65536, page, 0, len, true), Some(Consumer));
                assert_eq!(region(65536, page, page, len, false), Some(Producer));
                assert_eq!(region(65536, page, 0, len, false), None);
                assert_eq!(region(65536, page, page, len, true), None);
            }
            for len in [0, 7, 9, page - 1, page + 1, u64::MAX] {
                assert_eq!(region(65536, page, 0, len, true), None);
                assert_eq!(region(65536, page, page, len, false), None);
            }
        }
    }

    #[test]
    fn records_require_both_read_only_windows() {
        for page in [4096, 16384] {
            for cap in [page as u32, 65536, 16 << 20] {
                let len = 2 * u64::from(cap);
                assert_eq!(region(cap, page, 2 * page, len, false), Some(Records));
                assert_eq!(region(cap, page, 2 * page, len, true), None);
                for bad in [len / 2, len - 1, len + 1, u64::MAX] {
                    assert_eq!(region(cap, page, 2 * page, bad, false), None);
                }
                for off in [page, 2 * page - 1, 2 * page + 1, 3 * page, u64::MAX] {
                    assert_eq!(region(cap, page, off, len, false), None);
                }
            }
        }
    }

    #[test]
    fn invalid_geometry_is_rejected_before_offset_math() {
        for page in [0, 8, 8192, 65536, u64::MAX] {
            assert_eq!(region(65536, page, 0, 8, true), None);
        }
        for cap in [0, 4096, 8192, 16385, 32 << 20, u32::MAX] {
            assert_eq!(region(cap, 16384, 0, 8, true), None);
        }
    }
}
