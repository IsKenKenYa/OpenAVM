//! OpenAVM 核心调度引擎：SoC / Android 版本 Quirk 解析、统一生命周期与快照状态机、
//! AVF 硬件虚拟化启动规格构造、内存斜率主动治理与 120 FPS 零读回图形策略。

pub mod avf;
pub mod gpu_policy;
pub mod lifecycle;
pub mod memory_gov;
pub mod quirks;

pub use avf::{AvfConfigError, AvfDiskSpec, AvfLaunchSpec, AvfLaunchSpecBuilder, VsockPortMap};
pub use gpu_policy::{
    BroccoliniSupervisor, GpuPipelineConfig, GpuVendor, MobileGpuQuirks, VrrFramePacer,
    WorkerRecoveryOutcome, WorkerRecoveryStatus,
};
pub use lifecycle::{
    LifecycleError, ProcessCriticality, SnapshotPhase, SnapshotCoordinator, SupervisorPolicy,
    VmState, VmStateMachine,
};
pub use memory_gov::{
    LmkCommand, MemInfoSnapshot, MemPressureLevel, MemPressureMonitor, MemoryGovError,
};
pub use quirks::{
    AvfCpuTopology, BackendChoice, DeviceCapabilities, GuestKernelProfile, HypervisorKind,
    QuirkDecision, SocFamily, resolve_backend_and_quirks,
};
