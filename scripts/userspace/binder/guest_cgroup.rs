// SPDX-License-Identifier: AGPL-3.0-only
//! Process-local v2 membership for one verified Zygote child. The C adapter
//! authorizes the child and its directory operations. No host cgroup I/O.
use appos_loop::cgtree::{CgId, Cgroups, Procs, ROOT};
use std::sync::{Mutex, OnceLock};

const EPERM: i32 = 1;
const ENOENT: i32 = 2;
const EIO: i32 = 5;
const EFAULT: i32 = 14;
const EBUSY: i32 = 16;
const EINVAL: i32 = 22;
const ENOSPC: i32 = 28;

const UID_DIR: i32 = 1;
const PID_DIR: i32 = 2;
const PROCS: i32 = 1;
const SUBTREE: i32 = 2;
const SELF_CGROUP: i32 = 3;

// A static is born in the child and dies with it. A fork inheriting the
// memory cannot use its parent's tree, even if it passes the old PID.
static SERVER: OnceLock<Server> = OnceLock::new();
struct Server {
    owner: Owner,
    tree: Mutex<Tree>,
}

struct Owner(u32);

impl Procs for Owner {
    fn caller(&self) -> (u32, u32) {
        (self.0, self.0)
    }
    fn tgid(&self, tid: u32) -> Option<u32> {
        (tid == self.0).then_some(self.0)
    }
    fn threads(&self, tgid: u32) -> Vec<u32> {
        self.tgid(tgid).into_iter().collect()
    }
    fn processes(&self) -> Vec<u32> {
        vec![self.0]
    }
    fn token(&self, tgid: u32) -> Option<u64> {
        // This table never outlives its sole process or admits a second owner.
        self.tgid(tgid).map(u64::from)
    }
    fn parent(&self, _: u32) -> Option<u32> {
        None
    }
    fn may_move(&self, tgid: u32, v2: bool) -> Result<(), i32> {
        if v2 && tgid == self.0 {
            Ok(())
        } else {
            Err(EPERM)
        }
    }
    fn kill(&self, _: u32) {
        unreachable!("cgroup.kill is not an exposed control")
    }
}

struct Tree {
    groups: Cgroups,
    index: usize,
    system: CgId,
    uid: Option<CgId>,
    pid: Option<CgId>,
}

impl Tree {
    fn new() -> Result<Self, i32> {
        // CPU topology is unused by the unified hierarchy. mount() only
        // registers a hierarchy in the AppOS data model.
        let mut groups = Cgroups::new("");
        let index = groups.mount("cgroup2", Some("memory_recursiveprot"))?;
        let system = groups.get_mut(index).mkdir(ROOT, "system")?;
        Ok(Self {
            groups,
            index,
            system,
            uid: None,
            pid: None,
        })
    }

    fn mkdir(&mut self, owner: &Owner, level: i32) -> Result<i32, i32> {
        let v2 = self.groups.get_mut(self.index);
        match level {
            UID_DIR => self.uid = Some(v2.mkdir(self.system, "uid_1000")?),
            PID_DIR => {
                let uid = self.uid.ok_or(ENOENT)?;
                self.pid = Some(v2.mkdir(uid, &format!("pid_{}", owner.0))?);
            }
            _ => return Err(EINVAL),
        }
        Ok(0)
    }

    fn directory(&self, level: i32) -> Result<CgId, i32> {
        match level {
            UID_DIR => self.uid.ok_or(ENOENT),
            PID_DIR => self.pid.ok_or(ENOENT),
            _ => Err(EINVAL),
        }
    }

    fn write(&mut self, owner: &Owner, level: i32, kind: i32, data: &[u8]) -> Result<i32, i32> {
        let dir = self.directory(level)?;
        let file = match kind {
            // Restrict AppOS's wider parser (zero, task ids, whitespace)
            // to the decimal PID written by this GSI's createProcessGroup.
            PROCS if level == PID_DIR && data == owner.0.to_string().as_bytes() => "cgroup.procs",
            PROCS => return Err(EPERM),
            // Preserve the model's real error for the optional controller.
            SUBTREE if data == b"+memory" => "cgroup.subtree_control",
            _ => return Err(EINVAL),
        };
        self.groups
            .get_mut(self.index)
            .write(dir, file, data, owner)?;
        Ok(data.len() as i32)
    }

