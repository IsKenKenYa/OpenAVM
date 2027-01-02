# AppOS 宿主图形与输入

[构建脚本](../../scripts/appos/build-gfx.sh)为后端 B 生成 ARM64 共享库与归属通知。上游图形入口采用 GLES，关闭 Vulkan。它依赖配套的 Goldfish 图形设备、Guest 端驱动和输入设备。仅加载这两个库不能证明 Android 17 已有画面、触控或硬件加速。

## 来源和修改

| 组件 | 固定版本 | 用途与许可 |
| --- | --- | --- |
| [AppOS](https://github.com/jacksonlin-labs/AppOS/tree/534fd482ab53791365a2f51b476595e8cfcac381) | `534fd482ab53791365a2f51b476595e8cfcac381` | Apache-2.0，Copyright 2026 AppOS contributors。复用 `gfx/entry`、`gfx/patches/0001-android-ndk-cmake.patch`、构建和检查脚本，以及 `loader/app/jni/gfx_jni.c`。 |
| [Google gfxstream](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/) | `b09afb626f0c336eb2b239564e72ba659c57b794` | 主项目 Apache-2.0，保留各第三方目录的独立许可。应用 AppOS 固定的 Android CMake 补丁，编入其图形入口。 |
| Android NDK | 本机 r30，`30.0.16248370` | 构建目标 API 34。保留 NDK、工具链和 LLVM 通知。LLVM 运行库按 Apache-2.0 WITH LLVM-exception，Bionic 详见清单与原文。 |

OpenAVM 在临时目录调整构建工具发现、固定源码取用、并发数及 16 KiB ELF 段对齐。通过 `-ffile-prefix-map` 将源码根和 NDK 路径分别映射为 `AppOS` 与 `NDK`，避免把用户目录和临时目录写入诊断字符串。为适配新版 Ninja 的依赖格式，关闭 CMake 额外生成的链接器依赖清单，保留编译器依赖记录。上游 `bom.py --check` 逐项检查编译输入并另外列出 NDK 静态组件，`check_artifact.py` 复核动态依赖。工程额外核对两库的 LOAD 对齐和后端的四个导出。16 KiB 对齐不代表运行时能在 16 KiB 设备上执行。

## 六份头文件的许可核对

上游扫描器把匹配较短授权语句的文件标为 `ISC`。原文中实际包含以下三类宽松授权。按本仓 Apache-2.0 / MIT / BSD 兼容要求逐份判断，保留原文和版权归属，不将其重新标成 Apache-2.0。

| 构建输入 | 核对结果 | 分发要求 |
| --- | --- | --- |
| [X11](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/third_party/x11/include/X11/) 的 `X.h`、`Xutil.h`、`keysym.h`、`keysymdef.h` | The Open Group 与 Digital Equipment Corporation 的 MIT/X11 类授权，允许使用、复制、修改和分发。 | 保留两个权利人的完整版权与许可声明及免责声明，在随附文档中保留通知。未经书面授权不得借权利人名义宣传。 |
| NDK `sysroot/usr/include/inttypes.h` | Todd C. Miller，1997、2005。ISC，允许有偿或无偿使用、复制、修改和分发，属 BSD 类兼容条款。 | 保留版权与授权原文及免责声明。 |
| NDK `sysroot/usr/include/math.h` | Sun Microsystems，1993。SunPro 简短授权允许使用、复制、修改和分发。 | 完整保留 SunPro 声明。 |

上述六份授权均不要求公开衍生代码或采用特定项目许可证。构建脚本使用文件路径和完整 SHA-256 锁定已审阅的输入，在通知中保留其原始许可段落。若清单中的短式条目增减、头文件变化、出现未登记许可标签或新的第三方组件，停止生成可供打包的通知，先复核来源与条款。GLM 选择 MIT；Vulkan 头的双许可可选 Apache-2.0 或 MIT。完整上游许可文本覆盖的工具和产品范围大于实际二进制，应结合本次清单核对实际输入。

## 离线构建与 APK 归属通知

1. 使用已有的 `target/appos/AppOS-534fd482ab53791365a2f51b476595e8cfcac381.tar.gz`，SHA-256 为 `e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd`。脚本从 `target/appos/gfxstream/upstream` 读取固定 Git 对象。首次缺少时，可经授权设置 `OPENAVM_FETCH_GFXSTREAM=1` 只取指定提交。脚本不安装开发工具。
2. 使用 Bash 运行 `bash scripts/appos/build-gfx.sh`。需要 Git、patch、NDK、Python、CMake 和 Ninja。Windows 可用 Git Bash、NDK 自带 Python 与已有的 Visual Studio CMake 和 Ninja。若不在 PATH，设置 `APPOS_CMAKE` 与 `APPOS_NINJA` 为两个程序的绝对路径。可设置 `OPENAVM_GFX_JOBS`，默认 6。
3. 仅在脚本成功结束后采用其输出目录。将同轮 `gfx/out/arm64-v8a/libapposgfx.so`、`libgfxstream_backend.so` 置入调试变体生成的 `jniLibs/arm64-v8a`。将同轮生成的 `assets` 目录作为调试变体的 Android assets 源目录，保留 `assets/openavm-licenses/appos-graphics.txt` 和 `assets/openavm-licenses/appos-graphics-bom.tsv` 两个 APK 路径。不得只复制库。通过工程许可页面或随附文档提供这些通知。保持当前主 APK、Release 选择逻辑及其他第三方声明独立。
4. 核对本次 `SHA256SUMS` 和 APK 中条目解压后的字节。确认 JNI 原生方法名和回调未被混淆。检查 `appos_gfx_start`、`appos_gfx_status`、`appos_gfx_set_window`、`appos_gfx_input` 全部存在。许可证资产不完整或无法验证时停止打包。

## 合成与提交

[合成补丁](../../scripts/appos/gfx-compose-post.patch)启用 gfxstream 的主屏合成后提交逻辑。`FrameBuffer::Impl::compose` 收到合成回调后按 `needPost` 提交。[GL 合成器](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/host/gl/compositor_gl.cpp)仅在该回调中确认 CPU 命令已提交，显示路径仍需等待图像栅栏。补丁取消 AppOS 对命令流的提前计时和末帧重发。扫描器只用于统计。保留原生窗口路径，不注册读取像素的 post 回调。

`composes` 是扫描到的主屏合成指令数，`compose_posts` 和 `compose_post_fails` 记录合成后调用 `post` 的结果。直接提交的帧不在这组计数中。验证实际呈现仍需按同一时间窗采集宿主 SurfaceFlinger 的图层时间戳并核对画面内容。

### Guest 帧率与同步

CP2A 的 Ranchu 单模式显示单独关闭 Guest 的 `ro.surface_flinger.enable_frame_rate_override`，避免 SurfaceFlinger 再为应用分频。只在该镜像的 `ro.hardware.egl=emulation` 分支生效。物理屏幕仍由宿主调度。复测应关闭样例的峰值请求，记录持续滚动时的应用时钟和 Perfetto 实际呈现间隔。曾观察到 144 Hz 虚拟模式下应用时钟为 20.57 Hz，关闭覆盖后恢复到 144 Hz。应用时钟不能作为呈现帧率，重复的界面帧或高负载下的丢帧需另查。

[Goldfish HWC3](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android17-release/hals/hwc3/DisplayFinder.cpp) 从 `ro.boot.qemu.vsync` 取得固定显示时钟。主屏使用[端口 0](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android17-release/hals/hwc3/Display.cpp)。GPU 启动复用同一协商频率，生成 Vendor 的 [display_port_0.xml](../../scripts/appos/display_port_0.xml)，同时设置默认和峰值刷新率。它不写用户设置，不新增显示模式。宿主窗口和 Surface 另向手机请求刷新率，最终模式由手机系统决定。

Android 17 的 [DisplayModeDirector](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/display/mode/DisplayModeDirector.java#1295) 使用默认渲染上限。缺少显示配置时，[RefreshRateData](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/display/config/RefreshRateData.java) 回退到[框架资源](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/core/res/res/values/config.xml)，AOSP 默认 60 Hz。在允许按整数分频渲染的固定 144 Hz 模式下，[SurfaceFlinger](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android17-release/services/surfaceflinger/Scheduler/RefreshRateSelector.cpp#206) 可选的最高不超过 60 的频率是 48 Hz。该解释与[旧样本](reuse-and-refresh.md#旧采样复核与复测标准)吻合。离线核对 DP11.261030.003 的框架资源和系统服务，默认值为 60、峰值为 0，支持按端口查找配置。仍需验证运行时投票。[游戏专用上限](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/services/surfaceflinger/sysprop/SurfaceFlingerProperties.sysprop)不能用来解释系统设置页。

[Ranchu](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android17-release/hals/hwc3/HostFrameComposer.cpp) 发送异步合成命令后仍要取得同步栅栏。固定版 gfxstream 在同步与异步命令中都调用 `FrameBuffer::compose`。参照[上游句柄处理](https://github.com/google/gfxstream/blob/main/host/render_control.cpp)，按返回的 `*outSync` 查找栅栏，避免将输出参数地址当成栅栏对象。仅对直连窗口的桌面会话省去额外的 `scheduleVsyncTask` 软件时钟等待，保留 Goldfish 时间线、SyncThread 和图像同步。旧版是否实际触发该额外等待没有计数证据。

[同步补丁](../../scripts/appos/goldfish-sync.patch)在同一次打开的 `/dev/goldfish_sync` 上按提交顺序分配栅栏。安装文件描述符和写回 Guest 结果都成功后才提交时间点并请求宿主等待。失败时没有宿主回调，提前消耗时间点会让下一次成功提交多等一次回调。写回期间不持有时间线锁，先前的栅栏仍可完成。合并栅栏同样在写回成功后登记等待。

用 AppOS 的测试构建运行 `m3_05_sync` 和 `m3_05_sync_merge`。前者向只读结果缓冲区提交，检查 `EFAULT` 后的时间点和工作计数不变，随后重试并用一次推进唤醒。后者检查跨时间线合并和同一时间线上的先后关系。这两项使用模拟宿主，实际 GPU 回调和呈现仍需单独验证。

### 共享缓冲和读回边界

命令传输沿用 AppOS 图形管道。VFS 在同一接收线程复用 64 KiB 暂存区，仅图形管道采用较大上限。渲染端直接读入 gfxstream 的 `RenderChannel::Buffer`，小请求走内联存储，读满后下一次最多取 64 KiB。读取只取当前可用字节，不等凑满一包。原有合成扫描器在转移缓冲所有权前检查有效字节，通道接受后才计入合成数。这项改动处理命令分片，像素读回另计。

短回复复用 AppOS 的 `KIND_PIPE` 握手和 `SCM_RIGHTS`。服务可附带已打开图形管道的套接字副本。渲染端按当前会话校验服务连接的进程和 UID，另查副本为同 UID 的匿名 Unix 流套接字。创建副本对应套接字对的是 Guest 的 `loader/shim/vfd.c`，其 PID 与服务不同。直写只用 `MSG_DONTWAIT`，不改变共享文件状态。首次短写或背压后，未写尾部与后续回复都经原服务队列返回，避免乱序。旧端或无副本时仍使用原路径。渲染端只关闭副本，管道生命周期由 VFS 管理。 回程线程在收到首段数据前用 AppOS 的 `Sock.wait` 等待读事件。直写完整回复时无需唤醒该线程。出现回退后继续使用原读取循环，挂断时先读完积压数据。

**桌面图形协商**　Ranchu 桌面选择 gfxstream 的 `GOLDFISH_GRALLOC`，与 Guest 分配器的 YV12 平面步长一致。Cuttlefish 探针继续用 `MINIGBM`。分配器匹配只能修正传输布局，解码出的内容仍需单独验证。

CP2A 桌面的多个线程并发创建 Vulkan 管线时，原先的解码器会让同一进程的其他命令等到驱动编译完成。换成 pipe 仍可复现。[移植上游修复](../../scripts/appos/gfx-vk-pipeline.patch)后，在输入句柄解码完成并且快照关闭时，先推进进程序号，再调用驱动创建图形或计算管线。快照开启时仍按原顺序执行。ARM64 等待循环复用上游的让步和短暂休眠。保留进程退出检查、同步栅栏和错误路径。

Ranchu Vulkan 恢复 gfxstream 的命令缓冲和描述符批处理，ASG 与 pipe 共用该协商，GLES 回退不受影响。回归时覆盖多次冷启动、动态壁纸与模糊、应用切换、长列表滚动和 Vulkan 场景，检查 system_server、SystemUI、桌面进程是否重启，分别统计稳态与全程回读。

**共享命令缓冲（ASG，实验）**　在带图形引擎的 Debug 构建中，勾选「优先使用 Vulkan」后，默认仅在已验证的 V2417A（PD2417、MT6989）请求 ASG。其他设备和 GLES 继续用 pipe。显式传 `-PopenavmGfxAsg=true` 或 `false` 可对照两种传输，默认值为 `auto`。启用仍需 4 KiB 页、宿主声明 ASG 与 Vulkan 均可用、Guest 驱动校验完整。缺少任一条件就不启用 ASG。已经建立的连接若断开，需重启会话。

[地址空间设备](../../scripts/appos/goldfish-asg.patch)按文件分配独立的带封印 memfd，只允许映射该文件的 12 KiB 环和 1 MiB 数据区。[宿主入口](../../scripts/appos/gfx-asg.patch)通过会话认证后交给 gfxstream 的 Renderer、RingStream 和 RenderThread。进程管理、DMA 和同步仍用现有 AppOS 通道。ASG 传递命令与回复，像素共享仍由 AHardwareBuffer 负责。

共享环的命令与回复仍由 gfxstream 处理。RenderThread 在上游 `onUnavailableRead` 回调中直接读取已有 Unix 流套接字的唤醒字节。先到的提醒留在内核队列里，同一次读取可以合并多个提醒。写端使用 AppOS 的非阻塞发送，队列满时已有待处理提醒。控制线程仅监听对端断连，置错并唤醒可能卡在大块传输、已满回复环或读取中的消费者，等消费者退出后再解除映射。

`asg_created` 统计已成功握手的连接，`asg_notifications` 统计已读取的有效提醒字节，`asg_errors` 统计连接与通知错误。提醒允许合并，不能据此推算唤醒次数或命令条数。旧版 pipe 的字节和 `composes` 扫描计数不能覆盖 ASG，实际出帧需同时检查 `compose_posts`、`native_swaps` 与宿主呈现轨迹。[套接字测试](../../scripts/appos/gfx-reply-test.cpp)覆盖提前通知、多字节校验和双等待者退出，Rust 的 `gfxdev::asg_tests` 覆盖发送队列饱和及断连。

[环形缓冲测试](../../scripts/appos/asg-stream-test.cpp)与当前补丁后的 `host/ring_stream.cpp`、上游 `host/address_space/ring_buffer_unittest.cpp` 一起用 NDK GoogleTest 编译。沿用宿主的 GLES、快照开关和头文件路径，链接 gfxstream 的 `host_address_space`、`host_common`、`common_base` 和 `common_logging` 静态库，Android ARM64 链接使用 `-Wl,-z,max-page-size=16384`。在两台设备上验证并发、唤醒和退出，性能用下面的桌面负载单独测量。

[Android 合成目标](../../scripts/appos/gfx-android-target.patch)在主屏尺寸的 RGBA8 合成目标首次使用时申请 [AHardwareBuffer](https://developer.android.com/ndk/reference/group/a-hardware-buffer)。复用 gfxstream 的 EGLImage 导入流程，使用 [EGL_NATIVE_BUFFER_ANDROID](https://registry.khronos.org/EGL/extensions/ANDROID/EGL_ANDROID_image_native_buffer.txt) 绑定纹理。合成会覆盖目标像素，导入时无需保存旧图。按 [EGL 客户端缓冲生命周期](https://registry.khronos.org/EGL/extensions/ANDROID/EGL_ANDROID_get_native_client_buffer.txt)释放分配方的引用。分配、导入或首次帧缓冲检查失败时沿用普通 GL 存储，同一目标不逐帧重试。

宿主仍经过 gfxstream 的 GL 绘制和 EGL 窗口交换。没有把同一缓冲直接交给屏幕扫描，也未消除驱动内部可能发生的复制。

Ranchu 的 [Mapper 5](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android17-release/hals/gralloc/mapper.cpp#601) 在 CPU 读取非 YUV 图形缓冲时要求 `ANDROID_EMU_read_color_buffer_dma`。例如从应用回到主页时，系统可能为最近任务生成缩略图。AppOS 已提供通过文件描述符共享的地址空间、块分配、映射和 DMA 地址转换。此版本未实现完整的共享槽分配协议。只在会话映射可用时通过 gfxstream 的直接内存路径提供上述能力，校验 DMA 目标区间，不启用共享槽分配器。

GPU 会话结束后查看调试包的 `cache/appos.log`。计数按会话取差值，缺失或倒退记作 `unknown`。跟踪开启时沿用 250 ms 状态轮询，将差值写入 [Perfetto](https://perfetto.dev/docs/data-sources/atrace) 的 `OpenAVM.*` 计数器。无需逐帧 Binder 调用。

| 计数 | 解释 |
| --- | --- |
| `pipe_reads`、`bytes_in`、`bytes_out` | gfxstream 从图形管道成功读取的次数、收到的命令字节和返回的字节。用同一时段的 `Δbytes_in / Δpipe_reads` 观察分片，读次数为零时不计算。一次读取可含多条命令，也可能只含半条。 |
| `reply_direct_bytes` | `bytes_out` 中直接写入 Guest 的字节。总量使用同一份直写采样值加上成功转交给服务的字节。无此计数的旧渲染器报告 `unknown`。 |
| `ahb_import`、`ahb_fallback` | 首次导入并通过帧缓冲检查的目标数、尝试后回退的目标数。一份成功导入的目标可服务很多帧，持续绘制时导入计数可以不变。 |
| `ahb_read_bytes`、`ahb_read_us`、`ahb_read_fails` | 共享 AHB `lockPlanes` 读回成功复制的字节、耗时和失败次数。失败包括映射失败、格式或布局不满足以及解锁失败；失败时仍走 gfxstream 读取。 |
| `ahb_cpu_fallbacks`、`ahb_export_fallbacks` | CPU-readable AHB 失败后降级到 GPU-only AHB 的次数，以及 GPU-only AHB 也失败后走原非 AHB 导出路径的次数。两者为零不代表未发生 AHB 尝试。 |
| `buffer_reads`、`display_reads`、`read_pixels` | gfxstream FrameBuffer 的 RGB/YUV 读取请求数、其中与虚拟屏幕同尺寸或宽高对调的请求数、所有请求的累计像素面积。面积不等于传输字节数。应用的其他 GL 读像素指令和驱动内部复制可能未统计。 |
| `surface_fences`、`triggers`、`incs`、`unanswered` | 直连窗口路径处理的合成栅栏、触发等待、时间线推进和未响应请求。各计数涉及的操作范围不同。 |
| `native_swaps`、`native_swap_fails` | 宿主 `libEGL` 实际执行 `eglSwapBuffers` 的成功和失败次数。进入驱动前拒绝的请求不计入。旧版 `egl_swaps` 在 [gfxstream 包装层](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/host/gl/glestranslator/egl/egl_imp.cpp#1262)统计，可能漏掉[系统返回的失败](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/host/gl/glestranslator/egl/egl_os_api_egl.cpp#848)，新版宿主要求使用新版渲染器。首次提交还要核对新会话和渲染器状态。 |
| `egl_lock_us`、`native_swap_us` | 交换前获取驱动锁和执行系统 EGL 交换的累计耗时，单位为微秒。包括线程被调度出去的时间，后者包含失败调用。按同一时间窗除以总调用数可估计平均耗时，无法据此推算 GPU 执行时间或实际上屏帧率。 |

切换应用时，Android 可能为最近任务保存快照。沿用镜像自己的[任务快照配置](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/wm/TaskSnapshotController.java#92)，由系统决定[截取图层](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/wm/AbsAppSnapshotController.java#332)的比例和像素格式。GPU 会话不再覆盖预览质量。[持久化](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/wm/SnapshotPersistQueue.java)可能需要软件位图。分别测量连续动画、冷启动与热切换，检查最近任务内容、恢复后的应用状态、读取字节和耗时。仅凭读取尺寸无法确定调用来源。

## 构建验证

使用 Windows 存量工具链与 NDK r30 实测。原始构建有 220 个 Ninja 步骤，共享目标版增量复用 192 个编译对象中的 176 个，清单记录 1,550 项。上游构建仍报告构建信息宏重定义与 `initLibrary` 的 C 链接返回类型警告。后端只依赖 `libc.so`、`libdl.so`、`liblog.so`、`libm.so`、`libnativewindow.so` 和 `libEGL.so`。两库和两个通知文件的摘要及路径去标识均已复核。未知许可证、未登记第三方依赖、新增或缺失短授权文件、路径替换和摘要变化这六种负例均在生成资产前失败。以上检查不包含安装、渲染或输入。

## 连接边界

[静态 JNI 绑定](../../host-app/app/src/main/java/com/jacksonlin/labs/appos/Main.kt)保留上游要求的类名和签名。两个诊断回调 `readback` 和 `gesture` 均返回失败，不开放像素读取或手势回放。[宿主适配](../../host-app/app/src/main/java/org/openavm/userspace/AppOsGfx.kt)通过 Android AIDL 将窗口及输入交给[应用私有图形服务](../../host-app/app/src/debug/java/org/openavm/userspace/AppOsGraphicsService.kt)，不经 Binder 发送屏幕像素。服务使用 `gfxStart` 绑定窗口，通过 `gfxSetWindow` 重绑窗口，调用 `gfxInput` 传递触控与按键。加载器的 `APPOS_GFX_HOST` 与图形监听端使用相同的随机名称，保留同 UID 对等方校验。

窗口创建和重建通过 [StateFlow](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/) 通知后台协程，重绑与 250 ms 状态采样独立。每次挂接单独标识，即使 `SurfaceView` 复用同一对象，旧回调也不能摘除新窗口。重绑串行执行，期间多次替换只处理最新窗口。服务返回失败时，已失效或已替换的窗口可等待下一次挂接。当前有效窗口被拒绝或服务异常时结束会话。验收时快速切换窗口，检查末帧重发、触控与冷启动首帧，分别记录重绑耗时和实际呈现时间。 GPU 直显使用 Android 14 的 [SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT](https://developer.android.com/reference/android/view/SurfaceView#SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)。窗口暂时不可见时仍可能有 EGL 交换在途，Surface 保留至视图解绑。应用离开前台仍会取消会话。软件画面沿用默认生命周期。

上游没有停止监听的 JNI 接口。复用旧渲染器时曾出现第二次启动黑屏，尽管已收到启动完成事件且合成计数仍有增长。调试版每轮绑定独立的 `:gfx` 进程，解绑销毁服务时只结束该进程。主界面和系统镜像不受影响。验收需要连续启动两次，并逐次核对实际画面。

## Goldfish 桌面实验

使用 [Android 17 ARM64 37.2 r08](https://dl.google.com/android/repository/sys-img/android/arm64-v8a-37.2_r08.zip) 的 `arm64-v8a/vendor.img`，版本 `CE4A.260930.018 / 17096306`。本机按区间读取 ZIP，校验该条目的 CRC32 `8c76627e` 和解压后 SHA-256 `92918387a588717e0f8144e9ca6b0c267436904c9e044c34dc78b47f33a597f1`，未验证整包摘要或 AVB。

1. 从有权使用的本地镜像提取 Vendor。将含 `bin`、`lib64`、`etc` 的目录作为 `VENDOR_ROOT`，用现有 NDK 的 `llvm-readelf` 运行 `python3 scripts/appos/goldfish-stage.py "$VENDOR_ROOT" "$LLVM_READELF"`。脚本离线检查[清单](../../scripts/appos/goldfish-17096306.txt)、43 个 ARM64 ELF 的依赖与 16 KiB LOAD 对齐、3 个 VINTF 片段和原始 NOTICE。检查未覆盖运行时动态加载或 16 KiB 页设备启动。
2. 使用含[桌面补丁](../../scripts/appos/goldfish-display.patch)的 AppOS 运行时和下文的 `-PopenavmGfxProbe=true` Debug 变体。保留 DP11 及其非图形配套组件。虚拟机停止时，将 `target/goldfish-37.2/openavm-goldfish-17096306.tar` 作为 `BUNDLE`，仅执行下文的 `adb ... exec-in` 解包命令。原始 NOTICE 随缓存保留。46 个 Vendor 路径对应 16 个通知内容 ID，汇总 XML 有格式错误，路径匹配不能替代逐项授权核对。请勿发布此归档或将其加入 APK。
3. 在「设置」的「显示与性能」分组中启用 GPU 桌面，默认仅本次有效。启动时[核验缓存](../../scripts/appos/openavm_egl.rs)，选用该版本配套的 Ranchu 分配器、Mapper、[HWC3](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/android17-release/hals/hwc3/) 与模拟 GLES 库，跳过普通预览服务。显示配置和请求频率通过 bootconfig 提供。普通启动继续使用原有图形栈。

**可选 Ranchu Vulkan**　在第 1 步的命令末尾加 `--vulkan`，从相同 Vendor 验证 [Vulkan 驱动、zlib 和 Zstandard](../../scripts/appos/goldfish-vulkan-17096306.txt)。使用第 2 步的方式额外导入 `openavm-goldfish-17096306-vulkan.tar`。它有独立目录，共 50 个文件，含 46 个 ARM64 ELF。保留原来的 47 文件 GLES 缓存。两个归档都只用于本机调试。

开启 GPU 桌面后可勾选「优先使用 Vulkan」。宿主 [gfxstream](../../scripts/appos/gfx-vulkan.patch) 检查首个图形队列族、版本及外部共享能力。只有宿主已初始化且整组缓存通过校验，Guest 才选择 `vulkan.ranchu`。该配置的 SurfaceFlinger 使用线程化 SkiaVk RenderEngine，GLES 配置保留线程化 SkiaGL。未开启、组件不全或协商失败时沿用 GLES。会话中途驱动崩溃需停止后重新启动。

**动态壁纸与 YV12**　原版 [Goldfish 分配器](https://android.googlesource.com/device/generic/goldfish/+/296e55aa0244e8929e393e00e34471fef2a5d662/hals/gralloc/allocator.cpp)对多平面返回零行跨度。按 [YV12 布局](https://android.googlesource.com/platform/hardware/interfaces/+/refs/heads/android17-release/graphics/common/aidl/android/hardware/graphics/common/PixelFormat.aidl)，可由 CPU 访问的 YV12 窗口须返回亮度平面实际行跨度。Mapper 5 使用同一个值。宽 1200 时，亮度每行 1200 字节，两色度行各 608 字节。修复转绿不需要替换系统壁纸或重新编码资源。

[Surface::lock](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/gui/Surface.cpp#2700) 会同时申请读写。只在整帧 YV12 写锁且分配用途限于 CPU、纹理采样与合成读取时，保留共享平面，省掉旧纹理回读。仍等待 acquire fence，执行缓存同步和解锁上传。局部访问、只读锁、主动重读、其他格式及可能由设备写入的分配仍走上游路径。

在已经选好 ARM64 Goldfish 产品的 Android 17 源码环境中，对上述固定提交的 `hals/gralloc` 目录应用[补丁](../../scripts/appos/ranchu-yv12.patch)（`patch --fuzz=0 -p1`），用其 [Android.bp](https://android.googlesource.com/device/generic/goldfish/+/296e55aa0244e8929e393e00e34471fef2a5d662/hals/gralloc/Android.bp) 增量构建 `m android.hardware.graphics.allocator-service.ranchu mapper.ranchu`。将 `OPENAVM_RANCHU_GRALLOC` 设为此构建的 `$ANDROID_PRODUCT_OUT/vendor` 后构建 AppOS 运行时。该输入须来自自己信任的构建，脚本会核对文件类型、16 KiB 对齐、入口和依赖，记录两份摘要。只对 CP2A 的 Ranchu 显示生效。省略此输入将沿用原缓存，可能出现绿色画面。

回归需从冷启动录到动态锁屏，再解锁、展开两个面板、唤醒和重开应用。按每个阶段分别看 `read_pixels`、`display_reads`、`gl_read_bytes` 和跨 API 复制。640 × 1376 的桌面不等于 1200 × 2608 的视频，只统计桌面大小的回读会漏报视频传输。

**Zygote 与系统效果**　常规 Ranchu Vulkan 实例沿用 Goldfish 的预加载策略。CP2A 在同一个入口初始化 HWUI 的模糊着色器，跳过整个入口会导致桌面或设置进程缺少效果对象。若此时加载 Vulkan，进程专属的 Goldfish 连接会触发 Zygote 的文件描述符检查。[系统侧 init 配置](../../scripts/appos/openavm-display.rc)让 Zygote 走 [EGL 预加载](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/libs/hwui/apex/jni_runtime.cpp)，等 [SystemServer](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/java/com/android/server/SystemServer.java) 发布启动计数再让应用使用 SkiaVk。保留原系统的背景模糊设置和文件描述符检查。回归时分别在桌面与浅色设置页展开左右面板，检查背景随内容变化、文字对比度和进程连续性。另查驱动映射、Vulkan 提交和实际呈现时间。

选择「记住图形设置」后，普通启动和启动并安装均在首帧提交且用户停止或切到后台结束会话时保存选择。只记住 GPU 桌面、手机分辨率选项和 Vulkan 偏好，尺寸与驱动能力在下次启动时重新检查。启动前先移除上次记录，进程崩溃或启动失败后需手动重试。关闭记忆、关闭 GPU 桌面或替换 GSI 会清除对应选择。诊断不会写入 GPU 偏好。

安装 APK 复用普通桌面的显示路径。软件预览按会话标识关联安装请求，GPU 桌面直接使用渲染服务生成的随机标识，无需额外启动预览捕获服务。两条路径均由同一个安装服务核对请求，停止后按目标实例核对安装结果。

图形进程注册与渲染指令走不同连接。[控制通道](../../scripts/appos/goldfish-vk-map.patch)等 gfxstream 建立进程序列号后再向 Guest 返回进程 ID。共享映射只接受本连接拥有的分配和唯一匹配长度的数据 FD。AHardwareBuffer 在 GPU 间共享时无需经 CPU 搬运像素。线性图片的显式主机访问、无法共享的格式和任务缩略图仍可能发生复制。用 `vk_submits`、`vk_cb_releases` 和 `vk_cb_wait_us` 核对实际工作与等待开销，另查 `gl_read_bytes`、`vk_staged_bytes`、`vk_linear_in/out`、`vk_to_gl_bytes` 和 `gl_to_vk_bytes`。仅声明扩展不能证明外部栅栏已正确传递。

同步文件按 [Mesa 的导出流程](https://android.googlesource.com/platform/external/mesa3d/+/875160ed32cc5bc32777fa04870a0a57ed38c987/src/gfxstream/guest/vulkan_enc/ResourceTracker.cpp#6474)区分处理。控制连接在显示参数之后协商 gfxstream 的信号量句柄类型。二值信号量等待 Guest 显式通知，VkFence 和队列提交释放图像各用独立时间线。超时、注册失败、控制连接断开时以错误状态唤醒相应的宿主等待。未验证真实 GPU 丢失后的整机恢复。

**CPU 可读共享 AHB（RGB565 / RGBA8888）**　格式本身不授予 CPU 读权限。Guest 分配器在 `rcCreateColorBufferDMA` 前通过既有 `rcSetProcessMetadata` 发送 `openavm.cb_usage`（固定 8 字节 `uint64_t`，一次性）。宿主在 `rcCreateColorBufferDMA` 入口先取走并清空 thread-local 槽；创建失败、payload 长度不对或值为空时同样清理，其他 metadata key 不受影响。宿主只把 `CPU_READ_MASK` 位传给 `ComputeAhbShapeKey`/`allocAhb`，GPU-only 资源保持 GPU-only；目前仅 `R5G6B5_UNORM` 与 `R8G8B8A8_UNORM` ColorBuffer 传递该 usage。Vulkan 完成后，CPU 可读共享 AHB 可用 `AHardwareBuffer_lockPlanes` 读取（使用分配的实际 CPU usage），按实际行跨度填充 Guest Mapper 提供的目标；后续纯读取复用同一缓冲，GL 访问或重新写入时失效。暴露给 GL、映射失败、局部读取、格式不匹配或不满足布局要求时继续走 gfxstream 读取。分开统计 `ahb_read_bytes/us/fails`、`gl_read_bytes` 和 `display_reads`。共享映射仍会为 CPU 调用方复制所需字节。

**延迟布局池与回退**　`stashPendingDeferredLayoutAhb` 按 AHB 实际 usage（含 CPU 位）入池；CPU-readable ColorBuffer 跳过 GPU-only probe 池，按实际 CPU usage 重新分配并查询属性，GPU-only 重试仍可复用同形 probe，成功后清理同形 GPU-only probe，避免 key 不匹配与残留。AHB 导入按“请求的 CPU usage → GPU-only AHB → 原非 AHB 导出路径”顺序回退：`allocAhb` 失败、AHB 属性查询失败或无 `allocationSize`、无满足属性标志的 memoryType 都会进入下一级，Vulkan 缓冲仍通过 GPU-only AHB 或原导出路径分配。`ahb_cpu_fallbacks` 统计 CPU-readable AHB 降级为 GPU-only 的次数，`ahb_export_fallbacks` 统计最终走非 AHB 导出路径的次数。

**宿主 gralloc 影响（待真机验证）**　普通 RGBA8888（以及 RGB565）CPU_READ 分配会在 AHB usage 中带上 `CPU_READ_*` 位，宿主 gralloc 可能因此选择不同的布局/压缩策略（例如关闭 UBWC/压缩，改变 stride、rowPitch、内存类型或分配大小），进而影响 Vulkan 导入、EGLImage 共享、GPU 采样与性能。当前未在真机验证，不宣称无回归；需在目标设备（iQOO V2417A / PD2417）核对普通 RGBA8888/RGB565 最近任务快照、锁屏与动态壁纸 YV12、GPU-only 资源布局与压缩、`ahb_cpu_fallbacks`/`ahb_export_fallbacks`、像素/透明度/色序/行距/旋转以及性能。GLES 回退与实例隔离保持原路径。

宿主测试：`clang++ -std=c++17 -Wall -Wextra -Werror -I <patched-gfxstream>/host/common/include scripts/appos/ahb-read-test.cpp -o /tmp/ahb-read-test && /tmp/ahb-read-test`（可另加 `-fsanitize=address,undefined`）。覆盖 metadata 消费与清理、shape key 含 CPU usage、CPU-readable 跳过 probe 池、AHB 回退顺序与 memoryType 过滤，以及非紧密 stride、部分读取、GL 访问、重复读、重新写入等 helper 逻辑；不覆盖真实 gralloc 与 Vulkan 驱动。

「手机屏幕」使用当前 Display.Mode 的物理宽高，按屏幕旋转调整轴向。「虚拟系统渲染」显示本次实际选择的 Guest 模式，适配窗口时会预留上下操作栏。启用「使用手机分辨率」后按启动时的宽高和系统配置密度建立图形会话，旋转不重建 Guest 显示模式。触控使用透明 Drawable 提供 FIT_CENTER 变换，GPU 路径无需全尺寸占位 Bitmap。窗口和 SurfaceView 均请求选定的刷新率，实际值由系统决定。参见[实测结果及复测范围](reuse-and-refresh.md#ppg-an00-gpu-桌面)。

该模式在 Guest 的 `vendor_service_contexts` 中按 Goldfish 原配置加入 `mapper/ranchu` 对应的 `hal_graphics_mapper_service` 类型。仅放入 VINTF 和动态库仍会导致 Composer 在获取 Mapper 时退出。无需修改宿主 SELinux。

验收时需核对 Guest 图形服务、宿主 GPU 渲染器、桌面内容、输入命中和窗口重绑。检查捕获进程和实际像素传输，分别测量新帧呈现率与同机同负载吞吐。仅有组件校验成功、窗口创建、合成计数或下方探针结果，均不足以证明桌面无整帧回读或达到性能目标。

显示会话使用 [BIND_IMPORTANT](https://developer.android.com/reference/android/content/Context#BIND_IMPORTANT) 绑定独立图形服务，使渲染进程可跟随前台客户端的调度级别。会话结束时解除绑定。系统仍可按资源与温度调整性能。对照时可检查应用与图形进程的 `/proc/<pid>/cpuset`，并用实际帧时间和离屏负载验证影响。

### 触屏唤醒

Goldfish 的 GLES 和 Vulkan 桌面都直接向 Surface 提交画面。仅为 Guest 虚拟触屏生成 `/vendor/usr/idc/virtio_input_multi_touch_1.idc`，按 [AOSP 文件上下文](https://android.googlesource.com/platform/system/sepolicy/+/refs/heads/main/private/file_contexts#486) 标为 `vendor_idc_file`。[输入映射器](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/services/inputflinger/reader/mapper/TouchInputMapper.cpp#448) 读取 `touch.wake = 1`，唤醒和锁屏由 Guest 的 [窗口策略](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/policy/PhoneWindowManager.java#5867) 处理。无需抓取桌面检测黑屏。软件预览保留原来的唤醒键路径。

分别等 Guest 自动息屏、用工具栏电源键息屏。轻点一次应回到 Guest 锁屏，上滑后应能操作桌面并打开应用。比较前后系统和桌面进程、检查显示读回和提交失败计数。若点击无效，分开排查输入设备名、显示状态与图形服务存活情况。

### Android Vulkan 内存回归

同一个 `VkBuffer` 声明可以有多种合规分配方式。在 Adreno 830 上实测，16 和 64 MiB 的存储缓冲区声明 AHB 后，使用普通设备本地内存时 `vkBindBufferMemory` 返回 `5`。使用同一显存类型并匹配 [AHB 导出声明](https://docs.vulkan.org/refpages/latest/refpages/source/vkBindBufferMemory.html)后可完成绑定。

Qualcomm 的 Android AHB 路径复用 gfxstream 的 Guest 内存类型转换，将 GPU 专用缓冲区和普通图像分配到不同的别名。仅缓冲区别名进入 AHB 导出，保留原生设备本地属性，不向 CPU 映射。类型表容量不足时沿用上游分配。统一内存设备继续使用原有的平铺图像别名。

[GoogleTest 用例](../../scripts/appos/vk-memory-test.cpp)覆盖 Adreno 830 和 Mali-G720 的类型表、共享目标保留位及线性图像。用 NDK 的 `sources/third_party/googletest` 和相同构建中的 `vk_emulated_physical_device_memory.cpp.o`、`features.cpp.o`、`logging.cpp.o` 链接测试，无需重编整个引擎。真机还需通过 [六种 Vulkan 负载](reuse-and-refresh.md#单独测-vulkan-的六种负载)及桌面回归，单测不覆盖厂商驱动。

## PPG-AN00 独立 GLES 验证

2026-12-29 的 USB 实测使用调试包 `8664ff36`、4 KiB 页和已有 DP11 实例。独立进程直接调用 AppOS 的 C 导出，复用上游 `m3_06_probe`、Goldfish pipe 和 gfxstream，在 Guest 进程内运行 Cuttlefish 17174557 EGL/GLES 编码器。只获准加载固定测试文件。普通 Android 启动使用原显示栈。

首次测试 DMA 成功，EGL 初始化失败。[eglDisplay.cpp](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/guest/egl/eglDisplay.cpp) 还会动态加载 GLES 1 接口。补齐 `libGLESv1_CM_emulation.so` 并在探针的库搜索路径中加入 `/vendor/lib64/egl` 后，EGL 1.4 初始化成功。Guest 的 Renderer 为 `Android Emulator OpenGL ES Translator (Adreno (TM) 830)`。着色器、纹理、绘制、DMA 数据比对、原生 fence 和交换 fence 均成功。首个 480 × 800 Surface 以及替换后的 Surface 各有六处像素与预期匹配。宿主退出码 0。上游样例会保留最后一帧 600 秒，测试结束时仅终止并回收本次创建的子进程，日志中的子进程状态 9 来自这一步。

### 离线复现

1. 先准备包含当前补丁的 AppOS 调试运行时、已有 gfxstream 构建和 `target/appos/cf-store/blobs` 缓存。运行 `bash scripts/appos/build-gfx-probe.sh`。脚本按已验证的渲染库清单选择输入，编译两个小型测试程序，并从内核清单提取 8 个 Guest 库和 NOTICE。只在本机保留脚本输出的 tar。
2. 在 `host-app` 使用已有运行时参数 `-PopenavmAppOs=runtime.XXXXXXXX`，加上 `-PopenavmGfxProbe=true` 增量构建 `:app:assembleDebug`。检查签名和原生库对齐，指定目标设备安装。Release 和未开启参数的调试包不含这套测试宿主。
3. 确认 OpenAVM 已准备好 DP11 实例且虚拟机停止。以下命令使用 Bash，`SERIAL` 是已核对的目标序列号，`BUNDLE` 为第一步生成的 tar 路径。在空的应用私有缓存子目录内首次部署，同版本复测可跳过解包。

```bash
adb -s "$SERIAL" exec-in run-as org.openavm tar -C cache -xf - < "$BUNDLE"
base=$(adb -s "$SERIAL" shell pm path org.openavm | tr -d '\r' | sed -n 's/^package:\(.*\)\/base.apk$/\1/p')
test -n "$base" && adb -s "$SERIAL" shell run-as org.openavm "$base/lib/arm64/libopenavm_gfx_smoke.so"
```

探针的测试缓冲使用上游窗口样例和适配过的 `cb_handle` 布局。普通 Android 启动的 minigbm 与虚拟 DRM 目前只提供 CPU 线性缓冲。Cuttlefish 缓存内的 Ranchu Composer 与独立 EGL 有多份同名但摘要不同的库，不能混用。独立探针未验证完整桌面 GLES、Vulkan 或游戏帧率。
