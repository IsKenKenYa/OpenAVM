// SPDX-License-Identifier: AGPL-3.0-only
//! Guest-only Generic Netlink controller for Android 17 NetworkStack.
//! No host socket, hardware filter or offload driver is available here.
use super::{Reply, Request, Sender, a32, attr, attr_string, message, min_len, u16_at};

const CTRL: u16 = 16;
const GET_FAMILY: u8 = 3;
const NEW_FAMILY: u8 = 1;
const FAMILY_ID: u16 = 1;
const FAMILY_NAME: u16 = 2;

pub(super) fn input(req: &Request<'_>, from: &Sender) -> Result<Reply, i32> {
    if req.kind != CTRL {
        return Err(libc::ENOENT);
    }
    let attrs = req.attrs(4)?;
    if req.payload()[0] != GET_FAMILY || req.dump() {
        return Err(libc::EOPNOTSUPP);
    }
    min_len(&attrs, FAMILY_ID, 2)?;
    let name = attr_string(&attrs, FAMILY_NAME, 15)?;
    let id = attrs.get(&FAMILY_ID).map(|v| u16_at(v, 0));
    if name.is_none() && id.is_none() {
        return Err(libc::EINVAL);
    }
    if name.is_some_and(|s| s != "nlctrl") || id.is_some_and(|n| n != CTRL) {
        return Err(libc::ENOENT);
    }
    let mut data = vec![NEW_FAMILY, 2, 0, 0];
    attr(&mut data, FAMILY_ID, &CTRL.to_le_bytes());
    attr(&mut data, FAMILY_NAME, b"nlctrl\0");
    a32(&mut data, 3, 2); // CTRL_ATTR_VERSION
    a32(&mut data, 4, 0); // CTRL_ATTR_HDRSIZE
    a32(&mut data, 5, 0); // CTRL_ATTR_MAXATTR
    Ok(Reply::Complete(Some(message(
        CTRL,
        0,
        req.seq,
        from.portid,
        &data,
    ))))
}

#[cfg(test)]
mod tests {
    use super::super::{NETLINK_GENERIC, Net, REQUEST, u32_at};
    use super::*;

    #[test]
    fn discovery_has_only_the_instance_controller() {
        let from = Sender {
            portid: 7,
            net_admin: false,
            cap_ack: false,
            uid: 1073,
        };
        let mut net = Net::new();
        let mut lookup =
            |p: &[u8]| net.input(NETLINK_GENERIC, &from, &message(CTRL, REQUEST, 99, 0, p));
        for (name, result) in [("net-apf", libc::ENOENT), ("nlctrl", 0)] {
            let mut payload = vec![GET_FAMILY, 1, 0, 0];
            attr(&mut payload, FAMILY_NAME, format!("{name}\0").as_bytes());
            let reply = lookup(&payload);
            assert_eq!(reply.len(), 1);
            assert_eq!(u32_at(&reply[0], 8), 99);
            assert_eq!(u32_at(&reply[0], 12), 7);
            if result == 0 {
                assert_eq!(u16_at(&reply[0], 4), CTRL);
                assert_eq!(reply[0][16], NEW_FAMILY);
            } else {
                assert_eq!(u16_at(&reply[0], 4), 2);
                assert_eq!(u32_at(&reply[0], 16) as i32, -result);
            }
        }
        for bad in [&[GET_FAMILY][..], &[GET_FAMILY, 1, 0, 0]] {
            assert_eq!(u32_at(&lookup(bad)[0], 16) as i32, -libc::EINVAL);
        }
    }
}
