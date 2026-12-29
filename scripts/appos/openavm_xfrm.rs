// SPDX-License-Identifier: AGPL-3.0-only
//! AppOS namespaces cannot install IPsec transformations or policies. Both
//! databases are empty by construction. No host NETLINK_XFRM or key access.
use super::{Reply, Request, Sender, ACK, DUMP, REQUEST};

const GET_SA: u16 = 18;
const GET_POLICY: u16 = 21;
const FLUSH_SA: u16 = 28;
const FLUSH_POLICY: u16 = 29;

pub(super) fn input(req: &Request<'_>, from: &Sender) -> Result<Reply, i32> {
    if !from.net_admin {
        return Err(libc::EPERM);
    }
    // Linux xfrm_flush_sa and xfrm_flush_policy treat empty tables as success.
    // Keep AppOS handling of ACK, sequence numbers, multipart and port IDs.
    let result = match (req.kind, req.flags & !(REQUEST | ACK), req.payload()) {
        // xfrm_usersa_flush is a protocol byte with optional NLMSG_ALIGN padding.
        (FLUSH_SA, 0, [proto, padding @ ..])
            if padding.len() <= 3 && padding.iter().all(|x| *x == 0) =>
        {
            match *proto {
                50 | 51 | 108 | 255 => Ok(Reply::Complete(None)),
                _ => Err(libc::EOPNOTSUPP),
            }
        }
        (FLUSH_POLICY, 0, []) => Ok(Reply::Complete(None)),
        (GET_SA | GET_POLICY, DUMP, []) => Ok(Reply::Dump(Vec::new())),
        (FLUSH_SA | FLUSH_POLICY, _, _) => Err(libc::EINVAL),
        _ => Err(libc::EOPNOTSUPP),
    };
    eprintln!(
        "appos-kernel: Guest XFRM kind={} flags={} bytes={} errno={}",
        req.kind,
        req.flags,
        req.payload().len(),
        result.as_ref().err().copied().unwrap_or_default()
    );
    result
}

#[cfg(test)]
mod tests {
    use super::super::{message, u16_at, u32_at, Net, CAPPED, MULTI, NETLINK_XFRM};
    use super::*;

    fn sender() -> Sender {
        Sender {
            portid: 7350,
            net_admin: true,
            cap_ack: false,
            uid: 0,
        }
    }

    #[test]
    fn empty_table_flush_preserves_sequence_and_port() {
        let mut net = Net::new();
        let mut requests = message(FLUSH_SA, REQUEST | ACK, 4, 0, &[255, 0, 0, 0]);
        requests.extend(message(FLUSH_POLICY, REQUEST | ACK, 5, 0, &[]));
        let replies = net.input(NETLINK_XFRM, &sender(), &requests);
        assert_eq!(replies.len(), 2);
        for (i, reply) in replies.iter().enumerate() {
            assert_eq!(reply.len(), 36);
            assert_eq!(u16_at(reply, 4), 2);
            assert_eq!(u16_at(reply, 6), CAPPED);
            assert_eq!(u32_at(reply, 8), 4 + i as u32);
            assert_eq!(u32_at(reply, 12), 7350);
            assert_eq!(u32_at(reply, 16), 0);
            assert_eq!(&reply[20..], &requests[20 * i..20 * i + 16]);
        }
        let silent = message(FLUSH_SA, REQUEST, 6, 0, &[50]);
        assert!(net.input(NETLINK_XFRM, &sender(), &silent).is_empty());
    }

    #[test]
    fn unprivileged_malformed_and_unsupported_mutations_fail() {
        let mut net = Net::new();
        for (kind, payload, admin, err) in [
            (FLUSH_SA, &[255][..], false, libc::EPERM),
            (FLUSH_POLICY, &[], false, libc::EPERM),
            (FLUSH_SA, &[], true, libc::EINVAL),
            (FLUSH_POLICY, &[0; 4], true, libc::EINVAL),
            (FLUSH_SA, &[255, 1], true, libc::EINVAL),
            (16, &[], true, libc::EOPNOTSUPP),
            (19, &[], true, libc::EOPNOTSUPP),
        ] {
            let msg = message(kind, REQUEST, 7, 0, payload);
            let from = Sender {
                net_admin: admin,
                ..sender()
            };
            let replies = net.input(NETLINK_XFRM, &from, &msg);
            assert_eq!(replies.len(), 1);
            assert_eq!(u32_at(&replies[0], 16) as i32, -err);
        }
        for kind in [GET_SA, GET_POLICY] {
            let request = message(kind, REQUEST | DUMP, 8, 0, &[]);
            let replies = net.input(NETLINK_XFRM, &sender(), &request);
            assert_eq!(replies, vec![message(3, MULTI, 8, 7350, &[0; 4])]);
        }
    }
}
