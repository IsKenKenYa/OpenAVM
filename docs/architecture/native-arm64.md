# 后端 B 的 ARM64 原生执行评估

2026-12-27 · 在 V2417A 上使用可选 Debug 版、原生 ARM64 加载器和 AppOS 用户态内核，原版 Android 17 `init` 已启动 Zygote 并派生 system_server。默认命名空间激活 44 个 APEX，`perform_apex_config` 成功，`art_boot`、`bpfloader` 和 `netd1shot` 正常退出。在补齐图形、音频、网络同步和手持设备服务后，已观察到真实 Android 17 桌面，完成测试 APK 的安装、界面启动、点按与重启后读回。详见[验收与限制](#桌面应用与持久化验收)。

**优先用 AppOS 的加载器做独立调试实验，保留现有解释器作为功能对照。** 目标是让 ARM64 处理器直接执行 Guest 的普通指令，同时让 Guest 的文件、身份、权限判断和 Binder 请求仍由 OpenAVM 管理。[RFC 3.2](RFC-0001-architecture.md#32-后端-b通用免-root-用户态混合引擎) 的进程池和系统调用方案尚待验证。

## 现有证据

V2417A 图形启动路径使用解释执行。原版 SurfaceFlinger 在软件渲染下启动后，`8572fc96` 的一条工作线程在约 11 秒内累计使用 9 秒 CPU，主线程在等待事件。进程存活 71 秒时，Android `ps` 给出的累计平均 CPU 占用为 100%。仅在 Guest 的合成器诊断 RC 中设置 `service.sf.prime_shader_cache=false`，不改变宿主属性。之后两次启动在进程存活 68 秒时分别为 4.7% 和 5.2%。`79f1af90` 已通过 Guest getprop 核对关闭预热。两组构建另有 Binder 适配差异，样本尚不足以单独归因。按需编译可能增加首次绘制时延。上述数字不衡量整机性能或应用吞吐。

最近接入原版合成服务的 10 轮 V2417A 诊断中，整数滤波 JIT 相对宿主原生的吞吐损耗中位数为 **82.96%**，范围 81.03%–84.45%。末轮 `c3de7bb8` 原生耗时中位数 2.687 ms，JIT 为 17.097 ms，吞吐损耗 84.28%。不同轮次使用了迭代中的调试包。这项 CPU 样本没有达到 30% 目标，尚无整机或原生 ARM64 Guest 性能数据。

V2417A 为 4 KiB 页、MT6989。修复 Guest 热插拔通道后的两轮整数滤波，JIT 相对宿主原生的吞吐分别为 17.37% 和 14.95%。后一次耗时中位数为原生 2.24 ms、JIT 14.98 ms。实机运行的 AppOS 索引读取器是宿主 ARM64 程序，不表示已启用原生 Guest 执行。独立交叉构建了上游 `appos-kernel` 与 `appos-unpack`，未启动其原生执行服务。 接入 Keystore 的同版两次复测分别为 18.20% 和 16.53%。测量中没有切换执行引擎，不能由此确认优化。

同机后续 8 轮 Zygote 诊断包含独立的整数滤波对照，每种实现执行 5 次并比较各自耗时中位数。8 轮吞吐损耗中位数 **82.95%**，范围 82.08%–84.88%。最后一轮原生 2.66 ms、JIT 16.66 ms，吞吐损耗 84.03%。8 轮采用迭代中的不同构建，只用于诊断。未达 30% 目标，也不能外推整机、图形或骁龙性能。当前 Zygote 启动仍使用受限用户态执行器，原生 ARM64 Guest 待独立验证。

本批 10 轮 system_server 派生诊断仍使用原版 ARM64 整数滤波负载。JIT 吞吐损耗中位数 **83.06%**，范围 81.81%–85.42%。最后一轮原生 2.314 ms、JIT 15.229 ms。各轮为不同诊断构建，温控采样均为 0。只反映这项计算负载，不覆盖 Android 启动、图形、Binder 或应用执行，也没有验证原生 Guest。

后续 8 个 AMS 和电源服务诊断构建中，整数滤波 JIT 相对宿主原生的吞吐损失中位数为 **82.56%**，范围 81.34%–84.38%。末轮 `b3d80f5c` 在两端各运行 5 次，校验和相同，原生耗时中位数 2.304 ms，JIT 为 14.751 ms。只验证了 CPU 样本。现有解释器与探针的 PIE 布局复查通过，原生 Guest 性能仍未验证。

V2417A 图形服务开发期间共 5 轮独立整数滤波对照，JIT 吞吐损耗中位数为 **82.61%**，范围 82.21%–83.62%。末轮 `ac97a655` 原生 2.593 ms、JIT 14.571 ms，校验和相同。不同调试构建的计算样本未达到 30% 目标，不能代替原生 Guest、整机、图形或骁龙性能验证。[图形进程提前结束](userspace.md#v2417a-图形服务检查)只减少诊断等待时间。

PPG_AN00 为 4 KiB 页设备。[六轮对照](userspace.md#性能与稳定性)中，优化版整数滤波吞吐中位数为原生的 23.46%，损失 76.54%。若原生基准不变，这项吞吐还需提高约 2.98 倍才能达到 70%。[当前计时逻辑](../../host-app/app/src/main/java/org/openavm/userspace/GuestPerformance.kt)只测循环内的 CPU 工作，未覆盖程序加载、Binder、ART 和绘制。现有 JIT 仍需翻译基本块并转换 Guest 地址。各项开销的占比尚无性能剖析证据。

## 跨设备验证

按设备分别记录宿主系统、页大小、镜像和 APK 摘要、服务启动、应用安装与重启、缓冲区同步、触控、异常退出及同负载吞吐。多台设备同时连接时，通过 ADB 的 `-s` 参数明确选择目标设备。测试结论仅覆盖对应的设备、系统版本和运行配置。

## 候选与取舍

| 候选 | 复用价值 | 适配限制与决定 |
| --- | --- | --- |
| [arm64emu-user 90fe88ca](https://github.com/sylirre/arm64emu-user/tree/90fe88ca71794d29eecddc4b8925d68b79a2c342) · Apache-2.0 | 已有 ELF 装载、虚拟地址空间和 AArch64 JIT，可用上游差分测试 | 保留现有启动路径。上游的 x86 主机跑分不能外推到手机。 |
| [AppOS 534fd482](https://github.com/jacksonlin-labs/AppOS/tree/534fd482ab53791365a2f51b476595e8cfcac381) · Apache-2.0 | 同架构直接执行，配有独立用户态内核、加载器测试与设备回归。启动链复用其 Binder、LoopTable 和块设备 ABI。另有独立的[整镜像验证](userspace.md#完整镜像检查)，已编译 appos-unpack 和服务端的 apexstore。 | 固定快照的外壳版本为 0.3.0，验证的是 Android 14 模拟器镜像。本地已适配固定 Android 17 GSI 的存储与链接，尚缺配套 Vendor、策略执行和显示。 |
| [gVisor 20261226.0](https://github.com/gvisor/gvisor/releases/tag/release-20261226.0) · [Apache-2.0](https://github.com/gvisor/gvisor) | [systrap](https://gvisor.dev/docs/architecture_guide/platforms/) 分离程序执行和系统调用处理 | [无特权部署](https://gvisor.dev/docs/user_guide/rootless/)面向 Linux 用户命名空间。缺少普通 Android 应用 UID、Guest Binder 和 16 KiB 页的整体验收依据，暂作设计参考。 |
| [QBDI 0.12.1](https://github.com/QBDI/QBDI/releases/tag/v0.12.1) · [Apache-2.0](https://qbdi.quarkslab.com/) | 可用于 Android AArch64 单线程插桩分析 | [核心库限制](https://qbdi.quarkslab.com/)包括信号、新线程及 C++ 异常处理。无法独立承担 Android 多进程启动。 |

AppOS 依据已缓存的上游归档核对，SHA-256 与[登记值](../../THIRD_PARTY.md)相符，未确认其最新发行版。[构建脚本](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/build.sh)使用固定地址的静态 `ET_EXEC`，[页大小](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/sys.h)固定为 4096，[外壳](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/app/AndroidManifest.xml)要求解包原生库。OpenAVM 默认从 APK 直接加载已签名的 PIE。两种启动方式不能直接互换。此外，上游的 [selinuxfs](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/selinuxfs.rs) 原先无条件放行访问请求，原生实验已替换为 Starnix 的真实查询，仍缺少通用强制访问控制。只允许指定样本的调试验证。

## AppOS 运行环境构建

网络区域和 GPU 任务快照的[资源覆盖包](../../scripts/appos/build-overlay.sh)使用本机 JDK 的 keytool、Android SDK 37/37.2 及 Build Tools 37.0.0 离线构建。仅为 Guest 测试生成独立签名，保存在忽略的 `target/appos/guest-network-overlay.p12`，不使用宿主签名或平台密钥。构建时只把无代码 APK 嵌入调试内核。

在缓存有固定 AppOS 归档、Rust Android 目标和 NDK r30 的 Windows 环境运行 [`bash scripts/build-appos-runtime.sh`](../../scripts/build-appos-runtime.sh)。脚本核对归档 SHA-256，应用[单分区 GSI 适配](../../scripts/appos/apply-gsi.sh)，复用上游两个 release 构建脚本、Cargo.lock 与 ELF 检查。加载器、执行包装器、内核服务和解包器均通过格式和 16 KiB 段对齐检查。运行时仍只支持 4 KiB 页。

在 `host-app` 下运行 `.\gradlew.bat "-PopenavmAppOs=runtime.XXXXXXXX" :app:assembleDebug`，用脚本末行的实际目录名替换示例值。只有显式启用的 Debug 变体会请求包管理器提取原生程序并附带对应许可。Release 和默认 Debug 不包含这四个实验程序。原生入口仅接受通过 SAF 导入的 DP11.261030.003，长度 2,133,286,912 字节，SHA-256 为 `2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554`。

同一固定镜像可以从原 GSI 或[独立卡刷包实例](rom-preparation.md)启动。宿主每一阶段设置同一个 `APPOS_GUEST_DIR`，仅向解包器传递独立实例的提取标识。两种来源使用相同的 ARM64 加载器、镜像校验和策略编译流程。安装后从对应实例的 `rw/data` 查包记录和 APK 摘要。应用日志中 `slot=gsi` 和 `slot=ota` 用于区分验收记录。

### V2417A 原生执行结果

- 2026-12-27，在 OpenAVM 中选择「使用原生引擎加载 Android 17」。首次创建存储耗时 29,625 ms。AppOS 提取 38 个 system 和 6 个 system_ext 模块的索引，尚未验证原生路径的 apexd 激活。再次启动校验原镜像、索引、布局及 5,567 个内容文件，耗时 13,473 ms。首次需预留 5 GiB。持锁发布 `store.current`，不会覆盖已有可写数据。强制终止首次提取可能留下不完整目录，下次检查会拒绝复用，自动恢复尚待实现。
- 该 GSI 只有 ext4 系统分区，按 super 逻辑分区探测会报错 19。仅对固定布局摘要接受无 ramdisk 的系统盘，将虚拟 vda 用作只读根分区。复测加载器自检 9 ms，镜像内 bootstrap 链接器 31 ms，`@boot` 环境解析 `/system/bin/init` 的 26 个库 44 ms。以上均为单次阶段耗时。
- 独立于界面检查，用有线 ADB 的 `run-as org.openavm` 调用已安装包的同一加载器，在 Guest 中执行 `@boot /system/bin/init selinux_setup`。默认 fstab 缺失，未找到预编译策略，回退编译时缺少 `/vendor/etc/selinux/plat_sepolicy_vers.txt`。原版 init 报 `Unable to open SELinux policy` 和信号 6，外部命令返回 137。未到 20 秒上限。宿主 SELinux 保持 Enforcing，退出后只观察到主应用进程。
### 原生 Vendor 与第二阶段

- 2026-12-27，在 [AppOS 的持久存储](../../scripts/appos/openavm_gsi.rs)之外单独挂载只读 [Vendor 配置树](../../scripts/appos/openavm_vendor.rs)。此处使用 202604 的 Cuttlefish 配置，保留原有 AVF 的 202504 和 virtio 布局。构建依赖本机已缓存的 [Cuttlefish 17174557](../../THIRD_PARTY.md) 文件清单、VENDOR/etc/NOTICE.xml.gz 和 VENDOR/etc/selinux 下 14 个原件（目录 `target/softgpu/cf`），以及 Starnix 离线源。可用 `OPENAVM_PYTHON` 指向现有 Python 3.11+。不把用户的 GSI、生成的 policydb 或设备数据加入 APK。
- 原版 userdebug 的 Vendor 策略与 GSI 三类 neverallow 冲突。[暂存脚本](../../scripts/appos/stage-vendor.py)核验来源，仅从派生 CIL 删除 11 项调试授权。使用 GSI 内的 secilc 联编 system、system_ext、product、Vendor、版本映射和 genfs 标签，保留 neverallow。结果 889,797 字节，SHA-256 为 `16bf6d878ddb15a939f6de4e9d641c4fdf353b16441f9d783677f60803ebae6e`。init 自行回退编译的另一个结果（886,453 字节）被拒绝，差异原因仍待定位。按 [AOSP init 的预编译流程](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/selinux.cpp#136)发布已核验的结果及三份分区摘要。V2417A 拒绝创建硬链接，改为同目录移动，无覆盖发布。应用界面首轮编译约 11 秒。
- [原生策略适配](../../scripts/appos/openavm_policy.rs)仅允许 Guest init 加载一次固定的 v33 MLS 策略，通过类别、权限、允许和拒绝决策检查才发布。支持上下文验证、权限向量和无名称类型计算。未实现的查询会拒绝。宿主保持 Enforcing。Guest 的执行域切换、文件与进程操作尚未全面受该策略约束，不得据此推断完整 LSM 隔离。
- Android 17 传入的 `cpuset_v2_mode` 曾导致进程组创建失败。[cgroup 补丁](../../scripts/appos/cpuset.patch)复用 AppOS 的控制器树，按[内核 cpuset 文档](https://docs.kernel.org/admin-guide/cgroup-v1/cpusets.html)区分请求范围与生效范围。只用实例启动时的 CPU 集合，未实现动态热插拔、任务绑核或内存配额，`+memory` 仍失败。
- 44 项载荷共 43 个 ext4、1 个 EROFS。原先 `com.android.virt` 报 ENODEV。[挂载补丁](../../scripts/appos/apex-erofs.patch)沿用只读映射，从已绑定的 loop 校验偏移和文件系统魔数，并传递 EROFS 类型给加载器。复测原版 apexd-bootstrap 实际激活 4 项并以状态 0 退出。随后观察到 servicemanager、hwservicemanager、vold、system_suspend 和 vdc。两次 checkpoint 指令返回 0，已进入 post-fs-data。此时 /metadata、/data 尚未挂载，keystore2 多次中止。

- 之后复用实例的私有 `rw/metadata` 和 `rw/data`，由 [init.ranchu.rc](../../scripts/appos/init.ranchu.rc) 执行晚期挂载。没有接入宿主分区。提供 202604 目标的空设备清单，不声明尚未提供的 HAL。实测 `/metadata/aconfig`、`/data/misc` 和 `/data/tombstones` 等目录创建成功，两处 aconfigd 初始化返回 0。原生 keystore2 仍在 `IKeystoreService/default` 初始化期间中止。Guest 崩溃报告指出必需的安全级别无法连接 KeyMint，兼容实现返回 `HARDWARE_TYPE_UNAVAILABLE`。原版 vdc 等待 earlyBootEnded。
- 接入软件 KeyMint 之前从界面复测，存储复核 14,059 ms，策略缓存复核通过，原版 init 第二阶段和 4 个引导包已确认。Guest 因 keystore2 反复退出而中止。init 的外部进程返回 137，45 秒执行期限未触发，日志管道收尾超时，可能缺失尾部信息。退出后只观察到 OpenAVM 主进程。未验证长期稳定性。

### 软件 KeyMint 与全部 APEX

- 离线核对其他镜像的 ABI 时，可对已校验的系统库目录运行 `bash scripts/build-keymint-probe.sh --check-abi <system/lib64>`。脚本读取 `libkeymint_fake_latest.so` 的依赖，选择与它匹配的 V5 或 V6 NDK 库，核对 ARM64、SONAME、探针运行时依赖和 16 KiB 对齐。输出仅在 `target/arm-runner/`，不执行目标文件，不改 APK 资源。正常构建仍要求 DP11 的固定摘要。
- 两组额外的 Android 17 镜像均需要 V5 库，离线链接生成相同的探针。原 DP11 需要 V6 库，重链结果与已核验资产逐字节相同。库名中的版本不能用于判断运行时 Binder 接口版本。仍须验证链接命名空间、服务注册、实际接口和 keystore2。
- 构建原生调试引擎前，按 [README](../../README.md) 用相同 GSI 构建现有的 [KeyMint 入口](../../scripts/userspace/keymint-probe.cpp)，并缓存 [uBPF 的固定源码归档](https://codeload.github.com/iovisor/ubpf/tar.gz/26ef162fc415c5d6a495290894ba29d436f7715a) 到 `target/appos/ubpf-26ef162fc415c5d6a495290894ba29d436f7715a.tar.gz`。构建完全离线，校验两者的 SHA-256，版本与许可见 [THIRD_PARTY](../../THIRD_PARTY.md)。
- 调试内核启动时验证 [3 个附加文件](../../scripts/appos/openavm_extra.rs)，缓存到独立的 `store-1/extra`，在内存里合并到 AppOS 只读索引。遇到同名文件或内容不符即停止，不改原始 GSI、主索引或其 5,567 个 blob。使用 GSI 的 `libkeymint_fake_latest.so` 创建 SOFTWARE 实例，不连接宿主密钥服务，不宣称提供 TEE 或硬件证明。虚拟 Vendor 的补丁级别为空。沿用原版 init 的 early_hal 生命周期、框架清单 v5、nobody 身份和执行标签。策略的 noatsecure 决策与原有 UID/GID 条件共同决定 Guest 的 AT_SECURE。
- 真实启动首次记录 `servicemanager` 识别 `u:r:hal_keymint_system:s0` 的框架 VINTF，Guest UID 9999。进程表同时出现 `openavm-keymint` 与 `keystore2`，原版 `vdc keymaster earlyBootEnded` 返回 0。仅据退出码不能确认所有 KeyMint 方法的语义。随后 `apexd` 报告 44 个包，`apexd.status=activated` 与 `keystore.module_hash.sent=true` 解除等待。激活耗时首次 7,862 ms，热缓存复测 114 ms。该计时仅对应包激活。其后 `perform_apex_config` 成功，`mainline_aconfigd_init`、`derive_sdk`、`derive_classpath`、`art_boot` 与 `apexd-snapshotde` 以 0 退出。odsign 曾被停止，不能推断签名流程或 ART 已完全可用。

### Guest 的 BPF 引导

#### PPG-AN00 · DP11 · 2026-12-29

- 原版入口在 6.6.139 的第二阶段因 `property_service_for_system` 的 `fchmodat` 返回 EACCES 触发 `InitFatalReboot`。外层看到的 137 也可能来自 Guest 自己的重启。[加载器补丁](../../scripts/appos/fchmodat2.patch)在虚拟文件系统生效时复用 AppOS 的 `sys_no_walk`。DP11 Bionic 收到 ENOSYS 后用已有的 `openat` 和 `fchmod` 完成不跟随符号链接的操作。未改变宿主权限。
- 该机实测内核为 `6.6.139-android15-8-g160d27909d27-abogki586174352-4k`。只在型号、内核、页大小和 GSI 版本同时匹配时复用已验证的两项配置 `CONFIG_ARM64_4K_PAGES=y` 与 `CONFIG_VMAP_STACK=y`。
- 同一 Tethering APEX 在该机选择 `dscpPolicy@funcs.o` 与 `netd@funcs.o`。前者的函数引用经现有指令重定位表转换为有界索引，仅供 uBPF 翻译为不可执行的诊断数据。没有增加回调执行器或启动宿主 BPF。修复后在单独引导中记录到 `bpfloader` 退出 0，随后 `netd1shot` 遇到不支持的 socket 程序。
- [套接字回归](../../scripts/appos/ubpf-socket-test.c)现在依次输入原始 `netd.o` 和 `netd@funcs.o`。后者 SHA-256 为 `8451fd850fbc785811b0fea6bddf16fdae9f48608a09f9c319ed290b0640b8b3`。只对六个已核对长度、map 引用和摘要的程序使用上游解释器。两种布局共用相同的读清、长度、UID、TCP 状态和 PID 检查。离线回归不覆盖 Android 网络连通性。

#### V2417A · 先前的引导记录

- 同一个 Tethering APEX 内，原版 `netbpfload` 起初看到对象所在设备为 65027，`/proc/self/exe` 为 65103，触发 SIGABRT。后者来自保存 blob 的文件系统。[执行时保留镜像索引号与挂载设备号](../../scripts/appos/exe-identity.patch)后，跟随该链接的 stat/statx 使用 Guest 设备号与 inode。没有修改加载器的同设备检查。Vendor 同时采用 ARM64 配置和 AOSP 的 2 GiB ART 堆参数，确认 init 导入 `init.zygote64.rc`。
- 上游 AppOS 的虚拟 BPF 对象没有 JIT 图像。原版加载器因 JIT 长度为零而退出 38。调试内核现用 [uBPF](https://github.com/iovisor/ubpf) 为两个 Guest 启动域中具有相应虚拟能力的 root 加载器编译。把 map fd 转成持有的 Guest map 句柄，保留真实的输入和 ARM64 输出及其长度，输出不可执行。首次生成 20 份后遇到 netd.o 的旧式 `LD IND H`。[兼容层](../../scripts/appos/legacy_packet.rs)转换旧式读取并重定位跳转后，真机记录 44 次编译，`netbpfload` 完成并移交 `uprobestatsbpfload`。这个次数包含探测和重复编译，与 44 个 APEX 无关。未把程序加载到宿主，未验证虚拟网卡、流量统计或网络过滤。
- 早期两次移交后 `bpfloader` 返回 1。Bionic 打开 `/proc/self/exe` 后通过 fd 读到带版本号的 APEX 路径，选错 linkerconfig，无法从模块私有目录加载 `libbpf_trimmed_uprobestats.so`。[执行文件身份修复](../../scripts/appos/exe-identity.patch)让 AppOS 在 exec 后保留原挂载及索引记录，通过原来的挂载打开同一个文件。原镜像与动态库均未改动。
- 复测原版 `bpfloader` 退出 0，耗时 278 ms，init 看到 `bpf.progs_loaded=1`。日志中 99 次翻译包含探测和重复项。部分 UprobeStats 程序和 fuseMedia 仍报错。网络初始化进程 `netd1shot` 的新建 IPv6 UDP 套接字查询 `SO_ANDROID_DROP_REASON` 返回 ENOPROTOOPT (92)，收到 SIGABRT，触发 Guest `reboot,netd1shot-fail`，外层退出 137。
- [套接字适配](../../scripts/appos/openavm_sockops.rs)针对该 GSI 的 netd.o，核对去除 map 重定位值后的三个程序摘要、实际附件和存储布局。只在实例内用 [uBPF 解释器](../../scripts/appos/ubpf-socket.c)运行这三个程序，最多 256 条指令。复用 AppOS 的 UID 权限表和套接字记录，按 [Linux SK_STORAGE](https://docs.kernel.org/bpf/map_sk_storage.html) 处理同一套接字的共享状态。[离线回归](../../scripts/appos/ubpf-socket-test.c)从本地原文件读取三个程序，覆盖 TCP 读写、不同 PID 拒绝、正常读取、非零读清、短缓冲区、缺失存储和 UID 拒绝。未实现出站数据包丢弃、通用 cgroup 继承或完整流量处理。
- 第一轮只在电脑上通过。AppOS 的条件筛选字段只有 12 位，无法直接容纳 Android 扩展选项号。改为按 `SOL_SOCKET` 筛选，在 shim 中比较完整选项号。V2417A 上原版 `netd1shot` 的 8 字节读取成功，7 字节返回 EINVAL，随后报告设置 `RLIMIT_MEMLOCK` 失败。
- 原版 `netd.rc` 规定两个服务的内存锁定上下限均为 1 GiB。上游 AppOS 把 init 的请求截断为宿主上限，丢弃能力后的子进程再申请原值就会收到 EPERM。[进程资源限制](../../scripts/appos/process-limits.patch)复用 AppOS 已有进程身份、父子继承和 exec 交接。资源字段 0 保留原 NOFILE 行为，8 选择 MEMLOCK。Guest 内核在锁内校验权限与软硬上限，宿主 mlock 仍受其自身限制。这里未实现 Guest 自有的内存锁页计费。

### Zygote、netd 与图形服务

- 原版网络初始化随后卡在 `gs-s1`。相同的选项号在 SOL_SOCKET 层读取 8 字节丢包原因，在 TCP 层则读写单字节状态。后者还查询 Guest 的 netd PID 映射，依赖套接字的连接状态。针对固定的 [netd.o](../../scripts/appos/ubpf-socket-test.c) 增加 TCP 读写、拒绝错误 PID 及已连接状态的回归。输入摘要为 `707b26b2a69be91f719dfd9f8871b7a5108aed9663206ab93a7b61cb709cae48`，不随仓库分发。
- V2417A 使用 runtime.EmJcLOEG。原版 `netd1shot` 在 34 ms 后正常退出，init 进入 `zygote-start`，先后启动常驻 netd 和 Zygote。45 秒窗口内常驻 netd 以状态 4 退出 10 次，原版 `netd.rc` 定义 `onrestart restart zygote`。对应 10 次 Zygote 均收到 SIGKILL。核对原镜像 `/system/bin/netd`（摘要以 8c16eeec 开头），其退出 4 的分支报告 XfrmController 初始化失败。当时 AppOS netlink 只提供 ROUTE 和 NETFILTER。后续验证见下文。保持原版重启联动，不将策略操作发送至宿主。
- SurfaceFlinger 共 9 次收到 SIGABRT，Guest 崩溃记录指向 SkiaGLRenderEngine 选择 EGL 配置失败，未找到格式 1 的合适配置。应联合核对 Guest EGL、缓冲区、Composer 与宿主图形通道。进程表看到 installd 等多个服务，不能据此认定 PackageManager、安装应用或 UI 可用。
- 诊断在 45 秒由外层超时结束，退出 124。结束后该 UID 仅余 OpenAVM。未确认原生 Zygote 就绪、system_server、Launcher、图形触控、应用安装运行、长期稳定性、16 KiB 设备或整机性能。

### 网络初始化与原生图形分配器

- 在 V2417A 上复测同一份 DP11.261030.003。仅增加 XFRM 时，netd 仍以状态 4 退出，未发出 XFRM 请求。核对原版 libnetdutils 读取的 `/sys/class/net`，发现 AppOS 的隔离网络没有对应的 sysfs 入口。[网络设备目录](../../scripts/appos/openavm_netclass.rs)复用 AppOS 网络实例的接口和链路属性，不读取手机的网络设备。
- [XFRM 支持范围](../../scripts/appos/openavm_xfrm.rs)仅限实例内为空的安全关联及策略表。复用 AppOS 的 netlink 报文、权限检查和应答。仅接受受支持的清空以及整表查询，不支持创建 IPsec 状态或策略。参照 [AOSP XfrmController](https://android.googlesource.com/platform/system/netd/+/master/server/XfrmController.cpp#407) 和 [Linux v6.1 XFRM](https://github.com/torvalds/linux/blob/v6.1/net/xfrm/xfrm_user.c#L2147) 的行为。未向宿主发送 XFRM 请求。
- runtime.cyjcUsMe 的 45 秒诊断中，原版 netd 的两条清空请求（28、29）均返回 0，未再观察到状态 4。其他服务的重启仍导致 netd 收到 SIGKILL。不能据此认定网络已可用。
- [图形构建输入](../../scripts/appos/egl-stage.py)复用固定的 Cuttlefish SwiftShader、minigbm 及 Mapper 5。可选 Debug 包保留原来的诊断素材，原生内核另外嵌入已核验文件，会增加包体。Vendor 仍为只读 noexec，另挂只读的 `/vendor/bin`，最初仅有原版分配器。加入 SwiftShader 后，SurfaceFlinger 的首个已知失败从 EGL 配置变为缺失 gralloc mapper。加入分配器后，init 拉起服务，服务以状态 1 退出。SurfaceFlinger 等待 `IAllocator/default`，被重启联动终止。VINTF 声明不能证明 Binder 服务发布。
- 第一轮 Zygote PID 23451 因 `/bootstrap-apex/com.android.i18n@1/javalib/core-icu4j.jar` 未通过[路径检查](https://android.googlesource.com/platform/frameworks/base/+/master/core/jni/fd_utils.cpp#101)中止。该检查在 [fork 之前](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/com_android_internal_os_Zygote.cpp#2447)发生。保留原版安全检查。
- 仅保留 [dup 的文件来源](../../scripts/appos/fd-mount.patch)仍在同处中止。通过局部追踪验证，Zygote PID 30321 打开 fd 21 时使用命名空间 1 的挂载 127，读取链接时已经切换到命名空间 2，原 ID 无法命中。按内容反查会误选另一份引导挂载。[挂载来源补丁](../../scripts/appos/mount-origin.patch)复用共享表的 4 字节保留字段，在克隆命名空间时保留来源编号，绑定、传播和重新挂载产生新编号。Guest 的 mountinfo 继续使用各自命名空间内的实际挂载编号。未修改 framework、jar 或 Zygote 路径白名单。
- runtime.s2DZWDAr 去除临时追踪后复测。45 秒内首次采样到同属 OpenAVM 的 `zygote64` PID 31871 与其直接子进程 `system_server` PID 32055。Guest servicemanager 记录相同 PID、UID 1000、域 `u:r:system_server:s0` 查询系统服务。总计 9 个不同 PID 等待 `SurfaceFlingerAIDL`，SurfaceFlinger 等待 `IAllocator/default`，分配器退出 9 次，SurfaceFlinger 和 Zygote 各收到 8 次 SIGKILL。没有观察到上一轮的 Zygote SIGABRT 或 netd 状态 4。诊断在 45 秒退出 124，不构成开机成功。
- 本地诊断中，分配器 PID 30352 对实例内 `/dev/dri/r…` 和 `/dev/dri/c…` 的打开分别记录 63 次 ENOENT。后续先复用本机已有的 minigbm 和 Mapper 5。[AOSP Ranchu 分配器与 Mapper](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/main/hals/gralloc/Android.bp) 仍缺少完整的同版依赖。

### 原生图形服务与系统服务

- 在上述同一台 V2417A 上，沿用已核实的 Cuttlefish 17174557 组件与 AppOS VFS、Binder 和内存映射。在 Guest 内增加[线性缓冲区](../../scripts/appos/openavm_drm.rs)及 `/dev/dri/card0`，使用 NDK 的 ARM64 UAPI 生成 ioctl 号及布局校验。驱动名 `vkms` 仅用于选择 minigbm 的线性分配路径。实例没有加载 Linux VKMS 或打开手机 DRM 设备。PRIME 只接受本服务创建的缓冲对象。单个对象最多 32 MiB，分配器跟踪的存活对象合计最多 192 MiB，此限额不等于进程内存上限。
- 分配器保持运行后，SurfaceFlinger 曾因取不到 Composer 退出。接入同版合成服务后，一次 45 秒诊断中同时采样到 minigbm 分配器 PID 10008、Composer 10082、SurfaceFlinger 10066、bootanimation 10186 与 system_server 10189。另一轮前 24 条请求中，创建 7 次、导出 7 次、导入 9 次返回 0。`DRM_IOCTL_MODE_GETRESOURCES` 返回 ENOTTY，仍缺少真实显示输出。应在原版 Guest 合成器上验证抓帧，并对照 [gfxstream](appos-graphics.md) 的宿主窗口和触控通路。
- 通过限时调试日志发现 `BatteryService` 无法取得 Health 服务，加入原版 Cuttlefish Health V5 后，system_server 到达 `startOtherServices`。随后 `HintManagerService` 访问空的电源能力对象。接入 AOSP Power V7 示例服务后，PID 28293 进入 `ConnectivityService`，在本地网络事件监听器获取 BPF 环形缓冲区时收到 SIGABRT。此处的电源服务仅用于验证接口。
- 附加组件只从 OpenAVM 私有缓存读取。`cache/openavm-composer-17174557` 使用 [GuestComposer.kt](../../host-app/app/src/main/java/org/openavm/userspace/GuestComposer.kt) 的 15 个文件。`cache/openavm-health-17174557` 和 `cache/openavm-power-17174557` 分别使用[固定清单](../../scripts/appos/companion-17174557.txt)中的 4 个与 7 个文件，各自取文件名平铺，含原版 NOTICE。缺少整个目录时省略对应组件，目录存在但条目异常或哈希错误则拒绝。只在独立 Guest Vendor 树中发布，服务程序挂在只读的 `/vendor/bin/hw`。清除应用缓存或仅安装 APK 都无法自动补齐这些组件。[来源与发布限制](../../THIRD_PARTY.md#cuttlefish-health-服务可选本机测试)

### 原生网络事件读取

DP11.261030.003 的 `com.android.tethering@374399999` 提供了原版 `libservice-connectivity.so`（SHA-256 `a68e88b743bbeb41a82075fd929f5bf858411a3bd106993afcb02c774edb9ab3`）。在 V2417A 上看到该版本将消费位置、生产位置和事件数据分成三次 MAP_SHARED 映射。早期 [AOSP BpfRingbuf](https://android.googlesource.com/platform/frameworks/libs/net/+/8ef52686483cdff0040d22753bb516e99a96a88d/common/native/bpf_headers/include/bpf/BpfRingbuf.h) 合并后两次，无法直接照搬。

- 复用 AppOS 的 Guest bpffs、对象表和 VFS 传递文件描述符。[适配层](../../scripts/appos/openavm_ring.rs)限 UID 1000 的 system_server 在查到正式 pin 后访问三张已知的网络表。加载器先将表固定为 `tmp` 再重命名，不能根据首次固定的名称判断用途。
- 仅消费位置可以写入。生产位置和数据的共享文件经过内核封印后，用只读描述符映射。[加载器](../../scripts/appos/guest-ring.patch)在新分配的连续地址中将同一批记录页映射两遍，供跨边界读取。参见 [Linux BPF ring buffer](https://docs.kernel.org/bpf/ringbuf.html)。仅支持该 GSI 的读取方式，尚未提供事件生产端，不上报虚构流量或通知。不能作为联网或事件采集验收。
- 首次只读描述符复测，Guest 对本地网络表的请求依次为偏移 0 长度 8、偏移 4096 长度 8、偏移 8192 长度 8192。原先 `LocalNetEventHandler::GetRingbuf` 的中止消失，随后 `TcpMetricsLogger` 请求另一张容量 8192 的表。
- 加入按名称和容量校验的 TCP 统计表后，已安装的无临时日志服务版本 `runtime.mHdmM7V4` 中，两张表的三次映射均有记录。45 秒独立诊断的 42 组采样中，Zygote 8150、子进程 system_server 8329、netd 8145、SurfaceFlinger 8231 和 bootanimation 8326 的 PID 始终相同。之前多轮出现的 Zygote 反复退出在这次诊断内未重现。未观察到 `sys.boot_completed=1`，保护超时退出 124。
- 本轮还有 9 次 audioserver SIGSEGV 和 10 次 traced 状态 1 退出。最后一次 audioserver PID 9254 的崩溃位置为 `AudioFlinger::onFirstRef()+644`。日志显示缺少 Audio Core 的 `IModule/default` 与 Effect 的 `IFactory/default` 声明及对应 HAL。两轮 Guest 的 ANR 分别来自 PID 8329、10135，均报告主线程阻塞 15 秒。`SystemServer.startOtherServices` 创建 `AudioService` 后，调用 `AudioSystem::listAudioProductStrategies` 等待 `IAudioPolicyService`。优先验证同版 Cuttlefish 音频模块与策略，后续仍需验收显示和输入。

### 音频策略和手持设备服务

在核实上述等待位置后，把原版 `com.android.hardware.audio` 中两项服务、28 个配套库及配置加入可选调试输入。私有目录 `cache/openavm-audio-17174557` 必须具备[全部 42 个文件](../../scripts/appos/audio-17174557.txt)，按文件名平铺。复用已验证的图形、Power 和 Composer 库，缺少后两组输入时拒绝启动该组合。原版 VINTF 声明为 V4，服务 ELF 使用同版 V5 AIDL 库。未额外激活第 45 个 APEX。详见[来源和再分发限制](../../THIRD_PARTY.md#cuttlefish-audio-服务可选本机测试)。

- 22 秒诊断 PID 12726 的 audioserver 已查到核心和音效工厂。system_server 12861 越过 AudioService 后，在 `VirtualDeviceManagerService.onStart` 的 `ComputerControlCdmMonitor` 初始化处发生空指针异常，Zygote 和音频服务随后收到 SIGKILL。本轮未重现此前 AudioFlinger SIGSEGV。未测试播放、录音、蓝牙或音效插件。
- 核对同版 `VENDOR/etc/permissions/handheld_core_hardware.xml`（SHA-256 `8dbd117a8c9a908a65cb43973d8d40504512c0afa1a220404fb14b1e552bf138`）及本机 GSI 已有的 CompanionDeviceManager、Launcher3QuickStep 与 LatinIME。仅在独立的 [Guest Vendor](../../scripts/appos/openavm_vendor.rs) 启动配置中声明相应软件能力，未继承整套物理设备声明。
- 补齐声明后，新一轮诊断中未再捕获上述空指针。原版 BiometricService 随后调用 `ICameraService.addListener`，返回 -38，system_server 发生致命异常。这个 Guest 没有相机 HAL 或宿主摄像头桥接。试用 [Android 原有的 CameraManager 开关](https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/hardware/camera2/CameraManager.java#2314)，仅在此调试配置中设置 `config.disable_cameraservice=true`。
- 这项配置下，临时诊断中原版 `MobileDataStatsHandler` 在 `NetworkStatsService.readNetworkStatsUidDetail` 遇到 `synchronizeKernelRCU` 返回 -13，导致 system_server 退出。一次进程采样只看到已经退出的 `[ndroid.systemui]`，不能证明界面可见。去掉临时日志服务后，从应用启动 24914 ms 退出 137，未超时，出现多轮 Zygote 重启。

### 实例内网络统计同步

核对原版 `libnet_utils_device_common_bpfjni.so` 及 [AOSP 网络统计的同步调用](https://android.googlesource.com/platform/system/bpf/+/78b6022f42283107c5b24f4344d32f94f31a969c/libbpf_android/BpfUtils.cpp#68)。框架切换统计表后，用一次打开并立即关闭的套接字等待旧的读操作结束。AppOS 的网络 BPF 程序运行在用户态，宿主内核不掌握这些程序的读状态。

[加载器](../../scripts/appos/network-readers.patch)只为 Guest UID 1000、system_server 域和该特定请求等待[本实例的读操作](../../scripts/appos/openavm_net_readers.rs)。各个同步 socket hook 在执行期间持有读锁，对应的写锁在打开时等待已有读操作结束，返回已断开连接的本地端点供调用者关闭。锁异常则返回错误。该范围小于 Linux 通用 RCU，仅适用于这里已核实的立即关闭调用，不提供密钥管理、宿主 PF_KEY 或 IPsec 支持。

### 受限联网

调试版普通启动默认联网，可在首页关闭。「设置」的「网络」分组中的中国大陆网络检测地址默认关闭，仅联网时生效。宿主为 GSI 和卡刷包两个槽位分别保存这两项设置。关闭联网后再次启动仍离线，重新开启联网时沿用该槽位的检测地址选择。安装 APK 时，确认页显示目标实例和联网选择，只有用户确认后的桌面启动阶段会按设置传入 `APPOS_GUEST_NET`。解包、文件交换和无显示自检保持离线。

- 仅联网启动在合成 Vendor 声明以太网，使用 GSI 自带的 EthernetTracker、IpClient 和 netd。按这份 DP11 的 IpConfigStore v3 在实例私有数据区写入 [eth0 初始配置](../../scripts/appos/openavm_ethernet.rs)，地址为 `10.0.2.15/24`，网关 `10.0.2.2`，虚拟 DNS 为 `10.0.2.3`。不改原镜像。遇到不同配置保留原文件并中止联网启动。离线重启即使保留配置，也不会打开转发。
- 复用 AppOS 的虚拟接口、地址表和路由。只允许具备 Guest 网络管理权限的调用方清除虚拟 eth0 地址或修改启用状态。地址变更经本实例的 NETLINK_ROUTE 订阅送达，不写宿主网卡。沿用 AppOS DNS 报文校验、限流、超时与 TCP 转发，通过 Android NDK 调用手机当前的解析器。
- [出口策略](../../scripts/appos/openavm_outbound.rs)对普通应用核对 Guest 的 `inet` 补充组。将 IPv4 映射地址还原后，允许向公网 IPv4 的 TCP、UDP 端口 1–65535 发起连接或发送数据。端口 0 仅供选源查询。虚拟 DNS 继续走宿主解析器，应用直接向公网 DNS 发送的数据走对应的 TCP 或 UDP 转发。私有地址、其他特殊网段、原生 IPv6 和 ICMP 不对外转发。宿主与虚拟机共用流量计费和公网出口，请仅运行可信应用。
- 联网调试仅记固定的失败类别，每类在服务进程内最多一次。`openavm-outbound` 可区分权限不足、非公网 IPv4、原生 IPv6 和 TCP 建连失败。记录不含域名、地址、端口号或应用标识。它反映整个会话，无法归因到某个应用。没有拨号失败记录也无法证明 UDP 收到响应。
- 使用[独立测试 APK](../../scripts/guest-network/README.md) 在应用抽屉打开 AVM Network 并点「开始检查」。分别核对默认网络、系统 DNS、HTTPS、直连 TCP 53 和 UDP 53。公网 DNS 可能被所在网络拦截或重定向，单次超时不能定位故障。应用兼容性、代理、切网和长期稳定性需要另外验证。

#### 旧版 Android 17 联网实测

以下构建默认离线，联网选项仅对一次启动生效。新版的默认联网和按槽位保存设置仍待[真机复测](feature-map.md#回归场景)。

**Android 17 适配记录**　初次只声明以太网时，NetworkStack 在加载 `libnetworkstackutilsjni.so` 时返回 `JNI_ERR`，随后 `system_server` 报告 Lost network stack。沿用 AppOS 虚拟 Netlink 套接字为 [Generic Netlink](../../scripts/appos/openavm_genl.rs) 提供只读控制器查询。实例没有 `net-apf`，查询按不存在返回。修复后连续 43 次采样未再见上述重启，仍然缺少默认网络。Guest 的 `dumpsys ethernet` 证明静态配置已读取，但 `networkAgent` 为空且地址列表为空。将虚拟 sysctl 的网卡表与实例的 lo、eth0 对齐后，收到地址删除和新增事件。应用已能取得默认网络、一个 DNS 服务器，首轮解析仍失败。

Android 的 [IPv4 可用性检测](https://android.googlesource.com/platform/packages/modules/DnsResolver/+/refs/heads/main/getaddrinfo.cpp#256)和 [DnsResolver.query](https://android.googlesource.com/platform/frameworks/base/+/9c3627ab872738258dfbdeeba6e5a7b51dd3a340/packages/Connectivity/framework/src/android/net/DnsResolver.java#355) 会先检查源地址。[本地选源](../../scripts/appos/source-selection.patch)仅在打开联网、通过 Guest 联网权限检查、使用全新 IPv4 UDP 套接字及公网目的端口 0 时读取虚拟网卡的当前主地址。没有创建转发流，所有外部 UDP 发送仍被拦截。没有调整 Android 的验证结果或证书策略。

**V2417A 实测**　无线 ADB，仅操作 PD2417，用户已手动关闭宿主「限制子进程」。由 SAF 安装 `org.openavm.guestnetwork` 后核对 Guest 包记录及 APK 内容，离线基线为无默认网络。运行时内核 SHA-256 为 `15192ad070279a99ec212cce409db39d895c6458258fd6e0542047161b29ce88` 的一次联网会话持续 112.153 秒，共 204 帧，回退 0 帧。两次点按 Run checks 均取得 2 个 IPv4 地址，HTTPS 返回 200，标题匹配。58 次采样中 netd、NetworkStack、system_server、SystemUI 各只有一个 PID，Launcher3 出现后的 57 次采样 PID 不变。手动停止后不勾选联网重启，同一应用无默认网络，解析和 HTTPS 均为 UnknownHostException。仅覆盖该应用和该站点，网络能力标志为 Internet=true、Validated=false。尚未解决系统验证及其他应用对该标志的依赖。

**系统验证复测**　仅允许 Guest UID 0 选源时，DP11 的 NetworkMonitor 两次 DNS 预检均报 `ENONET`。HTTP 返回 204，默认 HTTPS 探测在此网络上报 `SSLHandshakeException: connection closed`。修复调用者选源权限后，可另选「使用中国大陆网络检测地址（gstatic.cn）」。[RRO](../../scripts/appos/network-overlay) 使用 [AOSP 允许 Vendor 配置的资源](https://android.googlesource.com/platform/packages/modules/NetworkStack/+/refs/heads/main/res/values/overlayable.xml) 将 HTTP 和 HTTPS 探测目标设为原镜像 mcc460 对应的 `connectivitycheck.gstatic.cn/generate_204`。只在本次联网启动的临时只读 Vendor 内挂载，不写入用户设置，不修改 SIM 国家码。未单独复测仅选源修复时默认端点的响应。

V2417A 在开启两个选项后，诊断构建的 Guest NetworkMonitor 两次 DNS 查询耗时 43、48 ms，HTTP 329 ms 和 HTTPS 682 ms 均收到 204。实际 eth0 的 NetworkAgentInfo 含 VALIDATED，AVM Network 也读到 Validated true。移除一次性诊断后重新构建，内核 SHA-256 为 `f7631a5821840cedbabc6353f5836f2ea13ca1b1f1528ad8c7d8832806dbf5a5`。同一应用再次读到 Validated true，解析到两个 IPv4 地址，HTTPS 200、标题相符。136.234 秒内交付 290 帧，无回退，69 次采样的 netd、NetworkStack、system_server、SystemUI、Launcher3 PID 均保持不变。停止为用户主动操作。仍有清除地址与抓包套接字的权限错误，以及未记录域名的 NDK 解析失败事件。单个端点成功不代表所有站点可达。

**撤销复测**　上述调试包按默认选项重新启动 92.602 秒，完成启动并交付 173 帧，无回退。AVM Network 显示 No active network，DNS 和 HTTPS 均为 UnknownHostException，日志没有联网或区域资源挂载事件。两次手动停止均记录 `stop=USER` 和 init 退出码 143，应用 UID 下只余宿主主进程。

### 无线真机与显示

2026-12-27，在同一台 V2417A（PD2417，MT6989，4 KiB）通过无线 ADB 复验。先核对设备型号、产品代号和硬件序列号，所有设备命令均显式选择匹配的无线序列号。宿主 SELinux 保持 Enforcing。以下结果仅适用于该调试组合及 DP11.261030.003。宿主和 Guest 的系统进程同名，采样需核对应用 UID 和 Zygote 父 PID。

- 网络统计修复后，Guest system_server 在 Android Debug 查询内核配置时触发断言。宿主 shell 能读取 `/proc/config.gz`，应用 UID 不能。核实本机内核与配置后，[内存信息补丁](../../scripts/appos/memory-config.patch)在匹配的机型、内核、页大小及镜像环境下以只读方式提供 4 KiB 和 VMAP_STACK 两项已核实的配置。此后采样中未再出现该断言。
- SystemUI 和设置的 RenderThread 在 SkiaOpenGLPipeline 以无 Surface 为由退出。[新增的 Guest 渲染节点](../../scripts/appos/openavm_drm.rs)仅允许符合身份条件的客户端导入已有 PRIME 图形缓冲区，不开放宿主设备和显示模式设置。此后 SystemUI 同一 PID 连续采样超过 30 秒。Launcher3 仍反复退出，Guest DropBox 确认是 AppWidgetManager 为空。加入 `android.software.app_widgets` 后由原版 SystemServer 启动小组件服务，Launcher3 不再出现上述异常。
- 复用 GSI 原版 screencap、AppOS 的 VFS、gfxwire 与 evdev。只有进入实际 init 前的本轮私有请求可启用取帧。核对 shell 身份、命令行和工具摘要，仅使用默认非安全图层，限制帧尺寸、帧数与时长。缓冲区在后台读入，完整帧才交给前台预览。该历史路径现作为[连续显示](#前台连续显示)的回退，取帧之间至少等待 650 ms，使用原子替换且跳过重复帧，仅供诊断。触控连接和事件入队均不能单独证明操作已生效。
- 从应用启动的三次连续预览都观察到原版 `init` 处理 `sys.boot_completed=1`。第一轮到达 45 秒诊断期限，SystemUI 和 Launcher3 最后分别为 41 秒和 36 秒。真实 1024×768 画面包含系统锁屏和内部问题提示框。另两轮约 20.7 秒就以 137 退出。此前两次退出 137 已由宿主 `am_kill` 确认为 Trimming phantom processes，宿主默认 `max_phantom_processes=32`。不能依据退出码推断所有退出原因，也不能以启动完成属性代替可操作桌面或稳定性验证。

### 桌面、应用与持久化验收

[触控适配](../../scripts/appos/touchscreen.patch)将本实例的多点屏标记为 `INPUT_PROP_DIRECT`，同步更新输入属性查询和 Guest 的设备描述。此前预览中的触摸被解释为鼠标移动。选择依据为 [Android 触控设备分类](https://source.android.com/docs/core/interaction/input/touch-devices)。输入只来自显示本轮有效位图、获得焦点且处于前台的窗口，按 ImageView 实际变换逆算坐标。宿主不需要系统级输入注入权限。

输入与画面共用连接。写入积压至 12 批后只替换队尾的连续移动快照，不跨越按下、抬起、取消和按键。抬指或多指切换前，已变化的触点先发独立同步报告。队列仍有 32 批上限，无法保留必要事件时主动断开以防触点残留。JVM 覆盖 400 次连续移动、指针重排、取消和拥塞。V2417A 实测在应用抽屉点开设置，单指向上长滑至系统与关于手机，再反向滑回顶部。尚未在真机制造拥塞或验证多指。

- 通过宿主 OpenAVM 的预览窗口确认系统提示、上滑解锁、进入 Launcher3、展开应用抽屉并点开验收应用。全部手势由 WiFi ADB 经该窗口进入 Guest，未直接操控 Guest 输入服务。上述操作不包括多指和旋转验证。
- [无权限验收应用](../../scripts/guest-smoke/MainActivity.java)由本机 SDK 独立构建。使用[构建脚本](../../scripts/guest-smoke/build.ps1)得到已签名 APK 和 SHA-256。首次验证曾使用只接受这一固定摘要的实验构建。当前版本从系统文件选择器导入，普通启动不再触发安装，也不会自动打开应用。
- V2417A 上 Guest 安装的 base.apk 摘要与原件一致，宿主用户 0 没有同名包。下一次启动未提供新 APK，从抽屉打开时显示 Taps 0。点按按钮后读取到该应用自己的计数为 1，重启 Guest 并从抽屉再打开显示 Taps 1。只验证了这个应用、一次数据写入和重启保留，不代表第三方应用兼容性。
- 修正触控后，三轮启动均跑满当时的 45 秒上限。每轮采样中 system_server、SystemUI、Launcher3 各只有一个 PID，同一轮的最后进程年龄分别为 42–43、39–40、35–36 秒。系统锁屏上出现的内部问题告警尚待定位，未关闭系统检查或屏蔽弹窗。

### 导入独立 APK

1. 在含 AppOS 的 Debug 构建中，先导入已适配的 Android 17 GSI。停止正在运行的预览，点「安装应用」。选择可信、完整、已签名的单个 APK，或一次选择基础 APK 与全部分包（总量上限 512 MiB，不支持应用商店包）。多分包须包名、版本号和签名一致，分包名唯一且依赖完整；缺基础 APK、重复分包、降级、空间不足或提交失败时保留旧版本与数据。
2. 宿主通过系统文件选择器获得单个或多个文档，后台复制到私有缓存，流式计算每个文件的 SHA-256，并用平台的集群 APK 解析核对包名、版本、签名、分包名、依赖和已导出的桌面入口数量；单个文件检查依赖是否完整。核对确认框中的包名、版本、分包数量和摘要后点「启动并安装」。签名信息不能证明来源可信。更新同名应用会影响虚拟机内的现有安装。
   空间预检按本次选择的总字节数一次性检查宿主缓存、Guest 暂存和包管理器各一份，不再对后续分包重复扣减。解压原生库和编译代码可能需要更多空间。
3. 本次启动的随机标识绑定一个短时请求：单 APK 保持一行格式；多分包使用 `set` 行列出基础 APK 的标识、大小、摘要、集合摘要与分包数量，后续每行列出分包名、标识、大小和摘要。勾选「安装后打开」时另带从 APK 读取的包名，宿主和 Guest 均限制为最多 223 字节的 ASCII 包名。AppOS 逐项复核大小与 SHA-256，在本轮 Vendor 暂存仅 shell 可读的 APK 与清单。原版 init 处理 `sys.boot_completed=1` 时运行一次安装脚本：用 `cmd package install-create --user 0 -r -S <总字节数>` 建立单个 PackageInstaller 会话，逐项 `install-write` 后 `install-commit`；失败或收到终止信号时 `install-abandon` 并写失败回执，不调用卸载。文件名和包名均不进入安装命令。宿主不申请安装应用权限。
4. 默认从 Guest 的应用抽屉手动打开。仅当基础 APK 恰好有一个已导出的桌面入口时，确认页才提供「安装后打开」；无入口、入口未导出或有多个入口时只安装并提示手动打开。选择自动打开时，安装成功后通过 `cmd activity start-activity` 请求该包的 `MAIN/LAUNCHER` 入口，随后轮询 `dumpsys activity activities` 中含 `topResumedActivity` 的单行，确认目标包确实位于前台才写 `F` 回执；启动失败或未确认前台写 `N`，仅安装写 `1`。运行结束后，宿主另行核对 `packages.list`、唯一安装目录，以及精确的 `base.apk` 与 `split_<splitName>.apk` 集合的长度和摘要。安装命令成功、内容核对通过且收到 `F` 才记录为前台打开；仅内容核对通过记录为 `VERIFIED`，前台未确认记录为 `OPEN_FAILED`，失败或降级拒绝记录为 `REJECTED`。取消、提前终止或缺少回执时不自动重试。安装验证不代表应用能启动或长期运行。暂存文件在回执、会话结束或截止时间清理，强杀进程仍可能残留到本轮 Vendor 目录回收。

#### V2417A 上通过文件选择器安装的证据

大文件用一份 183,814,728 字节的已签名 ARM64 APK 验证。Android 17 DP11 原 GSI 的包管理器返回成功，应用抽屉出现图标并可打开到应用首页。停止后宿主复核通过，`base.apk` 与原件 SHA-256 相同，另一个实例未安装。读取过程中可在首页查看进度或取消。选择器不提供长度时仅显示当前阶段。

另用项目网络测试应用的 DEX 和独立包名，添加不压缩的测试资源后签名，成品正好 536,870,912 字节（512 MiB）。通过系统选择器安装到原 GSI，在 GLES 桌面打开，连通性检测、DNS 和 HTTPS 测试通过。安装服务用时 4.658 秒，不包含选取、复制、启动和退出核验。退出后 `base.apk` 摘要与原文件一致，缓存已清理。此样本验证文件大小边界，未覆盖同等大小的多原生库应用。

再次从系统选择器选择同一文件，分别做以下两次覆盖安装。两次均取得本轮 `install=VERIFIED`，安装包摘要不变，另一实例与原有分区校验记录不变，退出后未发现遗留的安装包缓存。

| 安装时的设置 | 同一会话内的验证 |
| --- | --- |
| GPU 桌面、Vulkan 优先、联网 | Ranchu 和 gfxstream 启动，Vulkan 同步到达，打开已装应用。测试工具得到 DNS 响应和 HTTPS 200，标题匹配。默认网络检测未通过，另一个服务连接失败。 |
| 软件预览、离线 | 进入应用抽屉，运行同一工具。系统未提供默认网络，DNS 和 HTTPS 均未发起。 |

在同一份 Android 17 DP11.261030.003 GSI 上，另用本机独立签名、无权限的 AVM Notes 1.0（`org.openavm.guestnotes`，16,858 字节）验证。其 SHA-256 为 `aa5dbaa27bc14c5d84bf7e475caadf9bc96802251928adbf3e12a7513d4b4749`。手机的文件选择器按应用名展示。ADB 用于向下载目录放置测试文件、操作宿主界面及只读验证，未在宿主安装该包。

| 轮次 | 实测结果 | 限制 |
| --- | --- | --- |
| 首次安装 | 安装前两侧无同名包。选择并确认后 Launcher3 抽屉出现图标，Guest 包记录、APK 内容一致。 | 首版回执为空，宿主标记为未确认。系统日志记录 `Trimming phantom processes` 回收 Zygote，运行 33.692 秒后 init 退出 137。 |
| 不带安装请求重启 | 运行 120.111 秒。从抽屉打开 AVM Notes，点按令绿色 Morning walk 切换为橙色 At the market。 | system_server、SystemUI、Launcher3 最后采样进程年龄分别为 117、115、111 秒，应用为 69 秒。 |
| 改用两个互斥回执节点后，同版本覆盖安装 | 运行 120.148 秒。命令成功、本轮 `install=VERIFIED`、宿主应用未安装同名包、三类安装暂存文件无残留。重新从抽屉启动和点按成功。 | system_server、SystemUI、Launcher3 最后采样进程年龄分别为 118、116、112 秒，应用为 99 秒。没有验证跨版本升级、不同签名拒绝或卸载。 |

后两轮每个被观察进程各只有一个 PID，均由宿主在诊断时限结束时终止（`timeout=true exit=143`）。这是启动和交互的有限观察，不能计作正常关机、长期稳定性或其他 APK 兼容性通过。未改手机系统的子进程回收配置。

### 前台连续显示

在含 AppOS 的 Debug 包中点「启动系统」。向上滑动解锁，再上滑进入应用抽屉。连续显示全黑时点一下画面，也可点顶部「唤醒」，看到锁屏后再上滑。亮屏时点「唤醒」不会关屏。「虚拟电源键」仍负责切换屏幕开关。底部的「返回」「主页」「最近任务」控制本次 Guest 会话。宿主返回手势也转发为 Guest 返回。点「停止」会结束 Guest 进程并收尾安装核验和日志，切到后台会取消会话。都没有验证 Android 正常关机。

**黑屏触控。** 固定版 AppOS 连续显示流没有携带电源状态。接收线程校验帧头和长度后，按 RGBX 像素检查所有 RGB 分量，遇到非黑像素即停止。只对本次连接的当前全黑位图，在前台且触点位于有效画面内时发送一次现有的 `WAKEUP`。同一手势的后续移动和抬起不交给 Guest。低频回退图和正在进行的正常手势不改道。纯黑应用页也会触发此规则，黑帧本身无法证明屏幕已关闭。

**输入约束。** [前台绑定](../../host-app/app/src/main/java/org/openavm/userspace/AppOsInput.kt)核对会话、焦点和生命周期，触摸未抬起时不发送按键。复用 AppOS 的 gpio-keys，依照 DP11 的 `Generic.kl` 声明 116、143、158、172 和 580。143 是 Linux 扫描码 WAKEUP，与 [Android 的键值](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/KeyEvent.java)分开处理。布局改变时取消尚未完成的触点。102 对应文本光标移动。[接收端](../../scripts/appos/openavm_input_rules.rs)只在按下、同步、同键抬起和同步四个记录完整时交付。未加入任意键码或命令通道。

**启动配置。** 按 Cuttlefish 17174557 暂存的策略，在设备清单中声明 202604，并为已经由框架提供的 AIDL KeyMint v5 补齐设备兼容性矩阵。在 V2417A 此次进入锁屏和 Launcher3 时未再见到先前的系统内部错误提示。没有改写 GSI 或关闭一致性检查。单次观察不能代替 VTS 或完整 Vendor 兼容性测试。

**存储复核。** [解包器](../../scripts/appos/openavm_gsi.rs)和解释器共用[流式校验代码](../../crates/openavm-userspace/src/stream_digest.rs)。解包器改用工作区相同的 RustCrypto sha2 0.11.3，复用 256 KiB 读缓冲，保留每次核对完整镜像、清单和 5,567 个 blob 的要求。

**数据路径。** 当前 [DRM 适配](../../scripts/appos/openavm_drm.rs)只有 CPU 线性缓冲与 PRIME，没有完成显示提交的 KMS 接口。读取任意分配器缓冲无法证明其为最终画面，也可能包含受保护图层。改为在原 GSI 内运行 [AOSP screenrecord](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/cmds/screenrecord/screenrecord.cpp)，使用非安全虚拟显示的 `--output-format=frames`，不启用安全图层，不编码视频。通过[私有设备](../../scripts/appos/openavm_stream.rs)接收 [FrameOutput](https://android.googlesource.com/platform/frameworks/av/+/master/cmds/screenrecord/FrameOutput.cpp) 的 RGB888 数据，每次会话只接受一个事先约定的尺寸。启动预览的 shell 通过 exec 进入录屏工具，减少一个常驻进程。每次启动必须先取得一次性预览请求，核验工具摘要、shell 身份、命令行与写入进程。

[帧解析器](../../scripts/appos/openavm_stream_frame.rs)校验长度、尺寸、步长、像素格式和连续偏移，按完整帧补齐不透明通道。接收和触控共用经宿主 UID、PID 核验的实例套接字，方向互相独立。[宿主读取器](../../host-app/app/src/main/java/org/openavm/userspace/AppOsDisplay.kt)校验帧头和长度，完整帧才更新位图。连续路径不为每帧创建缓存文件。单帧传输超时或连接断开时结束交互。原工具在送达首帧前失败且退出时可回退到 screencap。该回退和温控停止尚未在真机上主动触发。

**会话。** 首帧等待上限 60 秒，低帧率回退仍限本次 init 启动后的 120 秒。连续图像路径去掉两分钟定时终止，静止画面允许无新帧。前台运行时检测严重温控和连接中断。软件读回、颜色转换、位图复制仍有开销，发送端提供每秒 10、20 和 30 帧的节流档位，默认最短间隔为 50 ms。宿主日志在停止时记录本轮总交付、连续与回退数量及停止原因。帧间隔统计包含静止时段。

**进程压力。** 「本次启动后释放虚拟机缓存进程」默认关闭，不适用于 APK 安装。选中后仅在这次普通启动的 Guest 内，由原版 init 在开机完成 10 秒后以 shell 身份调用一次 Android [ActivityManager](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/am/ActivityManagerService.java) 的缓存进程清理。所有 Guest 用户的缓存应用都可能重新加载。未修改宿主进程限制、系统设置或 Guest 的持久配置。

| V2417A 无线实测 | 画面 | 实际结束方式 |
| --- | --- | --- |
| 引入连续传输，仍有原两分钟限制 | 113 帧，回退 0 帧，抽屉、笔记应用和点按通过 | 82.694 秒，宿主回收 init、Zygote、system_server 和 SystemUI |
| 新版勾选一次缓存清理 | 88 帧，回退 0 帧。OpenAVM UID 进程 83 降至 56，Zygote 直接子进程 37 降至 12 | 37.563 秒，宿主回收 init、Zygote |
| 新版普通启动 | 112 帧，回退 0 帧。成功打开 AVM Notes 并点按切换笔记 | 86.903 秒，宿主回收 init、Zygote |
| 新版同版本覆盖安装 | 52 帧，回退 0 帧，`install=VERIFIED` | 21.968 秒后手动停止，`stop=USER`。核验后进程采样只见宿主主进程 |
| 新版普通启动，每隔约 26 秒采样 | 68 帧，回退 0 帧。在启动后的第 15、41、67、94 秒，系统服务、SystemUI、Launcher3 的各自 PID 保持一致 | 118.050 秒，`timeout=false`，宿主回收 init、Zygote、system_server 和 SystemUI |

除手动停止外四轮均有对应 PID 的 `Trimming phantom processes` 记录，均未通过连续运行超过两分钟的验收。UID 进程总数与系统跟踪的子进程数口径不同。清理前后的瞬时差值不能直接证明延长存活时间。后续需分别测量常驻系统服务、应用缓存与瞬时进程的成本，在保留核心服务和宿主约束的前提下缩减实际负载。

#### 自适应屏幕与存储统计

2026-12-27 在 V2417A 通过 WiFi ADB 覆盖安装含原生引擎的 Debug 版。继续使用同一份 DP11.261030.003 GSI 和已装好的 AVM Notes。

**启动时选择尺寸。** [宿主](../../host-app/app/src/main/java/org/openavm/userspace/AppOsScreen.kt)从当前窗口减去系统栏、挖孔与上下两排操作按钮，选择等比居中显示时覆盖面积最大的预设。共 11 个尺寸，关闭「适应手机屏幕」时固定为 1024×768。连续画面的尺寸在本次启动时确定，运行时改变窗口只重新缩放。未验证热切换 Guest 分辨率或旋转后重排。

**接口。** [原生侧](../../scripts/appos/openavm_preview_frame.rs)仍接受 32 个小写十六进制字符的单次请求，旧版可附加 `T` 进行一次缓存清理。默认档的其他尺寸追加两字节，第一字节 `N` 或 `T` 表示普通或清理，第二字节为枚举值。10 和 30 档使用 35 字节请求，模式、尺寸（含旧横屏 L）后追加 1 或 3。未知值拒绝。复用 AOSP [显示配置](https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/wm/DisplayWindowSettings.java)和 [screenrecord](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/cmds/screenrecord/screenrecord.cpp)，用临时 Vendor 目录的 `etc/display_settings.xml` 设置逻辑宽高与密度，录屏工具输出对应尺寸。未改写镜像或持久用户设置。

**触点。** V2417A 可用区域 1260×2324，选中 640×1184，Guest 内部按手机比例重新排版。宿主用 ImageView 的逆矩阵排除黑边，再按逻辑画面在 1024×768 虚拟面板上的居中投影换算触点。原始物理尺寸的回退帧不做二次投影。只在前台有焦点时向宿主[申请边缘手势区域](https://developer.android.com/reference/android/view/View#setSystemGestureExclusionRects(java.util.List))，两侧各限制在画面上半部的前 180 dp 内。真机多指、系统边缘手势优先级、分屏和折叠尚待验收。

| 最终安装包复测 | 观察到的行为 | 终止情况 |
| --- | --- | --- |
| 自适应，未清缓存 | 桌面、抽屉，102 帧。credstore 与 wificond 均有进程 | 23.169 秒，宿主回收 init、Zygote、system_server、SystemUI |
| 自适应，单次清理 | 155 帧。从抽屉直接点开 AVM Notes，点下一条，主页、最近任务和返回可用。采样中 system_server、SystemUI 和 Launcher3 各只有一个 PID | 两分钟附近画面黑屏，未确认能否唤醒。154.795 秒宿主回收 init 和 Zygote |
| 关闭自适应，1024×768 | 恢复横向桌面，134 帧。抽屉、笔记切换和导航复测通过 | 45.974 秒手动停止，随后 UID 仅余宿主应用。已恢复自适应选项 |

三轮都收到 `sys.boot_completed=1`，没有使用回退帧。前两轮有匹配 PID 的 `Trimming phantom processes` 事件，不能由两个样本推断缓存清理能延长会话。实验包尝试把两个服务延迟到首次查询，查询后未在服务列表找到注册项。已撤回该试验，最终包保留原启动路径。未更改宿主全局进程限制。未在本轮重复安装 Guest APK。

**空间。** 停机后按「查看虚拟机存储占用」触发[后台扫描](../../host-app/app/src/main/java/org/openavm/userspace/GuestStorageUsage.kt)。按普通文件实际分配的块计量，硬链接去重，跳过符号链接，超过遍历上限或读取失败不发布部分总数。设备显示合计 5.96 GB，导入镜像 2.14 GB、引擎系统副本 3.27 GB、应用与用户数据 475 MB、其他可写数据 1.92 MB、缓存与临时文件 78.50 MB。各项独立取整，不含目录及未接入的快照和回滚备份。

#### 唤醒与帧率实测

2026-12-27 在同一台 V2417A、同一镜像的竖屏模式下复测。虚拟机内部 `screen_off_timeout=60000`、`stay_on_while_plugged_in=0`。此次只读核对，没有更改手机或 Guest 的电源策略。

先用唤醒版验证事件。亮屏时按「唤醒」保持第一条笔记，切换第二条后按「虚拟电源键」得到黑屏。「唤醒」后看到锁屏，上滑恢复到原笔记。再次空闲约 67 秒后复现全黑，同样能恢复。启动超过两分钟后可点到第三条笔记并通过最近任务返回。采样中 system_server、SystemUI、Launcher3、笔记进程分别保持相同 PID。该轮 154.878 秒后宿主回收 init、Zygote。能恢复的空闲熄屏和进程回收是两种不同现象，不能据此解释所有黑屏。按键入队记录本身只说明输入已经送入虚拟设备。

在加入帧率选项的最终 Debug 包上重新测试。原生发送端在上一帧开始处理后至少等待相应的时间间隔再处理下一帧。接收峰值按首帧起算的完整一秒区间统计，计数点位于宿主位图更新后。向上取整的最短间隔分别为 100、50、约 33.333334 ms。该限制不改变 Guest VSync。接收时刻与发送时刻不同，三个设置值均不能用作实际合成或上屏帧率。

| 发送档位 | 交付帧数 | 单秒接收峰值 | 结果 |
| --- | ---: | ---: | --- |
| 10 | 69 | 11 | 切换到第二条笔记，50.491 秒手动停止 |
| 20 | 121 | 21 | 打开第一条笔记，未取到第二条的画面。25.718 秒，宿主回收四个核心进程 |
| 30 | 132 | 29 | 切换到第二条笔记，27.670 秒退出 137，未找到对应回收事件，原因未定 |
| 20，单次清理缓存 | 156 | 21 | 亮屏唤醒保持原页，手动熄屏再唤醒后上滑恢复第二条。56.492 秒手动停止，仅余宿主进程 |

各轮均收到开机完成事件，使用同一份已经安装的笔记应用，未触发单帧回退。10 和 20 档分别出现一个完整秒内多收一帧的情况。未测量每帧发出时间与合成时间，不能推断其具体原因。操作时长及静止时段不同，不将总帧数或峰值视为性能收益。

#### 2026-12-27 V2417A 导航与安装复测

在同一台 MT6989、4 KiB 页手机上使用 WiFi ADB，按型号、设备代号和硬件序列号校验目标。沿用已导入的 DP11 和原有应用数据。下表的运行时间来自应用的 init 阶段计时，包含退出处理，不等于桌面可交互时间。

| 构建与场景 | 存储复核 | 启动、操作和退出 |
| --- | ---: | --- |
| 兼容性修正后的第一次启动 | 7.811 秒 | 宿主黑屏，MediaTek GED 反复报告 dequeueBuffer fence 超时。日志只到 boot-link，未确认进入 Guest。只重启了 OpenAVM。 |
| 同一中间包复测 | 6.057 秒 | 看到锁屏、桌面、抽屉和 AVM Notes。收到 190 帧。125.330 秒时记录退出码 137。 |
| 导航版普通启动 | 6.605 秒 | 收到 170 帧。上滑进入 Launcher3，打开 AVM Notes，第一条切到第二条。主页返回桌面，最近任务显示该应用卡片，点返回和发送宿主返回键均可从最近任务回到桌面。176.959 秒时记录退出码 137。 |
| 导航版经 SAF 同版本覆盖安装 | 6.309 秒 | 核对 AVM Notes 1.0 包名与上述 SHA-256，得到 `install=VERIFIED`。抽屉启动、切换笔记和主页均有画面。收到 118 帧。43.738 秒手动停止，`stop=USER`，只剩宿主进程。 |
| 重新交叉编译 JNI 后的最终 Debug 包 | 6.247 秒 | 重新进入桌面，从抽屉打开刚才覆盖安装的应用，切换至第二条笔记，验证主页、最近任务和返回。收到 141 帧。31.819 秒时退出 137。 |

后四轮均观察到 `sys.boot_completed=1`，无截图回退。旧版同机五次复核为 14.390、15.121、14.351、15.163、14.462 秒。缓存、温度和负载未固定，耗时只覆盖复核阶段。尝试在中间包为 Guest 设置 Perfetto 默认关闭时仍观察到 traced 和 traced_probes，导航版已撤回该设置。

三轮非手动退出均有宿主 `am_kill` 记录，原因是 `Trimming phantom processes`，逐一命中 init、zygote64、system_server 和 SystemUI 的 PID。176.959 秒一轮的采样中，system_server、SystemUI、Launcher3 各只观察到一个 PID，最后一次的进程年龄分别为 173、171、167 秒。未观察到这三个进程在该轮内反复重启。不能据此认定长时稳定。宿主回收与首次黑屏须分别跟踪。

早期排查对照 AppOS 的进程模型和完整 Guest 功能所需的最小驻留集。一次释放缓存后的样本仍有 55 个宿主侧子进程，其中 12 个为 Zygote 的直接子进程。只清理应用缓存不足以证明符合宿主预算。评估替代后端时需要同时验证独立地址空间、原生 ARM64 执行、许可证隔离和同负载性能。上述测试未更改手机系统的进程和安全策略。

#### 手动调整子进程监控后的前台复测

2026-12-27，V2417A，无线 ADB，Android 17 DP11.261030.003，已安装的 AppOS 调试版，自适应 640×1184，传输上限 20 FPS。用户在手机开发者选项中手动关闭「限制子进程」，只读核实 `persist.sys.fflag.override.settings_enable_monitor_phantom_procs=false`。宿主应用和测试脚本均不设置该属性。全局 `max_phantom_processes` 数值仍为 32，不能单看这个数来判断实际回收行为。

- 未勾选单次清理，init 运行 616.807 秒，原版启动完成事件出现，连续交付 1740 帧，回退 0 帧。打开验收应用，计数 2 改为 3。AOSP 时钟秒表暂停在 46.93 秒，切到 AVM Notes 读下一条，再回时钟读数保留。手动停止，退出 143，随后同 UID 只剩宿主进程。
- 同轮 Zygote 主进程、system_server、Launcher3 和 SurfaceFlinger 保持同一 PID。约第 585 秒，Guest tombstone 显示 SystemUI 的 RenderThread 收到 SIGABRT，栈顶在 `SkiaOpenGLPipeline::getFrame`，没有可用的 EGL Surface。Zygote 派生了新的 SystemUI 进程。此轮不能计作 SystemUI 稳定运行通过。参考 [AOSP SkiaOpenGLPipeline](https://android.googlesource.com/platform/frameworks/base/+/master/libs/hwui/pipeline/skia/SkiaOpenGLPipeline.cpp) 的断言，仍需区分上游窗口失效和缓冲区故障。
- 点按唤醒版覆盖安装后，重新进入同一 Guest，验收应用读到 3，时钟读到 46.93 秒。全黑启动画面点按后显示锁屏，虚拟电源键熄屏后点按并上滑恢复原应用。时钟空闲熄屏后，第一次滑动只唤醒，第二次滑动回到原页面。该轮运行 431.804 秒，连续交付 725 帧，手动停止。SystemUI 与 system_server 采样 PID 未变，但 Launcher3 在进程运行 303 秒及重新启动 53 秒后两次出现相同的无 Surface 断言。
- [图形诊断](../../scripts/appos/openavm_drm.rs)针对每次启动单独保留前 12 条创建、导入、导出和映射失败。只记录操作类型、正 errno、当前分配量和申请字节数，后者仅对合法创建请求有值。与按键日志分开限量，不调整 192 MiB 虚拟显存预算。无记录不能排除 EGL 或窗口失效。

#### 应用切换时回收图形缓冲区

复现步骤为依次打开已安装的计数样例、AVM Notes、系统时钟和设置，每次都回主页再打开应用抽屉。在同一 GSI、分辨率和 192 MiB 限额下，修复前第 5 次切换时，Launcher3 的绘制线程在运行 99 秒后因没有 EGL Surface 中止。该轮有四次创建失败，首次已用 201195520 字节、剩余 131072 字节，申请 3112960 字节，返回 `ENOMEM`。这一证据来自 OpenAVM 虚拟图形分配器，与宿主回收子进程分开计量。

[虚拟渲染节点](../../scripts/appos/openavm_drm.rs)原来允许 PRIME 导入、映射与 GEM_CLOSE，却挡住了 [minigbm](../../THIRD_PARTY.md) 的 vkms 后端释放导入句柄时使用的 `DRM_IOCTL_MODE_DESTROY_DUMB`。现复用已有的当前文件句柄关闭逻辑，其他客户端的引用仍有效。最后一个持有者退出后，由现有 Rust 引用计数释放分配额度。渲染节点仍不能直接创建或导出缓冲区，未访问宿主显卡。首次成功关闭时记录一次 `Guest DRM render handle released`，仅说明命中该路径。

修复后仍保留 192 MiB 限额。第一组 12 次，第二组 8 次，四种应用按原顺序循环，应用截图与基准匹配，返回抽屉均成功。首次进入桌面曾重试一次上滑，未计入上述循环。该轮 init 运行 437.711 秒，交付 1564 帧，回退 0 帧。SystemUI、Launcher3、system_server 的采样 PID 分别为 21386、21843、20874，均未改变。停止时有关闭回执，无已记录的 DRM 创建、导入、导出或映射失败。另有输入法异常如下。

#### Guest 软键盘

- 以上两组应用切换之间，点 Launcher3 搜索框，原版 LatinIME 的 RenderThread 两次无 Surface 中止。Guest 包列表显示其 UID 为 10064，targetSdkVersion 为 30。核对同一 GSI 的 `/system/etc/selinux/plat_seapp_contexts`（SHA-256 `cc1e3229777587e69f2e69fd0e93ce9aa3d44b7881e18c9f297433fde3db0c84`），普通应用按目标 SDK 使用不同域。[导入检查](../../scripts/appos/openavm_gem.rs)按完整名称识别该镜像列出的 `untrusted_app` 及后缀 25、27、29、30、32、34，仍校验应用 UID 与类别，拒绝未知后缀。没有改变宿主或 Guest SELinux 策略。仅后缀 30 和已有样例实际走过真机验证，不能推断其余 SDK 的应用可用性。
- 仅调整渲染域后的 178.306 秒会话内，输入法进程保持同一 PID，焦点进入搜索框但软键盘未显示。AppOS 默认注册了未实际连接的 qwerty2 键盘。按照 [AOSP InputMethodService 的软键盘显示判断](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/inputmethodservice/InputMethodService.java)，[触屏版补丁](../../scripts/appos/touch-display.patch)将输入设备、热插拔事件和 `/proc/bus/input/devices` 使用的设备集合统一为触摸屏与 GPIO 键。未改用户的输入法或设置。
- 实测触摸软键盘的 A、V、M 后搜索框显示 `Avm`，出现 AVM Notes 和计数应用。点搜索结果能打开笔记，继续点击切换到第二条。宿主输入法桥接、中文输入、实体键盘和剪贴板互通均未验证。

最新会话在 V2417A 复用同一 GSI 和已安装样例，启动自适应 640×1184，上限 20 FPS，未选择单次清理。init 运行 658.045 秒，处理原版启动完成事件，连续交付 2317 帧，回退 0 帧。两组各 12 次切换，按计数样例、AVM Notes、时钟、设置的顺序循环。每次核对应用特征区域和返回后的抽屉。切换间再次使用软键盘输入 `Clo`，退格到 `Cl`，点搜索结果打开时钟。两次从空闲熄屏恢复，超过 10 分钟后仍可唤醒、回到时钟、进入主页和抽屉。

147 次采样中，system_server 4290、SystemUI 4635、Launcher3 5064、LatinIME 6050、SurfaceFlinger 4081 均未变。图形关闭回执出现，无已记录的 DRM 错误，未见新增 Guest tombstone。点击「停止」后 init 退出 143，标记为 USER，同 UID 只剩宿主。另在同一台手机运行 7 项 AppOS evdev 单测和 8 项 GEM 单测，均通过。以上只证明这组前台操作在本次观察时段内完成，未覆盖默认子进程监控、长时压力、中文输入、16 KiB 宿主或同负载性能。

### 前台两分钟预览（历史）

在普通原生 Debug 包里点「启动系统」。首次进入时可点按系统提示中的 OK，再上滑解锁。预览顶部的「虚拟电源键」仅向本实例 AppOS 的 gpio-keys 发送一次完整的短按，不能控制手机。停止或将宿主应用切到后台会结束本次运行。

将诊断上限从 45 秒延长到 120 秒后，首次复测运行到 120134 ms。按最后一次采样，system_server、SystemUI、Launcher3 的进程年龄分别为 117、114、110 秒。期间在验收应用中把计数由 1 点到 2，并核实保存结果。空闲后 Guest 画面变黑，增加虚拟电源键后，在同一设备上观察到黑帧变为原版锁屏。各次复测未改宿主进程上限。

旧版两分钟预览的三轮复测都收到原版 init 的启动完成事件，均能从抽屉打开此前安装的验收应用。两轮完成 120 秒观察，另一轮在 61.806 秒时由宿主以 Trimming phantom processes 回收 init。三轮采样中每轮的 system_server、SystemUI 和 Launcher3 各只有一个 PID。第三轮另验证了虚拟电源键熄屏、再次短按唤醒、及时上滑后回到原应用。该结果仍有宿主回收风险，不能用于承诺持续运行。

预览只用于确认真实显示、触控和应用行为。宿主记录的交付帧数经过重复帧过滤，不能用来衡量合成帧率或推断 GPU 性能。长时间会话、更多第三方 APK、旋转、持续图形传输、兼容性和性能另行验收。

此前八份图形诊断的独立 JIT 整数滤波样本，吞吐损失中位数为 83.58%，范围 81.88%–84.84%。其中一轮在此样本之后被 RC 校验拒绝。这些数字不代表原生执行、图形性能或整机性能。

## ARM64 加载器离线验证

2026-12-26，在 Windows 上用现有 NDK r30（30.0.16248370，Clang 21.0.0）交叉链接。只使用固定归档的 `loader/main.c`、`loader/shim/*.c`、`loader/elfload/*.c` 及头文件。另对 `loader/execwrap.c` 单独链接。未修改上游 C 源、执行候选、改动 APK 或引入新依赖。所有实验均传入 `-Wl,-z,max-page-size=16384`。

| 主机加载器方案 | NDK llvm-readelf 和仓内检查结果 |
| --- | --- |
| 上游 ARM64 的静态链接与原始 [loader.ld](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/loader.ld) | 仍是固定基址 0x5a00000000 的 ET_EXEC。虽然三个 LOAD 均声明 0x4000 对齐，代码段结束偏移 0x2523c 和只读段开始偏移 0x26000 却在同一 16 KiB 页上 |
| 保留原脚本，改为 `-fPIE -pie` | 得到 ET_DYN，仍有同页重叠。没有 PT_INTERP 或 PT_DYNAMIC 程序头，存在动态节不能证明可由 linker64 加载 |
| 去掉原脚本，使用 NDK 默认动态 PIE | 未链接成功。缺少 `__image_start`、`__image_end`、`__text_start`、`__text_end` |
| NDK 默认动态 PIE，单独提供上述边界符号 | **通过静态布局检查**。入口 0x5560，四个 LOAD 起始虚拟地址 0、0x5560、0x2e6c0、0x33348，按 16 KiB 分页后互不重叠。有 linker64、PT_DYNAMIC、GNU_RELRO、193 个 RELR 条目。需实测重定位和地址冲突 |
| 上游 [execwrap](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/execwrap.c) | 静态 PIE，缺少 PT_INTERP。仅负责启动主程序，不具备装载 Guest 的能力 |

复测最后一种主程序布局时，沿用固定版本 `loader/build.sh` 的 Release 通用参数，将最大页改为 16384，使用 `--target=aarch64-linux-android34 -mno-outline-atomics -fPIE -pie -Wl,-z,relro,-z,now -Wl,-T,layout.ld`。临时的 `layout.ld` 只定义边界，保留 LLD 生成的程序头。此片段依赖本次链接中 .bss 为最后一个分配内存的节，升级后必须重新核对。

```ld
SECTIONS {
    PROVIDE_HIDDEN(__image_start = __ehdr_start);
    PROVIDE_HIDDEN(__text_start = ADDR(.text));
    PROVIDE_HIDDEN(__text_end = ADDR(.text) + SIZEOF(.text));
    PROVIDE_HIDDEN(__image_end = ALIGN(ADDR(.bss) + SIZEOF(.bss), 16384));
}
INSERT AFTER .text;
```

[只读布局检查](../../crates/openavm-userspace/examples/check_native_loader.rs)复用已有的 elf 库，核对 ELF 类型和入口、16 KiB 页的装载范围、读写执行权限、解释器与动态标记。检查范围只针对 OpenAVM 的宿主命令行 PIE。它不判断所有 Android ELF 的合法性，也不替代签名、依赖、权限和真机验收。现有解释器和整数滤波程序均通过检查。将下方最后一行替换成待查 ELF 即可检查其他候选。

```bash
cargo test --offline --locked -p openavm-userspace --example check_native_loader
cargo run --offline --locked -p openavm-userspace --example check_native_loader -- \
  host-app/app/src/main/jniLibs/arm64-v8a/libopenavm_runner.so
```

### 仍需验证的运行条件

- **页大小。** [上游自检](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/app/src/com/jacksonlin/labs/appos/SelfCheck.java#L82-L84)直接拒绝非 4096 页设备。[装载器](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/elfload/elfload.c)的段偏移校验、BSS 补零和 [线程栈保护页](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/shim/thread.c#L25)也依赖编译期页大小。应按 [Android 官方指引](https://developer.android.com/guide/practices/page-sizes#fix-code)审查所有映射及保护边界，并分别在两类设备验收。
- **启动路径。** [上游应用](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/app/src/com/jacksonlin/labs/appos/Main.java#L2481-L2482)从解包目录启动 wrapper 和 loader，进入 `init selinux_setup`。OpenAVM 目前由 APK 内的程序启动 `init second_stage`。[加载器](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/main.c#L117-L142)核对入口、程序头和首参数，还会另行启动 [内核服务](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/loader/shim/service.c#L607-L615)。依赖 `/proc/self/exe` 旁的 `libapposkernel.so`，在 APK 内执行时没有验证此路径。需先验证本地固定负载的启动和退出。
- **依赖和许可。** 本次布局实验只编译 Apache-2.0 的 AppOS C 加载器和包装程序。[独立服务](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/Cargo.toml)依赖其 binder、proto、unpack、libc 与 sha2。上游[第三方许可清单](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/THIRD_PARTY_LICENSES.txt)中列出的 13 个 Rust 依赖均有 MIT 许可选项。服务、图形栈及其依赖未接入此实验，分发前仍需按实际构建输入逐项核验。

## 真实图形缓冲与输入的复用检查

对照 `534fd482` 归档和 DP11.261030.003 的 AppOS 索引。GSI 内有原版 `surfaceflinger`、启动 RC 和 Composer3 V6 客户端库，未找到匹配的 Goldfish Composer、Allocator 服务和 Gralloc 实现。该版 `DisplayManagerService` 在阶段 100 等待默认逻辑显示器，`LocalDisplayAdapter` 通过 SurfaceControl 查询显示器。单独发布 `display` 不能证明已经有画面。

1. [AppOS Binder 文件传递](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/binderfs.rs#L127)与[通信通道](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/channel.rs#L317)是优先复用对象。现有 [OpenAVM 接收区](../../scripts/userspace/binder-services.h) 只传只读映射句柄，普通事务的取出和安装文件描述符仍返回 `EOPNOTSUPP`。先用有界、来源可核验的 Guest 共享内存实测两端内容、权限、失败回滚、断连和关闭，排除宿主描述符和跨角色替换。 [本机服务查询回归](../../scripts/userspace/binder/tests.rs)覆盖 SurfaceFlingerAIDL、apexservice 和 ISystemSuspend/default。在调用方允许接收描述符时，服务管理器也不能以文件替代返回对象。确认拒绝后可再次发送普通查询。该测试没有跨进程交付可用文件。
2. 优先评估上游的 [gfxdev](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/gfxdev.rs)、[gfxhost](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/gfxhost.rs)、[evdev](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/evdev.rs)。其[渲染入口](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/gfx/entry/appos_gfx.cpp#L292)设置 API 34、使用 GLES 并关闭 Vulkan。适配前核查 Android 17 接口、队列上限、4/16 KiB 页和 PID 身份，逐项审查[构建清单](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/gfx/bom.tsv)中 6 项 ISC 及其他许可证的适用范围。未导入这条渲染链或相应 Vendor 文件。
3. [AOSP Goldfish HostFrameComposer](https://android.googlesource.com/device/generic/goldfish-opengl/+/54c571b333220fad6c20009e498d1c2f1b3780df/system/hwc3/HostFrameComposer.h) 在该 Apache-2.0 版本使用 DRM 客户端、交换链和同步设备描述符。可参考 Host 合成接口，但需要与 Guest 缓冲提供方和虚拟设备配套验证。当前没有直接复用该版二进制，也没有开放宿主 DRM 设备。

## 实验顺序与验收条件

1. **验证部署。** 从已核对版本列出加载器所需文件和传递依赖，逐项审查许可并更新第三方登记。先使用独立、签名的调试包与仓内固定负载，检查 APK 签名、ELF 段布局、地址冲突、正常退出和取消。保持主包的打包方式。Android [限制从应用可写目录直接执行文件](https://developer.android.com/about/versions/10/behavior-changes-10)，因此不能把暂存的 GSI 程序当宿主可执行文件启动。
2. **验证隔离。** 保持[宿主应用沙箱](https://source.android.com/docs/security/app-sandbox)和 SELinux 强制策略。仅使用可撤销的私有数据与通信端点，禁止交付宿主 Binder、宿主策略或不相关文件描述符。核对允许与拒绝、跨线程身份、进程退出和旧句柄失效。[系统调用过滤本身无法提供完整隔离](https://docs.kernel.org/userspace-api/seccomp_filter.html)。在隔离确认前只运行审查过的测试负载。
3. **验证真实执行。** 原生候选、现有 JIT、宿主原生分别记名。复用[同一份探针](../../scripts/build-perf-probe.sh)，增加独立执行凭证及 Guest 私有路径、跨进程 Binder 往返的正反例。只调用宿主基准程序、缺少候选执行证据或发生回退均不能计入候选成绩。再验证固定 GSI 的 Toybox、getprop、init 和服务管理器。
4. **验证性能与稳定性。** 同机同负载交替运行，固定预热、样本数和校验和，记录温度、频率、峰值内存、超时和残留进程。按负载分别报告吞吐比、时延中位数与 P95。固定工作量下吞吐比为宿主耗时除以 Guest 耗时，达到 70% 相当于 Guest 耗时不超过宿主的约 1.43 倍。整机另测开机、应用安装与启动、帧时间及长时间前后台切换。4 KiB 和 [16 KiB](https://developer.android.com/guide/practices/page-sizes) 设备都需实测，链接对齐不能替代运行验证。
