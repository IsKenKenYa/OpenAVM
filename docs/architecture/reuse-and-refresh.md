# 开源项目复用核查与高刷新率验收

下表列出可复用的开源组件及已核对的版本。候选项与实际依赖分开记录，实际构建版本及许可证见[第三方清单](../../THIRD_PARTY.md)。使用场景见[功能验收表](feature-map.md)。

| 项目与参考版本 | 可复用的现有实现 | OpenAVM 的使用位置或缺口 |
| --- | --- | --- |
| Google gfxstream · `f2a035a` | Guest EGL、GLES 编码和宿主 stream renderer | [现有构建](appos-graphics.md)用的是另一固定版本 `b09afb6`。已经有宿主库，当前桌面未接通此硬件路径。Guest Vulkan ICD 还要核对 Mesa。 |
| rutabaga_gfx · `481477d` | Kumquat 的资源与 fence 传递、Broccolini 的渲染进程隔离 | 优先验证同一缓冲区能否在 ARM64 Android 两端导入、等栅栏和释放。只有传输链和 Guest 驱动一起可用，才有条件替换整帧复制。 |
| AEmulator · `3b97ed5` | `native/glbridge` 与 `native/gralloc5` | 比较 GLES 与分配器接口。默认整帧回读仍可能受内存带宽限制，不能用其接口存在证明 Vulkan 或高刷。 |
| VineOS · `f72a8cc` | `framebuffer_bridge.cpp` 的显示时序 | 本轮采用同一平台的按帧调度能力。现有宿主是 ImageView，直接使用 Android 的按帧重绘，避免增加 NDK 渲染线程。特权容器启动方式不适用。 |
| 两仪旧版 · `dd052a0` | SurfaceView 的窗口生命周期和输入桥 | 可比对旋转、离开后重连与坐标映射。旧版中的预编译渲染部分无法作为可维护的源代码接入。 |
| Android Cuttlefish · `2eb3942` | `ReadGuestConfig`、显示配置、Composer HAL 及设备声明 | 当前使用同体系的 Composer 等输入。检查新 ROM 时先确认 VINTF、可选 HAL、显示模式和 GPU 缓冲格式。 |
| gVisor · `88a10c9` | `pkg/tcpip`、TCP/UDP forwarder、`adapters/gonet` | 作为扩展网络候选，需量化 Go 运行时内存和包转发开销。Sentry、systrap 与现有 ARM64 运行时重叠，不另造内核。 |
| rsbinder · `a76613e` | `rsbinder-aidl`、`RpcServer`、已有文件描述符上的 RPC | 可用于已授权的控制连接。与当前 Guest 的 Binder 驱动分工不同。 |
| erofs-utils · `f50650e` | `mkfs.erofs`、`fsck.erofs`、`dump.erofs` | 已用前者构建 Vendor，后两者适合独立校验。ext4 使用现有 ext4-view，离线可用 e2fsprogs 作对照。 |
| Waydroid · `c75abd0` | 剪贴板、通知服务生命周期 | 用来核对重连、权限和跨实例泄漏。依赖 Linux、GLib、gbinder 的服务无法在当前普通 Android 应用内直接运行。 |
| AOSP AVF · `9679727` | VirtualMachineManager、Vsock、受保护 VM 检查 | 已在后端 A 使用。系统内部显示接口不作为普通应用的图形入口。 |
| Podroid · `7f2fa7b` | `AvfCpuPolicy`、`AvfReasonCodes` 和 `AvfFailureGuidance` | 用于核对后端 A 的 CPU 拓扑和停机诊断，接入代码前核对具体文件的许可。 |
| crosvm-on-android · `550966c` | GenieZone、VirGL 的环境要求和对照测试步骤 | 资料对应的是运行说明。相同 SoC 无法证明具有所需设备节点和系统权限。 |

## 当前路径与测量边界

Android 17 DP11 的 `screenrecord` 从非安全虚拟显示读取 RGB。现有解包器之外的显示路径由 [发送端](../../scripts/appos/openavm_stream.rs) 展开为 RGBA 并经 Unix socket 发送。[宿主接收器](../../host-app/app/src/main/java/org/openavm/userspace/AppOsDisplay.kt)将字节拷到可变 Bitmap。640 × 1184 的单帧像素占 3,031,040 字节，假设每秒 144 帧，仅单向传输像素就约为 436 MB/s。这是理论数据量，未测得该吞吐。

