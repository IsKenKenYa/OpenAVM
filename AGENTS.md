# OpenAVM 仓库开发规范（AGENTS.md）

## 首要原则：禁止手搓，禁止重复造轮子
- 完全禁止非必要的手写实现。先查[已有项目研究与组件选择](docs/architecture/reuse-and-refresh.md)和[版本回归清单](docs/architecture/feature-map.md)，不能只看 AppOS。优先使用平台 API、已有库和可维护的上游实现。手写部分限于确有必要的集成、兼容修复与验证，说明现成能力缺口。
- 性能验收要求同机同负载的吞吐损失严格小于 30%。默认按当前分辨率请求屏幕最高刷新率。分开记录请求、实际显示模式、Guest 出帧、宿主接收与呈现，禁止以档位、刷新率或瞬时峰值代替持续新帧率。
- 保留 OpenAVM 现有宿主与入口。按需复用 AppOS 和其他成熟开源项目的组件，不整体搬入 AppOS 应用。能直接复用的就直接复用，能改上游的就在上游实现上改，禁止另建平行框架或重写已有能力。
- 优先用同机、同版本、同负载下的实测选择高性能、稳定的实现。只引入实际需要的组件，未经比较不得宣称性能最优。不要把上游功能计为本项目新增。
- 默认增量构建，复用已验证的源码、工具链、中间产物和测试结果。按改动运行相关模块与回归用例。禁止例行 clean、重复解包重编整个引擎、反复全量构建或重复安装依赖。确因 ABI、工具链变更、失效缓存或发布门禁需要扩大验证时，先说明具体原因。不得用旧产物冒充新代码验证。
- 实现前先检查仓库已有能力，再寻找成熟、可维护的开源组件；满足需求和本仓库约束时优先复用，不要重复造轮子。
- 选型要核对许可证、维护状态、安全性、平台兼容性、性能与测试能力。遵守下方许可证隔离，记录来源、版本和许可信息，并维护 THIRD_PARTY.md。

## 工作方式
- 按模块或用户可独立验收的功能组织提交，相关代码、资源和测试放在一起。避免混入无关改动，也避免逐行拆分。仅供本机参考的调研与设备记录放在 Git 忽略的 `local-research/`，不要提交或自动删除。
- 先读 README.md、docs/architecture/RFC-0001-architecture.md 与相关代码和测试；区分设计目标与已实现功能。沿用现有模块边界与邻近代码风格，避免无关重构。
- 修改跨 Rust、JNI、Kotlin 或 Guest 的接口时，同步检查调用方、协议、资源和生命周期，补充相应测试与文档。保留用户的已有改动。
- 按改动范围运行下方验证；无法执行时写明命令、缺失前置条件和未覆盖的风险，不把未运行的检查说成通过。


## 1. 项目定位与许可证

- OpenAVM 是净室开源的 Android-in-Android 虚拟机项目，自有代码采用 AGPL-3.0-only。目标是面向 ARM64 Android 14–17 的 4 KiB 与 16 KiB 页设备运行未修改的 AOSP Android 15–17 GSI 镜像。
- 允许按许可复用适合的 GPL、AGPL、Apache、MIT、BSD 等开源实现。逐项确认版本、兼容性、源码提供、署名与再分发要求。保留上游原有许可及声明，禁止引入未授权的闭源代码、私有协议或反编译材料。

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

### 验证环境
- 上表默认从仓库根目录使用 Bash；Android 命令先进入 host-app。Windows 上可在 host-app 使用 gradlew.bat，Shell 脚本需要 Bash。
- 运行前检查 Rust/Clippy、JDK、Android SDK/NDK 和脚本要求；缺失时报告。主机单测不能替代兼容真机上的 AVF 验证。
