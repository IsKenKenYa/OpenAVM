// SPDX-License-Identifier: AGPL-3.0-only
//! Local handles and shared object accounting for the AppOS DRM adapter.
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;

const ALIGN: u64 = 16 * 1024;
const MAX_BUFFER: u64 = 32 << 20;
const MAX_BYTES: u64 = 192 << 20;
const MAX_HANDLES: usize = 256;
const MAX_FAILURES: u32 = 12;

pub enum Operation {
    Create(u64),
    Import,
    Export,
    Map,
}

// Render clients may only import buffers already received over Guest Binder.
// Keep the control node separate from all application and shell identities.
pub fn can_import(uid: u32, context: &str) -> bool {
    let Some((domain, level)) = context.strip_prefix("u:r:").and_then(|s| s.split_once(':')) else {
        return false;
    };
    if level != "s0" {
        let Some(categories) = level.strip_prefix("s0:") else {
            return false;
        };
        if domain == "shell"
            || !categories.split(',').all(|item| {
                item.strip_prefix('c').is_some_and(|n| {
                    !n.is_empty()
                        && n.len() <= 4
                        && n.bytes().all(|b| b.is_ascii_digit())
                        && n.parse::<u16>().is_ok_and(|value| value <= 1023)
                })
            })
        {
            return false;
        }
    }
    match domain {
        "shell" => uid == 2000,
        "system_app" => uid == 1000,
        // DP11 plat_seapp_contexts assigns regular apps to distinct domains
        // by target SDK. The GSI's own LatinIME targets 30. Match exact names
        // only, with the same application UID check as the current SDK domain.
        "platform_app" | "priv_app" | "untrusted_app" | "untrusted_app_34" | "untrusted_app_32"
        | "untrusted_app_30" | "untrusted_app_29" | "untrusted_app_27" | "untrusted_app_25" => {
            (10000..20000).contains(&(uid % 100000))
        }
        _ => false,
    }
}

pub fn layout(width: u32, height: u32, bpp: u32) -> Option<(u32, u64)> {
    if !(1..=8192).contains(&width)
        || !(1..=8192).contains(&height)
        || !matches!(bpp, 8 | 16 | 24 | 32 | 64)
    {
        return None;
    }
    let pitch = width * (bpp / 8);
    let size = (u64::from(pitch) * u64::from(height)).next_multiple_of(ALIGN);
    (size <= MAX_BUFFER).then_some((pitch, size))
}

#[derive(Default)]
pub struct Budget {
    used: AtomicU64,
    failures: AtomicU32,
}
pub struct Lease {
    pub(crate) budget: Arc<Budget>,
    pub size: u64,
}

impl Budget {
    // Share the diagnostic limit across all opens of both nodes and PRIME fds.
    // The usage snapshot includes live leases, not the failed allocation.
    pub fn failure(&self, operation: Operation, result: i64) -> Option<String> {
        if !(-4095..0).contains(&result) {
            return None;
        }
        self.failures
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |n| {
                (n < MAX_FAILURES).then_some(n + 1)
            })
            .ok()?;
        let (op, bytes) = match operation {
            Operation::Create(size) => ("create", size),
            Operation::Import => ("import", 0),
            Operation::Export => ("export", 0),
            Operation::Map => ("map", 0),
        };
        let used = self.used.load(Ordering::Relaxed);
        let errno = -result;
        Some(format!(
            "appos-kernel: Guest DRM failure op={op} errno={errno} used={used} bytes={bytes}"
        ))
    }

    pub fn reserve(self: &Arc<Self>, size: u64) -> Option<Lease> {
        if size == 0 || size > MAX_BUFFER || !size.is_multiple_of(ALIGN) {
            return None;
        }
        self.used
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |used| {
                used.checked_add(size).filter(|sum| *sum <= MAX_BYTES)
            })
            .ok()?;
        Some(Lease {
            budget: self.clone(),
            size,
        })
    }
}

impl Drop for Lease {
    fn drop(&mut self) {
        self.budget.used.fetch_sub(self.size, Ordering::Relaxed);
    }
}

pub struct Handles<T> {
    serial: u32,
    files: BTreeMap<u32, (Arc<T>, bool)>,
}

