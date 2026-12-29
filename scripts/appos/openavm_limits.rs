// SPDX-License-Identifier: AGPL-3.0-only
//! Per-process Guest limits. Copy on fork, preserve across exec.
//! Host memory locking and host hard limits are never raised here.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Limits {
    pub(crate) nofile: [u64; 2],
    memlock: [u64; 2],
}

pub(crate) enum LimitError {
    Invalid,
    Denied,
}

impl Limits {
    pub(crate) fn new(nofile: [u64; 2]) -> Self {
        Self {
            nofile,
            memlock: [65536; 2],
        }
    }

    // The caller holds the process limit lock throughout this operation.
    pub(crate) fn swap(
        &mut self,
        resource: i64,
        value: Option<[u64; 2]>,
        can_raise: bool,
    ) -> Result<[u64; 2], LimitError> {
        let pair = match resource {
            0 => &mut self.nofile, // original AppOS ID_NOFILE request
            8 => &mut self.memlock,
            _ => return Err(LimitError::Invalid),
        };
        let old = *pair;
        if let Some([soft, hard]) = value {
            if soft > hard {
                return Err(LimitError::Invalid);
            }
            if hard > old[1] && !can_raise {
                return Err(LimitError::Denied);
            }
            *pair = [soft, hard];
        }
        Ok(old)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn netd_inherits_init_limits_without_raising_the_parent_or_nofile() {
        let mut parent = Limits::new([32768, 524288]);
        let mut child = parent;
        let gib = [1 << 30; 2];
        assert_eq!(child.swap(8, Some(gib), true).ok(), Some([65536; 2]));
        let mut exec = child;
        assert_eq!(exec.swap(8, Some(gib), false).ok(), Some(gib));
        assert_eq!(exec.swap(8, None, false).ok(), Some(gib));
        assert_eq!(exec.nofile, [32768, 524288]);
        assert_eq!(parent.swap(8, None, false).ok(), Some([65536; 2]));
    }
    #[test]
    fn rejects_invalid_limits_and_unprivileged_hard_limit_increases() {
        let mut limits = Limits::new([10, 100]);
        for (id, original) in [(0, [10, 100]), (8, [65536; 2])] {
            assert!(matches!(
                limits.swap(id, Some([3, 2]), true),
                Err(LimitError::Invalid)
            ));
            assert!(matches!(
                limits.swap(id, Some([0, u64::MAX]), false),
                Err(LimitError::Denied)
            ));
            assert_eq!(limits.swap(id, Some([1, 10]), false).ok(), Some(original));
            assert_eq!(limits.swap(id, Some([10, 10]), false).ok(), Some([1, 10]));
        }
        assert!(matches!(
            limits.swap(1, None, true),
            Err(LimitError::Invalid)
        ));
    }
}
