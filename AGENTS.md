# OpenAVM 仓库开发规范（AGENTS.md）

## 1. 项目定位与许可证

- OpenAVM 是一个全新净室开源（Apache-2.0）的高性能、高稳定性 Android-in-Android 虚拟机项目，面向 ARM64 Android 14–17（原生支持 4 KiB 与 16 KiB 页），运行未修改上游 AOSP Android 15–17 GSI 镜像。
- 严格遵循许可证隔离：主仓所有代码仅采用 Apache-2.0 / MIT / BSD 兼容依赖；禁止将 GPL / AGPL / 闭源项目的代码表达、文案或私有协议引入本仓。

## 2. 仓库地图

| 目录 | 职责 | 语言 |
| --- | --- | --- |
| `crates/openavm-protocol/` | Vsock 多路复用帧编解码、64B 隔离无锁 SPSC 环形缓冲、PI 分数阶重采样控制器、越界安全输入事件编码 | Rust |
| `crates/openavm-core/` | 统一 `VmBackend` 生命周期状态机、SoC/Android 15–17 Quirk 解析引擎、AVF 启动规格构造、`/proc/meminfo` 斜率内存治理与 `lmkd` 协议、GPU `GuestVulkanOnly`/Broccolini/VRR 策略 | Rust |
| `crates/openavm-storage/` | 内存安全 EROFS / Android Sparse / `super.img` 校验解析器、每实例 CoW 与原子快照存储管理器 | Rust |
| `crates/openavm-jni/` | 面向 Android `aarch64-linux-android`（16 KiB 页边界链接）的 JNI 适配层 | Rust |
| `host-app/` | Android 宿主应用（Kotlin 2.5 + Jetpack Compose + Material 3 Expressive 1.5.0、AGP 9.5.3 / Gradle 9.6.0 / `compileSdk 37`、`compileOnly` AVF 桩库、`:vm_supervisor` 前台监控、离屏 `SurfaceControl.reparent()` 热重绑、SAF 镜像导入） | Kotlin |
| `guest-vendor/` | 可复现最小 7-HAL 虚拟 Vendor EROFS 镜像定义（VINTF、`fstab.virt`、`init.virt.rc`、GKI 6.6/6.12 内核片段、`mkfs.erofs` 构建脚本） | XML / Shell |
| `docs/architecture/` | 架构 RFC 与协议规范 | Markdown |

## 3. 工程硬约束

1. **后端 A（免 Root AVF）核心铁律**：
   - 仅使用一次性 `adb shell pm grant` / Shizuku 借用 shell 授权 `MANAGE_VIRTUAL_MACHINE` 与 `USE_CUSTOM_VIRTUAL_MACHINE`，全程在应用自身 UID 上下文调用 `VirtualMachineManager`；禁止常驻 Shizuku 守护进程与尝试直连 `/dev/kvm`。
   - Android 17（API 37）严禁依赖被 `hiddenapi` 拦截后静默降级的 `CpuOptions` 反射（避免空转 450%–620% CPU 发热缺陷），必须采用显式 `@SystemApi` 拓扑接口（`CPU_TOPOLOGY_ONE_CPU` / `CPU_TOPOLOGY_MATCH_HOST`）。
   - 严禁调用被 `vmlauncher_app` 锁定的 `IVirtualizationServiceInternal` / `ICrosvmAndroidDisplayService` 与受限 `vmnic`；所有 I/O 统一由 Guest 监听 `AF_VSOCK`、宿主调用 `VirtualMachine.connectVsock()` 主动出站并结合共享内存区传输。
2. **16 KiB 页强制兼容**：所有 Android 原生动态库链接时必须传递 `-Wl,-z,max-page-size=16384`，EROFS 镜像块边界采用 16 KiB 配置。
3. **零静默吞错与零阻塞主线程**：生产 Rust 代码禁止 `.unwrap()` / `.expect()`；Compose UI 交互不得在主线程做阻塞 I/O 或同步镜像校验。
4. **安全导入**：ROM/GSI 导入仅允许经系统 SAF（`ACTION_OPEN_DOCUMENT`）进行，禁止暴露无权限 `VIEW` Intent。

## 4. 验证门禁命令

| 轨道 | 门禁命令 |
| --- | --- |
| Rust 宿主检查与测试 | `cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace` |
| Rust ARM64 Android 交叉编译 | `./scripts/build-android-jni.sh`（产物写入 `host-app/app/src/main/jniLibs/arm64-v8a/libopenavm_jni.so`） |
| Android 宿主单元测试与调试构建 | `cd host-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug` |
| Guest Vendor 脚本校验 | `bash -n guest-vendor/scripts/build-vendor-erofs.sh` |
