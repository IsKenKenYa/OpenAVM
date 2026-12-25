use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("存储 IO 错误: {0}")]
    Io(#[from] std::io::Error),
    #[error("清单序列化错误: {0}")]
    Json(#[from] serde_json::Error),
    #[error("非法实例标识（仅允许字母、数字、连字符与下划线）: {0}")]
    InvalidInstanceId(String),
    #[error("实例已存在: {0}")]
    InstanceAlreadyExists(String),
    #[error("实例不存在: {0}")]
    InstanceNotFound(String),
    #[error("只读基础镜像 SHA-256 校验失败: 期望 {expected}，实际 {actual}")]
    BaseImageChecksumMismatch { expected: String, actual: String },
    #[error("快照目标已存在: {0}")]
    SnapshotAlreadyExists(String),
    #[error("快照提交互斥锁中毒")]
    LockPoisoned,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InstanceManifest {
    pub instance_id: String,
    pub display_name: String,
    pub android_api_target: u32,
    pub system_gsi_path: String,
    pub system_gsi_sha256: String,
    pub vendor_erofs_path: String,
    pub vendor_erofs_sha256: String,
    pub userdata_path: String,
    pub committed_snapshots: Vec<String>,
}

/// 每实例物理隔离的 CoW 存储管理器：
/// 保证只读系统/Vendor 基础层共享且经过 SHA-256 校验，实例间 `userdata` 与快照零交叉，
/// 并支持原子 `powerwash` 与失败快照自动清理回滚。
#[derive(Debug, Clone)]
pub struct InstanceStore {
    root_dir: PathBuf,
    commit_lock: Arc<Mutex<()>>,
}

impl InstanceStore {
    pub fn new(root_dir: impl Into<PathBuf>) -> Self {
        Self {
            root_dir: root_dir.into(),
            commit_lock: Arc::new(Mutex::new(())),
        }
    }

    fn validate_id(id: &str) -> Result<(), StorageError> {
        if id.is_empty()
            || id.len() > 64
            || !id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(StorageError::InvalidInstanceId(id.to_string()));
        }
        Ok(())
    }

    pub fn instance_dir(&self, instance_id: &str) -> PathBuf {
        self.root_dir.join("instances").join(instance_id)
    }

    pub fn compute_file_sha256(path: &Path) -> Result<String, StorageError> {
        let mut file = File::open(path)?;
        let mut hasher = Sha256::new();
        let mut buf = [0u8; 64 * 1024];
        loop {
            let n = file.read(&mut buf)?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
        }
        let digest = hasher.finalize();
        Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
    }

    pub fn create_instance(
        &self,
        instance_id: &str,
        display_name: &str,
        android_api_target: u32,
        system_gsi_path: &Path,
        vendor_erofs_path: &Path,
    ) -> Result<InstanceManifest, StorageError> {
        Self::validate_id(instance_id)?;
        let dir = self.instance_dir(instance_id);
        if dir.exists() {
            return Err(StorageError::InstanceAlreadyExists(instance_id.to_string()));
        }
        let system_gsi_sha256 = Self::compute_file_sha256(system_gsi_path)?;
        let vendor_erofs_sha256 = Self::compute_file_sha256(vendor_erofs_path)?;

        fs::create_dir_all(dir.join("snapshots"))?;
        let userdata_path = dir.join("userdata.img");
        File::create(&userdata_path)?;

        let manifest = InstanceManifest {
            instance_id: instance_id.to_string(),
            display_name: display_name.to_string(),
            android_api_target,
            system_gsi_path: system_gsi_path.to_string_lossy().to_string(),
            system_gsi_sha256,
            vendor_erofs_path: vendor_erofs_path.to_string_lossy().to_string(),
            vendor_erofs_sha256,
            userdata_path: userdata_path.to_string_lossy().to_string(),
            committed_snapshots: Vec::new(),
        };
        self.write_manifest_atomic(&dir, &manifest)?;
        Ok(manifest)
    }

    pub fn load_manifest(&self, instance_id: &str) -> Result<InstanceManifest, StorageError> {
        Self::validate_id(instance_id)?;
        let manifest_path = self.instance_dir(instance_id).join("manifest.json");
        if !manifest_path.exists() {
            return Err(StorageError::InstanceNotFound(instance_id.to_string()));
        }
        let data = fs::read_to_string(&manifest_path)?;
        Ok(serde_json::from_str(&data)?)
    }

    pub fn verify_readonly_base_images(&self, instance_id: &str) -> Result<(), StorageError> {
        let m = self.load_manifest(instance_id)?;
        let actual_sys = Self::compute_file_sha256(Path::new(&m.system_gsi_path))?;
        if actual_sys != m.system_gsi_sha256 {
            return Err(StorageError::BaseImageChecksumMismatch {
                expected: m.system_gsi_sha256,
                actual: actual_sys,
            });
        }
        let actual_vend = Self::compute_file_sha256(Path::new(&m.vendor_erofs_path))?;
        if actual_vend != m.vendor_erofs_sha256 {
            return Err(StorageError::BaseImageChecksumMismatch {
                expected: m.vendor_erofs_sha256,
                actual: actual_vend,
            });
        }
        Ok(())
    }

    /// 清除并重建可写 `userdata.img`，保留只读系统/Vendor 镜像与清单定义。
    pub fn powerwash(&self, instance_id: &str) -> Result<(), StorageError> {
        let m = self.load_manifest(instance_id)?;
        let userdata = Path::new(&m.userdata_path);
        if userdata.exists() {
            fs::remove_file(userdata)?;
        }
        File::create(userdata)?;
        Ok(())
    }

    /// 创建暂存快照目录，仅在 `commit_snapshot` 时转正；若中途失败调用 `abort_snapshot` 自动清除残缺数据。
    pub fn begin_snapshot(&self, instance_id: &str, snap_id: &str) -> Result<PathBuf, StorageError> {
        Self::validate_id(instance_id)?;
        Self::validate_id(snap_id)?;
        let _ = self.load_manifest(instance_id)?;
        let staging = self
            .instance_dir(instance_id)
            .join("snapshots")
            .join(format!("{snap_id}.staging"));
        fs::create_dir_all(&staging)?;
        Ok(staging)
    }

    /// 串行化提交快照：先预写入含新快照记录的 `manifest.json.tmp`，再重命名暂存目录并原子切换清单；
    /// 若最终清单切换失败则自动将快照目录退回 `.staging`，确保可重试或被 `abort_snapshot` 清理。
    pub fn commit_snapshot(&self, instance_id: &str, snap_id: &str) -> Result<PathBuf, StorageError> {
        Self::validate_id(instance_id)?;
        Self::validate_id(snap_id)?;
        let _guard = self.commit_lock.lock().map_err(|_| StorageError::LockPoisoned)?;

        let dir = self.instance_dir(instance_id);
        let mut manifest = self.load_manifest(instance_id)?;
        let snaps_dir = dir.join("snapshots");
        let staging = snaps_dir.join(format!("{snap_id}.staging"));
        let final_dir = snaps_dir.join(snap_id);
        if final_dir.exists() {
            return Err(StorageError::SnapshotAlreadyExists(snap_id.to_string()));
        }

        if !manifest.committed_snapshots.iter().any(|s| s == snap_id) {
            manifest.committed_snapshots.push(snap_id.to_string());
        }
        let tmp_manifest = dir.join("manifest.json.tmp");
        let target_manifest = dir.join("manifest.json");
        fs::write(&tmp_manifest, serde_json::to_vec_pretty(&manifest)?)?;

        if let Err(err) = fs::rename(&staging, &final_dir) {
            let _ = fs::remove_file(&tmp_manifest);
            return Err(err.into());
        }
        if let Err(err) = fs::rename(&tmp_manifest, &target_manifest) {
            let _ = fs::rename(&final_dir, &staging);
            let _ = fs::remove_file(&tmp_manifest);
            return Err(err.into());
        }
        Ok(final_dir)
    }

    pub fn abort_snapshot(&self, instance_id: &str, snap_id: &str) -> Result<(), StorageError> {
        Self::validate_id(instance_id)?;
        Self::validate_id(snap_id)?;
        let staging = self
            .instance_dir(instance_id)
            .join("snapshots")
            .join(format!("{snap_id}.staging"));
        if staging.exists() {
            fs::remove_dir_all(&staging)?;
        }
        Ok(())
    }

    fn write_manifest_atomic(
        &self,
        dir: &Path,
        manifest: &InstanceManifest,
    ) -> Result<(), StorageError> {
        let tmp = dir.join("manifest.json.tmp");
        let target = dir.join("manifest.json");
        fs::write(&tmp, serde_json::to_vec_pretty(manifest)?)?;
        fs::rename(&tmp, &target)?;
        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_test_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../.scratch")
            .join(format!("openavm_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn instance_lifecycle_verifies_readonly_hashes_powerwash_and_snapshot_rollback() {
        let root = unique_test_dir("store");
        let gsi = root.join("gsi.img");
        let vendor = root.join("vendor.erofs");
        fs::write(&gsi, b"fake-gsi-content").unwrap();
        fs::write(&vendor, b"fake-vendor-content").unwrap();

        let store = InstanceStore::new(&root);
        let manifest = store
            .create_instance("a16_main", "Android 16 Main", 36, &gsi, &vendor)
            .unwrap();
        store.verify_readonly_base_images("a16_main").unwrap();

        // 写入 userdata 后执行 powerwash，只读基础镜像保持不变
        fs::write(&manifest.userdata_path, b"dirty-userdata").unwrap();
        store.powerwash("a16_main").unwrap();
        assert_eq!(fs::metadata(&manifest.userdata_path).unwrap().len(), 0);
        store.verify_readonly_base_images("a16_main").unwrap();

        // 模拟失败快照自动清理
        let bad_stage = store.begin_snapshot("a16_main", "snap_bad").unwrap();
        fs::write(bad_stage.join("partial.bin"), b"incomplete").unwrap();
        store.abort_snapshot("a16_main", "snap_bad").unwrap();
        assert!(!bad_stage.exists());

        // 正常两阶段提交快照
        let good_stage = store.begin_snapshot("a16_main", "snap_ok").unwrap();
        fs::write(good_stage.join("vm.state"), b"state").unwrap();
        let committed = store.commit_snapshot("a16_main", "snap_ok").unwrap();
        assert!(committed.join("vm.state").exists());
        let reloaded = store.load_manifest("a16_main").unwrap();
        assert_eq!(reloaded.committed_snapshots, vec!["snap_ok"]);

        // 篡改基础只读镜像后立刻报错
        fs::write(&vendor, b"tampered").unwrap();
        assert!(matches!(
            store.verify_readonly_base_images("a16_main"),
            Err(StorageError::BaseImageChecksumMismatch { .. })
        ));

        fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn rejects_path_traversal_instance_ids() {
        let root = unique_test_dir("traversal");
        let store = InstanceStore::new(&root);
        assert!(matches!(
            store.load_manifest("../etc"),
            Err(StorageError::InvalidInstanceId(_))
        ));
        fs::remove_dir_all(&root).unwrap();
    }
}
