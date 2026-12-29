use crate::quirks::{AvfCpuTopology, BackendChoice, GuestKernelProfile, QuirkDecision};
use openavm_protocol::ChannelId;
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// AVF 客户机监听、宿主机通过 `VirtualMachine.connectVsock(port)` 主动出站连接的端口表。
/// 全程不依赖宿主 `AF_VSOCK` listen（受 `untrusted_app` SELinux 禁止）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct VsockPortMap {
    pub control_port: u32,
    pub display_port: u32,
    pub audio_port: u32,
    pub input_port: u32,
    pub network_port: u32,
    pub storage_9p_port: u32,
    pub adb_port: u32,
}

impl VsockPortMap {
    /// 按逻辑通道解析对应的客户机监听 Vsock 端口
    pub const fn port_for(&self, channel: ChannelId) -> u32 {
        match channel {
            ChannelId::Control => self.control_port,
            ChannelId::Display => self.display_port,
            ChannelId::Audio => self.audio_port,
            ChannelId::Input => self.input_port,
            ChannelId::Network => self.network_port,
            ChannelId::Storage => self.storage_9p_port,
            ChannelId::Sensors => self.control_port,
            ChannelId::Camera => self.display_port,
        }
    }
}

impl Default for VsockPortMap {
    fn default() -> Self {
        Self {
            control_port: 5500,
            display_port: 5501,
            audio_port: 5502,
            input_port: 5503,
            network_port: 5504,
            storage_9p_port: 5505,
            adb_port: 5555,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AvfDiskSpec {
    pub label: String,
    pub path: String,
    pub writable: bool,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum AvfConfigError {
    #[error("当前设备或权限状态不满足后端 A 启动条件: {0:?}")]
    BackendUnavailable(BackendChoice),
    #[error("必填启动镜像路径为空: {0}")]
    MissingImage(&'static str),
    #[error("Guest 内存配置超出安全范围: {0} MiB（允许区间 512..=8192 MiB）")]
    InvalidMemoryMib(u64),
    #[error("显示分辨率非法: {width}x{height}@{refresh_hz}Hz")]
    InvalidDisplay {
        width: u32,
        height: u32,
        refresh_hz: u32,
    },
    #[error("只读系统或 Vendor 分区禁止以可写模式挂载: {0}")]
    ReadOnlyPartitionMarkedWritable(String),
    #[error("内核镜像档位不匹配当前 SoC 安全要求: 必需 {required:?}，实际提供 {provided:?}")]
    KernelProfileMismatch {
        required: GuestKernelProfile,
        provided: GuestKernelProfile,
    },
}

/// 交付给 Android 宿主 `VirtualMachineManager` / `VirtualMachineCustomImageConfig` 的确定性启动规格。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AvfLaunchSpec {
    pub vm_name: String,
    pub protected_vm: bool,
    pub cpu_topology: AvfCpuTopology,
    pub forbid_internal_cpu_options_reflection: bool,
    pub memory_mib: u64,
    pub kernel_path: String,
    pub initrd_path: String,
    pub disks: Vec<AvfDiskSpec>,
    pub kernel_cmdline: String,
    pub display_width: u32,
    pub display_height: u32,
    pub display_dpi: u32,
    pub target_refresh_hz: u32,
    pub vsock_ports: VsockPortMap,
    /// 明确关闭系统内置 `crosvm_vu_snd` 与 `vmnic` 网络，统一经 vsock 与共享内存提供外设能力
    pub enable_system_avf_network: bool,
    pub enable_system_avf_display: bool,
}

#[derive(Debug, Clone)]
pub struct AvfLaunchSpecBuilder {
    vm_name: String,
    kernel_path: String,
    kernel_profile: Option<GuestKernelProfile>,
    initrd_path: String,
    system_gsi_path: String,
    vendor_erofs_path: String,
    userdata_path: String,
    memory_mib: Option<u64>,
    display_width: u32,
    display_height: u32,
    display_dpi: u32,
    target_refresh_hz: u32,
    vsock_ports: VsockPortMap,
}

impl AvfLaunchSpecBuilder {
    pub fn new(vm_name: impl Into<String>) -> Self {
        Self {
            vm_name: vm_name.into(),
            kernel_path: String::new(),
            kernel_profile: None,
            initrd_path: String::new(),
            system_gsi_path: String::new(),
            vendor_erofs_path: String::new(),
            userdata_path: String::new(),
            memory_mib: None,
            display_width: 1080,
            display_height: 2400,
            display_dpi: 420,
            target_refresh_hz: 60,
            vsock_ports: VsockPortMap::default(),
        }
    }

    pub fn kernel(mut self, path: impl Into<String>) -> Self {
        self.kernel_path = path.into();
        self
    }

    pub fn kernel_profile(mut self, profile: GuestKernelProfile) -> Self {
        self.kernel_profile = Some(profile);
        self
    }

    pub fn initrd(mut self, path: impl Into<String>) -> Self {
        self.initrd_path = path.into();
        self
    }

    pub fn system_gsi(mut self, path: impl Into<String>) -> Self {
        self.system_gsi_path = path.into();
        self
    }

    pub fn vendor_erofs(mut self, path: impl Into<String>) -> Self {
        self.vendor_erofs_path = path.into();
        self
    }

    pub fn userdata(mut self, path: impl Into<String>) -> Self {
        self.userdata_path = path.into();
        self
    }

    pub fn memory_mib(mut self, mib: u64) -> Self {
        self.memory_mib = Some(mib);
        self
    }

    pub fn display(mut self, width: u32, height: u32, dpi: u32, refresh_hz: u32) -> Self {
        self.display_width = width;
        self.display_height = height;
        self.display_dpi = dpi;
        self.target_refresh_hz = refresh_hz;
        self
    }

    pub fn build(self, quirk: &QuirkDecision) -> Result<AvfLaunchSpec, AvfConfigError> {
        if quirk.backend != BackendChoice::AvfHardware {
            return Err(AvfConfigError::BackendUnavailable(quirk.backend));
        }
        if self.vm_name.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("vm_name"));
        }
        if self.kernel_path.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("kernel_path"));
        }
        if self.initrd_path.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("initrd_path"));
        }
        if self.system_gsi_path.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("system_gsi_path"));
        }
        if self.vendor_erofs_path.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("vendor_erofs_path"));
        }
        if self.userdata_path.trim().is_empty() {
            return Err(AvfConfigError::MissingImage("userdata_path"));
        }
        // 联发科 GenieZone 等要求安全 LTS 6.6/6.12 档位时，强校验提供的内核档位防止触发 EL2 看门狗复位
        if quirk.kernel_profile == GuestKernelProfile::Lts6_6Or6_12Safe {
            match self.kernel_profile {
                Some(GuestKernelProfile::Lts6_6Or6_12Safe) => {}
                Some(other) => {
                    return Err(AvfConfigError::KernelProfileMismatch {
                        required: GuestKernelProfile::Lts6_6Or6_12Safe,
                        provided: other,
                    });
                }
                None => {
                    return Err(AvfConfigError::MissingImage("verified_lts_kernel_profile"));
                }
            }
        }

        let memory_mib = self.memory_mib.unwrap_or(quirk.recommended_guest_ram_mib);
        if !(512..=8192).contains(&memory_mib) {
            return Err(AvfConfigError::InvalidMemoryMib(memory_mib));
        }
        if self.display_width < 320
            || self.display_height < 320
            || !(30..=144).contains(&self.target_refresh_hz)
        {
            return Err(AvfConfigError::InvalidDisplay {
                width: self.display_width,
                height: self.display_height,
                refresh_hz: self.target_refresh_hz,
            });
        }

        let disks = vec![
            AvfDiskSpec {
                label: "system".to_string(),
                path: self.system_gsi_path,
                writable: false,
            },
            AvfDiskSpec {
                label: "vendor".to_string(),
                path: self.vendor_erofs_path,
                writable: false,
            },
            AvfDiskSpec {
                label: "userdata".to_string(),
                path: self.userdata_path,
                writable: true,
            },
        ];

        // 构造面向未修改 Android 15-17 GSI 的确定性内核命令行
        let mut cmdline_parts = vec![
            "console=hvc0".to_string(),
            "androidboot.hardware=openavm".to_string(),
            "androidboot.selinux=permissive".to_string(),
            "androidboot.verifiedbootstate=orange".to_string(),
            "androidboot.vbmeta.device_state=unlocked".to_string(),
            "androidboot.fstab_suffix=virt".to_string(),
            "androidboot.boot_devices=pci0000:00/0000:00:01.0".to_string(),
            "mac80211_hwsim.radios=2".to_string(),
            format!(
                "androidboot.openavm.vsock_ctrl={} openavm.vsock_disp={} openavm.vsock_audio={} openavm.vsock_net={}",
                self.vsock_ports.control_port,
                self.vsock_ports.display_port,
                self.vsock_ports.audio_port,
                self.vsock_ports.network_port
            ),
            format!(
                "openavm.display={}x{}@{}dpi:{}hz",
                self.display_width, self.display_height, self.display_dpi, self.target_refresh_hz
            ),
        ];
        for arg in &quirk.extra_kernel_cmdline {
            cmdline_parts.push(arg.clone());
        }

        Ok(AvfLaunchSpec {
            vm_name: self.vm_name,
            protected_vm: false,
            cpu_topology: quirk.cpu_topology,
            forbid_internal_cpu_options_reflection: quirk.forbid_internal_cpu_options_reflection,
            memory_mib,
            kernel_path: self.kernel_path,
            initrd_path: self.initrd_path,
            disks,
            kernel_cmdline: cmdline_parts.join(" "),
            display_width: self.display_width,
            display_height: self.display_height,
            display_dpi: self.display_dpi,
            target_refresh_hz: self.target_refresh_hz,
            vsock_ports: self.vsock_ports,
            enable_system_avf_network: false,
            enable_system_avf_display: false,
        })
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;
    use crate::quirks::{DeviceCapabilities, resolve_backend_and_quirks};

    fn ready_quirk() -> QuirkDecision {
        resolve_backend_and_quirks(&DeviceCapabilities {
            api_level: 37,
            soc_model: "Tensor G5".to_string(),
            device_model: "Pixel 10 Pro".to_string(),
            host_page_size_bytes: 16384,
            host_cpu_cores: 8,
            total_ram_mib: 12288,
            has_avf_feature: true,
            supports_non_protected_vm: true,
            supports_protected_vm: true,
            has_manage_vm_permission: true,
            has_use_custom_vm_permission: true,
            hypervisor_version_prop: "pkvm".to_string(),
            is_hyperos_android17: false,
        })
    }

    #[test]
    fn builds_valid_non_protected_avf_spec_with_readonly_base_disks() {
        let quirk = ready_quirk();
        let spec = AvfLaunchSpecBuilder::new("android16-dev")
            .kernel("/data/user/0/org.openavm/files/kernel-6.12")
            .initrd("/data/user/0/org.openavm/files/initramfs.img")
            .system_gsi("/data/user/0/org.openavm/files/gsi-a16.img")
            .vendor_erofs("/data/user/0/org.openavm/files/vendor-min.erofs")
            .userdata("/data/user/0/org.openavm/files/instances/1/userdata.img")
            .display(1080, 2400, 420, 120)
            .build(&quirk)
            .unwrap();

        assert!(!spec.protected_vm);
        assert!(!spec.enable_system_avf_network);
        assert!(!spec.enable_system_avf_display);
        assert!(spec.forbid_internal_cpu_options_reflection);
        assert_eq!(spec.disks.len(), 3);
        assert!(!spec.disks[0].writable);
        assert!(!spec.disks[1].writable);
        assert!(spec.disks[2].writable);
        assert!(spec.kernel_cmdline.contains("mac80211_hwsim.radios=2"));
        let port_arg = format!(
            "androidboot.openavm.vsock_ctrl={}",
            spec.vsock_ports.control_port
        );
        assert!(
            spec.kernel_cmdline
                .split_ascii_whitespace()
                .any(|arg| arg == port_arg)
        );
    }

    #[test]
    fn rejects_unready_backend_and_missing_images() {
        let mut quirk = ready_quirk();
        quirk.backend = BackendChoice::AvfAwaitingOneTimeGrant;
        assert_eq!(
            AvfLaunchSpecBuilder::new("vm1").build(&quirk),
            Err(AvfConfigError::BackendUnavailable(
                BackendChoice::AvfAwaitingOneTimeGrant
            ))
        );

        let quirk_ok = ready_quirk();
        assert_eq!(
            AvfLaunchSpecBuilder::new("vm1").build(&quirk_ok),
            Err(AvfConfigError::MissingImage("kernel_path"))
        );

        // 联发科 GenieZone 强制要求已校验的 LTS 6.6/6.12 内核档位
        let mut mtk_quirk = ready_quirk();
        mtk_quirk.kernel_profile = GuestKernelProfile::Lts6_6Or6_12Safe;
        let mismatch = AvfLaunchSpecBuilder::new("vm-mtk")
            .kernel("/data/kernel-7.3")
            .kernel_profile(GuestKernelProfile::Gki6_12Standard)
            .initrd("/data/initrd")
            .system_gsi("/data/gsi.img")
            .vendor_erofs("/data/vendor.erofs")
            .userdata("/data/userdata.img")
            .build(&mtk_quirk);
        assert_eq!(
            mismatch,
            Err(AvfConfigError::KernelProfileMismatch {
                required: GuestKernelProfile::Lts6_6Or6_12Safe,
                provided: GuestKernelProfile::Gki6_12Standard,
            })
        );
    }
}
