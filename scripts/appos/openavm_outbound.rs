// SPDX-License-Identifier: AGPL-3.0-only
//! Additional restrictions for AppOS's opt-in virtual network.
//! Offline check: rustc --edition=2021 --test scripts/appos/openavm_outbound.rs

use std::net::SocketAddrV4;
use std::sync::atomic::{AtomicU16, Ordering};

/// Only fixed, process-wide receipts. Never format a peer, caller or error.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Failure {
    NonPublicIpv4,
    NonWebTcp,
    NonDnsUdp,
    NativeIpv6,
    Permission,
    DialRefused,
    DialTimeout,
    DialUnreachable,
    DialOther,
}

impl Failure {
    /// Called only for external TCP/UDP destinations already rejected by the
    /// open relay's policy. IPv4-mapped peers have already been normalized.
    pub(crate) fn rejected(v4: Option<SocketAddrV4>, udp: bool) -> Self {
        match v4 {
            None => Self::NativeIpv6,
            Some(_) if udp => Self::NonDnsUdp,
            Some(dest) if !public(dest) => Self::NonPublicIpv4,
            Some(_) => Self::NonWebTcp,
        }
    }

    pub(crate) fn report(self) {
        static SEEN: AtomicU16 = AtomicU16::new(0);
        if let Some(label) = self.first(&SEEN) {
            eprintln!("appos-kernel: openavm-outbound: {label}");
        }
    }

    fn first(self, seen: &AtomicU16) -> Option<&'static str> {
        let bit = 1u16 << (self as u8);
        if seen.fetch_or(bit, Ordering::Relaxed) & bit != 0 {
            return None;
        }
        Some(match self {
            Self::NonPublicIpv4 => "ipv4-nonpublic",
            Self::NonWebTcp => "tcp-nonweb",
            Self::NonDnsUdp => "udp-nondns",
            Self::NativeIpv6 => "ipv6-native",
            Self::Permission => "permission",
            Self::DialRefused => "dial-refused",
            Self::DialTimeout => "dial-timeout",
            Self::DialUnreachable => "dial-unreachable",
            Self::DialOther => "dial-other",
        })
    }
}

/// Android 17 GSI platform.xml grants the supplementary group inet for INTERNET.
/// Use the guest thread's credentials, never the host app's Linux UID or groups.
/// Keep the primary system services (including netd) on AppOS's normal path.
pub(crate) fn internet(euid: u32, groups: &[u32]) -> bool {
    const AID_APP_START: u32 = 10_000;
    const AID_INET: u32 = 3003;
    euid < AID_APP_START || groups.contains(&AID_INET)
}

/// Only the final numeric IPv4 destination is authoritative, even after DNS
/// or IPv4-mapped IPv6 normalization. This filters ports, not application data.
pub(crate) fn web(dest: SocketAddrV4) -> bool {
    matches!(dest.port(), 80 | 443) && public(dest)
}

/// DnsResolver (including application-side DnsUtils) checks the source
/// before resolving. Authorize as for DNS, without a relay or packet.
pub(crate) fn source_lookup(dest: SocketAddrV4, euid: u32, groups: &[u32]) -> bool {
    dest.port() == 0 && public(dest) && internet(euid, groups)
}