    fn read(&self, owner: &Owner, level: i32, kind: i32) -> Result<String, i32> {
        let file = match kind {
            PROCS => "cgroup.procs",
            SUBTREE => "cgroup.subtree_control",
            SELF_CGROUP if matches!(level, 0 | UID_DIR | PID_DIR) => {
                return Ok(self.groups.proc_text(owner.0, owner.0, owner));
            }
            _ => return Err(EINVAL),
        };
        self.groups
            .get(self.index)
            .read(self.directory(level)?, file, owner)
    }
}

fn checked_pid(pid: i32) -> Result<u32, i32> {
    if pid > 0 && pid as u32 == std::process::id() {
        Ok(pid as u32)
    } else {
        Err(EPERM)
    }
}

fn dispatch(
    pid: i32,
    op: impl FnOnce(&mut Tree, &Owner) -> Result<i32, i32> + std::panic::UnwindSafe,
) -> i32 {
    let result = std::panic::catch_unwind(|| {
        let current = checked_pid(pid)?;
        let server = SERVER.get().ok_or(ENOENT)?;
        if server.owner.0 != current {
            return Err(EPERM);
        }
        let mut tree = server.tree.lock().map_err(|_| EIO)?;
        op(&mut tree, &server.owner)
    });
    result.unwrap_or(Err(EIO)).unwrap_or_else(|errno| -errno)
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_cg_start(pid: i32) -> i32 {
    let result = std::panic::catch_unwind(|| {
        let owner = Owner(checked_pid(pid)?);
        let tree = Mutex::new(Tree::new()?);
        SERVER.set(Server { owner, tree }).map_err(|_| EBUSY)?;
        Ok(0)
    });
    result.unwrap_or(Err(EIO)).unwrap_or_else(|errno| -errno)
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_cg_mkdir(pid: i32, level: i32) -> i32 {
    dispatch(pid, |tree, owner| tree.mkdir(owner, level))
}

/// # Safety
/// The C adapter must pass a local copy of at least len readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_cg_write(
    pid: i32,
    level: i32,
    kind: i32,
    bytes: *const u8,
    len: usize,
) -> i32 {
    dispatch(pid, |tree, owner| {
        // Positive signed PID text has at most 10 bytes. "+memory" has 7.
        if !(1..=10).contains(&len) {
            return Err(EINVAL);
        }
        if bytes.is_null() {
            return Err(EFAULT);
        }
        // SAFETY: local C copy held through this call, bounded above.
        let data = unsafe { std::slice::from_raw_parts(bytes, len) };
        tree.write(owner, level, kind, data)
    })
}

/// # Safety
/// The C adapter must own cap writable local bytes until return.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_cg_read(
    pid: i32,
    level: i32,
    kind: i32,
    out: *mut u8,
    cap: usize,
) -> i32 {
    dispatch(pid, |tree, owner| {
        if out.is_null() {
            return Err(EFAULT);
        }
        let text = tree.read(owner, level, kind)?;
        if text.len() > cap {
            return Err(ENOSPC);
        }
        // SAFETY: local C buffer is exclusive and the full read fits.
        unsafe { std::ptr::copy_nonoverlapping(text.as_ptr(), out, text.len()) };
        Ok(text.len() as i32)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const EEXIST: i32 = 17;

    #[test]
    fn v2_membership_and_proc_share_one_model() -> Result<(), i32> {
        let owner = Owner(4200);
        let mut tree = Tree::new()?;
        assert_eq!(tree.mkdir(&owner, PID_DIR), Err(ENOENT));
        assert_eq!(tree.mkdir(&owner, 0), Err(EINVAL));
        assert_eq!(tree.read(&owner, UID_DIR, PROCS), Err(ENOENT));
        assert_eq!(tree.read(&owner, 0, SELF_CGROUP)?, "0::/\n");
        tree.mkdir(&owner, UID_DIR)?;
        assert_eq!(tree.mkdir(&owner, UID_DIR), Err(EEXIST));
        assert_eq!(
            tree.write(&owner, UID_DIR, SUBTREE, b"+memory"),
            Err(EINVAL)
        );
        assert_eq!(tree.read(&owner, UID_DIR, SUBTREE)?, "\n");
        tree.mkdir(&owner, PID_DIR)?;
        assert_eq!(tree.read(&owner, PID_DIR, PROCS)?, "");
        assert_eq!(tree.write(&owner, PID_DIR, PROCS, b"4200")?, 4);
        assert_eq!(tree.read(&owner, PID_DIR, PROCS)?, "4200\n");
        assert_eq!(tree.read(&owner, UID_DIR, PROCS)?, "");
        assert_eq!(
            tree.read(&owner, 0, SELF_CGROUP)?,
            "0::/system/uid_1000/pid_4200\n"
        );
        assert_eq!(tree.mkdir(&owner, PID_DIR), Err(EEXIST));
        assert_eq!(tree.read(&owner, PID_DIR, PROCS)?, "4200\n");
        Ok(())
    }

    #[test]
    fn only_the_owner_can_join_its_leaf() -> Result<(), i32> {
        let owner = Owner(4200);
        let mut tree = Tree::new()?;
        tree.mkdir(&owner, UID_DIR)?;
        tree.mkdir(&owner, PID_DIR)?;
        for bytes in [
            b"0".as_slice(),
            b"4201",
            b"04200",
            b"4200\n",
            b"4200\0",
            b"-1",
        ] {
            assert_eq!(tree.write(&owner, PID_DIR, PROCS, bytes), Err(EPERM));
        }
        assert_eq!(tree.write(&owner, UID_DIR, PROCS, b"4200"), Err(EPERM));
        assert_eq!(
            tree.write(&owner, PID_DIR, SELF_CGROUP, b"4200"),
            Err(EINVAL)
        );
        assert_eq!(tree.write(&owner, PID_DIR, SUBTREE, b""), Err(EINVAL));
        assert_eq!(tree.read(&owner, -1, SELF_CGROUP), Err(EINVAL));
        assert_eq!(tree.read(&owner, PID_DIR, 4), Err(EINVAL));
        assert_eq!(tree.read(&owner, PID_DIR, PROCS)?, "");
        assert_eq!(owner.may_move(4201, true), Err(EPERM));
        assert_eq!(owner.may_move(4200, false), Err(EPERM));
        Ok(())
    }

    #[test]
    fn ffi_owns_one_tree_and_rejects_invalid_buffers() {
        let pid = std::process::id() as i32;
        let other = if pid == 1 { 2 } else { 1 };
        let text = pid.to_string();
        let mut out = [0x7f; 64];
        assert_eq!(avm_cg_start(other), -EPERM);
        assert_eq!(avm_cg_start(-1), -EPERM);
        assert_eq!(avm_cg_mkdir(pid, UID_DIR), -ENOENT);
        assert_eq!(avm_cg_start(pid), 0);
        assert_eq!(avm_cg_mkdir(other, UID_DIR), -EPERM);
        assert_eq!(avm_cg_mkdir(pid, UID_DIR), 0);
        assert_eq!(avm_cg_mkdir(pid, PID_DIR), 0);
        // SAFETY: all buffers are valid local slices or explicit null probes.
        unsafe {
            assert_eq!(avm_cg_write(other, 2, 1, text.as_ptr(), text.len()), -EPERM);
            assert_eq!(avm_cg_write(pid, 2, 1, std::ptr::null(), 1), -EFAULT);
            assert_eq!(avm_cg_write(pid, 2, 1, std::ptr::null(), 11), -EINVAL);
            assert_eq!(
                avm_cg_write(pid, 2, 1, text.as_ptr(), text.len()),
                text.len() as i32
            );
            assert_eq!(avm_cg_start(pid), -EBUSY);
            assert_eq!(avm_cg_read(pid, 2, 1, std::ptr::null_mut(), 1), -EFAULT);
            assert_eq!(
                avm_cg_read(other, 2, 1, out.as_mut_ptr(), out.len()),
                -EPERM
            );
            assert_eq!(
                avm_cg_read(pid, 2, 1, out.as_mut_ptr(), text.len()),
                -ENOSPC
            );
            assert_eq!(out, [0x7f; 64]);
            let n = avm_cg_read(pid, 2, 1, out.as_mut_ptr(), out.len());
            assert_eq!(n as usize, text.len() + 1);
            assert_eq!(&out[..n as usize], format!("{pid}\n").as_bytes());
            assert_eq!(out[n as usize], 0x7f);
            let n = avm_cg_read(pid, 0, 3, out.as_mut_ptr(), out.len());
            assert_eq!(
                &out[..n as usize],
                format!("0::/system/uid_1000/pid_{pid}\n").as_bytes()
            );
        }
    }
}