impl<T> Handles<T> {
    pub fn new() -> Self {
        Self {
            serial: 0,
            files: BTreeMap::new(),
        }
    }
    // Importing the same PRIME object twice does not add a close obligation.
    pub fn insert(&mut self, file: Arc<T>) -> Option<(u32, bool)> {
        if let Some((&id, _)) = self
            .files
            .iter()
            .find(|(_, (other, _))| Arc::ptr_eq(other, &file))
        {
            return Some((id, false));
        }
        if self.files.len() >= MAX_HANDLES {
            return None;
        }
        self.serial = self.serial.checked_add(1)?;
        self.files.insert(self.serial, (file, false));
        Some((self.serial, true))
    }
    pub fn get(&self, id: u32) -> Option<Arc<T>> {
        self.files.get(&id).map(|(file, _)| file.clone())
    }
    pub fn close(&mut self, id: u32) -> bool {
        self.files.remove(&id).is_some()
    }
    pub fn enable_map(&mut self, id: u32) -> Option<u64> {
        self.files.get_mut(&id)?.1 = true;
        Some(u64::from(id) * MAX_BUFFER)
    }
    pub fn mapping(&self, offset: u64) -> Option<Arc<T>> {
        if !offset.is_multiple_of(MAX_BUFFER) {
            return None;
        }
        let id = u32::try_from(offset / MAX_BUFFER).ok()?;
        self.files
            .get(&id)
            .filter(|(_, enabled)| *enabled)
            .map(|(file, _)| file.clone())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_guest_render_clients_can_import() {
        assert!(can_import(2000, "u:r:shell:s0"));
        assert!(can_import(1000, "u:r:system_app:s0"));
        assert!(can_import(10021, "u:r:platform_app:s0:c21,c256"));
        assert!(can_import(1010555, "u:r:untrusted_app:s0"));
        assert!(!can_import(0, "u:r:shell:s0"));
        assert!(!can_import(2000, "u:r:untrusted_app:s0"));
        assert!(!can_import(2000, "u:r:shell:s0:c1"));
        assert!(!can_import(10021, "u:r:priv_app:s0:c1,c1024"));
        assert!(!can_import(10021, "u:r:priv_app:s0:c1:other"));
        assert!(!can_import(10021, "u:r:priv_app:s0:c1,"));
        assert!(!can_import(10021, "u:r:untrusted_app_shadow:s0"));
        assert!(!can_import(10021, "u:r:isolated_app:s0"));
        assert!(!can_import(1000, "u:r:system_server:s0"));
    }
    #[test]
    fn gsi_target_sdk_domains_use_the_same_import_only_path() {
        for sdk in [25, 27, 29, 30, 32, 34] {
            let label = format!("u:r:untrusted_app_{sdk}:s0:c64,c256,c512,c768");
            assert!(can_import(10064, &label));
            assert!(!can_import(1000, &label));
            assert!(!can_import(2000, &label));
            assert!(!can_import(99064, &label));
        }
        for suffix in ["", "030", "30_more", "31", "36", "37", "999"] {
            assert!(!can_import(
                10064,
                &format!("u:r:untrusted_app_{suffix}:s0")
            ));
        }
    }

    #[test]
    fn bounds_and_alignment() {
        assert_eq!(layout(4, 4, 32), Some((16, 16384)));
        assert_eq!(layout(1260, 2800, 32), Some((5040, 14123008)));
        for (w, h, bpp) in [
            (0, 4, 32),
            (4, 0, 32),
            (1, 1, 7),
            (u32::MAX, 1, 32),
            (8192, 8192, 32),
        ] {
            assert_eq!(layout(w, h, bpp), None);
        }
    }
    #[test]
    fn prime_and_map_lifetime() {
        let budget = Arc::new(Budget::default());
        let mut a = Handles::new();
        let mut b = Handles::new();
        let (id, _) = a.insert(Arc::new(budget.reserve(ALIGN).unwrap())).unwrap();
        assert!(a.mapping(MAX_BUFFER).is_none());
        let offset = a.enable_map(id).unwrap();
        let prime = a.get(id).unwrap();
        assert_eq!(prime.size, ALIGN);
        assert!(Arc::ptr_eq(&prime, &a.mapping(offset).unwrap()));
        assert!(a.mapping(offset + ALIGN).is_none());
        assert!(b.mapping(offset).is_none());
        assert!(a.close(id));
        assert!(a.mapping(offset).is_none());
        let (import, fresh) = b.insert(prime.clone()).unwrap();
        assert!(fresh);
        assert_eq!(b.insert(prime), Some((import, false)));
        assert_eq!(budget.used.load(Ordering::Relaxed), ALIGN);
        assert!(b.close(import));
        assert!(!b.close(import));
        assert_eq!(budget.used.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn reports_live_bytes_separately_from_requested_bytes() {
        let budget = Arc::new(Budget::default());
        let leases: Vec<_> = (0..MAX_BYTES / MAX_BUFFER)
            .map(|_| budget.reserve(MAX_BUFFER).unwrap())
            .collect();
        assert!(budget.reserve(ALIGN).is_none());
        assert_eq!(
            budget.failure(Operation::Create(ALIGN), -12).as_deref(),
            Some("appos-kernel: Guest DRM failure op=create errno=12 used=201326592 bytes=16384")
        );
        drop(leases);
        for (op, name) in [
            (Operation::Create(0), "create"),
            (Operation::Import, "import"),
            (Operation::Export, "export"),
            (Operation::Map, "map"),
        ] {
            assert_eq!(
                budget.failure(op, -22),
                Some(format!(
                    "appos-kernel: Guest DRM failure op={name} errno=22 used=0 bytes=0"
                ))
            );
        }
    }

    #[test]
    fn only_errors_consume_the_shared_limit() {
        let budget = Arc::new(Budget::default());
        let lease = budget.reserve(ALIGN).unwrap();
        for result in [0, 1, i64::MIN, -4096] {
            assert!(budget.failure(Operation::Map, result).is_none());
        }
        for _ in 0..6 {
            assert!(budget.failure(Operation::Import, -28).is_some());
            assert!(lease.budget.failure(Operation::Map, -9).is_some());
        }
        assert!(budget.failure(Operation::Export, -9).is_none());
        assert!(lease.budget.failure(Operation::Map, -9).is_none());
        assert!(Budget::default().failure(Operation::Export, -9).is_some());
    }
    #[test]
    fn repeated_import_release_reclaims_only_the_last_reference() {
        let budget = Arc::new(Budget::default());
        let mut allocator = Handles::new();
        let mut render = Handles::new();
        let mut compositor = Handles::new();
        // More than the per-file handle limit and several full budgets in total.
        let size = 3_112_960;
        for _ in 0..(MAX_HANDLES * 2) {
            let (id, _) = allocator
                .insert(Arc::new(budget.reserve(size).unwrap()))
                .unwrap();
            let prime = allocator.get(id).unwrap();
            let (app_id, _) = render.insert(prime.clone()).unwrap();
            let (layer_id, _) = compositor.insert(prime).unwrap();
            let offset = render.enable_map(app_id).unwrap();
            assert!(allocator.close(id));
            assert!(render.close(app_id));
            assert!(!render.close(app_id));
            assert!(render.mapping(offset).is_none());
            assert_eq!(compositor.get(layer_id).unwrap().size, size);
            assert_eq!(budget.used.load(Ordering::Relaxed), size);
            assert!(compositor.close(layer_id));
            assert_eq!(budget.used.load(Ordering::Relaxed), 0);
        }
    }

    #[test]
    fn rejects_overcommit_and_stale_ids() {
        let budget = Arc::new(Budget::default());
        let mut leases: Vec<_> = (0..MAX_BYTES / MAX_BUFFER)
            .map(|_| budget.reserve(MAX_BUFFER).unwrap())
            .collect();
        assert!(budget.reserve(ALIGN).is_none());
        leases.pop();
        assert!(budget.reserve(MAX_BUFFER).is_some());
        let mut table = Handles::new();
        let (id, _) = table.insert(Arc::new(7)).unwrap();
        assert!(table.close(id));
        assert_ne!(table.insert(Arc::new(7)).unwrap().0, id);
        table.serial = u32::MAX;
        assert!(table.insert(Arc::new(42)).is_none());
    }
}
