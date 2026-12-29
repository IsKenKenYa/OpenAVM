// SPDX-License-Identifier: AGPL-3.0-only
//! Read-only sysfs projection of the instance's existing AppOS links.
use super::Net;

pub(crate) const NAMES: &[&str] = &["ifindex", "mtu", "type", "address", "operstate"];

impl Net {
    pub(crate) fn link_attr(&self, index: i32, name: &str) -> Option<String> {
        let link = self.links.iter().find(|l| l.index == index)?;
        match name {
            "ifindex" => Some(format!("{}\n", link.index)),
            "mtu" => Some(format!("{}\n", link.mtu)),
            "type" => Some(format!("{}\n", link.kind)),
            "address" => {
                let [a, b, c, d, e, f] = link.address;
                Some(format!("{a:02x}:{b:02x}:{c:02x}:{d:02x}:{e:02x}:{f:02x}\n"))
            }
            "operstate" => {
                let states = [
                    "unknown",
                    "notpresent",
                    "down",
                    "lowerlayerdown",
                    "testing",
                    "dormant",
                    "up",
                ];
                Some(format!("{}\n", states.get(link.operstate as usize)?))
            }
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sysfs_matches_netlink_and_follows_one_instances_changes() {
        let mut net = Net::new();
        let other = Net::new();
        let names = net.link_names();
        assert_eq!(names, [(1, "lo".into()), (2, "eth0".into())]);
        for (index, _) in names {
            for field in NAMES {
                assert!(net
                    .link_attr(index, field)
                    .is_some_and(|s| s.ends_with('\n')));
            }
        }
        let before = net.link_attr(2, "mtu");
        net.links[1].mtu = 1328;
        assert_eq!(net.link_attr(2, "mtu").as_deref(), Some("1328\n"));
        assert_eq!(other.link_attr(2, "mtu"), before);
        assert_eq!(net.link_attr(3, "address"), None);
        assert_eq!(net.link_attr(2, "../mtu"), None);
    }
}
