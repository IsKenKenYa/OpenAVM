// SPDX-License-Identifier: AGPL-3.0-only
//! Register /sys/class/net in AppOS's owned sysfs tree. The pinned backend
//! has fixed link names and indices. Mutable values are fetched on every read.
use super::NetNs;
use crate::battery::Dir;
use crate::bootconfig::copy_text;
use crate::channel::Call;
use crate::netlink::link_attrs::NAMES;
use crate::shm::NodeAttrs;
use crate::storage::DirEnt;
use crate::vfs::{File, OpenFile, Vfs};
use appos_proto::NODE_F_SYNC;
use std::{io, sync::Arc};

pub(crate) const CLASS: &str = "/sys/class/net";
const BASE: u64 = 0x3c000;

struct Attribute(i32, &'static str);
impl File for Attribute {
    fn read(&self, _of: &OpenFile, call: &Call, pos: u64, out: &mut [u8]) -> Result<usize, i64> {
        let net = call
            .inst()
            .netns
            .net
            .lock()
            .map_err(|_| -i64::from(libc::EIO))?;
        let text = net
            .link_attr(self.0, self.1)
            .ok_or(-i64::from(libc::ENODEV))?;
        Ok(copy_text(text.as_bytes(), pos, out))
    }
    fn write(&self, _: &OpenFile, _: &Call, _: u64, _: &[u8]) -> Result<usize, i64> {
        Err(-i64::from(libc::EACCES))
    }
    fn size(&self) -> u64 {
        4096
    }
}

fn register(vfs: &Vfs, path: String, ino: u64, file: Arc<dyn File>, dir: bool) -> io::Result<()> {
    let attrs = NodeAttrs {
        path,
        link: None,
        rdev: 0,
        uid: 0,
        gid: 0,
        flags: NODE_F_SYNC,
        dev: 20,
        ino,
        size: if dir { 0 } else { 4096 },
        mode: if dir {
            libc::S_IFDIR | 0o555
        } else {
            libc::S_IFREG | 0o444
        },
    };
    let open = move |_: u32| -> Result<Arc<dyn File>, i64> { Ok(file.clone()) };
    vfs.register(&attrs, Arc::new(open))
        .map_err(|e| io::Error::other(format!("{}: {e:?}", attrs.path)))?;
    Ok(())
}

fn dots(ino: u64) -> Vec<DirEnt> {
    vec![
        DirEnt::new(".", ino, libc::DT_DIR),
        DirEnt::new("..", BASE, libc::DT_DIR),
    ]
}

impl NetNs {
    pub(crate) fn register_class(&self, vfs: &Vfs) -> io::Result<()> {
        let links = self
            .net
            .lock()
            .map_err(|_| io::Error::other("AppOS links unavailable"))?
            .link_names();
        let mut root = dots(BASE);
        for (index, name) in links {
            let dir = BASE + (index as u64) * 16;
            let path = format!("{CLASS}/{name}");
            root.push(DirEnt::new(&name, dir, libc::DT_DIR));
            let mut files = dots(dir);
            for (offset, &field) in NAMES.iter().enumerate() {
                let ino = dir + offset as u64 + 1;
                files.push(DirEnt::new(field, ino, libc::DT_REG));
                register(
                    vfs,
                    format!("{path}/{field}"),
                    ino,
                    Arc::new(Attribute(index, field)),
                    false,
                )?;
            }
            register(vfs, path, dir, Arc::new(Dir(files.into())), true)?;
        }
        register(vfs, CLASS.into(), BASE, Arc::new(Dir(root.into())), true)
    }
}
