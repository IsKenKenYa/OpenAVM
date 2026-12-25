use serde::{Deserialize, Serialize};
use thiserror::Error;

/// 虚拟机确定性主生命周期状态
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VmState {
    Stopped,
    Probing,
    Preparing,
    Booting,
    Running,
    Suspending,
    Suspended,
    Stopping,
    Faulted,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum LifecycleError {
    #[error("非法生命周期状态转换: {from:?} -> {to:?}")]
    InvalidTransition { from: VmState, to: VmState },
    #[error("非法快照阶段转换: {from:?} -> {to:?}")]
    InvalidSnapshotPhase {
        from: SnapshotPhase,
        to: SnapshotPhase,
    },
    #[error("当前宿主平台不支持 Linux 子进程收割与 PDEATHSIG 机制")]
    UnsupportedPlatform,
}

/// 严格状态机：拦截任意非法跳转，确保崩溃恢复、挂起快照与热停止可验证。
#[derive(Debug, Clone)]
pub struct VmStateMachine {
    state: VmState,
    boot_attempts: u32,
}

impl Default for VmStateMachine {
    fn default() -> Self {
        Self::new()
    }
}

impl VmStateMachine {
    pub const fn new() -> Self {
        Self {
            state: VmState::Stopped,
            boot_attempts: 0,
        }
    }

    pub const fn state(&self) -> VmState {
        self.state
    }

    pub const fn boot_attempts(&self) -> u32 {
        self.boot_attempts
    }

    pub fn transition(&mut self, next: VmState) -> Result<VmState, LifecycleError> {
        let valid = matches!(
            (self.state, next),
            (VmState::Stopped, VmState::Probing)
                | (VmState::Probing, VmState::Preparing | VmState::Faulted | VmState::Stopped)
                | (VmState::Preparing, VmState::Booting | VmState::Faulted | VmState::Stopped)
                | (VmState::Booting, VmState::Running | VmState::Stopping | VmState::Faulted)
                | (VmState::Running, VmState::Suspending | VmState::Stopping | VmState::Faulted)
                | (VmState::Suspending, VmState::Suspended | VmState::Running | VmState::Faulted)
                | (VmState::Suspended, VmState::Running | VmState::Stopping | VmState::Faulted)
                | (VmState::Stopping, VmState::Stopped | VmState::Faulted)
                | (VmState::Faulted, VmState::Stopped | VmState::Probing)
        );
        if !valid {
            return Err(LifecycleError::InvalidTransition {
                from: self.state,
                to: next,
            });
        }
        if next == VmState::Booting {
            self.boot_attempts = self.boot_attempts.saturating_add(1);
        }
        self.state = next;
        Ok(self.state)
    }
}

/// 快照一致性两阶段协议（参考 Cuttlefish 严格顺序）：
/// 挂起严格遵循 Guest → Host；恢复严格遵循 Host → Guest；任一阶段失败强制触发清理回滚。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SnapshotPhase {
    Idle,
    GuestSuspended,
    HostSuspended,
    SnapshotCommitted,
    HostResumed,
    RolledBack,
}

#[derive(Debug, Clone)]
pub struct SnapshotCoordinator {
    phase: SnapshotPhase,
}

impl Default for SnapshotCoordinator {
    fn default() -> Self {
        Self::new()
    }
}

impl SnapshotCoordinator {
    pub const fn new() -> Self {
        Self {
            phase: SnapshotPhase::Idle,
        }
    }

    pub const fn phase(&self) -> SnapshotPhase {
        self.phase
    }

    pub fn advance(&mut self, next: SnapshotPhase) -> Result<SnapshotPhase, LifecycleError> {
        let valid = matches!(
            (self.phase, next),
            (SnapshotPhase::Idle, SnapshotPhase::GuestSuspended)
                | (SnapshotPhase::GuestSuspended, SnapshotPhase::HostSuspended | SnapshotPhase::RolledBack)
                | (SnapshotPhase::HostSuspended, SnapshotPhase::SnapshotCommitted | SnapshotPhase::RolledBack)
                | (SnapshotPhase::SnapshotCommitted, SnapshotPhase::HostResumed)
                | (SnapshotPhase::HostResumed, SnapshotPhase::Idle)
                | (SnapshotPhase::RolledBack, SnapshotPhase::Idle)
        );
        if !valid {
            return Err(LifecycleError::InvalidSnapshotPhase {
                from: self.phase,
                to: next,
            });
        }
        self.phase = next;
        Ok(self.phase)
    }

    /// 任一步骤异常时强制进入回滚并按 Host → Guest 逆序指示恢复，防止残留不完整快照。
    pub fn rollback(&mut self) -> SnapshotPhase {
        self.phase = SnapshotPhase::RolledBack;
        self.phase
    }
}