fn public(dest: SocketAddrV4) -> bool {
    let ip = dest.ip();
    // Exclude the entire IANA IPv4 special-purpose registry, including
    // globally reachable anycast services, plus multicast and class E.
    // https://www.iana.org/assignments/iana-ipv4-special-registry/
    !ip.is_private()
        && !ip.is_loopback()
        && !ip.is_link_local()
        && !ip.is_documentation()
        && !matches!(
            ip.octets(),
            [0 | 224..=255, ..]
                | [100, 64..=127, ..]
                | [192, 0, 0, _]
                | [192, 31, 196, _]
                | [192, 52, 193, _]
                | [192, 88, 99, _]
                | [192, 175, 48, _]
                | [198, 18..=19, ..]
        )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn addr(ip: [u8; 4], port: u16) -> SocketAddrV4 {
        SocketAddrV4::new(ip.into(), port)
    }

    #[test]
    fn rejected_peers_use_fixed_once_only_receipts() {
        let seen = AtomicU16::new(0);
        for (reason, label) in [
            (
                Failure::rejected(Some(addr([198, 18, 0, 1], 443)), false),
                "ipv4-nonpublic",
            ),
            (
                Failure::rejected(Some(addr([1, 1, 1, 1], 8443)), false),
                "tcp-nonweb",
            ),
            (
                Failure::rejected(Some(addr([1, 1, 1, 1], 443)), true),
                "udp-nondns",
            ),
            (Failure::rejected(None, false), "ipv6-native"),
            (Failure::Permission, "permission"),
            (Failure::DialRefused, "dial-refused"),
            (Failure::DialTimeout, "dial-timeout"),
            (Failure::DialUnreachable, "dial-unreachable"),
            (Failure::DialOther, "dial-other"),
        ] {
            assert_eq!(reason.first(&seen), Some(label));
            assert_eq!(reason.first(&seen), None);
            reason.report();
        }
        assert_eq!(Failure::rejected(None, true), Failure::NativeIpv6);
    }

    #[test]
    fn internet_uses_guest_supplementary_groups_across_users() {
        for uid in [10_000, 10_123, 19_999, 99_000, 110_123] {
            assert!(!internet(uid, &[]));
            assert!(!internet(uid, &[3002, 3004, 9997, 103_003]));
            assert!(internet(uid, &[9997, 3003, 3002]));
        }
        assert!(internet(0, &[]));
        assert!(internet(1000, &[]));
    }

    #[test]
    fn web_ports_only_even_for_public_resolvers() {
        for port in 0..=u16::MAX {
            assert_eq!(web(addr([1, 1, 1, 1], port)), matches!(port, 80 | 443));
            assert_eq!(source_lookup(addr([8, 8, 8, 8], port), 0, &[]), port == 0);
        }
        assert!(!web(addr([8, 8, 8, 8], 0)));
    }

    #[test]
    fn resolver_probe_allows_network_stack_and_internet_apps_only() {
        let lookup = addr([8, 8, 8, 8], 0);
        assert!(source_lookup(lookup, 1073, &[]));
        assert!(source_lookup(lookup, 10_123, &[3003]));
        assert!(!source_lookup(lookup, 10_123, &[3002]));
        assert!(!source_lookup(addr([192, 168, 0, 1], 0), 0, &[]));
        assert!(!source_lookup(addr([10, 0, 2, 3], 0), 10_123, &[3003]));
        assert!(!source_lookup(addr([8, 8, 8, 8], 53), 10_123, &[3003]));
    }

    #[test]
    fn special_destinations_never_reach_the_host_dialer() {
        for ip in [
            [0, 0, 0, 0],
            [0, 1, 2, 3],
            [10, 0, 2, 3],
            [10, 255, 255, 255],
            [100, 64, 0, 0],
            [100, 127, 255, 255],
            [127, 0, 0, 1],
            [127, 3, 2, 1],
            [169, 254, 169, 254],
            [172, 16, 0, 0],
            [172, 31, 255, 255],
            [192, 0, 0, 9],
            [192, 0, 2, 1],
            [192, 31, 196, 1],
            [192, 52, 193, 1],
            [192, 88, 99, 2],
            [192, 168, 1, 1],
            [192, 175, 48, 1],
            [198, 18, 0, 0],
            [198, 19, 255, 255],
            [198, 51, 100, 1],
            [203, 0, 113, 1],
            [224, 0, 0, 0],
            [239, 255, 255, 255],
            [240, 0, 0, 1],
            [255, 255, 255, 255],
        ] {
            for port in [80, 443] {
                assert!(!web(addr(ip, port)), "{ip:?}:{port}");
            }
        }
    }

    #[test]
    fn adjacent_public_ranges_stay_reachable() {
        for ip in [
            [100, 63, 255, 254],
            [100, 128, 0, 1],
            [172, 15, 255, 254],
            [172, 32, 0, 1],
            [192, 0, 1, 1],
            [198, 17, 255, 254],
            [198, 20, 0, 1],
            [223, 255, 255, 254],
        ] {
            assert!(web(addr(ip, 443)), "{ip:?}");
        }
    }
}
