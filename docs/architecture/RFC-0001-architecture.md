# RFC-0001：高性能高稳定性开源 Android-in-Android 虚拟机总体架构规范

> 状态：架构草案。后端 B 为最高开发优先级，保留后端 A。请以[后端 B 实施记录](userspace.md)区分原型能力与下文的长期设计。
> 更新日期：2026-12-26
> OpenAVM 自有代码使用 **AGPL-3.0-only**。第三方模块保留各自许可证。
> 目标环境：ARM64 Android 14–17 宿主机（原生支持 4 KiB 与 16 KiB 内存页），运行未修改上游 AOSP Android 15–17 GSI 镜像

## 1. 设计目标与工程约束

1. **高性能**：
   - 支持非受保护 AVF 硬件虚拟化的真机，计算与编译吞吐接近原生（较传统用户态模拟提速约 10 倍）。
   - 免 Root 通用真机绕开全量指令翻译与无差别系统调用转发，热路径系统调用直通宿主内核。
   - 显示与图形链路支持 60–120 Hz 可变刷新率与零像素读回合成，音频桥接端到端延迟控制在 20 ms 级别，冷启动目标 5 秒以内。
2. **高稳定性**：
   - 宿主应用保持源码公开、无壳、无 `ActivityThread` 隐藏反射；UI 生命周期变更、折叠屏展开与画中画切换通过离屏 `SurfaceControl.reparent()` 热重绑完成，绝不重启虚拟机。
   - 渲染异常、外设异常与 Guest 进程崩溃按进程边界隔离并自动恢复，不牵连宿主进程。
   - 主动治理内存与后台查杀，规避 Android 12–17 Phantom Process Killer（32 子进程上限）及宿主 OOM 整树终止。
3. **主路径极简与确定性**：
   - 宿主应用、控制面、GPU 管线、最小虚拟 Vendor 镜像、外设桥接与存储引擎全部统一为后端无关协议。
   - 启动时通过探测状态机选择唯一确定性执行后端，不堆叠多级静默回退链。

---

## 2. 总体架构拓扑

```mermaid
flowchart TD
    subgraph Host["Android 宿主空间 (untrusted_app, Kotlin + Rust)"]
        UI["UI 进程 (Jetpack Compose + SurfaceView + SAF 导入)"]
        Sup[":vm_supervisor 子收割进程 (PR_SET_CHILD_SUBREAPER + ProcessMonitor)"]
        Comp[":gpu_compositor 独立合成进程 (ASurfaceTransaction + AChoreographer VRR)"]
        Kumquat["Kumquat UDS 路由 + Broccolini 按进程隔离渲染 Worker (Rust + gfxstream Vulkan)"]
        Ctrl["控制面与外设桥接 (Rust: rsbinder::rpc / Oboe SPSC / CameraX AHB / Userspace Netstack / 9p-FUSE)"]
        MemGov["内存治理 (/proc/meminfo 一阶导数 + pidfd 用户态 lmkd)"]
    end

    subgraph Backends["统一执行后端接口 (VmBackend)"]
        AVF["后端 A: 硬件虚拟化 AVF / pKVM / Gunyah / GenieZone / Halla (crosvm + LTS 6.6/6.12 内核)"]
        User["后端 B: 通用免 Root 用户态引擎 (Manifest Zygote 进程池 + 选择性 Seccomp-BPF + 分片 Rust Binder)"]
    end

    subgraph Guest["未修改上游 AOSP 15–17 GSI + 最小虚拟 Vendor EROFS"]
        Kernel["Guest 内核 / Rust 虚拟子系统 (selinuxfs / dma_heap / VirtWifi / Binder)"]
        HAL["7 项核心 AIDL 虚拟 HAL (IMapper5 / IAllocator2 / IComposer3 / KeyMint / Gatekeeper / Health / Audio)"]
        GFX["Guest ANGLE (GLES -> Vulkan) + gfxstream-vulkan + Codec2 透传"]
    end

    UI --> Sup
    UI --> Comp
    Sup --> Ctrl
    Sup --> MemGov
    Sup --> AVF
    Sup --> User
    Comp <-->|"AHardwareBuffer + VK_QUEUE_FAMILY_FOREIGN_EXT + Sync FD"| Kumquat
    AVF <-->|"connectVsock() + 共享内存环"| Ctrl
    AVF <-->|"共享内存 + vsock"| Kumquat
    User <-->|"AF_UNIX + SCM_RIGHTS + memfd"| Ctrl
    User <-->|"AF_UNIX SOCK_SEQPACKET + SCM_RIGHTS"| Kumquat
    AVF --> Kernel
    User --> Kernel
    Kernel --> HAL
    HAL --> GFX
```

