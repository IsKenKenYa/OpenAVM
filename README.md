# <img src="docs/branding/openavm-mark.svg" width="54" height="36" align="center" alt=""> OpenAVM

OpenAVM 是一款实验性的 Android 虚拟机，目标是在 ARM64 Android 手机上运行独立的 Android 系统。项目自有代码采用 [AGPL-3.0-only](LICENSE)，依赖项保留[各自的许可和署名](THIRD_PARTY.md)。

## 目前能做什么

包含 [AppOS 原生运行时](docs/architecture/native-arm64.md#appos-运行环境构建)的 Debug 版已在 4 KiB 页设备上启动 Android 17 DP11 GSI，进入 Launcher3 桌面，安装并运行样例 APK。普通 Release 包不含该实验运行时。可选的 [GPU 桌面](docs/architecture/appos-graphics.md#goldfish-桌面实验)支持 GLES。PPG-AN00 和 V2417A 还验证了实验性的 Ranchu Vulkan 界面、应用渲染与系统合成，需自行准备对应的本地组件。切换任务仍会读取缩略图。实际帧率和性能限制见[同机对照](docs/architecture/reuse-and-refresh.md#ranchu-vulkan-双机验证)。其他镜像、16 KiB 页设备和长期稳定性仍待验证。

[功能与限制](docs/architecture/feature-map.md) · [兼容性与验收](docs/architecture/compatibility.md) · [图形与性能](docs/architecture/reuse-and-refresh.md)

## 开始使用

含原生运行时的版本提供「首页」「系统」「设置」三个入口，宽屏时导航移到左侧。点右上角的终端图标查看运行诊断。普通 Release 版的第三个入口是「诊断」。

1. **准备镜像**　按[原生运行时构建说明](docs/architecture/native-arm64.md#appos-运行环境构建)准备调试包和所需组件，预留至少 5 GiB 暂存空间。在「系统」中点「选择 GSI 镜像」，用系统文件选择器打开受支持的 ARM64 ext4 GSI。请只使用有权使用的镜像和可信应用。
2. **启动系统**　导入后展开 GSI 卡片，点「在首页使用」，再点「启动系统」。上滑解锁，再上滑打开应用抽屉。底栏提供返回、主页和最近任务。可在应用内或运行通知中点「停止」。后台停留过久时系统可能回收会话。
3. **安装应用**　停止系统后点「安装应用」，选择不超过 512 MiB 的单个已签名 APK，或一次选择基础 APK 与全部分包（总量不超过 512 MiB），核对实例、包名、版本和摘要。识别到已安装的应用时，确认页会提示升级、同版覆盖或可能被拒绝的降级。点「启动并安装」。只有单个已导出桌面入口的应用可勾选「安装后打开」；没有桌面入口或有多个入口时请在安装后手动打开。勾选后请及时上滑解锁虚拟系统，以便确认应用已经打开。当前隔离仍在实验阶段，请勿在虚拟机中存放敏感数据。
4. **调整显示**　在「设置」中对照手机屏幕与虚拟系统的渲染分辨率，选择屏幕适配和帧率上限。GPU 桌面选择「跟随屏幕」时优先请求最高档。若系统限制了应用刷新率，持续运动时会尝试可用的次高档。手动限帧设置保持不变。打开「全屏启动」后，普通启动会隐藏宿主控制栏与系统栏。运行中也可点顶部的全屏按钮，用宿主返回手势或返回键恢复控制栏。屏幕熄灭时，恢复控制栏后点「唤醒」并上滑解锁。
5. **传输文件**　首次进入桌面后停止系统，在首页点「文件传输」。通过系统文件选择器导入文件，或把虚拟系统「下载」目录中的文件另存到手机。仅支持不超过 2 GiB 的单个普通文件，同名导入会保留两份。

已适配的 CP2A 实例会在图形组件就绪时默认使用 GPU 桌面，优先选择可用的 Vulkan。在「设置」可手动调整。异常退出后请先检查图形选项。软件渲染时，部分原厂壁纸和模糊效果可能触发系统界面崩溃。

开启「适应手机屏幕」与「全屏启动」时，GPU 桌面按当前窗口比例选择渲染尺寸。软件桌面使用最接近的固定尺寸。运行中切换全屏保留原有分辨率，比例不同时会留边。安装应用时先显示安装状态。系统决定实际刷新率，画面流畅度还取决于 Guest 出帧和宿主呈现。

GPU 桌面默认只启用一次。勾选「记住图形设置」后，成功显示画面并手动停止或切到后台，下次启动同一实例会沿用分辨率选项和 Vulkan 偏好。若启动失败，请重新开启 GPU 桌面。

**联网**　普通启动默认使用手机网络，可能产生流量费用。允许虚拟机应用通过 TCP 和 UDP 访问公网 IPv4 的有效端口。系统 DNS 仍由手机解析，不转发到私有地址或原生 IPv6 地址。要离线使用，请在首页关闭联网。中国大陆网络检测地址（gstatic.cn）默认关闭，联网时可在「设置」的「网络」分组中开启。GSI 和卡刷包实例分别记住这两项设置。启动并安装 APK 时沿用该实例的联网与图形设置，确认页会标明联网状态。无显示自检始终离线。

在 [V2417A 的早期测试](docs/architecture/native-arm64.md#受限联网)中，Android 17 GSI 使用两种检测地址均能解析 DNS、通过 HTTPS 打开测试页。使用中国大陆地址后，Android 网络验证也通过。可用[联网样例](scripts/guest-network/README.md)分别检查系统验证、域名解析、HTTPS 和直连 TCP、UDP。网络环境与目标服务都会影响结果。

**系统更新包**　在「系统」的「卡刷包检查」中[选择 OTA ZIP 或 payload.bin](docs/architecture/rom-preparation.md)。含原生运行时的 Debug 版可临时检查另一个包，也可分别保存 DP11 单分区镜像与 CP2A 六分区样本。DP11 已验证进入桌面，CP2A 为实验适配，两个实例和原 GSI 的应用数据分开保存。

**语言**　可在 Android 的应用语言设置中为 OpenAVM 选择简体中文或英语。导航、首页、设置、安装确认和虚拟机控制已接入系统语言资源。部分诊断和导入详情仍为中文。虚拟机内部语言由 Guest 自行设置。欢迎[参与翻译和验证](CONTRIBUTING.md)。

## 运行环境

| 路径 | 用途 | 前提与限制 |
| --- | --- | --- |
| [用户态运行时](docs/architecture/native-arm64.md) | 运行 Android 17 桌面和应用 | 使用 AppOS 用户态内核和 ARM64 加载器。需匹配的镜像、图形组件与宿主环境。 |
| [启动诊断](docs/architecture/userspace.md) | 分阶段检查镜像、系统服务和兼容性 | 解释器测试有独立的超时和性能限制。 |
| [Microdroid](docs/architecture/microdroid.md) | 在受支持设备上验证原生负载和 Vsock 通信 | 需要设备支持受保护 AVF。自定义 GSI 另需非受保护 AVF、相应权限和配套镜像，尚未端到端验证。 |

遇到异常退出时，请先核对[真机诊断记录](docs/architecture/userspace.md#真机验收)。仅凭退出码 137 无法判断宿主是否回收了子进程。开发者可进一步查阅 [AVF 控制通道](docs/architecture/avf-control.md)及[项目架构](docs/architecture/RFC-0001-architecture.md)。

## 构建与验证

Android 构建请使用 Rust 1.101 或更新的稳定版。脚本默认用 Cargo 的 [`trim-paths = "object"`](https://doc.rust-lang.org/stable/cargo/reference/profiles.html#trim-paths) 在编译 Rust 库时隐藏本机源码路径，保留本地诊断位置。调试用的 `*.trim-paths.json` 可能含绝对路径，请留在本机。

```bash
# 1. Rust 核心静态检查与全量测试
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# 2. 交叉编译 Android arm64-v8a 的 JNI、Microdroid 负载、解释器和独立 GSI 代理
./scripts/build-android-jni.sh
bash scripts/build-userspace-runner.sh  # 首次构建下载固定版本源码并校验 SHA-256
bash scripts/build-mount-probe.sh       # 调试 APK 中的 Guest 挂载、Binder 测试程序
bash scripts/build-userspace-binder.sh --probe  # 调试 APK 中的独立 AppOS 驱动进程
bash scripts/build-userspace-binder.sh --test   # 本机 Binder 状态机与适配测试
bash scripts/build-perf-probe.sh        # 同一份 ARM64 程序用于原生与 Guest 计时
bash scripts/build-guest-vulkan-probe.sh  # 调试 APK 中独立检查 Vulkan 的设备和图形队列
bash scripts/build-guest-gralloc-probe.sh  # 独立检查 Guest 线性缓冲区和 PRIME 导入
# 可选，限本地 Debug 图形检查。仅接受 THIRD_PARTY.md 指定的官方 ARM64 APEX。
# bash scripts/stage-guest-swiftshader.sh /path/to/com.google.cf.vulkan.pastel.apex
# bash scripts/stage-guest-minigbm.sh /path/to/com.google.cf.gralloc.apex
# bash scripts/stage-guest-mapper.sh  # 同版 Vendor Mapper 文件、VINTF 和已校验的 minigbm 声明
bash scripts/check-appos-gsi.sh --android  # 调试版完整 APEX 暂存器和许可文件
bash scripts/check-appos-gsi.sh --test-compose  # 离线运行上游合成数据测试，不启动渲染器
# 仅调试软件 KeyMint 需要同一份本机 GSI 作为链接库来源，第二个路径须为新目录
cargo run --offline -p openavm-userspace --example inspect_gsi -- "$GSI" target/keymint-stage --apexd
bash scripts/build-keymint-probe.sh target/keymint-stage/system/lib64
# 可选，支持 CP2A 还需用对应样本的四个系统库单独链接。保留上方 DP11 入口。
# bash scripts/build-keymint-probe.sh --framework "$CP2A_SYSTEM/lib64"
bash scripts/userspace/policy/build.sh --test   # Starnix 只读策略查询与反例测试
bash scripts/userspace/test-guest-caps.sh      # Guest 能力集正反例，Windows 需 VS x64 Native Tools 环境
bash scripts/build-policy-query.sh      # 调试 APK 中的策略查询工具和许可证
bash scripts/build-guest-agent.sh

# 3. 运行 Android 单元测试并打包 Debug APK
cd host-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

架构规范详见 [RFC-0001-architecture.md](docs/architecture/RFC-0001-architecture.md)。

[品牌素材](docs/branding/)包含图标、横幅和设计原稿。[Android 自适应图标](host-app/app/src/main/res/mipmap-anydpi/ic_launcher.xml)使用宿主应用资源目录中的彩色与单色图层。
