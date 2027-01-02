# 开源项目复用核查与高刷新率验收

下表列出可复用的开源组件及已核对的版本。候选项与实际依赖分开记录，实际构建版本及许可证见[第三方清单](../../THIRD_PARTY.md)。使用场景见[功能验收表](feature-map.md)。

| 项目与参考版本 | 可复用的现有实现 | OpenAVM 的使用位置或缺口 |
| --- | --- | --- |
| [Droidmony](https://github.com/NarYuki/Droidmony/tree/a371f18a4c318de610bb22c81bf3ab854189c50e) · `a371f18` | [宿主套接字和网络接口](https://github.com/NarYuki/Droidmony/blob/a371f18a4c318de610bb22c81bf3ab854189c50e/runtime/net.cc)、[共享缓冲和释放栅栏](https://github.com/NarYuki/Droidmony/blob/a371f18a4c318de610bb22c81bf3ab854189c50e/native/screen.cc) | HarmonyOS 的 ARM64 运行时，供设计对照。Android 继续使用 AppOS 的网络转发和 gfxstream 显示，未引入额外运行时。 |
| Google gfxstream · `f2a035a` | Guest EGL、GLES 编码和宿主 stream renderer | [现有构建](appos-graphics.md)用的是另一固定版本 `b09afb6`。Goldfish 实验桌面支持 GLES 和可选 Ranchu Vulkan。两条路径均输出到宿主 SurfaceView。 |
| rutabaga_gfx · `481477d` | Kumquat 的资源与 fence 传递、Broccolini 的渲染进程隔离 | 优先验证同一缓冲区能否在 ARM64 Android 两端导入、等栅栏和释放。只有传输链和 Guest 驱动一起可用，才有条件替换整帧复制。 |
| AEmulator · `3b97ed5` | `native/glbridge` 与 `native/gralloc5` | 比较 GLES 与分配器接口。默认整帧回读仍可能受内存带宽限制，不能用其接口存在证明 Vulkan 或高刷。 |
| VineOS · `f72a8cc` | `framebuffer_bridge.cpp` 的显示时序 | 普通预览使用 SurfaceView，位图回退使用 ImageView 按帧重绘。特权容器启动方式不适用。 |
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

[实验性 GPU 桌面](appos-graphics.md#goldfish-桌面实验)使用 Ranchu 和 gfxstream 直接向 SurfaceView 提交，跳过捕获服务。以下共享缓冲说明适用于普通软件预览。

Android 17 DP11 的 `screenrecord` 从非安全虚拟显示读取 RGB。[宿主接收器](../../host-app/app/src/main/java/org/openavm/userspace/AppOsDisplay.kt)从 ImageWriter 借出 RGBA 缓冲区并等待 acquire fence。沿用 AppOS 同 UID 握手，使用 SCM_RIGHTS 传递独立的数据报套接字，再通过 Android NDK 的 [AHardwareBuffer](https://developer.android.com/ndk/reference/group/a-hardware-buffer) 接口传递句柄。[发送端](../../scripts/appos/openavm_stream.rs)检查格式、尺寸、步幅和 CPU 写权限后把 RGB 展开到这个缓冲区，同步解锁才允许宿主排队。Surface 尚未就绪、句柄缺失或导入被拒绝时保留原来的像素传输。此优化只省去共享帧的 RGBA 套接字传输，Guest 捕获和颜色转换仍在。

- [当前分辨率的可用模式](https://developer.android.com/reference/android/view/Display#getSupportedModes())决定「跟随屏幕」的请求值。用 [preferredRefreshRate](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#preferredRefreshRate) 在实际显示 Guest 的 Dialog 上请求精确频率。系统保留最终选择权。关闭时恢复原窗口属性，不改全局设置。
- 跟随模式沿用现有的 35 字节启动标志，选择 `M` 时由原来的虚拟显示生产者和阻塞写入控制节奏，不再额外休眠。10、20、30 FPS 兼容原标记。新增 60、90、120、144、165 FPS 的定时上限。高于屏幕能力的固定档不显示。固定档也不会让 Guest 生成更多画面。
- 按实例将选择写入 Android SharedPreferences。SurfaceView 就绪后向 BufferQueue 交帧。仅位图回退路径调用 [View.postInvalidateOnAnimation](https://developer.android.com/reference/android/view/View#postInvalidateOnAnimation())。
- 根据[Android 帧率指南](https://developer.android.com/media/optimize/performance/frame-rate)区分窗口请求和显示模式。GPU 会话将协商频率传给 Guest HWC3 和显示配置，手机上的实际呈现仍受宿主调度限制。没有注入插值帧。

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

## PPG-AN00 的显示与输入实测 · 2026-12-29

使用 Android 17、SM8750、Adreno 830、4 KiB 页的 PPG-AN00，Guest 为原有 DP11.261030.003 GSI，网络关闭，预览 640 × 1136。调试包 SHA-256 为 `5b4956ff014cf66c687e253400201056e9553cedbdd81d81b031eee017708e4d`。

宿主在验证帧头后，用 Android [ImageWriter](https://developer.android.com/reference/android/media/ImageWriter) 从 SurfaceView 的 BufferQueue 取一块可写的 RGBA 缓冲。仅接受 4 字节像素、无行填充且容量充足的单平面，原有 RGBX 的 X 固定为 255。直接从已认证通道读取精确长度，交给系统排队和释放。首次显示、尺寸或 stride 不符、图层不可用时仍可用位图。入队后不再读取缓冲。原 ImageView 负责触摸坐标、黑屏唤醒和回退。前台会话保持常亮，不写系统设置。

运行 `7484b25e` 请求 144.00002 Hz。SurfaceFlinger 确认独立 BLAST 层，源裁剪 640 × 1136，目标区域 1264 × 2244，HWC 合成为 `DEVICE`。活动时屏幕采样 120.00001 Hz，空闲时曾记录约 60 Hz。连续会话 267.633 秒，记录到 `sys.boot_completed=1`。进入 Launcher3、打开应用抽屉和设置，返回主页。system_server、SystemUI、Launcher3 的采样 PID 保持一致。收帧 3092，BufferQueue 入队 3090，启动等阶段流式位图 2，screencap 回退 0。按「停止」后 `stop=USER`、退出 143，未发现残留 Guest 进程。

采样使用该 SurfaceView 图层的 `dumpsys SurfaceFlinger --latency`，排除开始前已有记录，每次操作后采样，以非零且非待定的实际呈现时间戳去重。分母为手机端首个滑动到最后一次采样完毕的总时间。帧间隔包含手势间停顿。

| 操作 | 时间 | 独立呈现记录 | 记录数 / 秒 | 帧间隔 P50 / P95 / P99 |
| --- | ---: | ---: | ---: | --- |
| 桌面及通知栏交替滑动 10 次，390 ms，停顿 330 ms | 8.20 s | 138 | 16.83 | 33.33 / 283.33 / 475.01 ms |
| 设置列表交替滑动 10 次，680 ms，停顿 90 ms | 8.95 s | 469 | 52.40 | 16.66 / 25.00 / 41.67 ms |
| 设置列表同样操作 34 次 | 30.35 s | 1781 | 58.68 | 16.66 / 24.99 / 33.32 ms |

以上负载不同，不能计算优化百分比。旧版在此机进入 init 第二阶段后因属性服务故障退出，缺少同机旧版帧率。计数不验证每帧画面内容都发生变化，Guest 生产帧数未独立计量。尚未做同机同负载原生吞吐对照。

第二次启动 `8882f017` 仍使用同一调试包。通过 SAF 选择已登记的 AVM Notes 1.0，在原 GSI 内安装，日志记录 `sys.boot_completed=1`、`install command success=true` 和安装服务退出 0。抽屉打开笔记，触摸切到第二条，从最近任务恢复后仍显示第二条。Guest 进程出现在 OpenAVM UID 下，宿主应用列表没有该样例。95.609 秒内收到 275 帧，直接入队 273 帧，位图 2 帧。两次启动均为用户主动停止路径，`exit=143 valid=false` 是进程退出记录，启动完成由独立的 init 动作和桌面交互验证。未做长时间稳定性、通用 APK 兼容或联网回归。

Guest SurfaceFlinger 仍映射 `vulkan.pastel.so` 和 SwiftShader JIT。已移除稳定显示时的主线程整帧 Bitmap 复制。Guest 仍通过 screenrecord 回读 RGB，用户态内核展开为 RGBX 后经 Unix socket 传输，尚未把 Guest 图形缓冲直接导入宿主。gfxstream 的 Guest 编码器与分配器仍需配套，Rutabaga 和 AEmulator 没有接入本次运行。

## PPG-AN00 共享缓冲与联网

2026-12-29，USB ADB，Android 17 DP11，640 × 1136，调试包 SHA-256 以 `b3460963` 开头。两次均记录 `sys.boot_completed=1` 和手动停止 `stop=USER`，init 最终收到 SIGTERM。计数只包含交付成功的帧。

| 运行 | 成功交付 | 共享缓冲 | 位图 | 经套接字交付的像素字节 |
| --- | ---: | ---: | ---: | ---: |
| 离线安装 AVM Network | 232 | 230 | 2 | 5,816,320 |
| 联网、应用检测与滚动 | 2,156 | 2,154 | 2 | 5,816,320 |

该版第二次启动勾选「本次联网」和中国大陆检测地址。新版改为按实例保存，启动默认值和恢复行为待复测。在 Guest 抽屉打开 AVM Network，点 Run checks。Android 默认网络 Internet 和 Validated 均为 true，1 个 DNS 服务器。`example.com` 返回 2 个 IPv4 地址和 0 个 IPv6 地址，HTTPS 状态 200 且页面标题匹配。内核同时记录过其他 DNS 失败事件，未记录域名，不能推断所有请求成功。未验证 IPv6、任意端口、切网或后台重连。

在 Guest 设置首页交替滚动 34 次。按前一轮方法排除窗口前已记录的时间戳及无效值，按实际呈现时间去重。30.14 秒得到 1,707 个 SurfaceView 呈现记录，约 56.64 帧/秒，间隔 P50、P95、P99 分别为 16.66、25.00、33.32 ms。窗口请求 144 Hz，34 次显示模式采样均为 120 Hz。该数字不直接测量 Guest 生成的不重复内容。上次为 58.68 帧/秒，本次同时打开了网络，无法据此归因或宣称性能提升。未做同机同负载原生吞吐对照。

普通启动的 Guest SurfaceFlinger 仍有 `vulkan.pastel.so` 和 SwiftShader JIT 映射。独立 [gfxstream 场景](appos-graphics.md#ppg-an00-独立-gles-验证)已调用 Adreno。下方为另一个使用配套 Goldfish 组件的完整系统实验。

## PPG-AN00 GPU 桌面

同一 Android 17 DP11 GSI，手机屏幕 1264 × 2800、系统密度 560 dpi，Guest 为 640 × 1136、280 dpi。[实验启动](appos-graphics.md#goldfish-桌面实验)使用 Ranchu HWC3、Mapper 和分配器，经 gfxstream GLES 输出到宿主 SurfaceView。实测宿主渲染器为 Adreno 830，Guest 到达启动完成事件并显示 Launcher3。未启动 screenrecord 或 screencap 预览。

| 会话 | 整轮时长 | 合成提交成功 / 请求 | 颜色缓冲读取 / 其中屏幕尺寸 | 设置页 34 次滚动的呈现记录 |
| --- | ---: | ---: | ---: | --- |
| 独立渲染进程 | 70.330 s | 1718 / 1718 | 0 / 0 | 1409 次 / 29.92 s，47.09 次/秒 |
| 不退出宿主再次启动，切换应用 | 57.562 s | 264 / 264 | 2 / 2 | 未采集 |
| 启用上游 AsyncComposeSupport | 62.817 s | 1717 / 1717 | 0 / 0 | 1429 次 / 29.93 s，47.74 次/秒 |

头两轮保持宿主主进程不变，每次单独启动渲染进程。第二轮打开已安装的 AVM Notes，点击切换笔记，检查最近任务缩略图并返回桌面。未在该模式重新安装 APK。三轮均由用户停止，未记录提交失败或输入丢弃。计数仅覆盖 gfxstream 的 RGB 和 YUV 读取入口。第二轮仍有两次与屏幕同尺寸的读取，尚未独立定位调用方，不能认定全程零回读。

滚动窗口按上文方法对 SurfaceFlinger 呈现时间去重。两轮都请求 144 Hz，各 34 次显示采样均为 120 Hz。呈现间隔 P50 / P95 / P99 从 24.994 / 25.003 / 41.664 ms 变为 24.992 / 25.002 / 25.005 ms。每种配置仅一个样本，尚不足以判断异步提交的收益。呈现频率低于前述普通路径的 56.64 次/秒，且计数无法证明内容逐帧不同。尚未达到 144 FPS，未完成同机同负载原生吞吐对照。

最后一轮测试 APK 的 SHA-256 为 `ff7a94cd511ecab97d90d5d57c8767610a7f70e21ef81a9d38d4f4614e9d4e2a`。后续加入的手机原分辨率选项、直接向 SurfaceView 请求帧率、无位图触控定位和联网设置持久化均待真机复测。

## 旧采样复核与复测标准

按[图层帧时间记录](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android17-release/services/surfaceflinger/FrameTracker.cpp#165)复算。相邻两份滚动历史缺少共同的有效呈现时间时，无法排除历史已被覆盖。旧版每次滑动才取一次，间隔约 0.88 秒。该机每次只返回 63 条记录，144 Hz 下约 0.44 秒就可能写满。下表的就绪时间来自宿主图层，不能直接作为 Guest 应用帧时间。

| 同机设置页滚动 | 记录数 / 秒 | 就绪间隔 P50 | 未重叠次数 |
| --- | ---: | ---: | ---: |
| 软件共享缓冲 | ≥ 56.64 | 16.737 ms | 1 |
| GPU 独立进程 | ≥ 47.09 | 20.885 ms | 2 |
| GPU 异步合成 | 47.74 | 20.837 ms | 0 |

异步合成样本的 1,428 个呈现间隔中，699 个约 16.67 ms，719 个约 25 ms，分别约为 120 Hz 下的两次和三次扫描。就绪间隔接近 144 Hz 三分频的 20.833 ms，整轮没有记录到 FrameBuffer 读取。优先验证 [Guest 渲染上限和栅栏](appos-graphics.md#guest-帧率与同步)，暂不能归因于 GPU 算力或缩略图回读。

### 原分辨率与共享合成目标

2026-12-31，PPG-AN00，Android 17 DP11。开启「GPU 桌面」「使用手机分辨率」和「全屏启动」，窗口和 Guest 都为 1264 × 2800，560 dpi。采用 [gfxstream 同步修复和 Android 共享合成目标](appos-graphics.md#共享缓冲和读回边界)。同一会话导入了 3 个目标，回退 0 次。

| 负载 | 有效时长 | 去重呈现时刻 | 每秒呈现 | P95 间隔 | 颜色缓冲读取 / 其中整屏 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 设置首页交替滚动，第一轮 | 29.740 s | 3,553 | 119.47 | 8.32 ms | 0 / 0 |
| 设置首页交替滚动，第二轮 | 29.738 s | 3,553 | 119.48 | 8.32 ms | 0 / 0 |
| 测试应用动画，默认 | 29.588 s | 1,789 | 60.46 | 16.65 ms | 0 / 0 |
| 测试应用动画，请求最高档 | 29.565 s | 1,792 | 60.61 | 16.65 ms | 0 / 0 |
| 桌面、最近任务、恢复设置 | 29.710 s | 1,346 | 45.30 | 16.64 ms | 20 / 0 |

每轮滚动交替上、下滑各 21 次，每次 600 ms，间隔 160 ms。滚动时显示模式采样为 120 Hz。动画两次各运行 30 秒，Guest UI 分别报告每秒 143.63 和 143.90 帧，宿主显示模式采样为 60 Hz。窗口请求 144 Hz，SurfaceFlinger 的应用请求范围上限为 120 Hz。任务切换含静止等待，读取面积合计 17,696,000 像素，平均每次为屏幕的四分之一。以上窗口没有观测到整屏读取。其他应用自行读取、驱动内部复制和长期负载仍需验证。不同负载、分辨率和采样方法的结果不可直接换算为优化幅度。

### 固定 144 Hz 后的同机复测

同日，同一系统和分辨率。用户在系统设置中允许应用固定 144 Hz 后，原调试包无触控动画的实际呈现从 60.93 提至 143.77 次/秒。此变化先于代码更新。新版控制栏显示系统报告的屏幕刷新率，不将其计作 Guest FPS。

用同一份测试 APK 分别在手机和 Guest 请求峰值，自动播放动画或滚动 [AOSP UiBench 列表](../../scripts/guest-smoke/UiBenchList.java)。在 35 秒 Perfetto 录制开始约 0.75 秒后触发，`steady` 取开始后 3.5 秒到结束前 4 秒的固定窗口。宿主使用测试应用主窗口，Guest 使用 OpenAVM 的 SurfaceView。按图层和帧号匹配入队与呈现栅栏，按呈现时刻去重。下表为每秒呈现次数，降幅用三轮中位数计算。

| 负载 | 原生三轮 | Guest 三轮 | 降幅 |
| --- | --- | --- | ---: |
| 连续动画，测试包 1.3 | 144.05 / 144.08 / 144.09 | 143.96 / 143.77 / 142.78 | 0.22% |
| 无触控列表，测试包 1.4 | 144.07 / 144.09 / 144.06 | 143.08 / 143.33 / 142.96 | 0.69% |

列表三轮均到达第 366 行，Guest 最长呈现间隔 20.82 ms。保留较长的 `desktop` 窗口对齐计数器，包含动画收尾，列表为 140.49 / 141.38 / 140.96 次/秒。三轮均无新增输入、缓冲读取、回退或交换失败。设置页往返滑动实测 123.67 次/秒。不能据此认定全桌面持续输出 144 个不同画面。

- **离屏对照**　用 Android HardwareBufferRenderer 回放预录的列表，1080 × 2400，预热 1 秒，计时 5 秒，每次等待返回的 SyncFence。原生 410.93 / 398.58 / 400.01 次/秒，Guest 435.04 / 445.68 / 430.48 次/秒。未交替运行，尚未独立验证虚拟栅栏与物理 GPU 完成时间等价。该数据不能换算成屏幕帧率或整机性能。
- **最近任务**　两个版本各两轮，窗口内均为 20 次 632 × 1400 读取。对照组每轮请求 70,784,000 字节，新版不透明缩略图采用 RGB565，降到 35,392,000 字节，未发生 CPU 格式重排。统计的是 GL 请求字节，未测总线传输量。透明窗口仍可使用四通道格式。
- **初始 GLES 配置**　原生测试能枚举到 Vulkan 1.3 集成 GPU。仅启用 GLES 的 Guest 没有 Vulkan 设备，下面用同一 APK 单独核验 Ranchu。

### Ranchu Vulkan 双机验证

2026-12-31，Android 17 DP11，4 KiB 页，使用手机分辨率、全屏和 144 Hz 请求。[实验配置](appos-graphics.md#goldfish-桌面实验)复用 gfxstream 的 Vulkan 解码器和 Goldfish 编码器，HWUI 使用 SkiaVk，RenderEngine 使用 SkiaGL。每机连续三次启动到 Launcher3 并打开已有样例，Vulkan 图像读写与 64 KiB 缓冲复制通过。首轮各做四次任务切换，缩略图可见，核心进程 PID 保持不变。两台关闭 Vulkan 后也能进入系统并运行同一应用。未模拟驱动故障或损坏缓存。

| 同一应用滚动 30 秒 | PPG-AN00 · 1264 × 2800 | V2417A · 1260 × 2800 |
| --- | ---: | ---: |
| 宿主显示模式采样 | 60 Hz | 120 Hz |
| 原生应用实际呈现 / 秒 | 60.77 | 121.04 |
| GLES 桌面实际呈现 / 秒 | 60.81 | 90.33 |
| Vulkan 桌面实际呈现 / 秒 | 60.75 | 104.79 |
| Vulkan Guest UI 回调 / 秒 | 143.27 | 104.73 |
| Vulkan 交还颜色缓冲平均等待 | 2.15 ms | 4.00 ms |

用 [Perfetto 查询](../../scripts/appos/frame-presentation.sql)的 `steady` 固定窗口统计同一图层、能配对的不同呈现时间，约 27.5 秒。每种配置各取一轮，宿主先测。帧间隔不均匀，呈现也可能重复相同内容。两机滚动窗口的显示回读、GL 读取、Vulkan 暂存和跨 API 像素传输增量均为零。含最近任务的整次会话仍分别读回 8 和 7 张半尺寸 RGB565 图，另有显式 Vulkan 校验读回。尚未验证所有格式、栅栏时序和长期运行。

1080 × 2400 离屏同负载各三次，中位数按原生、GLES、Vulkan 排列。骁龙为 406.80、442.93、172.68 次/秒，天玑为 234.63、74.12、67.04 次/秒。两机 Vulkan 吞吐损失分别约 58% 和 71%。这组非交替样本没有验证物理 GPU 完成时间等价性，也不代表整机性能。持续 144 FPS 和整机损失小于 30% 均未验收。

#### 开启线程化 Vulkan 合成后的复测

同日改为 HWUI 与 RenderEngine 均使用 SkiaVk，测试应用升级到 1.7。保持「跟随屏幕」，首次进入时请求原分辨率峰值。仅在直接显示的 GPU 桌面上，若应用实际刷新率低于 120 Hz，且合成和交换连续 3 秒各达到 120 次/秒，首次请求满 6 秒后才尝试一次同分辨率下可无缝切换的次高档（至少 120 Hz）。只改宿主窗口和 Surface 的[帧率请求](https://developer.android.com/media/optimize/performance/frame-rate)，Guest 启动频率和手动设置不变。

| 30 秒列表滚动，按固定窗口统计 | PPG-AN00 | V2417A |
| --- | ---: | ---: |
| 第一次实际呈现 / 秒 | 113.35，包含自动切换 | 104.51 |
| 第二次实际呈现 / 秒 | 120.11 | 102.47 |
| 第二次 Guest 回调 / 秒 | 143.83 | 102.33，丢失 2 个回调报告 |
| 第二次帧间隔 p95 | 8.33 ms | 16.52 ms |
| 第二次入队至呈现 p50 | 25.36 ms | 16.32 ms |
| 关闭 Vulkan 后第一次实际呈现 / 秒 | 113.58 | 81.93 |

骁龙的宿主策略上限为 120 Hz。第二轮的 27.54 秒内，3,308 个实际呈现时刻对应帧号跨度 3,961，不能用帧号跨度推算上屏率。此前手选 120 FPS 用同一份测试 APK 实测 119.92 和 119.88 次/秒。手动首轮与自动第二轮的入队至 Latch 中位数分别为 5.02 和 15.43 ms，Latch 至呈现为 9.99 和 9.95 ms。存在明确的延迟差异，两轮使用不同的宿主构建，仍需交替对照。查询中的 12 ms 只用于统计较长间隔。

这四段 Vulkan 滚动的显示回读、GL 和 AHB 读取、跨 API 像素传输、Vulkan 暂存增量均为零。每机另做 5 次最近任务切换及一次截图，缩略图可见。包含这些操作和启动的整次会话中，骁龙、天玑各有 1 次半尺寸 RGB565 的 GL 读取，另有 10 和 9 张同尺寸图的 AHB 读取量。两机均无 AHB 读取失败。显式 Vulkan 检查另有 256 字节线性图片读出。

在 1080 × 2400 的离屏回放中，原生和 Vulkan Guest 各 3 次，中位数分别为骁龙 394.19 和 175.62 次/秒、天玑 241.09 和 70.93 次/秒，吞吐损失约 55.4% 和 70.6%。原生与 Guest 的 HWUI 后端可能不同。此测量不能代替整机性能，144 FPS 和损失小于 30% 仍未验收。

### Vulkan 正确性检查

将同一份[无权限测试应用](../../scripts/guest-smoke/build.ps1)分别装在宿主和 Guest，选择 `Check Vulkan`。1.7 版先提交 4 × 4 图像清除命令，只等本次提交的 fence，再核对像素。随后复用同一命令缓冲区，两次改变 64 KiB 源数据、提交复制并逐字校验结果，以检查第二次提交仍能同步映射内存。

若设备支持导出同步文件，测试会提交二值信号量、取得文件描述符并用 NDK 的 `sync_file_info` 核对完成状态。记录 `signaled`、超时和不支持三种情况。`AHB: yes` 仅说明驱动声明了扩展，共享是否生效要另查桌面计数。以上操作在正式帧率采样前完成。

#### 单独测 Vulkan 的六种负载

可选的 [DriverLab 离屏程序](../../THIRD_PARTY.md#可选-driverlab-离屏测试)使用系统 Vulkan 驱动，不加载外部驱动。准备[固定版本](https://github.com/The412Banner/DriverLab/tree/df958fb5b722d0e40e7e6d6cb9d4317295f894b6)的 `LICENSE`、`native/build-native.sh` 和 `native/dlbench/`，保留 LF 换行。已有 Windows NDK r30、SDK 37 和 JDK 时，在仓库根目录运行以下命令。构建只使用本地文件，省略 `-DriverLab` 则不包含该程序。

```powershell
./scripts/guest-smoke/build.ps1 -DriverLab C:\src\DriverLab
```

在宿主与 Guest 安装同一份已签名的 `guest-smoke.apk`。点 `Vulkan scenes · 30 s`，在前台保持到六行结果全部出现。每场 1920 × 1080、预热 1 秒、计时 4 秒，不开预览。分别对照颜色填充、纹理采样、每帧重录 20,000 次绘制、8 次渲染通道、计算和设备内存带宽。界面列出每次迭代的平均耗时和 GPU 时间戳耗时（毫秒）。无时间戳的设备显示 `-`。保留的最近一次原始输出位于测试应用私有目录 `files/dlbench-latest.txt`。

核对设备、驱动、场景和 `check=ok`。场景失败、超时、零帧或中断要单列，不能计为通过。相同负载下用 `1 - 原生平均耗时 / Guest 平均耗时` 估算吞吐损失。各项分别报告，不能将离屏迭代率当作上屏率。

**Android 17 原生分辨率回归**　启用 Ranchu Vulkan、前台渲染服务绑定和图形管道批量读取及短回复直写。两台设备各跑三轮，上述六场景均通过输出校验。下表是各场景平均耗时的三轮中位数，格式为原生 / Guest（毫秒）。频率与温度未锁定，分批测量的结果可能发生反转，不能据此判断 Guest 快于原生。

| GPU | 填充 | 纹理 | 两万次绘制 | 八个渲染通道 | 计算 | 带宽 |
| --- | --- | --- | --- | --- | --- | --- |
| Adreno 830 | 1.018 / 1.051 | 1.045 / 0.879 | 32.777 / 30.957 | 0.551 / 0.671 | 4.861 / 4.465 | 2.605 / 2.337 |
| Mali-G720 | 2.280 / 5.748 | 1.323 / 4.049 | 21.182 / 29.190 | 1.847 / 1.900 | 1.366 / 2.863 | 4.943 / 5.551 |

另做两次 30 秒连续滚动。按 `steady` 窗口统计，Adreno 呈现 113.79、119.67 FPS，Mali 呈现 117.45、119.47 FPS。两台手机均请求 144 Hz，采样时前者的系统应用请求范围为 1–120 Hz，后者为 60–144 Hz。四个窗口的短回复均直接送达，显示回读、GL / AHB 读取、跨 API 复制与 Vulkan 暂存字节无增量。这不覆盖切换应用或截屏。

相同测试中，强制交换间隔为 1 时 Adreno 的呈现降至约 61 FPS，保留异步交换。对照第三轮离屏跟踪中的 2–10.5 秒，回程线程改为等待首段数据后，`gfx-pipe-in` 的调度片段数在 Adreno 和 Mali 上分别从 22,944 和 5,641 降至 0。该窗口内仍有 Guest 线程持续占用 CPU。Mali 纹理测试吞吐损失约 67%，Adreno 两万次绘制的原生耗时跨批波动明显（20.652 至 32.777 毫秒）。持续 144 FPS 和整机吞吐目标均未达标。

**共享命令环对照**　同一 Android 17 桌面在两台设备上分别使用 pipe 和 gfxstream ASG。离屏 UI 回放的三轮中位数在 Mali-G720 上从 127.62 升到 173.16 FPS，在 Adreno 830 上从 197.38 降到 100.40 FPS。八通道场景在 Adreno 上也从 0.671 变为 1.897 毫秒。因此仅为已验证的 V2417A、PD2417、MT6989 组合在手动启用 Vulkan 时[自动请求 ASG](appos-graphics.md)。其他机型继续用 pipe。

在 Mali 上，ASG 的纹理采样从 4.049 降至 1.536 毫秒。两万次绘制仍需 30.510 毫秒，同期原生 21.209 毫秒，吞吐损失约 30.5%。GPU 频率在不同批次明显波动，不能将所有变化归因于传输方式。加入 fence 修复后，两次连续滚动的稳定区间呈现 116.54 和 116.68 FPS，均未增加显示回读、GL / AHB 读取和跨 API 复制。任务切换仍观察到半分辨率的快照读取。

**原生分辨率复测**　V2417A 全屏使用 1260 × 2800、Ranchu Vulkan 和 ASG。启动页沿用当前会话的渲染尺寸，避免一次性开关复位后显示为 640 × 1376。请求 144 Hz，三轮 30 秒列表滚动中 Guest 应用分别报告 125.77、124.90、125.00 UI 帧/秒。宿主输出图层在 27.62、24.58、24.65 秒的重叠连续采样中分别呈现 120.28、120.06、120.08 帧/秒，所有采样的显示模式均为 120 Hz。

同一会话持续约 6 小时，包含长时间静置，恢复后桌面与应用均可操作。前后 SystemUI、system_server、Launcher3 进程号相同。14,031 次交换无失败，显示回读为零，另有 5 次缓冲读取，共 8,820,000 字节。尚未验证持续满载和整机吞吐损失。

### 复测步骤

1. 选定同一设备、GSI、亮度、温控状态、网络、屏幕尺寸和密度。先在 640 × 1136 复现旧负载，再分别测手机原分辨率下的宿主和 Guest。每档至少三轮，交替先后顺序。固定 120 Hz 与 144 Hz 分开测，记录宿主实际模式。不要修改手机全局设置。
2. 用[同一个无权限 APK](../../scripts/guest-smoke/build.ps1)运行 `Measure UI frames`。Guest 通过系统文件选择器安装。先用默认策略，再勾选 `Request peak refresh rate` 请求当前分辨率最高档。记录启动前从当前模式[能无缝到达的最高刷新率](https://developer.android.com/reference/android/view/Display.Mode#getAlternativeRefreshRates())。仅测试窗口投票，结束或失焦时恢复。1 秒预热后统计 30 秒内不同的 [FrameMetrics 预期 VSync](https://developer.android.com/reference/android/view/FrameMetrics#INTENDED_VSYNC_TIMESTAMP)。`Mode/app Hz` 只比较首帧回调与结束时的显示模式和应用可见频率。`HWUI GPU` 是应用窗口[有效正时长](https://developer.android.com/reference/android/view/FrameMetrics#GPU_DURATION)的均值和样本数，无法代替宿主 GPU 耗时或上屏测量。失焦中断、回调丢失、动画关闭或测量条件不同都要单独标注。
3. 另测连续滚动和应用切换。使用下方命令采集**实际输出图层**，不要选中宿主控制栏或背景窗口。保持连续运动覆盖整个采样窗口。图层重建后重新选择。若采样不重叠，缩短间隔再测。另跑一轮 Perfetto 对照 `OpenAVM.*` 计数器，核对采样本身的开销。
4. 单独检查最近任务与从主页恢复。检查缩略图是否正确、有无黑图，核对 `display_reads`、`buffer_reads`、`read_pixels` 的变化。还需覆盖二次启动、触控、窗口重绑、安装和联网。

验收应用 1.3 增加两项读数。宿主和 Guest 使用同一版本，逐项对照。

- `Timeline step` 每隔约半秒在动画期间取一次[候选时间线](https://developer.android.com/reference/android/view/Choreographer.FrameData#getFrameTimelines())，显示相邻候选的最小和最大间隔、有效次数与总次数。只比较同一次回调内的候选，至少两项，预期呈现时间和截止时间的差值须一致且为正。[Android 14](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android14-release/services/surfaceflinger/Scheduler/EventThread.cpp#597) 和 [Android 17](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android17-release/services/surfaceflinger/Scheduler/EventThread.cpp#712) 按应用周期生成这些候选。厂商实现可能不同。
- `At/over budget` 统计总时长达到或超过[应用帧预算](https://developer.android.com/reference/android/view/FrameMetrics#DEADLINE)的帧数和有效帧数。总时长或预算非正的样本不参与。缺少有效数据时显示 `unavailable`。

若应用每秒报告约 48 帧，候选间隔稳定在 20.83 ms，先查刷新策略。若间隔约 6.94 ms，优先对照超时、回调丢失、应用出帧和交换等待。这两项读数只代表测试窗口，设置页和桌面的实际呈现需单独采集。

以下命令使用 Bash，先选定并核对 `serial`。将 `layer` 设为列表中完整的目标图层名，保留编号。含单引号的名称需要另行转义。原始采样和跟踪仅存本地。

```bash
adb -s "$serial" shell getprop ro.product.model
adb -s "$serial" shell dumpsys SurfaceFlinger --list | grep org.openavm
mkdir -p target/timing
adb -s "$serial" shell -T "sh -s -- '$layer' 150" < scripts/appos/sample-layer.sh > target/timing/layer.txt
python3 scripts/appos/layer-timing.py target/timing/layer.txt
adb -s "$serial" shell -T perfetto --txt -c - -o - < scripts/appos/frame-presentation.textproto > target/timing/gfx.pftrace
trace_processor query -f scripts/appos/frame-presentation.sql target/timing/gfx.pftrace
python3 scripts/appos/frame-report.py trace target/timing/gfx.pftrace
```

用 Bash 运行以上命令。Perfetto 跟踪可能包含其他图层信息，仅在本地保留。用 trace_processor v60 读取录制起止时间，在中间约 30 秒内对齐宿主计数轮询。按同一 SurfaceView 的帧号配对 Queue 与 PresentFenceSignaled，对呈现时刻去重。短录制、计数缺失、多个活动图层或数据丢失时不报告呈现率。检查丢失、重复和解析统计，计数缺失不可按零处理。

窗口内的 `request_hz` 是宿主请求，`actual_hz` 是应用收到的 Display 刷新率。一个窗口中出现多种值时全部列出，缺值时显示 unknown。二者都不能证明屏幕持续呈现不同内容。另核对 `guest_submit`、`host_recv`、`swaps` 和 `presented`，用固定窗口的 `present_s` 衡量配对呈现率。

用 `python3 scripts/appos/frame-report.py compare rounds.json` 对比同机同负载的至少三轮样本，每轮交换原生与 Guest 的运行顺序。输入字段见[报告脚本](../../scripts/appos/frame-report.py)。只有实际模式、持续新帧与整机负载均有证据时才评估联合目标。`sustained_fps` 应填写各轮实际持续新帧率的最低值，无法判断内容是否重复时留空。离屏吞吐不能填入该字段。

### 共享缓冲与会话回归

以下为两台 4 KiB 页设备一次集成测试的结果。两台均请求跟随屏幕。PPG-AN00 的应用可见刷新率在 60 和 120 Hz 间切换，宿主请求从 144 降至 120 Hz。V2417A 在本次滚动中收到 120 Hz，热状态为 2。不同系统和温控条件不宜横向比较。

| 系统与路径 | 稳态窗口 | 合成提交 | 宿主入队 | 成功交换 | 配对呈现 | 呈现率 | P95 间隔 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| PPG-AN00 · DP11 · Ranchu Vulkan 管道 | 27.5169 s | 3944 | 3121 | 3944 | 3121 | 113.42 FPS | 16.66 ms |
| V2417A · CP2A · Mesa Vulkan ASG | 27.5774 s | 2732 | 2750 | 2731 | 2750 | 99.72 FPS | 16.53 ms |

两个滚动窗口内 GL 和 AHB 读取字节增量均为 0。计数器按轮询采样，统计边界与图层事件并不完全一致。CP2A 切换任务的独立采样中，AHB 读取 3,528,000 字节，恰为一帧 630 × 1400 RGBA，另有 34,596 字节 GL 读取。运行期间仍有 CPU 复制。PPG-AN00 在包含多次切换应用的整段会话中有 5559 次成功交换和 1 次交换失败，返回后可继续交互。

PPG-AN00 上，使用哈希相同的测试应用做 1080 × 2400 HWUI 离屏列表回放，热状态为 0。按 Guest 先跑、原生先跑、Guest 先跑的顺序，原生为 416.88、449.18、392.47 帧/秒，Guest 为 178.72、182.88、182.73 帧/秒。两组中位数计算的吞吐损失为 56.17%。该单项未达标，整机损失仍待测。

[采样脚本](../../scripts/appos/sample-layer.sh)先排除旧记录，再每隔约 180 ms 取样。用第二列实际呈现时间去重，排除 0 和待定值。分母按手机端经过时间计算，间隔分位数取最近秩。首行刷新周期仅供核对，采样不验证每次内容都不同。[Perfetto](https://developer.android.com/tools/perfetto) 可查看各阶段累计计数，比较同一稳定区间的增量。144 FPS 要求屏幕实际运行在足够高的模式，并持续呈现对应数量的独立新帧。同负载吞吐损失按 `1 − Guest 吞吐 / 宿主吞吐` 计算，必须严格低于 30%。受刷新率封顶的单个 UI 负载不能代表整机损失。