---

## 3. 双后端执行引擎规格

### 3.1 后端 A：硬件虚拟化后端（AVF / pKVM / Gunyah / GenieZone / Halla）

面向支持 `CAPABILITY_NON_PROTECTED_VM`（`ro.boot.hypervisor.vm.supported=1`）的 Android 15–17 真机（如 Pixel 7–10、Exynos 2500/2600、天玑 9400+/9500、骁龙 8 Elite Gen 6 等）。

| 设计维度 | 确定性规范 | 规避的真实故障 |
| --- | --- | --- |
| 权限获取 | 应用 Manifest 声明 `MANAGE_VIRTUAL_MACHINE` 与 `USE_CUSTOM_VIRTUAL_MACHINE`，引导用户经电脑 ADB 或本机 Shizuku 执行一次性 `pm grant`（跨重启持久化）；全程在应用自身 UID 上下文通过 `VirtualMachineManager` 拉起 VM | 规避 `crosvm.te` 对 `/dev/kvm` 的 `neverallow` 封锁、规避 `shell.te` 对 `virtualization_service` 的查找禁止、消除常驻 Shizuku 与重启重配对依赖 |
| Android 17 Hidden API 防护 | 严格只使用 `@SystemApi` 层的 `setCpuTopology(CPU_TOPOLOGY_MATCH_HOST / CPU_TOPOLOGY_ONE_CPU)`，或在一次性授权阶段同步配置 `hidden_api_blacklist_exemptions`；严禁依赖静默降级的 `CpuOptions` 内部 AIDL 反射 | 根除 Android 17（API 37）反射被拦截后多余 vCPU 在 `KVM_RUN` 内核态 100% 空转、整机 CPU 飙升至 450%–620% 与 60°C 过热问题（Podroid #125） |
| 平台 Quirk 表 | 按 SoC 型号与 Android 版本静态查表：(1) Pixel 8/9（Tensor G3/G4）锁定单核 `1 vCPU` 防多核启动 `STOP_REASON_REBOOT`；(2) Pixel 8 Pro Android 17 在 Guest 内核屏蔽 pKVM 泄漏特性位；(3) 联发科 GenieZone（天玑 9500）强制锁定 **LTS 6.6 / 6.12** Guest 内核，禁用 Armv9.3 LPA2/GICv5 与异常 SVE/vGIC-ITS 参数 | 规避 Tensor 多核启动随机退出、Pixel 8 Pro 特性位 Panic、天玑 9500 击穿 EL2 触发 21 秒硬件看门狗重启及 HyperOS 4 单核内核态无限循环（Google Issue #593969775） |
| 绕过 SELinux 受限服务 | 不调用被 `vmlauncher_app` 域锁定的 `IVirtualizationServiceInternal` / `ICrosvmAndroidDisplayService`，不依赖受限 `vmnic` TAP 网桥与 `crosvm_vu_snd`；全部由 Guest 监听 `AF_VSOCK`，宿主调用 `VirtualMachine.connectVsock(port)` 主动出站建立多路复用通道，辅以共享内存区承载帧缓冲与音频环 | 彻底免受 `untrusted_app` SELinux 拦截与 OEM 裁剪 `vmnic` 网络配置的影响 |
| 引导完整 Android GSI | 打包极简 GKI 6.6/6.12 内核 + 定制 `initramfs.img`（`virtio_pci`、`virtio_blk`、`virtio_vsock`、`virtio_gpu`、`mac80211_hwsim`、`dma_heap`），关闭 `vbmeta` 校验；在 Guest 内核内原生提供 `selinuxfs` 与原生 Binder，实现宿主机零 SELinux 依赖 | 兼容 Android 17 移除旧 ION 分配器（强制 `/dev/dma_heap/`）与 `first_stage_mount_android` 分离变更 |

