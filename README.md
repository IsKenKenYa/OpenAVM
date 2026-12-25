# OpenAVM

Apache-2.0 开源高性能、高稳定性 Android-in-Android 虚拟机（面向 ARM64 Android 14–17，支持 4 KiB 与 16 KiB 页设备）。

## 核心架构特性

- **双后端统一抽象（首期交付后端 A：免 Root AVF 硬件虚拟化）**：
  - 支持 `CAPABILITY_NON_PROTECTED_VM` 的量产设备仅需一次性 ADB / Shizuku 执行 `pm grant`（跨重启持久化），在应用自身 UID 内通过 `VirtualMachineManager` 引导极简 LTS 6.6/6.12 内核与未修改 AOSP Android 15–17 GSI。
  - 内置 2026 真机 SoC Quirk 解析器：自动规避 Tensor G3/G4 多核 `STOP_REASON_REBOOT`、Android 17 `CpuOptions` 隐藏 API 空转过热、Pixel 8 Pro pKVM 特性位泄漏及联发科 GenieZone EL2 兼容问题。
  - 以 `connectVsock()` 多路复用通道 + 64 字节隔离无锁共享内存环替代受 SELinux 限制的内部显示、音频与 `vmnic` 服务。
- **120 FPS 零读回图形策略**：强制单开 `RUTABAGA_CAPSET_GFXSTREAM_VULKAN`（Guest ANGLE `GuestVulkanOnly`）、按进程隔离 `Broccolini` 渲染故障、移动 GPU 压缩格式（UBWC/AFBC/DCC/PVRIC）策略与 `AChoreographer` VRR 帧节拍。
- **现代宿主界面与工具链**：宿主应用采用 Android 17（`compileSdk 37`）、AGP 9.5.3、Gradle 9.6.0、Kotlin 2.5.0、Compose BOM 2026.12.00 与 Google Material 3 Expressive（`material3 1.5.0`、`MaterialExpressiveTheme`、`MotionScheme.expressive()`、动态取色与 edge-to-edge 规范）。
- **高稳定性治理**：`/proc/meminfo` 一阶导数内存斜率监测 + `lmkd` 协议主动防 OOM、`SurfaceControl.reparent()` 离屏热重绑（旋转/折叠不重启 VM）、内存安全 Rust EROFS / Sparse / `super.img` 校验与 SAF 导入。
- **最小 7-HAL 虚拟 Vendor EROFS**：剥离废弃 VNDK 与旧版 HIDL，仅保留 7 项核心 AIDL HAL，支持公开脚本可复现构建。

## 构建与验证

```bash
# 1. Rust 核心静态检查与全量测试
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. 交叉编译 Android arm64-v8a 16 KiB 边界原生库
./scripts/build-android-jni.sh

# 3. 运行 Android 单元测试并打包 Debug APK
cd host-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

架构规范详见 [RFC-0001-architecture.md](docs/architecture/RFC-0001-architecture.md)。