- [当前分辨率的可用模式](https://developer.android.com/reference/android/view/Display#getSupportedModes())决定「跟随屏幕」的请求值。用 [preferredRefreshRate](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#preferredRefreshRate) 在实际显示 Guest 的 Dialog 上请求精确频率。系统保留最终选择权。关闭时恢复原窗口属性，不改全局设置。
- 跟随模式沿用现有的 35 字节启动标志，选择 `M` 时由原来的虚拟显示生产者和阻塞写入控制节奏，不再额外休眠。10、20、30 FPS 兼容原标记。新增 60、90、120、144、165 FPS 的定时上限。高于屏幕能力的固定档不显示。固定档也不会让 Guest 生成更多画面。
- 按实例将选择写入 Android SharedPreferences。正常连续帧只更新同一个 Bitmap，调用 [View.postInvalidateOnAnimation](https://developer.android.com/reference/android/view/View#postInvalidateOnAnimation())。新会话或新位图才更换绑定，显示期间不再绘制后面的首页进度条。
- 根据[Android 帧率指南](https://developer.android.com/media/optimize/performance/frame-rate)区分窗口请求和显示模式。当前没有调整 Guest 硬件合成器的真实 VSync 或注入插值帧。

## V2417A 对照记录

2026-12-28，MT6989，原 GSI，网络关闭，预览 640 × 1184，手机 1260 × 2800。原版使用其最高的 30 FPS 档，新版使用跟随屏幕。窗口属性实测请求 144.00002 Hz，系统在滑动前后均报告 mode 1，约 120 Hz。165 Hz 只有逻辑测试，未做对应设备实测。

每版从 Launcher3 主页开始，在同一位置上下交替滑动 10 次，每次 390 ms，间隔至少 330 ms。含 ADB 开销的操作时长为 9.316 和 9.064 秒。用 `dumpsys gfxinfo org.openavm framestats` 对照两份窗口记录，取预览对应窗口最后 120 个不重复的有效 DisplayPresentTime，按时间排序求 119 个相邻间隔。两组 Flags 均为 0，采样窗口长度不同，分位数取排序后向上取整的位置。旧版背后首页仍有约 120 Hz 的进度动画，不能将该窗口计作 Guest。新版背后窗口在滑动前后的时间戳未变。

| 模式 | 宿主预览采样时长 | 每秒呈现记录 | 间隔 P50 | P95 | P99 | 整轮最高一秒接收 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 原版 30 FPS | 6.005 s | 19.82 | 41.30 ms | 115.66 ms | 181.71 ms | 29 帧 |
| 新版跟随屏幕 | 5.146 s | 23.12 | 33.05 ms | 115.66 ms | 148.70 ms | 49 帧 |

各一轮。呈现记录包含宿主窗口更新，不能区分每次呈现的 Guest 内容是否不同。接收峰值是整轮数据，可能出现在启动阶段。首轮跟随模式只到锁屏，三次滑动都触发了唤醒，未进入对照。复测在唤醒约 1 秒后上滑，成功进入桌面，完成对照、打开 AVM Notes 并翻页。记录到 `sys.boot_completed=1`、连续交付 453 帧、回退 0 帧。主动停止，未残留 Guest 进程。

**仍未达标。** 长帧间隔仍然明显。没有验证持续 120/144/165 FPS，未直接计数 Guest 生产帧，也没有同一应用在宿主原生和 Guest 内的整机性能对照。旧整数 JIT 测试不代表原生运行路径。吞吐损失严格小于 30% 要求同机同负载的 Guest 吞吐超过原生的 70%，等于 70% 时判为未达到。

下一步先用现有 gfxstream 的宿主与匹配 Guest 驱动验证一个非安全缓冲区的导入、显示、释放和重连，同时用 Android FrameTimeline 定位长帧。复用已有分配器和同步组件，避免再写一套图形协议。