### 3.2 后端 B：通用免 Root 用户态混合引擎

当前主测机为无线 ADB 连接的 V2417A（MT6989、4 KiB 页）。解释器实验验证了特定启动阶段和受限的跨进程 Binder 服务。另一路可选 Debug 构建复用 AppOS 的 ARM64 原生加载器和用户态内核，在同一份未修改的 Android 17 GSI 上完成 44 个 APEX 激活、Launcher3 交互、单个验收应用安装与重启后数据读回。下表的通用原生执行、进程池与完整 Binder 能力仍是目标。见[真机验证范围](native-arm64.md#桌面应用与持久化验收)。

面向尚不支持非受保护 AVF 的主流真机（如骁龙 8 Gen 2 / 3 / Elite / Gen 5 及未做 ADB 授权的普通用户），规避单一方案的致命缺陷（ARM64 GKI 5.15–6.12 无 SUD、上游 gVisor 缺 ARM64 指令热补丁与 16 KiB 页支持、ARM64 UML 存在 10.8 倍损耗）。

| 设计维度 | 确定性规范 | 解决的核心痛点 |
| --- | --- | --- |
| Manifest Zygote 进程池 | 在 `AndroidManifest.xml` 静态声明隔离托管进程槽位（`:vproc0`..`:vprocN`），由宿主调度器按需复用进程槽承载 Guest 进程，并将全部虚拟 HAL 合并进单一多线程 VMM 进程 | 托管进程归属标准 Android 应用进程，绕过 Android 12–17 `max_phantom_processes=32` 后台子进程查杀 |
| 位图缓存友好型选择性 Seccomp-BPF | 静态无标准库跳板 ELF 链接至固定地址窗口，cBPF 过滤器以紧凑位图查表仅拦截路径、UID/GID、`ioctl`、`execve`、`socket`/`bpf`/`madvise` 等必需系统调用，窗口内与非虚拟化热路径直接放行至宿主内核 | 避免 ARM64 每次系统调用陷入跨进程切换，保持近原生计算性能并原生兼容 4 KiB 与 16 KiB 内存页 |
| GKI 6.1–6.12 内核陷阱防护 | (1) 通过放行窗口内匿名可执行跳板页执行 `MADV_DONTNEED`，规避宿主内核长路径触发 `madvise_vma_pad_pages` 崩溃；(2) 处理 `process_madvise` `EPERM`；(3) 全量原生库编译强制指定 `-Wl,-z,max-page-size=16384`，防范 16 KiB `GNU_RELRO` 越界 | 消除不同 GKI 小版本内核及 16 KiB 设备上的随机崩溃与启动中止 |
| Rust 虚拟内核子系统 | 借鉴 Fuchsia Starnix（BSD-3-Clause）架构思路，以 Rust 实现内存安全的虚拟 VFS、`/proc/meminfo` 动态视图、虚拟 `/sys/fs/selinux` 最小状态、`/dev/ashmem`→`memfd` 适配与分片用户态 Binder | 许可证完全宽松兼容（Apache-2.0 / BSD-3-Clause），杜绝 C/C++ 字符串路径拼接与内存越界漏洞 |

### 3.3 32 位应用兼容策略（纯 64 位 ARMv9 SoC）

针对移除 AArch32 EL0 的旗舰芯片（骁龙 8 Gen 3 / Elite、天玑 9300+ 等），排除方向不符的 `Box32`/`FEX` 及闭源不可再分发的 `Tango`/`libndk_translation`：

- **可立即交付插件路径**：构建高位加载、`guest_base == 0` 恒等地址映射并补齐 Binder Protocol 8 与 Virtio-GPU `ioctl` 透传的 `qemu-arm` 进程外独立插件（按上游 GPL-2.0 条款独立分发）；同时启用 `dalvik.vm.dex2oat64.enabled=true` 跨架构编译与 `zygote_secondary` 惰性预加载，消除 32 位启动阻塞。
- **长期原生路径**：基于 AOSP `berberis` 与 `native_bridge_support`（Apache-2.0）构建进程内 ARM32 NativeBridge。

---

## 4. 图形、显示与视频硬解管线（120 FPS 零读回）

```mermaid
sequenceDiagram
    participant App as Guest App (GLES / Vulkan)
    participant ANGLE as Guest ANGLE + gfxstream Vulkan ICD
    participant Kumquat as Host Kumquat Router
    participant Worker as Broccolini 隔离渲染进程 (gfxstream Vulkan)
    participant Comp as :gpu_compositor (ASurfaceTransaction)
    participant Choreo as Host AChoreographer (VRR)

    Choreo->>Comp: postVsyncCallback (60/90/120 Hz)
    Comp->>ANGLE: HWC3 VSync 节拍
    App->>ANGLE: GLES / Vulkan 绘制调用
    ANGLE->>Kumquat: 仅 RUTABAGA_CAPSET_GFXSTREAM_VULKAN (GuestVulkanOnly)
    Kumquat->>Worker: 按 Guest 进程路由至独立 Worker
    Worker->>Comp: AHardwareBuffer + VK_QUEUE_FAMILY_FOREIGN_EXT + 硬件 Sync FD
    Comp->>Comp: ASurfaceTransaction 零拷贝提交（无像素读回）
```

1. **单开 Vulkan 路径（`GuestVulkanOnly`）**：Guest 侧采用 ANGLE 将 OpenGL ES 统一翻译至 Vulkan，跨边界严格单开 `RUTABAGA_CAPSET_GFXSTREAM_VULKAN`（参考 `google/gfxstream#201`，消除同步 Fence 等待与像素读回后在 6 核 ARM 宿主上吞吐提升 3.9 倍）。
2. **进程级渲染故障隔离**：改造 `rutabaga_gfx` Kumquat（BSD-3-Clause / MIT），按 Guest 进程派生独立 `Broccolini` 渲染工作进程；结合 `graphicsDriverLock()` 串行化 `vkDestroyDevice` 竞态，任一 Guest 应用触发 `VK_ERROR_DEVICE_LOST` 时仅回收该 Worker 与悬空 Fence 并重建上下文，不牵连其他应用、合成器与宿主。
3. **跨进程零拷贝与移动 GPU 压缩格式适配**：宿主分配 `AHardwareBuffer` 并经 `VK_ANDROID_external_memory_android_hardware_buffer` 绑定，使用 `VK_QUEUE_FAMILY_FOREIGN_EXT` 显式所有权移交与硬件 Sync FD 传递至独立 `:gpu_compositor` 进程由 `ASurfaceTransaction` 合成；内置 Adreno UBWC、Mali/Immortalis AFBC、Xclipse DCC、PowerVR PVRIC 布局与 `udmabuf` 非一致缓存适配。
4. **VRR 帧调度与无黑屏热切分辨率**：宿主通过 `AChoreographer_postVsyncCallback` 实时驱动 Guest HWC3（`IComposer3`）刷新周期；屏幕旋转、分屏、折叠屏展开时通过 HWC3 热插拔 / 活动配置切换配合离屏 `SurfaceControl.reparent()` 完成无黑屏无缝重绑。
5. **硬件视频编解码直通**：在 Guest 侧提供轻量自定义 Codec2 组件，将压缩码流与格式参数经控制通道送至宿主 `AMediaCodec` 解码，解码输出直接进入共享 `AHardwareBuffer` 零拷贝回传显示。

---

## 5. 最小虚拟 Vendor EROFS 与 7 项核心 AIDL HAL

为保证未修改上游 AOSP Android 15 / 16 / 17 GSI 在 5 秒内可靠启动：

1. **虚拟 Vendor 裁剪规范**：
   - 彻底剥离废弃的 VNDK 属性与旧版 Android 8–10 HIDL 兼容层；遵循 Android 15–17 FCM 矩阵与 `/metadata/aconfig` 规范；所有原生产物满足 16 KiB ELF 页面 boundary（`-Wl,-z,max-page-size=16384`）；不依赖已废弃的扁平化 APEX 路径。
   - 仅声明并实现 **7 项核心虚拟 AIDL HAL**（裁剪非必需硬件 feature XML 避免 `system_server` Watchdog 阻塞）：
     1. `IMapper` 5.0（Stable-C）
     2. `IAllocator` v2（Gralloc5）
     3. `IComposer3` v3/v4（虚拟 HWC3）
     4. `IKeyMintDevice` v3/v4（纯软件加密实现）
     5. `IGatekeeper`（软件验证）
     6. `IHealth`（映射宿主电量与充电状态）
     7. `IAudio`（Primary AIDL HAL，对接 64B 隔离 SPSC 音频环）
   - 外设扩展 HAL（`Sensors`、`Camera2`、`GNSS`）按需通过控制面异步桥接宿主 `SensorManager`、`CameraX` 与 `LocationManager`。
2. **EROFS 镜像与存储引擎**：
   - 基于 `erofs-utils`（MIT 路径）通过公开可复现脚本构建只读系统/Vendor EROFS 镜像：固定输出 LZ4 + `LZ4_0PADDING` 原地解压、32B 紧凑 inode、内联 SELinux xattr、16 KiB 块配置、`--compress-hints` 跳过 `.apk` 压缩。
   - 每实例独占可写 `userdata` 稀疏/CoW 覆盖层与状态机快照（严格按 `Guest → Host` 挂起与 `Host → Guest` 恢复，失败自动删除残缺快照）。
   - ROM 导入全面使用内存安全语言（Rust / Kotlin）解析 ZIP / `super.img` / `payload.bin` / EROFS / APEX，并仅经系统 SAF（`ACTION_OPEN_DOCUMENT`）打开文件。

---

## 6. 系统级高稳定性治理与 20 ms 级外设桥接

| 治理领域 | 确定性设计方案 |
| --- | --- |
| 多线程用户态 Binder（后端 B） | Rust 实现按 **3 个 Treble 域 × 目标进程** 双层分片，强制执行 **三级单向锁序**（域注册表 → 进程状态 → 线程队列），静态根除锁反转与类 CVE-2025-68260 竞态；完整支持 `BC_TRANSACTION_SG`、`BR_TRANSACTION_SEC_CTX`、`TF_ONE_WAY` 单节点保序、`SCM_RIGHTS` FD 传递与 >48 KiB `memfd` 溢出 |
| 宿主 ↔ Guest 控制面 | 使用 `rsbinder::rpc`（Apache-2.0，兼容 Android 12–16 AOSP `libbinder` RPC）：后端 B 走 `AF_UNIX`（`FileDescriptorTransportMode::Unix` 支持 FD 透传），后端 A 走 `AF_VSOCK`；服务注册引入 `presence_handler` 监听 Guest `servicemanager` 重启并自动重注册 |
| 主动内存治理与防宿主 OOM | 不依赖 Android 14+ 后台已失效的 `onTrimMemory` 回调；由宿主守护线程持续采样 `/proc/meminfo` 一阶导数（可用内存衰减斜率）结合 `pidfd` 驱动用户态 `lmkd`（兼容 AOSP `include/lmkd.h` 二进制协议），在宿主 LMK 触发前主动按 `oom_score_adj` 裁剪 Guest 缓存进程，同时向 Guest 呈现缩放后的内存预算 |
| 20 ms 级低延迟音频 | 使用 `memfd` 64 字节缓存行隔离的无锁 SPSC 环形缓冲取代阻塞 FIFO，宿主侧通过 Oboe / AAudio 配合 **PI 控制器分数阶重采样** 动态吸收宿主与 Guest 时钟漂移，杜绝爆音与累积延迟 |
| 零拷贝相机桥接 | 宿主 CameraX 与 Guest Camera2 AIDL HAL 建立双路径 `AHardwareBuffer` 帧通道，预览/录制帧免 CPU 像素转换 |
| 网络与存储通用通道 | Guest 通过 `mac80211_hwsim` 暴露标准 `VirtWifi`（`wlan0`）满足 `ConnectivityService` 与应用网络探测，流量经 `vsock` / UDS 汇入宿主用户态 TCP/IP 引擎（`gvisor-tap-vsock` / `smoltcp`）；共享目录由宿主内置 9p / FUSE 服务端挂载至 Guest |
| 零重启生命周期与防孤儿 | 独立前台服务 `:vm_supervisor` 设置 `PR_SET_CHILD_SUBREAPER`，全部子进程启动前设置 `PR_SET_PDEATHSIG(SIGKILL)` 并校验 `getppid() == 1`；日志管道由独立线程持续排空防写满阻塞；`Activity` 重建或形态变化仅调用 `SurfaceControl.reparent()` 完成热重绑 |

---

## 7. 拟定开源仓库目录布局

| 路径 | 语言 / 许可证 | 职责边界 |
| --- | --- | --- |
| `host-app/` | Kotlin + Jetpack Compose（自有代码 AGPL-3.0-only） | 宿主 UI、SAF 镜像导入、`:vm_supervisor` 进程监控、`:gpu_compositor` 合成与 `SurfaceControl.reparent()` 热重绑 |
| `crates/vm-core/` | Rust（自有代码 AGPL-3.0-only） | 统一 `VmBackend` 接口、生命周期状态机、SoC Quirk 表、`/proc/meminfo` 斜率采样与 `pidfd` 用户态 `lmkd` |
| `crates/backend-avf/` | Rust / Kotlin（自有代码 AGPL-3.0-only） | 后端 A：一次性 `pm grant` 引导、`VirtualMachineManager` 接入、`connectVsock()` 多路复用与共享内存窗口 |
| `crates/openavm-userspace/` | Rust（自有代码 AGPL-3.0-only） | 后端 B 的 ext4、APEX、ELF 检查和启动文件准备。隔离服务及执行控制位于 Android 宿主的 `userspace` 包 |
| `crates/binder-engine/` | Rust（自有代码 AGPL-3.0-only） | 双层分片与三级单向锁序多线程用户态 Binder、`rsbinder::rpc` 宿主桥接 |
| `crates/gpu-bridge/` | Rust / C++（自有代码 AGPL-3.0-only） | Kumquat 改造、按进程隔离 `Broccolini` Worker、`gfxstream-vulkan` 与 `AHardwareBuffer` / Sync FD 移交 |
| `crates/media-bridge/` | Rust / C++（自有代码 AGPL-3.0-only） | 64B 隔离无锁 SPSC + Oboe PI 分数阶重采样音频、CameraX 双路径 AHB、Codec2 透传 |
| `crates/net-storage/` | Rust（自有代码 AGPL-3.0-only） | 用户态 TCP/IP 网关、9p/FUSE 共享目录、内存安全 EROFS / `super.img` / `payload.bin` / APEX 解析器 |
| `crates/protocol/` | Rust / AIDL（自有代码 AGPL-3.0-only） | 跨语言共享协议定义（AIDL、Protobuf、共享内存环形布局） |
| `guest-vendor/` | Soong / Shell（自有代码 AGPL-3.0-only） | 可复现最小虚拟 Vendor 镜像构建脚本（7 项核心 AIDL HAL、VINTF、`mkfs.erofs`） |
| `plugins/compat-arm32-qemu/` | C（GPL-2.0，独立进程外插件） | 可选 32 位兼容插件（高位恒等映射 `qemu-arm`），与主仓物理隔离分发 |
| `docs/` | Markdown | 架构 RFC、二进制协议规范与上游开源调研记录 |
