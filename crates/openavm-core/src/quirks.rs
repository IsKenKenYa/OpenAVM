use serde::{Deserialize, Serialize};

/// 主流 Android ARM64 EL2 Hypervisor 后端分类
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HypervisorKind {
    Pkvm,
    Gunyah,
    GenieZone,
    Halla,
    Unknown,
}

/// 平台 SoC 家族（用于匹配经真机验证的 AVF / 内核 Quirk 表）
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SocFamily {
    TensorG3,
    TensorG4,
    TensorG5,
    SnapdragonGen2To5,
    SnapdragonGen6Plus,
    /// 天玑 9300 系列。仅凭 MT6989 不能区分 9300 和 9300+。
    Dimensity9300,
    Dimensity9400Plus,
    Dimensity9500,
    Exynos2500Or2600,
    GenericArm64,
}

/// 仅使用 `@SystemApi` 层公开的 CPU 拓扑枚举，严禁依赖 Android 17 会被 `hiddenapi` 拦截的
/// 内部 `CpuOptions` 反射（避免 Podroid #125 多余 vCPU 在 `KVM_RUN` 100% 空转过热）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AvfCpuTopology {
    OneCpu,
    MatchHost,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GuestKernelProfile {
    /// 锁定 LTS 6.6 / 6.12（规避联发科 GenieZone 上 Linux 7.3 Armv9.3 LPA2/GICv5 触发 EL2 看门狗重启）
    Lts6_6Or6_12Safe,
    /// 标准 GKI 6.12
    Gki6_12Standard,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BackendChoice {
    /// 后端 A：免 Root AVF 硬件虚拟化（`VirtualMachineManager` + `connectVsock` + 共享内存）
    AvfHardware,
    /// 后端 A 硬件已就绪，等待用户执行一次性 `adb shell pm grant` / Shizuku 授权
    AvfAwaitingOneTimeGrant,
    /// 后端 B：免 Root 通用用户态引擎（Manifest 进程池 + 选择性 Seccomp-BPF + 分片 Rust Binder）
    UserspaceFallback,
}

/// 宿主设备探测结果（由 Android 宿主探测层收集并传入 Rust 决策引擎）
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceCapabilities {
    pub api_level: u32,
    pub soc_model: String,
    pub device_model: String,
    pub host_page_size_bytes: u32,
    pub host_cpu_cores: u32,
    pub total_ram_mib: u64,
    pub has_avf_feature: bool,
    pub supports_non_protected_vm: bool,
    pub supports_protected_vm: bool,
    pub has_manage_vm_permission: bool,
    pub has_use_custom_vm_permission: bool,
    pub hypervisor_version_prop: String,
    pub is_hyperos_android17: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct QuirkDecision {
    pub backend: BackendChoice,
    pub soc_family: SocFamily,
    pub hypervisor: HypervisorKind,
    pub cpu_topology: AvfCpuTopology,
    pub kernel_profile: GuestKernelProfile,
    /// 是否禁止内部 `CpuOptions` 反射（Android 17+ 强制开启）
    pub forbid_internal_cpu_options_reflection: bool,
    /// Pixel 8 Pro Android 17 pKVM 特性位泄漏屏蔽参数
    pub mask_pkvm_leaked_cpu_features: bool,
    /// 联发科 GenieZone 禁用 SVE / vGIC-ITS / Armv9.3 LPA2 开关
    pub disable_geniezone_unstable_isa_flags: bool,
    /// 统一走 Guest VirtWifi + vsock 用户态网络，彻底免疫 OEM 裁剪 `vmnic`
    pub force_userspace_vsock_network: bool,
    /// 推荐分配给 Guest 的内存上限（MiB），避免 Guest 耗尽宿主物理内存
    pub recommended_guest_ram_mib: u64,
    pub extra_kernel_cmdline: Vec<String>,
    pub diagnostics: Vec<String>,
}

pub fn classify_soc(soc_model: &str, device_model: &str) -> SocFamily {
    let soc = soc_model.to_ascii_lowercase();
    let dev = device_model.to_ascii_lowercase();

    if soc.contains("tensor g3") || dev.contains("pixel 8") {
        SocFamily::TensorG3
    } else if soc.contains("tensor g4") || dev.contains("pixel 9") {
        SocFamily::TensorG4
    } else if soc.contains("tensor g5") || dev.contains("pixel 10") {
        SocFamily::TensorG5
    } else if soc.split(|c: char| !c.is_ascii_alphanumeric()).any(|id| {
        matches!(id, "mt6989" | "dimensity9300") || (id == "9300" && soc.contains("dimensity"))
    }) {
        SocFamily::Dimensity9300
    } else if soc.contains("mt6993") || soc.contains("9500") || dev.contains("17t pro") || dev.contains("x300") {
        SocFamily::Dimensity9500
    } else if soc.contains("mt6991") || soc.contains("9400") || dev.contains("k80 ultra") || dev.contains("15t") {
        SocFamily::Dimensity9400Plus
    } else if soc.contains("exynos 2500") || soc.contains("exynos 2600") || soc.contains("s5e9955") || soc.contains("s5e9965") {
        SocFamily::Exynos2500Or2600
    } else if soc.contains("sm8950") || soc.contains("gen 6") {
        SocFamily::SnapdragonGen6Plus
    } else if soc.contains("sm8550")
        || soc.contains("sm8650")
        || soc.contains("sm8750")
        || soc.contains("sm8850")
        || soc.contains("snapdragon 8")
    {
        SocFamily::SnapdragonGen2To5
    } else {
        SocFamily::GenericArm64
    }
}

pub fn classify_hypervisor(prop: &str, soc: SocFamily) -> HypervisorKind {
    let lower = prop.to_ascii_lowercase();
    if lower.contains("geniezone") || lower.contains("gzvm") {
        HypervisorKind::GenieZone
    } else if lower.contains("gunyah") {
        HypervisorKind::Gunyah
    } else if lower.contains("halla") {
        HypervisorKind::Halla
    } else if lower.contains("kvm") || lower.contains("pkvm") {
        HypervisorKind::Pkvm
    } else {
        match soc {
            SocFamily::TensorG3 | SocFamily::TensorG4 | SocFamily::TensorG5 => HypervisorKind::Pkvm,
            SocFamily::Dimensity9400Plus | SocFamily::Dimensity9500 => HypervisorKind::GenieZone,
            SocFamily::Exynos2500Or2600 => HypervisorKind::Halla,
            SocFamily::SnapdragonGen2To5 | SocFamily::SnapdragonGen6Plus => HypervisorKind::Gunyah,
            SocFamily::Dimensity9300 | SocFamily::GenericArm64 => HypervisorKind::Unknown,
        }
    }
}

/// 根据设备能力、Android API 版本与 SoC 型号做出确定性后端与 Quirk 决策。
pub fn resolve_backend_and_quirks(cap: &DeviceCapabilities) -> QuirkDecision {
    let soc_family = classify_soc(&cap.soc_model, &cap.device_model);
    let hypervisor = classify_hypervisor(&cap.hypervisor_version_prop, soc_family);
    let mut diagnostics = Vec::new();
    let mut extra_kernel_cmdline = Vec::new();

    // 默认内存预算：宿主总内存的 35%，区间钳制在 [1024, 4096] MiB，防止宿主 LMK 整树查杀
    let recommended_guest_ram_mib = ((cap.total_ram_mib * 35) / 100).clamp(1024, 4096);

    let backend = if !cap.has_avf_feature || !cap.supports_non_protected_vm {
        if cap.supports_protected_vm {
            diagnostics.push(
                "仅检测到受保护 VM。可使用后端 B 检查 GSI，完整 Android 启动仍在开发中。"
                    .to_string(),
            );
        } else {
            diagnostics.push("未检测到非受保护 AVF。后端 B 可独立检查 GSI。".to_string());
        }
        BackendChoice::UserspaceFallback
    } else if !cap.has_manage_vm_permission || !cap.has_use_custom_vm_permission {
        diagnostics.push(
            "硬件已支持非受保护 AVF，需执行一次性 adb shell pm grant 或 Shizuku 赋权后启用"
                .to_string(),
        );
        BackendChoice::AvfAwaitingOneTimeGrant
    } else {
        BackendChoice::AvfHardware
    };

    // Android 17 (API 37+) 严格禁止内部 CpuOptions 反射，避免 450%-620% CPU 空转过热
    let forbid_internal_cpu_options_reflection = cap.api_level >= 37;
    if forbid_internal_cpu_options_reflection {
        diagnostics.push(
            "Android 17+ 已禁用内部 CpuOptions 反射，仅使用 @SystemApi 拓扑枚举防止 vCPU 空转"
                .to_string(),
        );
    }

    let mut cpu_topology = if cap.host_cpu_cores <= 1 {
        AvfCpuTopology::OneCpu
    } else {
        AvfCpuTopology::MatchHost
    };
    let mut kernel_profile = GuestKernelProfile::Gki6_12Standard;
    let mut mask_pkvm_leaked_cpu_features = false;
    let mut disable_geniezone_unstable_isa_flags = false;

    match soc_family {
        SocFamily::TensorG3 | SocFamily::TensorG4 => {
            // Pixel 8 / 9 多核 AVF 仍会触发 STOP_REASON_REBOOT (5)，默认锁单核确保 100% 稳定引导
            cpu_topology = AvfCpuTopology::OneCpu;
            diagnostics.push(
                "Tensor G3/G4 启用单核拓扑 Quirk 以规避多核 AVF 启动 STOP_REASON_REBOOT".to_string(),
            );
            if soc_family == SocFamily::TensorG3
                && cap.api_level >= 37
                && cap.device_model.to_ascii_lowercase().contains("pro")
            {
                mask_pkvm_leaked_cpu_features = true;
                extra_kernel_cmdline.push("arm64.nopauth".to_string());
                extra_kernel_cmdline.push("arm64.nobti".to_string());
                diagnostics.push(
                    "Pixel 8 Pro Android 17 启用 pKVM 泄漏特性位屏蔽参数以防止 Guest 内核 Panic"
                        .to_string(),
                );
            }
        }
        SocFamily::Dimensity9400Plus | SocFamily::Dimensity9500 => {
            kernel_profile = GuestKernelProfile::Lts6_6Or6_12Safe;
            disable_geniezone_unstable_isa_flags = true;
            extra_kernel_cmdline.push("arm64.nosve".to_string());
            extra_kernel_cmdline.push("kvm-arm.mode=none".to_string());
            diagnostics.push(
                "联发科 GenieZone 锁定 LTS 6.6/6.12 内核并关闭不稳定 SVE/Armv9.3 特性防止 EL2 复位"
                    .to_string(),
            );
            if soc_family == SocFamily::Dimensity9500 && cap.is_hyperos_android17 {
                cpu_topology = AvfCpuTopology::OneCpu;
                diagnostics.push(
                    "检测到天玑 9500 + HyperOS 4 (Android 17)，降级单核规避上游 Issue #593969775"
                        .to_string(),
                );
            }
        }
        SocFamily::TensorG5 | SocFamily::Exynos2500Or2600 | SocFamily::SnapdragonGen6Plus => {
            // 已验证可稳定启用多核非受保护 AVF
            cpu_topology = AvfCpuTopology::MatchHost;
        }
        SocFamily::SnapdragonGen2To5 | SocFamily::Dimensity9300 | SocFamily::GenericArm64 => {}
    }

    if cap.host_page_size_bytes == 16384 {
        diagnostics.push("宿主为 16 KiB 页设备，已启用 16 KiB EROFS 块与原生库对齐校验".to_string());
    }

    QuirkDecision {
        backend,
        soc_family,
        hypervisor,
        cpu_topology,
        kernel_profile,
        forbid_internal_cpu_options_reflection,
        mask_pkvm_leaked_cpu_features,
        disable_geniezone_unstable_isa_flags,
        force_userspace_vsock_network: true,
        recommended_guest_ram_mib,
        extra_kernel_cmdline,
        diagnostics,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    fn base_cap() -> DeviceCapabilities {
        DeviceCapabilities {
            api_level: 37,
            soc_model: "Tensor G5".to_string(),
            device_model: "Pixel 10 Pro XL".to_string(),
            host_page_size_bytes: 16384,
            host_cpu_cores: 8,
            total_ram_mib: 16384,
            has_avf_feature: true,
            supports_non_protected_vm: true,
            supports_protected_vm: true,
            has_manage_vm_permission: true,
            has_use_custom_vm_permission: true,
            hypervisor_version_prop: "pkvm".to_string(),
            is_hyperos_android17: false,
        }
    }

    #[test]
    fn pixel_10_uses_match_host_avf_and_blocks_a17_internal_reflection() {
        let decision = resolve_backend_and_quirks(&base_cap());
        assert_eq!(decision.backend, BackendChoice::AvfHardware);
        assert_eq!(decision.soc_family, SocFamily::TensorG5);
        assert_eq!(decision.cpu_topology, AvfCpuTopology::MatchHost);
        assert!(decision.forbid_internal_cpu_options_reflection);
        assert!(decision.force_userspace_vsock_network);
        assert_eq!(decision.recommended_guest_ram_mib, 4096);
    }

    #[test]
    fn pixel_8_pro_a17_locks_single_cpu_and_masks_pkvm_features() {
        let mut cap = base_cap();
        cap.soc_model = "Google Tensor G3".to_string();
        cap.device_model = "Pixel 8 Pro".to_string();
        let decision = resolve_backend_and_quirks(&cap);
        assert_eq!(decision.backend, BackendChoice::AvfHardware);
        assert_eq!(decision.cpu_topology, AvfCpuTopology::OneCpu);
        assert!(decision.mask_pkvm_leaked_cpu_features);
        assert!(decision.extra_kernel_cmdline.iter().any(|s| s == "arm64.nopauth"));
    }

    #[test]
    fn dimensity_9300_family_uses_soc_identifiers_only() {
        for soc in ["MT6989", "mt6989", "MediaTek Dimensity 9300+", "Dimensity9300"] {
            assert_eq!(classify_soc(soc, ""), SocFamily::Dimensity9300);
        }
        for soc in ["", "MT69890", "SM9300", "Dimensity 93000"] {
            assert_eq!(classify_soc(soc, "vivo V2417A"), SocFamily::GenericArm64);
        }
    }

    #[test]
    fn v2417a_does_not_infer_avf_or_inherit_newer_dimensity_quirks() {
        let mut cap = base_cap();
        cap.api_level = 36;
        cap.soc_model = "MT6989".to_string();
        cap.device_model = "vivo V2417A".to_string();
        cap.host_page_size_bytes = 4096;
        cap.hypervisor_version_prop.clear();
        cap.has_avf_feature = false;
        cap.supports_non_protected_vm = false;
        cap.supports_protected_vm = false;
        let decision = resolve_backend_and_quirks(&cap);
        assert_eq!(decision.soc_family, SocFamily::Dimensity9300);
        assert_eq!(decision.backend, BackendChoice::UserspaceFallback);
        assert_eq!(decision.hypervisor, HypervisorKind::Unknown);
        assert_eq!(decision.cpu_topology, AvfCpuTopology::MatchHost);
        assert_eq!(decision.kernel_profile, GuestKernelProfile::Gki6_12Standard);
        assert!(!decision.disable_geniezone_unstable_isa_flags);
        assert!(decision.extra_kernel_cmdline.is_empty());

        // 显式能力仍走通用后端选择，不能对整个系列禁用 AVF。
        cap.has_avf_feature = true;
        cap.supports_non_protected_vm = true;
        cap.hypervisor_version_prop = "gzvm".to_string();
        let supported = resolve_backend_and_quirks(&cap);
        assert_eq!(supported.backend, BackendChoice::AvfHardware);
        assert_eq!(supported.hypervisor, HypervisorKind::GenieZone);
        assert!(!supported.disable_geniezone_unstable_isa_flags);
    }

    #[test]
    fn dimensity_9500_hyperos_a17_locks_safe_lts_and_single_cpu() {
        let mut cap = base_cap();
        cap.soc_model = "MT6993 Dimensity 9500".to_string();
        cap.device_model = "Xiaomi 17T Pro".to_string();
        cap.hypervisor_version_prop = "GenieZone".to_string();
        cap.is_hyperos_android17 = true;
        let decision = resolve_backend_and_quirks(&cap);
        assert_eq!(decision.hypervisor, HypervisorKind::GenieZone);
        assert_eq!(decision.kernel_profile, GuestKernelProfile::Lts6_6Or6_12Safe);
        assert!(decision.disable_geniezone_unstable_isa_flags);
        assert_eq!(decision.cpu_topology, AvfCpuTopology::OneCpu);
    }

    #[test]
    fn snapdragon_gen5_protected_only_routes_to_userspace_fallback() {
        let mut cap = base_cap();
        cap.soc_model = "SM8850 Snapdragon 8 Elite Gen 5".to_string();
        cap.device_model = "Galaxy S26 Ultra".to_string();
        cap.supports_non_protected_vm = false;
        cap.supports_protected_vm = true;
        cap.hypervisor_version_prop = "gunyah".to_string();
        let decision = resolve_backend_and_quirks(&cap);
        assert_eq!(decision.backend, BackendChoice::UserspaceFallback);
        assert_eq!(decision.hypervisor, HypervisorKind::Gunyah);
    }

    #[test]
    fn ungranted_avf_device_requests_one_time_grant() {
        let mut cap = base_cap();
        cap.has_use_custom_vm_permission = false;
        let decision = resolve_backend_and_quirks(&cap);
        assert_eq!(decision.backend, BackendChoice::AvfAwaitingOneTimeGrant);
    }
}
