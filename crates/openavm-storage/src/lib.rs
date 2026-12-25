//! 内存安全的 Android 镜像校验解析（EROFS / Android Sparse / Dynamic super.img / Ext4）
//! 与每实例隔离的只读基础层 + CoW 可写存储及原子快照管理。

pub mod android_img;
pub mod erofs;
pub mod instance_store;

pub use android_img::{
    AndroidImageFormat, DetectedImageReport, LpPartitionSummary, SparseHeaderInfo,
    expand_sparse_file, inspect_image_bytes, inspect_image_file,
};
pub use erofs::{ErofsError, ErofsSuperblockInfo, EROFS_SUPER_MAGIC_V1, EROFS_SUPER_OFFSET};
pub use instance_store::{InstanceManifest, InstanceStore, StorageError};
