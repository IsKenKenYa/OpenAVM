// SPDX-License-Identifier: AGPL-3.0-only
//! Per-instance grace period for the Guest's current synchronous network
//! BPF hooks. The stats reader switches maps, waits, then reads the old map.
//! A shared lock covers each hook, including its final access to a map.
//! This does not synchronize the host kernel or implement IPsec.
use std::sync::{RwLock, RwLockReadGuard};

#[derive(Default)]
pub(crate) struct Readers(RwLock<()>);

impl Readers {
    pub(crate) fn enter(&self) -> Result<RwLockReadGuard<'_, ()>, ()> {
        self.0.read().map_err(|_| ())
    }

    pub(crate) fn synchronize(&self) -> Result<(), ()> {
        self.0.write().map(drop).map_err(|_| ())
    }
}

#[cfg(test)]
mod tests {
    use super::Readers;
    use std::sync::mpsc;
    use std::time::Duration;

    #[test]
    fn waits_for_pending_hooks_without_blocking_a_different_instance() {
        let readers = Readers::default();
        let active = readers.enter().unwrap();
        let (started, waiting) = mpsc::channel();
        let (finish, done) = mpsc::channel();
        std::thread::scope(|scope| {
            scope.spawn(|| {
                started.send(()).unwrap();
                finish.send(readers.synchronize()).unwrap();
            });
            waiting.recv_timeout(Duration::from_secs(3)).unwrap();
            Readers::default().synchronize().unwrap();
            assert!(matches!(
                done.recv_timeout(Duration::from_millis(20)),
                Err(mpsc::RecvTimeoutError::Timeout)
            ));
            drop(active);
            assert_eq!(done.recv_timeout(Duration::from_secs(3)), Ok(Ok(())));
        });
        assert!(readers.enter().is_ok());
    }

    #[test]
    fn failure_does_not_report_a_grace_period() {
        let readers = Readers::default();
        let _ = std::panic::catch_unwind(|| {
            let _held = readers.0.write().unwrap();
            panic!("interrupted");
        });
        assert!(readers.enter().is_err());
        assert!(readers.synchronize().is_err());
    }
}