/// 受管子进程重要性分级（用于 `:vm_supervisor` 决定单点重启还是整组逆序回收）
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ProcessCriticality {
    Vmm,
    CriticalSupport,
    NonCriticalSupport,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RestartAction {
    RestartAfterMs(u64),
    TeardownAllReverseOrder,
    RecordCleanGuestOff,
}

#[derive(Debug, Clone)]
pub struct SupervisorPolicy {
    pub max_restarts: u32,
    pub base_backoff_ms: u64,
    pub max_backoff_ms: u64,
}

impl Default for SupervisorPolicy {
    fn default() -> Self {
        Self {
            max_restarts: 3,
            base_backoff_ms: 250,
            max_backoff_ms: 4_000,
        }
    }
}

impl SupervisorPolicy {
    pub fn decide_on_exit(
        &self,
        criticality: ProcessCriticality,
        exit_code: Option<i32>,
        prior_restarts: u32,
    ) -> RestartAction {
        if criticality == ProcessCriticality::Vmm && exit_code == Some(0) {
            return RestartAction::RecordCleanGuestOff;
        }
        match criticality {
            ProcessCriticality::Vmm => RestartAction::TeardownAllReverseOrder,
            ProcessCriticality::CriticalSupport | ProcessCriticality::NonCriticalSupport => {
                if prior_restarts < self.max_restarts {
                    let shift = prior_restarts.min(10);
                    let delay = self
                        .base_backoff_ms
                        .saturating_mul(1u64 << shift)
                        .min(self.max_backoff_ms);
                    RestartAction::RestartAfterMs(delay)
                } else if criticality == ProcessCriticality::CriticalSupport {
                    RestartAction::TeardownAllReverseOrder
                } else {
                    RestartAction::RecordCleanGuestOff
                }
            }
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn state_machine_allows_valid_lifecycle_and_rejects_skipped_states() {
        let mut sm = VmStateMachine::new();
        assert_eq!(sm.transition(VmState::Probing).unwrap(), VmState::Probing);
        assert_eq!(sm.transition(VmState::Preparing).unwrap(), VmState::Preparing);
        assert_eq!(sm.transition(VmState::Booting).unwrap(), VmState::Booting);
        assert_eq!(sm.boot_attempts(), 1);
        assert_eq!(sm.transition(VmState::Running).unwrap(), VmState::Running);

        // 不能直接从 Running 跳回 Stopped（必须先经过 Stopping）
        assert!(matches!(
            sm.transition(VmState::Stopped),
            Err(LifecycleError::InvalidTransition {
                from: VmState::Running,
                to: VmState::Stopped
            })
        ));

        assert_eq!(sm.transition(VmState::Stopping).unwrap(), VmState::Stopping);
        assert_eq!(sm.transition(VmState::Stopped).unwrap(), VmState::Stopped);
    }

    #[test]
    fn snapshot_coordinator_enforces_guest_before_host_suspend_and_reverse_resume() {
        let mut snap = SnapshotCoordinator::new();
        // 禁止跳过 Guest 挂起直接挂起宿主
        assert!(snap.advance(SnapshotPhase::HostSuspended).is_err());

        snap.advance(SnapshotPhase::GuestSuspended).unwrap();
        snap.advance(SnapshotPhase::HostSuspended).unwrap();
        snap.advance(SnapshotPhase::SnapshotCommitted).unwrap();
        // 恢复时禁止跳过 Host 恢复直接回到 Idle
        assert!(snap.advance(SnapshotPhase::Idle).is_err());
        snap.advance(SnapshotPhase::HostResumed).unwrap();
        snap.advance(SnapshotPhase::Idle).unwrap();
    }

    #[test]
    fn supervisor_policy_handles_clean_exit_and_exponential_backoff() {
        let policy = SupervisorPolicy::default();
        assert_eq!(
            policy.decide_on_exit(ProcessCriticality::Vmm, Some(0), 0),
            RestartAction::RecordCleanGuestOff
        );
        assert_eq!(
            policy.decide_on_exit(ProcessCriticality::Vmm, Some(137), 0),
            RestartAction::TeardownAllReverseOrder
        );
        assert_eq!(
            policy.decide_on_exit(ProcessCriticality::CriticalSupport, Some(1), 0),
            RestartAction::RestartAfterMs(250)
        );
        assert_eq!(
            policy.decide_on_exit(ProcessCriticality::CriticalSupport, Some(1), 2),
            RestartAction::RestartAfterMs(1000)
        );
        assert_eq!(
            policy.decide_on_exit(ProcessCriticality::CriticalSupport, Some(1), 3),
            RestartAction::TeardownAllReverseOrder
        );
    }
}
