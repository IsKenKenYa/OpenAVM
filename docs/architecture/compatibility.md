# OpenAVM 兼容性与验收

本页记录包含 AppOS 原生运行时的 OpenAVM Debug 版。当前实测镜像为 Android 17 DP11.261030.003，宿主为 4 KiB 页 ARM64 设备。普通 Release 包、AVF、其他系统镜像和 16 KiB 宿主需要分别验收。

## 真机验证范围

- **V2417A**　已通过 SAF 导入 GSI，启动到可交互的 Launcher3 桌面，安装并运行独立 APK。已验证一个应用样例重启后仍保留数据，另测了[合成单分区 OTA 的独立实例](rom-preparation.md#v2417a-独立实例实测)。[启动与持久化记录](native-arm64.md#桌面应用与持久化验收)
- **PPG-AN00**　已启动同版 Android 17，完成应用安装、触控、联网和[共享缓冲实测](reuse-and-refresh.md#ppg-an00-共享缓冲与联网)。[独立 GLES 测试](appos-graphics.md#ppg-an00-独立-gles-验证)在 Adreno 830 上完成绘制、DMA 校验、同步和窗口重绑。普通启动使用 SwiftShader 和屏幕捕获。[GPU 桌面实验](reuse-and-refresh.md#ppg-an00-gpu-桌面)已显示 Launcher3 并切换应用，尚有个别整帧读取。

## 功能验收清单

以下按当前开发优先级列出可复验的操作。每项记录宿主机型、系统版本、页大小、调试包版本、镜像摘要、运行配置和实际结果。单项测试仅覆盖当次设备和场景。

### P0 屏幕自适应与持续使用

- **屏幕与触控。** V2417A [启动自适应](native-arm64.md#自适应屏幕与存储统计)实测竖屏 640 × 1184，关闭后恢复横屏 1024 × 768。两种布局均能从应用抽屉打开应用，执行主页、返回、最近任务及长拖与反向滑动。运行中变更窗口尺寸只缩放显示。仍需验证旋转、分屏、折叠和多指操作时的布局、触点与应用状态。
- **唤醒与缓冲回收。** V2417A 从手动和空闲熄屏恢复时，第一组触摸唤醒，第二次上滑可返回原页面。[修复 minigbm 导入句柄泄漏](native-arm64.md#应用切换时回收图形缓冲区)后，在同一 192 MiB 上限下切换 20 次，未观察到核心进程重启。仍需覆盖显示连接中断、队列超时和缓冲分配失败后的恢复。
- **进程与生命周期。** V2417A 早期两次运行分别在 23.169 秒和 154.795 秒被宿主回收。[手动调整子进程监控后仍记录过渲染崩溃](native-arm64.md#手动调整子进程监控后的前台复测)。后续[前台复测](native-arm64.md#guest-软键盘)持续 658.045 秒，切换 24 次，147 次采样中桌面、SystemUI、system_server 与输入法各自的 PID 保持不变。应用不修改开发者选项。仍需在默认进程限制、长时空闲、内存压力下复测，并检查停止后的残留资源。
- **共享缓冲。** PPG-AN00 在联网和滚动过程中交付 2,156 帧，其中 2,154 帧使用共享缓冲，启动阶段 2 帧通过套接字传送像素。Guest 内仍有整帧回读。下一步验证配套的分配器、Mapper、Composer 和同步栅栏，检查窗口切换、丢帧与缓冲释放。
- **持续帧率。** PPG-AN00 在 640 × 1136 的设置列表中交替滚动 34 次，窗口请求 144 Hz，显示模式采样均为 120 Hz。30.14 秒内记录 1,707 次宿主 SurfaceView 呈现，约 56.64 次/秒。Guest 实际生成的新帧数尚未单独测得。验收时分开记录请求、实际模式、Guest 出帧、宿主接收与最终呈现。目标为持续 144 FPS。[测量方法和结果](reuse-and-refresh.md#ppg-an00-共享缓冲与联网)

### P1 应用、性能和数据可靠性

- **应用管理。** V2417A 已验证[单 APK 导入](native-arm64.md#导入独立-apk)、同版本覆盖、手动启动与交互。已实现 base + 多 split 单会话安装、安装/前台打开分别取证和失败保留旧版本，待真机验证。还需验证分包签名冲突、降级失败、权限拒绝、应用图标刷新、中断恢复、卸载再安装和派生进程。
- **镜像与实例。** 已校验的系统存储可在同一实例中复用。复测重复导入、大镜像替换和中断恢复时，分别记录校验耗时、启动到可触控桌面的时间与峰值内存。验证只读镜像复用、可写数据隔离及旧实例权限。
- **快照与空间。** V2417A 可[统计文件分配量](native-arm64.md#自适应屏幕与存储统计)。[存储库](../../crates/openavm-storage/src/instance_store.rs)提供快照提交和中止接口，原生运行时尚未接入快照与回滚统计。后续验证导出、恢复、中断、过期回收和共享镜像保护。
- **性能。** 目标为同机、同版本、同负载下 Guest 吞吐超过原生的 70%，即损失严格小于 30%。交替运行原生与 Guest 负载，分别测应用热启、任务切换、内存映射、IPC 和绘制，记录耗时分位数、温度、内存压力及失败样本。[内存治理逻辑](../../crates/openavm-core/src/memory_gov.rs)与整数滤波测试仅覆盖局部行为，整机目标仍待验证。
- **故障诊断。** 保留启动阶段、安装回执与退出原因，结合宿主回收事件、Guest 服务日志和关键 PID 判断故障。退出码 137 单独不足以归因。继续验证导入、启动和恢复失败时的提示、重试与脱敏日志。

### P2 系统服务、互联与设备

- **受限联网。** 旧版在两台设备上手动开启联网并选用中国大陆检测地址。[V2417A](native-arm64.md#受限联网) 的 Android HTTP 和 HTTPS 探测均返回 204。默认 HTTPS 探测曾握手失败。[PPG-AN00](reuse-and-refresh.md#ppg-an00-共享缓冲与联网) 的 Guest 应用读到 `Validated=true`，DNS 解析成功，HTTPS 返回 200，页面标题匹配。同期仍记录过其他 DNS 失败。新版普通启动默认联网，仍需在真机上验证首次启动、关闭后重启和切换槽位时的设置恢复。尚未验证 IPv6、切网、代理、多实例网络隔离和后台重连。
- **输入与调试。** V2417A 的 [Guest LatinIME](native-arm64.md#guest-软键盘)已验证英文输入、退格和桌面搜索。继续验证中文、长文本、焦点切换、旋转及物理键盘。连接宿主的 ADB 只能证明宿主调试可用，Guest ADB 的认证、拒绝和重连仍待验证。
- **系统服务与外设。** [音频服务](native-arm64.md#音频策略和手持设备服务)已参与启动。实际播放、录音、相机、定位、传感器、剪贴板和共享目录仍需独立验证，覆盖缺少硬件、拒绝权限、撤销授权及断连后的行为。

### P3 引擎与版本扩展

- **系统包检查。** 通过 SAF 只读检查 A/B OTA ZIP 和原始 payload v2，解析设备、版本、分区和源分区依赖。可选流式校验整个 payload，检查 ZIP CRC 和已声明的 FILE_HASH 并显示 SHA-256。包内摘要无法认证发行者。支持的操作、信任边界和失败条件见[卡刷包分区准备](rom-preparation.md)。
- **分区提取。** 全量候选可提取到应用私有目录。V2417A 实测五个合成分区摘要全部匹配，错误分区未发布，重装后可查看和移除。JVM 稀疏 ZIP64 样本覆盖 4 GiB + 4096 字节的 REPLACE 及少一字节的反例，仅验证清单。真实厂商 OTA 的分区布局、APEX、SELinux 与 HAL 尚待验证。提取不刷写宿主分区。
- **独立实例。** 原 GSI 与合成 OTA 使用各自的 AppOS 存储目录和包记录。目前仅验证相同 DP11 系统内容，尚不支持任意 ROM、并行启动或单独销毁实例数据。Android 15–17 其他 GSI、16 KiB 宿主与其他 ARM64 芯片需分别验证。

## OpenAVM 的实现与验收顺序

1. **保留原始镜像。** 使用 [AppOS 镜像存储](https://github.com/jacksonlin-labs/AppOS/tree/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/unpack)管理系统文件。手机端复用 SAF、ZipFile、Protobuf 与 [XZ for Java、Apache Commons](../../THIRD_PARTY.md) 进行清单检查和流式解码。候选工具 [payload-dumper-go](https://github.com/ssut/payload-dumper-go) 采用 Apache-2.0，依赖外部 xz，未集成进 APK。
2. **验证启动。** 当前后端 B 复用 [AppOS 用户态内核与 ARM64 加载器](native-arm64.md#appos-运行环境构建)，按 Android 版本配套 AOSP 和 Cuttlefish 组件。V2417A 接入 GSI 软件 KeyMint 后完成 [44 个 APEX 的激活和配置](native-arm64.md#软件-keymint-与全部-apex)，随后验证 Zygote、system_server、SurfaceFlinger 和桌面。继续核对启动顺序、VINTF 与策略兼容性。
3. **验证图形与输入。** 结合 [Google gfxstream](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/) 与 [AppOS 图形接口](appos-graphics.md)，从独立绘制推进到完整 Android 桌面。记录每次触控后的实际画面变化，检查旋转和窗口重绑后的帧顺序与资源释放。
4. **验证应用和数据。** 每次迭代复测安装、启动、交互、停止和重启后的数据保留。分别报告版本、机型和后端的验证结果，不跨设备推断兼容性。

网络扩展候选包括 [gVisor](https://gvisor.dev/docs/architecture_guide/intro/) 的用户态网络栈，需先评估内存和转发开销。[Waydroid](https://github.com/waydroid/waydroid) 的剪贴板与通知服务可供核对重连和权限处理，其 Linux 服务依赖在普通 Android 应用中尚未满足。两者均未集成。详见[开源组件核查](reuse-and-refresh.md)与[第三方声明](../../THIRD_PARTY.md)。
