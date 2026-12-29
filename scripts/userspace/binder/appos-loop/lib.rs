// SPDX-License-Identifier: AGPL-3.0-only
//! Unmodified loop and cgroup models from the verified AppOS archive.
//! Both use libc only for Linux errno values, even in Windows host tests.
extern crate self as libc;

#[cfg(test)]
const EPERM: i32 = 1;
const ENOENT: i32 = 2;
const ESRCH: i32 = 3;
const ENXIO: i32 = 6;
const EAGAIN: i32 = 11;
const EACCES: i32 = 13;
const EBUSY: i32 = 16;
const EEXIST: i32 = 17;
const ENODEV: i32 = 19;
const EINVAL: i32 = 22;
const ENOSPC: i32 = 28;
const ERANGE: i32 = 34;
const ENAMETOOLONG: i32 = 36;
const EOVERFLOW: i32 = 75;
const EOPNOTSUPP: i32 = 95;

#[path = "../upstream/ukernel/service/src/blockabi.rs"]
pub mod blockabi;
#[expect(
    clippy::len_without_is_empty,
    reason = "the pinned AppOS Cgroups API exposes only the hierarchy count"
)]
#[path = "../upstream/ukernel/service/src/cgtree.rs"]
pub mod cgtree;
#[path = "../upstream/ukernel/service/src/looptable.rs"]
pub mod looptable;
