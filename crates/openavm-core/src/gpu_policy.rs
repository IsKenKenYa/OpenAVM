use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// `rutabaga_gfx` 中单开 Vulkan 路径的唯一合法 Capset 常量
pub const CAPSET_GFXSTREAM_VULKAN: &str = "gfxstream-vulkan";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GpuVendor {
    QualcommAdreno,
    ArmMaliImmortalis,
    SamsungXclipse,
    ImaginationPowerVr,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CompressionFormat {
    Ubwc,
    Afbc,
    Dcc,
    Pvric,
    Linear,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MobileGpuQuirks {
    pub vendor: GpuVendor,
    pub preferred_compression: CompressionFormat,
    /// IMG/PowerVR 驱动需禁用 `VK_KHR_shader_float_controls2` 并钳制至 Vulkan 1.3
    pub disable_shader_float_controls2: bool,
    /// 非缓存一致移动 GPU 使用 `udmabuf` 进行宿主可见内存传输
    pub use_udmabuf_host_visible: bool,
    /// 启用 `graphicsDriverLock` 串行化 `vkDestroyDevice` 防止并发驱动竞态
    pub serialize_vk_destroy_device: bool,
    /// 启用 `VK_QUEUE_FAMILY_FOREIGN_EXT` 向独立 `:gpu_compositor` 零拷贝移交 AHB
    pub use_foreign_queue_ahb_handoff: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct GpuPipelineConfig {
    pub guest_vulkan_only: bool,
    pub enabled_capsets: Vec<String>,
    pub broccolini_per_guest_process_isolation: bool,
    pub quirks: MobileGpuQuirks,
}

impl GpuPipelineConfig {
    /// 构建演进版 120 FPS 零读回配置：强制单开 `gfxstream-vulkan` + Guest ANGLE + Broccolini 进程隔离。
    pub fn for_mobile_vendor(vendor_str: &str) -> Self {
        let lower = vendor_str.to_ascii_lowercase();
        let vendor = if lower.contains("adreno") || lower.contains("qualcomm") {
            GpuVendor::QualcommAdreno
        } else if lower.contains("mali") || lower.contains("immortalis") || lower.contains("arm") {
            GpuVendor::ArmMaliImmortalis
        } else if lower.contains("xclipse") || lower.contains("amd") || lower.contains("samsung") {
            GpuVendor::SamsungXclipse
        } else if lower.contains("powervr") || lower.contains("imagination") || lower.contains("img") {
            GpuVendor::ImaginationPowerVr
        } else {
            GpuVendor::Unknown
        };

        let quirks = match vendor {
            GpuVendor::QualcommAdreno => MobileGpuQuirks {
                vendor,
                preferred_compression: CompressionFormat::Ubwc,
                disable_shader_float_controls2: false,
                use_udmabuf_host_visible: false,
                serialize_vk_destroy_device: true,
                use_foreign_queue_ahb_handoff: true,
            },
            GpuVendor::ArmMaliImmortalis => MobileGpuQuirks {
                vendor,
                preferred_compression: CompressionFormat::Afbc,
                disable_shader_float_controls2: false,
                use_udmabuf_host_visible: true,
                serialize_vk_destroy_device: true,
                use_foreign_queue_ahb_handoff: true,
            },
            GpuVendor::SamsungXclipse => MobileGpuQuirks {
                vendor,
                preferred_compression: CompressionFormat::Dcc,
                disable_shader_float_controls2: false,
                use_udmabuf_host_visible: false,
                serialize_vk_destroy_device: true,
                use_foreign_queue_ahb_handoff: true,
            },
            GpuVendor::ImaginationPowerVr => MobileGpuQuirks {
                vendor,
                preferred_compression: CompressionFormat::Pvric,
                disable_shader_float_controls2: true,
                use_udmabuf_host_visible: true,
                serialize_vk_destroy_device: true,
                use_foreign_queue_ahb_handoff: true,
            },
            GpuVendor::Unknown => MobileGpuQuirks {
                vendor,
                preferred_compression: CompressionFormat::Linear,
                disable_shader_float_controls2: false,
                use_udmabuf_host_visible: true,
                serialize_vk_destroy_device: true,
                use_foreign_queue_ahb_handoff: true,
            },
        };

        Self {
            guest_vulkan_only: true,
            enabled_capsets: vec![CAPSET_GFXSTREAM_VULKAN.to_string()],
            broccolini_per_guest_process_isolation: true,
            quirks,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WorkerSlot {
    pub guest_pid: u32,
    pub worker_generation: u32,
    pub pending_fences: Vec<u64>,
    pub device_lost_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum WorkerRecoveryStatus {
    Respawned { generation: u32 },
    CircuitBroken,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WorkerRecoveryOutcome {
    pub guest_pid: u32,
    pub orphaned_fences: Vec<u64>,
    pub status: WorkerRecoveryStatus,
}

/// 按 Guest 进程派生的 Broccolini 渲染工作进程状态监控器：
/// 当单个应用触发 `VK_ERROR_DEVICE_LOST` 或 Worker 异常退出时，无论是否触发熔断上限，
/// 均始终返回该进程全部悬空 Fence 列表供合成器立即退还唤醒，杜绝合成器永久等待。
#[derive(Debug, Default)]
pub struct BroccoliniSupervisor {
    workers: HashMap<u32, WorkerSlot>,
    max_device_lost_recoveries: u32,
}

impl BroccoliniSupervisor {
    pub fn new(max_device_lost_recoveries: u32) -> Self {
        Self {
            workers: HashMap::new(),
            max_device_lost_recoveries,
        }
    }

    pub fn register_fence(&mut self, guest_pid: u32, fence_id: u64) {
        let slot = self.workers.entry(guest_pid).or_insert_with(|| WorkerSlot {
            guest_pid,
            worker_generation: 1,
            pending_fences: Vec::new(),
            device_lost_count: 0,
        });
        slot.pending_fences.push(fence_id);
    }

    pub fn complete_fence(&mut self, guest_pid: u32, fence_id: u64) {
        if let Some(slot) = self.workers.get_mut(&guest_pid) {
            slot.pending_fences.retain(|&id| id != fence_id);
        }
    }

    pub fn recover_device_lost(&mut self, guest_pid: u32) -> WorkerRecoveryOutcome {
        let slot = self.workers.entry(guest_pid).or_insert_with(|| WorkerSlot {
            guest_pid,
            worker_generation: 1,
            pending_fences: Vec::new(),
            device_lost_count: 0,
        });
        let orphaned_fences = std::mem::take(&mut slot.pending_fences);
        slot.device_lost_count = slot.device_lost_count.saturating_add(1);
        let status = if slot.device_lost_count > self.max_device_lost_recoveries {
            WorkerRecoveryStatus::CircuitBroken
        } else {
            slot.worker_generation = slot.worker_generation.saturating_add(1);
            WorkerRecoveryStatus::Respawned {
                generation: slot.worker_generation,
            }
        };
        WorkerRecoveryOutcome {
            guest_pid,
            orphaned_fences,
            status,
        }
    }

    pub fn active_worker_count(&self) -> usize {
        self.workers.len()
    }
}

/// 宿主 `AChoreographer_postVsyncCallback` 驱动的 VRR 帧节拍与热切分辨率状态机
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VrrFramePacer {
    pub width: u32,
    pub height: u32,
    pub refresh_hz: u32,
    pub vsync_period_ns: u64,
    pub config_generation: u64,
    pub last_vsync_ns: u64,
}

impl VrrFramePacer {
    pub fn new(width: u32, height: u32, refresh_hz: u32) -> Self {
        let clamped_hz = refresh_hz.clamp(30, 144);
        Self {
            width,
            height,
            refresh_hz: clamped_hz,
            vsync_period_ns: 1_000_000_000 / u64::from(clamped_hz),
            config_generation: 1,
            last_vsync_ns: 0,
        }
    }

    /// 旋转、分屏或折叠屏展开时热切换分辨率与刷新率，递增代际供 `SurfaceControl.reparent()` 同步，绝不重启 VM。
    pub fn reconfigure_live(&mut self, width: u32, height: u32, refresh_hz: u32) -> u64 {
        let clamped_hz = refresh_hz.clamp(30, 144);
        if self.width != width || self.height != height || self.refresh_hz != clamped_hz {
            self.width = width;
            self.height = height;
            self.refresh_hz = clamped_hz;
            self.vsync_period_ns = 1_000_000_000 / u64::from(clamped_hz);
            self.config_generation = self.config_generation.saturating_add(1);
        }
        self.config_generation
    }

    pub fn on_choreographer_vsync(&mut self, frame_time_ns: u64, deadline_ns: u64) -> u64 {
        self.last_vsync_ns = frame_time_ns;
        deadline_ns.saturating_sub(frame_time_ns)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn gpu_config_enforces_single_vulkan_capset_and_vendor_quirks() {
        let img = GpuPipelineConfig::for_mobile_vendor("Imagination PowerVR DXT");
        assert!(img.guest_vulkan_only);
        assert_eq!(img.enabled_capsets, vec![CAPSET_GFXSTREAM_VULKAN]);
        assert_eq!(img.quirks.preferred_compression, CompressionFormat::Pvric);
        assert!(img.quirks.disable_shader_float_controls2);
        assert!(img.quirks.use_udmabuf_host_visible);

        let adreno = GpuPipelineConfig::for_mobile_vendor("Qualcomm Adreno 830");
        assert_eq!(adreno.quirks.preferred_compression, CompressionFormat::Ubwc);
        assert!(!adreno.quirks.disable_shader_float_controls2);
        assert!(adreno.quirks.use_foreign_queue_ahb_handoff);
    }

    #[test]
    fn broccolini_isolates_device_lost_and_always_returns_fences_even_on_circuit_break() {
        let mut sup = BroccoliniSupervisor::new(2);
        sup.register_fence(101, 1);
        sup.register_fence(101, 2);
        sup.register_fence(202, 10);

        let r1 = sup.recover_device_lost(101);
        assert_eq!(r1.orphaned_fences, vec![1, 2]);
        assert_eq!(r1.status, WorkerRecoveryStatus::Respawned { generation: 2 });

        // 其他进程 202 不受影响，继续正常回收
        sup.complete_fence(202, 10);
        assert_eq!(sup.active_worker_count(), 2);

        // 第 2 次恢复成功，第 3 次触发熔断但仍必须交回全部悬空 Fence 供合成器释放
        let r2 = sup.recover_device_lost(101);
        assert_eq!(r2.status, WorkerRecoveryStatus::Respawned { generation: 3 });

        sup.register_fence(101, 99);
        let terminal = sup.recover_device_lost(101);
        assert_eq!(terminal.status, WorkerRecoveryStatus::CircuitBroken);
        assert_eq!(terminal.orphaned_fences, vec![99]);
    }

    #[test]
    fn vrr_pacer_reconfigures_live_without_reset() {
        let mut pacer = VrrFramePacer::new(1080, 2400, 60);
        assert_eq!(pacer.vsync_period_ns, 16_666_666);
        let gen2 = pacer.reconfigure_live(2200, 2480, 120);
        assert_eq!(gen2, 2);
        assert_eq!(pacer.vsync_period_ns, 8_333_333);
        let budget = pacer.on_choreographer_vsync(10_000_000, 18_333_333);
        assert_eq!(budget, 8_333_333);
    }
}
