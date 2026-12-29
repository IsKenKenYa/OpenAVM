# 后端 B · 宿主内核上的 Android 启动实验

本页记录 V2417A（PD2417）通过 SAF 导入 Android 17 GSI 后的启动测试。可选的 AppOS 原生调试版已进入可交互桌面，并完成一次验收应用安装、点按和重启后数据读回。详见[原生路径与局限](native-arm64.md#桌面应用与持久化验收)。以下解释器和分阶段探针的结果独立记录。后端 A 与 Microdroid 独立保留。

## 如何复测

**原生桌面。** 使用[可选 AppOS 构建](native-arm64.md#appos-运行环境构建)和已导入的固定 Android 17 镜像。按[导入独立 APK](native-arm64.md#导入独立-apk)复测选择、确认、安装、手动打开与重启。分开记录安装回执、落盘校验、应用界面和触控证据。以下步骤供解释器和独立探针使用。

1. 按 [README](../../README.md) 交叉编译 JNI、解释器、调试工具和 APK。解释器脚本默认编入 AppOS Binder 状态机。首次需要固定版本的上游归档和 Starnix 源文件。后续可从 `target/arm-runner`、`target/appos` 和 `target/starnix-study` 离线复用，核对 SHA-256。已有缓存时可设置 `OPENAVM_POLICY_OFFLINE=1`。需要 Bash、patch、tar、已配置的 NDK 和 Rust ARM64 Android 目标。组件选择和许可见 [THIRD_PARTY.md](../../THIRD_PARTY.md)。
2. 用 `adb devices -l` 找到此次授权的无线 V2417A 传输序列号，设置环境变量 `SERIAL`。所有设备操作都显式指定该序列号。先以 `adb -s "$SERIAL" shell getprop ro.product.model` 和 `adb -s "$SERIAL" shell getprop ro.product.device` 确认返回 `V2417A` 和 `PD2417`，并核对 `adb -s "$SERIAL" shell getprop ro.serialno` 与预期硬件序列号一致。断线或不匹配时停止。执行 `adb -s "$SERIAL" install -r host-app/app/build/outputs/apk/debug/app-debug.apk`。后端 B 无需 AVF 权限。使用系统文件选择器导入 ARM64 ext4 GSI，已导入时，运行 AppOS 原生预览请选择「启动系统」。以下分阶段探针使用独立的「运行诊断 → 运行 GSI 启动检查」。ZIP 和 XZ 文件需要先解压，不从外部 Intent 直接运行程序。
3. 调试版首次勾选平台策略编译并保持前台。编译保留 neverallow 检查，严重发热时中止，可手动取消。首次编译位于本轮末尾，下次检查才使用经校验的缓存。缓存丢失时需重新编译。普通检查不会触发长时间编译。以下日志首行的 `run` 应一致。`pending` 表示尚无结果，`skipped` 表示未执行。
4. 调试版通过缓存和策略检查后，`guest-START_INIT.log` 应含 `managedApex=true`，独立引导检查显示 `skipped=managed_by_init`。核对同一轮的服务 PID、`OPENAVM_EXEC`、`OPENAVM_APEX`、`OPENAVM_LOOP`、`OPENAVM_IPC` 与 init 日志。`guest-BOOT_PROPERTIES.log` 在这棵进程树终止后、独立 servicemanager 启动前采集。它保留的是终止前写入的属性值，不能证明服务仍然存活。
5. 对照同一个父子 PID 的 `OPENAVM_SERVER` 顺序事件 `forked`、`startup`、`domain`、`library`。用 `OPENAVM_IPC` 复查管理器与角色 7 的对应关系。`allow_server_dumper_add` 是一次授权，只有后续匹配的 `server_dumper_add_reply method=5 result=0` 才能确认这项注册。记录 `sys.use_memfd` 和 `sys.system_server.start_*` 的实际值，分别验证 `sys.boot_completed`、桌面交互及应用重启。

```bash
for task in READ_BUILD READ_FINGERPRINT LINK_INIT MOUNT_PROBE APEX_STAGE KEYMINT APEXD_BOOTSTRAP BINDER_PROBE START_INIT BOOT_PROPERTIES SERVICE_MANAGER \
            LINKERCONFIG ART_VERSION POLICY_SAMPLE POLICY_CONFLICT COMPILE_POLICY ACCESS_PLATFORM ACCESS_SAMPLE PERF
do
  adb -s "$SERIAL" shell run-as org.openavm cat "cache/guest-$task.log"
done
adb -s "$SERIAL" shell run-as org.openavm ls no_backup
adb -s "$SERIAL" shell getenforce
```

本机可运行 `cargo run --release -p openavm-userspace --example inspect_gsi -- system.img`。可选第二个参数为**尚不存在**的输出目录，用于调试受限的启动文件准备。目录参数后可追加 `--apexd` 暂存调试输入，ART CAPEX 还需单独展开。命令不会执行其中的 Android 程序。单独验证 Binder 可运行 `bash scripts/build-userspace-binder.sh --test`。复查全部分区的包数、归档和类路径文件见[离线 APEX 清单](../../crates/openavm-userspace/examples/apex_inventory/README.md)。

## 实现和安全边界

- 非导出的 [Android isolatedProcess 服务](https://developer.android.com/guide/topics/manifest/service-element#isolated) 接收一次只读文件描述符。宿主校验回复 UID。Rust 使用 ext4-view 和 elf 限制并解析超级块、属性、程序头和依赖。包含 AVB 尾部的 ext4 可读取，尚未验证 AVB 签名、APEX 签名、来源或完整的动态命名空间。
- 普通应用进程在后台重新打开镜像，在同一个文件描述符上先计算整图 SHA-256，再读取已识别的样本。仅接受本次用户导入的 `2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554`。这项约束用于限定原型输入，不能证明发行方身份。其他镜像仅作隔离检查。
- 暂存目录位于应用私有的 `no_backup/openavm-b-<UUID>`。Android 的缓存目录可带有不同的 setgid 组，会影响 [Bionic 的属性区所有者校验](https://android.googlesource.com/platform/bionic/+/refs/heads/main/libc/system_properties/prop_area.cpp#116)。按固定清单取出系统程序、启动脚本和上下文文件，从未压缩的 [Runtime APEX](https://source.android.com/docs/core/ota/apex) 读取运行时链接器和 Bionic，另保留 bootstrap 库。系统库按固定清单和 DT_NEEDED 依赖闭包准备，最多 128 个不同库名。常规暂存文件上限为 160 MiB，调试版最初六包和 ART 的基础暂存上限合计 288 MiB。启用全量暂存还需额外空间。尚未准备完整的根文件系统。
- 调试版用 [Android `ZipInputStream`](../../host-app/app/src/main/java/org/openavm/userspace/GuestArt.kt) 只解压 ART CAPEX 的 `original_apex`。检查外包、内包和 ext4 载荷的固定长度与摘要，不使用归档内路径写文件。最初的另五个包直接读取 APEX。全量暂存由 AppOS 补齐其余 38 个包。Guest `apexd` 看到 44 个原始预装 APEX，未测试其自行解压 CAPEX、更新或回滚。
- 经平台策略验证后，原版 `init` 读取[受限的服务声明](../../crates/openavm-userspace/src/stage.rs)。只接受固定样本的 `apexd-bootstrap`、`apexd` 参数、用户、组和虚拟能力，不导入失败重启、快照等动作。`init` 从空的 Guest `/apex` 开始，两个阶段的清单和属性由原版程序产生。没有验证缓存时，调试版可独立测试引导包，结果不作为 `init` 的激活证据。独立 `linkerconfig` 和 `dalvikvm64 -version` 检查也不证明系统启动。
- 同一调试路径核对 GSI 的 `keystore2.rc`，以原身份 1017 和数据库路径在 late-fs 启动一次，不导入 critical 重启规则。复用 i18n APEX 的三份 ICU 库，准备 system、system_ext 主清单与 keystore2、vold 框架片段。设备侧为目标 202504 的空 VINTF 清单，没有引入宿主 HAL。服务必须由 Guest 真实注册，不预置 `keystore.module_hash.sent`。
- 复用 [AppOS LoopTable](../../THIRD_PARTY.md) 预分配 88 个 Guest loop 槽位，解释器允许 128 个挂载槽位。两个 `apexd` 进程各用独立的控制表，实际挂载记录由解释器同一 Guest 挂载命名空间中的进程共享。核对包身份、只读标志、载荷区间、目录和目标版本后，才将 ext4-view 与 AppOS 取出的白名单文件树只读映射到 Guest。不会打开宿主块设备。缺通用 device-mapper、队列配置和 dm-verity。
- 系统 [linker64](https://android.googlesource.com/platform/bionic/+/refs/heads/main/linker/linker_main.cpp#809) 加载 APK 内签名、未压缩且按页对齐的 PIE。调试版完整启动检查现限时 75 秒，每 5 秒检查温度，达到严重发热状态时停止，普通检查仍限时 20 秒，独立 servicemanager 5 秒，独立 apexd、ART 和 Binder 探针各 8 秒，调试版全量暂存 180 秒，独立软件 KeyMint 检查 25 秒，平台策略编译 12 分钟。每次启动共享 8 次进程派生尝试，软件 KeyMint 的可信暂存增加 1 次，三项激活后工具的完整标签再增加 4 次（含第二次 linkerconfig），验证签名服务和快照服务后再增加 2 次。仅在 snapshotde 已提交执行且原版 app_process64 身份匹配时，init 获得第 16 次专用派生机会。odsign 单独限一次 odrefresh 检查，Zygote 不能再派生子进程，已授权的 ueventd 另有合计 12 次冷启动工作进程预算，Zygote 和最后一次 init 的重试返回 EAGAIN，其余超限返回 125。init 树设置父进程死亡信号。退出、超时和取消回收直接子进程，清理不跟随符号链接。此限制尚不能用于常驻系统。
- **执行程序的子进程仍使用宿主应用 UID**，独立 UID 只用于只读检查。解释器只改变 Guest 内部的虚拟身份与文件视图，不能安全地运行不可信应用。禁止把程序接入手机自身的 Binder、内核日志或 SELinux 控制面。
- 解释器关闭通用设备和 proc 透传，唯一的宿主设备绑定为标准空设备。`init` 的日志包装器可一次性分配新伪终端。使用 `TIOCGPTPEER` 取得该主端对应的从端，不向 Guest 开放宿主 devpts 目录。`/proc/sys/kernel/random/boot_id` 使用该轮的随机 UUID，不读取宿主启动 ID。初始线程目录只含主线程号，`/proc/self/exe` 返回 Guest 程序路径。虚拟 Vendor 只声明 ARM64，避免从通用镜像继承未实现的 32 位 ABI。Bionic 随机源在每个新地址空间随机化 mmap 起点，Guest 私有配置范围为 24–33 位。栈、程序布局与通用 ASLR 仍有差距。
- 挂载通知复用解释器的挂载表、路径解析与描述符管理，按 [AOSP MountHandler](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/mount_handler.cpp#172) 使用 eventfd 与 epoll。支持进程内单一监听器和等待线程，回卷时刷新快照。对 `/proc/self/ns/mnt` 的打开与读链、`unshare`、`setns` 使用 Guest 表和独立令牌，最多 32 次表复制、32 个并发句柄。尚缺句柄复制、不同命名空间之间的挂载传播和完整的命名空间语义。
- 只用 GSI 自带的 system、system_ext、product 三份 CIL 和 secilc 编译平台策略，保留 neverallow。调试缓存仅接受 721079 字节、SHA-256 为 `4f1095256f49c1f93023bb3fa8c290cb6f9f34825d9be370c1dac2b5dc22b34e` 的产物。每次都要通过 Starnix 解析和固定的 15 项检查。目标版本 202504 的 [Vendor 侧策略输入](https://source.android.com/docs/security/features/selinux/build#precompiled-selinux-policy) 仍缺失。仅添加映射会在 `202504.cil:10` 遇到未解析的版本化属性。
- [子进程执行](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/subcontext.cpp#220)只接受预审的直接子进程。vendor_init 和 ueventd 使用显式上下文。servicemanager、casefolding_remover、linkerconfig、apexd、keystore2、软件 KeyMint、derive_sdk、derive_classpath 和 art_boot 通过平台策略计算类型转换，复核程序 inode、标签、参数、虚拟身份、execute、entrypoint、transition 和 noatsecure 决策。成功装载 ELF 并设置 AT_SECURE 后才记录执行回执。现有 ext4-view 无扩展属性接口，Runtime linkerconfig 标签使用固定镜像、程序摘要和唯一的系统规则限定。
- [服务降权](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/capabilities.cpp#189)只改变解释器内的能力集。media_rw 的 CHOWN、DAC_OVERRIDE 仅用于建模，设置时临时保留 SETPCAP，exec 前收回。没有在手机上授予这些能力。属性服务以套接字实际对端 PID 和应用 UID 核对进程登记表，只向 init 提供存活直接子进程成功 exec 后的 Guest 身份。
- 解释器内的 selinuxfs 子集使用 [Starnix](../../scripts/userspace/policy/README.md) 只读策略。提供单代状态页、类和权限编号、上下文校验、类型计算及访问向量查询。只在上述执行、属性和 Binder 路径使用，尚无通用文件访问强制检查、策略重载或通知。状态页不能证明整个 Guest 已受完整 MAC 保护。
- 从 GSI 校验 `ueventd → init` 别名和配置。按 [AOSP 设备枚举](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/uevent_listener.cpp#140)处理对私有 `/sys/devices/virtual/misc/binder/uevent` 的 add 请求。复用 Unix 数据报和解释器的 recvmsg 路径，仅向该 Guest 的 ueventd 提供 Binder 端点事件。单监听器，最多 9 次重放，不订阅宿主热插拔事件。无物理设备或 HAL 验证。 在 MT6989 上，Guest 配置请求 16 MiB，后备套接字的主机回读值低于 Guest 库要求，原先触发 `SO_RCVBUFFORCE` 和 `EPERM`。现在仅在经 PID、文件身份和角色核验的私有端点维护 Guest 接收预算，检查后备缓冲容量，保留真实收发错误，不向宿主申请强制扩容。
- Binder 只认领临时根目录中的单链接空文件。调试版以独立 AppOS 驱动、匿名 socketpair 和只读共享接收区验证两个单线程 Guest，使用 Android 14 样例的 checkService 布局和预设虚拟身份。
- [Android 17 原版服务间通信](../../scripts/userspace/binder-services.h)使用一份由 servicemanager 持有的 AppOS 驱动。上下文管理器需要 `binder set_context_mgr`。apexd、keystore2 和软件 KeyMint 各有一个私有连接、独立的 eventfd 和最多 4 MiB 的只读 Guest 接收区。按执行域、Guest UID、登记 PID 和 `SO_PEERCRED` 校验身份。检查 Guest 策略对客户端与管理器双向的 `binder call/transfer` 授权。在驱动解析出接收者后，另允许 keystore2 向 apexd 或软件 KeyMint 发起无对象调用及对应的无对象回复，禁止反向发起和跨两客户端转交对象。未接入任意文件描述符传递和服务重启。连接 25 秒空闲上限只适用于短时诊断。
- 仅对固定样本的原版 keystore2 观察 [liblog SYSTEM 和 MAIN 日志](https://android.googlesource.com/platform/system/logging/+/refs/heads/main/liblog/logd_writer.cpp)中已知启动事件，记录分类，不转储正文，不改变写入结果。Guest 不含运行中的 logd。按 [IServiceManager](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/binder/aidl/android/os/IServiceManager.aidl) 方法和请求名识别实例查询。仅在成功回执恰为零异常码和零长度数组且无对象时判断列表为空，不把事务成功视作有服务。
- JIT 禁用单一可写、可执行的缓存映射。ARM64 代码生成复用上游位域提取和成对读取指令，减少普通访存时访问地址转换缓存的指令数，保留页标识、跨页和权限检查。构建解释器时设 `OPENAVM_JIT_A64=0` 可对照上游代码生成路径。

## 完整镜像检查

[检查脚本](../../scripts/check-appos-gsi.sh)和[小型适配程序](../../scripts/userspace/appos-gsi.rs)直接调用 AppOS 开源库。依赖固定的 AppOS 归档及其 Cargo.lock 对应的本机源码缓存，所有构建都使用离线模式。仅接受已核对 SHA-256 的 Android 17 `DP11.261030.003` 样本。建议预留 5 GiB 空间。

- 在主机运行 `bash scripts/check-appos-gsi.sh system.img`。独立检查解包结果写到新建的 `target/appos/gsi.*/store`，包含内容寻址文件、`apex.jsonl` 和 `index.jsonl`。Windows 不编译依赖 Unix 描述符的上游安装器，跳过一项打开目录做 fsync 的旧存储升级测试。
- 在构建 Debug 前运行 `bash scripts/check-appos-gsi.sh --android`，按上文校验序列号、安装、通过 SAF 导入并运行一次常规检查后，执行下方命令。该工具从调试 APK 加载，只读打开应用已导入的镜像。生成的临时目录在检查正常结束或返回错误时清理。异常断电时可能残留暂存文件。

```bash
apk=$(adb -s "$SERIAL" shell pm path org.openavm | tr -d '\r' | sed -n 's/^package://p')
test -n "$apk" && adb -s "$SERIAL" shell run-as org.openavm /system/bin/linker64 "$apk!/lib/arm64-v8a/libopenavm_gsi_probe.so"
```

固定镜像包含 38 个 system 包和 6 个 system_ext 包。原始 ext4 树保留 `/system_ext` 指向的真实目录 `/system/system_ext`。适配层按载荷类型调用上游 ext4 或 EROFS 解包器。对照[独立清单](../../crates/openavm-userspace/examples/apex_inventory/README.md)核验外包、展开包和载荷的 132 项摘要，再固定两份索引的摘要。设备端另用服务端 `apexstore` 读取条目、检查属主、模式与 xattr、重读 72 份不同的源包和展开包，并生成供 Guest 使用的二进制索引。只生成索引不会执行镜像程序，也不构成 AVB、dm-verity、完整系统盘、挂载或 Android 启动的验收。

有已校验的平台策略时，调试版自动执行 `--stage-apex <本次 UUID>`，检查当前可用空间至少 5 GiB。只读取应用通过 SAF 导入的同一文件，校验固定镜像摘要及两份索引，再将剩余 38 个原始包和 2,490 个载荷条目暂存到本次根目录。额外的 27 个 CAPEX 使用各自的 `original_apex`，`com.android.virt` 的载荷是 EROFS。临时索引存储在返回成功之前清理，外层负责取消和退出清理。不能把 `guest-APEX_STAGE.log` 的成功当成原版服务激活成功。

## 真机验收

### V2417A 当前设备

**当前主线**　请先看[原生引擎前台显示与进程回收实测](native-arm64.md#前台连续显示)。同一台手机上的 AppOS 原生 Debug 版已通过启动完成事件、桌面、触控和样例 APK 验证，仍有宿主批量回收子进程的问题。下文的解释器、独立探针与早期分步启动结果仅适用于各自的路径。

[vivo 的机型资料](https://www.vivo.com.cn/vivo/param/iqooz9turboplus)与实测的 iQOO Z9 Turbo+、MT6989 和最高 3.4 GHz 一致。宿主 Android 16（API 36），ARM64、4 KiB 页、Mali-G720-Immortalis MC12、内核 6.1。保留 `dimensity9300` 家族级识别，不能仅从 MT6989 推断具体频率或虚拟化支持。虽然系统安装了 `com.android.virt`，但未声明虚拟化特性，`vm info` 报告不支持两种 VM，随后厂商工具异常。没有通过 AVF 验收。

2026-12-27，使用系统文件选择器导入与历史记录相同的 Android 17 GSI。导入前后 SHA-256 一致。首轮编译平台策略用时 305,876 ms，得到 721,079 字节的 v33 策略并核对 15 项决策。初次无缓存时权限切换被拒绝。第一次启用策略时，`ueventd` 申请缓冲区失败，停在设备枚举。

修复后的诊断 `e2bbdeba-1ea1-47fd-8fd7-5b7eb415b955` 中，`ueventd` 收到 120 字节 Binder 事件。冷启动耗时 0.003 秒，`init` 等待时属性已经设置。引导与默认两份 `apex-info-list.xml` 中活动包分别为 3 和 6 个。默认清单包含 Runtime、i18n、tzdata、ART、sdkext、statsd。观察到注册权限判定以及同一对服务间的正常 Binder 回复，未通过第三个进程查询。原版 `init` 在 5,066 ms 后越过 `apexd.status=activated` 等待点。20 秒后诊断终止，属性快照中 `servicemanager.ready=true`、`ro.casefolding.adjusted=1`，`keystore.module_hash.sent`、`init.svc.zygote` 和 `sys.boot_completed` 都为空。原版 `dalvikvm64 -showversion` 独立报告 `ART version 2.1.0 arm64`，未验证执行应用。整数滤波吞吐为原生的 17.37%，未达到 70% 目标。

复测 `5c78a2a4-8fae-4a32-9af5-555a990f0d78` 得到相同两份清单。屏幕正确报告单设备冷启动，`init` 在 5,172 ms 后越过 APEX 激活等待。20 秒时仍停在同一阶段。独立服务管理器在 5 秒超时终止。两轮的 JIT 整数滤波吞吐分别是原生的 17.37% 和 14.95%，没有整机或长期稳定性证据。

同机独立镜像检查通过。AppOS 在应用 UID 内读出 44 个包、7,164 项元数据和 72 个不同的包文件。服务端二进制索引长 1,187,721 字节。这版早期检查仅解包和回读，随后接入两阶段启动。

### Android 17 的 Keystore 与 VINTF

同一 V2417A 与原版 GSI 的后续调试，均在 OpenAVM 前台复用经验证的平台策略。各轮独立暂存，未改动设备的权限和镜像。

| 运行编号前缀 | 观测 |
| --- | --- |
| `4df81696` | 首次将原版 keystore2 与 apexd 接入同一 Guest servicemanager。前者执行、连接和映射成功，但 `faccessat("/dev/binder", R_OK)` 反复得到 EACCES，转向缺失的 RPC 路径。 |
| `7478670e` | 只对通过身份、进程、原始节点及策略检查的 Keystore 修正虚拟访问检查。管理器开始读取 VINTF，报告设备与框架清单缺失，keystore2 退出码 1。 |
| `e89ac789` | 加入 GSI 的四份框架清单和未声明 HAL 的设备清单，两侧 VINTF 均解析成功。keystore2 向管理器查询 KeyMint 实例，正常收到回复，仍退出。 |
| `55e05b9f` | 核对到返回的是空实例数组。原始 init 在两个目录上的标签读取均返回 ENODATA。 |

最终版 `224d31e4-0b50-4d5c-856c-94a43a711241` 中，只有原始 init 主线程在成功创建目录、策略允许时才保留两个 `O_PATH` 句柄。读取时复核路径、目录类型、所有者、设备、inode、链接数、可用的创建时间和父目录，拒绝被替换的对象。两处标签创建及读回均返回 0，原先 `init.rc:669` 的 restorecon 报错消失。没有写入宿主安全标签。

原版 keystore2（PID 19887）通过原版 servicemanager（19886）查询 KeyMint，异常码 0，实例列表为空。0.473 秒后 Keystore 退出码 1。没有获得内部退出堆栈，不能认定这是唯一失败原因。apexd（19888）激活默认 6 个包并收到服务注册回复。未见第三方对 `apexservice` 的成功查询。`vold` 未启动，`vdc` 未暂存，`earlyBootEnded` 没有执行。5,097 ms 后通过 APEX 激活等待点，20 秒诊断到期时仍在 post-fs-data。

复测同一 APK（`ea2001d2-c979-44c9-9862-b1eb4c5ec114`）确认两处标签创建与读回、VINTF 成功以及空 KeyMint 列表，keystore2 在 0.227 秒后退出码 1。该次回复与连接关闭之间还有一次 `remote_ioctl=-14`（EFAULT），未确定是远程内存访问还是断开时的传输失败，不能判为稳定。APEX 激活等待耗时 5,084 ms。两轮整数滤波 JIT 吞吐分别为原生的 18.20% 和 16.53%，均低于 70% 目标，不能代表整机性能。

**软件组件选型**　GSI 的 `libkeymint_fake_latest.so`（SHA-256 `b46fe5217e5d5b0fac583b931cb25cb60fa9678e44771bd8d14f54e32fa03dde`）为 ARM64，四个 LOAD 段均按 16 KiB 对齐，20 个直接依赖在暂存库内均可找到。当时只证明软件库存在。优先核对 [AOSP C++ 服务入口](https://android.googlesource.com/platform/hardware/interfaces/+/a7ce9003ed918b12a7e31f52bb1787a530acf5f3/security/keymint/aidl/default/service.cpp)和 [Soong 模块](https://android.googlesource.com/platform/hardware/interfaces/+/refs/heads/main/security/keymint/aidl/default/Android.bp)所用的 `libkeymint` 与此镜像中库的 ABI、AIDL 版本及平台头文件。同步接入隔离的 Guest 域、服务进程和 VINTF 片段，再实测注册、查询及 [Keystore 的设备初始化](https://android.googlesource.com/platform/system/security/+/refs/heads/main/keystore2/src/globals.rs#202)。软件实现只适用于调试，不能当作硬件 TEE。当前工作区未发现可直接执行的匹配服务端或完整平台构建树。

### V2417A 完整 APEX 激活

2026-12-27，V2417A（PD2417）Android 16，4 KiB 页，仍使用同一份未修改的 Android 17 `DP11.261030.003`。在六包基础上启用 AppOS 全量暂存。原版 `apexd-bootstrap` 激活 Runtime、i18n、tzdata 和 virt 后正常退出。默认命名空间原版 `apexd` 激活 44 个不同包，包含前述 4 个。引导和默认阶段各有 4 与 44 个独立挂载回执。核对同一 PID 的配置、设备槽、载荷长度、包名及对应激活日志。默认 `apex-info-list.xml` 有 38 个 SYSTEM、6 个 SYSTEM_EXT，模块、路径、版本、分区、预装与激活标记吻合。独立工具使用在本轮临时根中校验并只读保存的原始 XML，从同一批载荷恢复只读挂载，不依赖已退出会话的 tmpfs。

| 诊断前缀 | 结果 |
| --- | --- |
| `2b96db4c` | AppOS 暂存 26,004 ms，实测两份 XML 分别 4 与 44 项。服务激活耗时 848 ms，init 等待 5,983 ms。 |
| `1b1c9a3e` | 48 个挂载回执与 44 包激活日志吻合。未在挂载存活时间内采到 XML。独立 KeyMint 创建超时。 |
| `97d37bcc` | 应用首次核实原始 44 项清单。后续独立进程启动后临时清单不再可用，该轮没有取得独立 linkerconfig 和 ART 结果。 |
| `f9c3b16e` | 改为在启动后续进程前保存核验过的逐字节副本。独立 linkerconfig 生成基础配置 273,875 B、Runtime 配置 43,362 B、APEX 库配置 1,229 B。独立 ART 报告 2.1.0 arm64。 |
| `88a0cf17` | 调试版虚拟 Vendor 没有公开补丁日期，显式保留空值。探针在软件工厂调用前发现读不到 Guest 版本属性，独立 getprop 可读指纹。 |
| `d6e8908e` | 调整 Guest 属性区属主视图后，软件 KeyMint 本地 Binder 读回与 ping 用时 105 ms。Keystore 获得空实例列表，0.292 秒后退出码 1。 |
| `4af5d067` | 同一 APK 重跑，本地软件设备检查 114 ms。Keystore 0.370 秒退出码 1，未取得该轮实例列表回复。 |

最终调试 APK SHA-256 `fd3a7532150811623eccf944a5701542ea0cf49abb1efed34de5b5981f4df187`。最后两轮分别耗时 26,898 与 30,630 ms 暂存全部 APEX，默认服务激活耗时 381 与 512 ms，`init` 等待激活 5,495 与 5,615 ms。两轮激活清单相符，独立链接配置文件的摘要一致，ARM64 ART 均返回版本。退出后未见残留诊断进程或暂存根。整数滤波的 Guest JIT 吞吐仅为宿主的 15.06% 和 16.07%，不代表整机性能。没有验证长期稳定性。

原版 `init` 能读取属性并通过 `apexd.status=activated`。独立 linkerconfig 使用清单时复查了基础和 Runtime 配置，独立 ART 只测 `dalvikvm64 -showversion`，仍用指定的诊断库路径，未证明 ART 使用了新生成的配置。没有确认 `apexd.status=ready`、`perform_apex_config` 或 `sys.boot_completed=1`。缺完整的文件系统、vold、默认 fstab、device-mapper、队列配置和部分 restorecon 支持。

**早期单进程探针**　调试探针只在读取本轮 `init` 的属性快照后运行。它使用与 Guest `getprop` 一致的虚拟属主视图，确认版本、平台和 Vendor 补丁属性存在，再调用镜像自带的 [AOSP 软件设备工厂](https://android.googlesource.com/platform/system/keymaster/+/refs/heads/main/ng/AndroidKeyMintDevice.cpp#222)及 AIDL V6 库。虚拟 Vendor 的补丁值为空，不声明安全补丁日期。此处只核验本进程设备对象、接口描述符和本地 Binder ping，不注册服务、不操作密钥、不访问手机的 KeyMint。软件实现不能提供 TEE 保证。后续独立服务的验证见下节。

**当时的阻塞**　已观察到 `apexservice` 注册事务的正常 Binder 回复。原版 `keystore2` 查询 KeyMint 得到空实例列表并退出，尚未确认其内部唯一失败原因。新增的 IPC 诊断区分了内存复制错误与断开。曾观察到 peer 3 在写入确认阶段关闭（-104），或在读取数据时断开（-32），对外仍返回 -14，不能判作稳定。没有向 Guest 注入成功回执或写入启动完成属性。20 秒的 init 诊断和 5 秒的独立服务管理器诊断均由超时终止。

### V2417A 软件 KeyMint 与旧版 HAL 枚举

在调试版的临时目录中暂存[独立服务](../../host-app/app/src/main/java/org/openavm/userspace/GuestKeyMintStage.kt)，由原版 init 在 early-fs 启动。服务只用平台库的 SOFTWARE 实现，虚拟 UID/GID 9999，Guest 域为 `hal_keymint_system`。清单只声明 `android.hardware.security.keymint.IKeyMintDevice/default`。运行时版本事务返回 5，与框架清单一致。启动参数、平台策略摘要、文件身份和执行域检查均通过后才接入 Guest 的服务管理器。没有改写原始 GSI、连接宿主 KeyMint 或向 Guest 声明硬件安全能力。

- `b5193b3b` 中原版 servicemanager 找到声明，允许服务注册并回复成功。原版 keystore2 查询到单个 default，取得另一进程传入的 Binder 对象。复测 `ba477427` 在取得句柄前退出。单轮句柄获取不能证明可用性。
- `93a2538b` 中 keystore2 收到 SIGSEGV（code 1）。捕获到返回地址 `keystore2+0x231670`，同一镜像的原始程序在 `0x23166c` 调用 HIDL 的 `getAllHalInstanceNames`。故障指令自身的模块未能解析。与 [AOSP HIDL 枚举](https://android.googlesource.com/platform/system/libhidl/+/master/transport/ServiceManagement.cpp#726)对照发现，[管理器获取函数](https://android.googlesource.com/platform/system/libhidl/+/master/transport/ServiceManagement.cpp#370)在无法读写 `/dev/hwbinder` 时返回空指针，枚举时直接使用。
- 复用 AppOS 的 `Driver.add_device` 隔离框架 Binder、硬件 Binder 和独立自测域。只有经过身份、inode 和 Guest 策略检查的 keystore2 能在本次启动使用硬件 Binder 节点，文件描述符复制和关闭保持各自的路由。当前精简系统树没有启动 hwservicemanager，也没有导入硬件 HAL。设备可访问不能证明已支持 HIDL 硬件服务。

- 新增设备后，`0a9d0f81` 和 `ad16a536` 的 keystore2 均拿到 KeyMint 接口版本 5，完成 `getHardwareInfo`，保持运行至诊断结束。`ad16a536` 中框架管理器对主服务及 `android.security.maintenance` 的授权与各自的 addService 正常回复均已核对。镜像的 AIDL 代理使用方法 18 调用 `setAdditionalAttestationInfo`，该次回复为零异常码。诊断只记录状态，未检查参数内容。init 等到 `keystore.module_hash.sent=true`，两轮分别用时 883、721 ms。未验证对真实密钥的操作、硬件认证或 `vold` 发出的维护调用。

### V2417A 激活后的类路径与 ART

固定 GSI 的原始导出工具和启动程序由 [AppOS 暂存器](../../scripts/userspace/appos-apex-stage.rs)补回索引中记录的 SELinux 标签和两份系统 protobuf 类路径片段。调试版仅允许经核验的 init 在默认命名空间再次启动 linkerconfig，随后按原配置启动三个程序。原版 init 的 `perform_apex_config` 即使内部 linkerconfig 失败也可能报告成功，须另外检查两次执行和默认挂载中的配置文件。

- `fb558102` 中默认配置已生成，`derive_sdk`、`derive_classpath` 和 `art_boot` 依次以 9999、1000、0 执行，分别用时 79、158、91 ms，退出码均为 0。
- `b9f37f6f` 中从 `/data/system/environ/classpath` 读取四项导出，启动类路径 53 项、dex2oat 15 项、系统服务 18 项、独立服务 10 项。去重后 81 个 JAR 中 APEX 已提供 70 个，11 个系统 JAR 缺失。后续按原镜像的路径、大小、哈希、元数据和标签补入这 11 项，包含 `framework.jar` 和 `services.jar`。APK 不携带这些文件。
- 最终调试 APK SHA-256 `14825357df500e0ea92f40ef78e64fe27d8369e2e9622f0d9dc92a84615fcd29`。同一 APK 两轮 `62c1cab7`、`da268fde` 均现场校验了全部 81 个 JAR 的文件 SHA-256，与原镜像的 AppOS 索引一致。类路径文件 SHA-256 均为 `d38325c2731939b7215c00d087c8b0938100da3d41c32cf5178ff9624cce5551`，默认命名空间的 `ld.config.txt` 均为 `acb004a6e1bd6bab2ab58ab3ebf339f90938f229aaa626c629a4ca7ad1705a50`。两轮均有 4 和 44 项激活清单、两项 Keystore 注册及三项工具的成功退出记录。整数滤波相对吞吐分别为 16.50% 和 15.65%，不代表整机性能。
- `post-fs-data` 在该版本报 `service odsign not found`。原始 init.rc 第 1034 行等待 `odsign.key.done=1`，属性为空或未设置。平台策略覆盖仍有限，`/data/system/environ` 的 restorecon 和 mainline_aconfigd_init 也报错。程序退出码、类路径文件与 ART 版本均不能证明 Zygote 或 system_server 已执行。

### V2417A 签名服务与 Zygote

2026-12-27，继续使用同一 GSI 和 721079 字节的 Guest 平台策略。保留 GSI 自带的 `odsign.rc`、`init.zygote64.rc` 和工具，复用 AppOS 的索引、Binder 与挂载机制。Keystore 由独立的 Guest 软件 KeyMint 提供服务。平台策略允许 keystore 读取密钥命名空间映射并拒绝写入。仅在经过身份、路径、模式和大小校验的 Guest 中按该权限处理 `access(R_OK)`。宿主应用文件仍为 0400。签名、刷新、Keystore 和 KeyMint 进程的系统调用不再记录参数或成功返回值。

- `209bea98` 首次由 init 真实执行 odsign。它拿到了 keystore2 的 Binder 句柄，第二个接口调用后 keystore2 收到 SIGABRT，退出码 1。odsign 报密钥初始化失败。启动脚本继续等待快照服务，后者返回 0，`apexd.status=ready`。其查找缺失的 vold 时出现 56 条 Binder -95。出现 `zygote-start` 动作，但没有 Zygote 执行记录。
- `8c096c0e` 中三份密钥上下文的读取检查均通过，未再观察到 keystore2 崩溃。odsign 调用已经到达 Keystore 的安全级别接口，后者收到了软件 KeyMint 的回复，生成密钥仍返回服务异常。snapshotde 通过仅允许查询 vold 的独立 Binder 角色访问 servicemanager，查询回复正常，vold 本身仍缺失。原版 init 开始启动 zygote，套接字缺少 sockcreate 属性，随后触发第 16 次派生限制，诊断退出码 125。
- [离线核对](../../scripts/userspace/zygotedeps.mjs)使用已有 Node 与 NDK llvm-readelf。运行 `node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF`，分别传入同一镜像的 AppOS 导出目录、初步暂存根和工具路径。首版只递归程序直接或间接引用的系统库，8 个 APEX 引用按命名空间保留。首版实机核对 239 个摘要，覆盖主程序、230 个系统库和 8 个直接引用的 APEX 库。尚未覆盖运行时 dlopen 与完整 ART 引导资源。
- `9afc25df` 由 Guest init 在私有目录绑定两个流套接字。仅在原版 init、策略和启动身份匹配时允许指定的创建标签，通过已固定的父目录解析路径并执行真实 bind，限制监听者为 Zygote。首个 Zygote（PID 21077）执行后，打开 `/proc/self/stat` 返回 ENOENT，随后触发 SIGABRT 并以状态码 1 退出。按 [AOSP bionic 的主线程栈发现代码](https://android.googlesource.com/platform/bionic/+/main/libc/bionic/pthread_internal.cpp#131)核对调用顺序，复用 arm64emu-user 的 `put_pidstat`、`put_maps` 和 Guest ELF 初始栈指针。只向已确认的 Zygote 开放这两项只读合成视图，保留 `--no-proc`，不直接交出宿主 proc 文件描述符。
- `89bb4114` 中 Zygote（PID 22718）成功打开两项进程视图、`core-oj.jar`、`core-libart.jar`、`okhttp.jar`、`bouncycastle.jar`、`apache-xml.jar` 和 `framework.jar`。到 20 秒上限时属性仍为 running，尚不足以确认能响应连接、完成 Java 初始化或创建系统服务。
- 延长诊断时间后，`03d7b528` 中 Guest init PID 23903 创建了 zygote 和 usap_pool_primary 两个套接字。子进程 24194 进入 Zygote 域，按顺序打开 libart.so、两个进程视图、core-oj.jar、core-libart.jar 与 framework.jar。有线 ADB 采样在进程运行 2、7 和 12 秒时仍能看到对应 PID，17 秒采样前已经退出。执行器捕获 SIGABRT，回溯 `app_process64+0x4598` 对应同一 GSI 内调用 `AndroidRuntime::start` 后的返回点。退出码 1，原版 init 随后尝试重启，因仅授权一次而返回 EAGAIN，终止前属性为 restarting。短诊断中的 running 无法说明运行时已就绪。
- `5f84cade` 再现约 12 秒后退出。按已确认的 Guest 可执行映射和偏移定位返回地址。同版 libart.so 中 `JNI_CreateJavaVM` 的调用点在 0x8ae7e4，目标为 InitializeNativeLoader。另见 liblog 的 __android_log_assert 和 ART 的 Runtime::Abort。未保存日志正文或栈内存。结合 [AOSP 公共库加载流程](https://android.googlesource.com/platform/art/+/refs/heads/main/libnativeloader/library_namespaces.cpp#162)核查，原先仅按 DT_NEEDED 准备程序闭包，遗漏原版清单首项 libandroid.so 等动态加载项。回溯本身不能判定第一个失败的库名。
- 更新离线核对脚本，验证原始 `/system/etc/public.libraries.txt` 摘要和暂存副本。按 [AOSP 预加载规则](https://android.googlesource.com/platform/art/+/refs/heads/main/libnativeloader/public_libraries.cpp#156)处理位数和 nopreload。原镜像有 28 个 ARM64 预加载项，新增 10 个平台库及其余 17 个递归依赖（共 3147008 字节），另有 4 个已暂存的 APEX 导出。仍用同一 AppOS 索引、原文件标签和只读权限，未修改镜像或关闭断言。
- `5ce5dedb` 在设备上核对全部 270 个摘要（1 个原版程序、257 个系统 DSO 和 12 个 APEX 库）以及 81 个 JAR。init 进程 28328 启动 Zygote 28899，执行后第 38 秒仍在采样，43 秒时已退出。未再捕获 InitializeNativeLoader 阶段的断言。新的信号为 SIGSEGV（code 1），退出码 1，`init.svc.zygote=restarting`，开机完成属性为空。可识别的回溯返回点为 `libart.so+0x724970`，前一条指令是间接调用，首帧无法匹配到已验证的模块。不能据此判定实际故障指令或是 ART、本机库、执行器中的哪一层出错。
- 同一 APK 的第二次启动 `89225146` 复核 270 个文件、81 个 JAR、58 项策略判定和 4/44 包真实清单。Zygote PID 30272 在第 40 秒仍有 6 个线程，随后同样收到 SIGSEGV（code 1），首帧未知，返回点仍为 `libart.so+0x724970`。物理设备上两次诊断均在 75 秒上限终止 init，未达到 sys.boot_completed。离线检查执行器的 BLR x30 处理次序，未发现读取目标前覆盖返回寄存器的情况。宿主 SELinux 保持 Enforcing，结束时未残留启动根或执行器。两次 JIT 整数滤波的吞吐损耗为 84.51% 和 83.39%，未达 30% 目标。该测试独立于 init 诊断，不能外推 Android 整机性能或骁龙设备表现。

### V2417A 的 system_server 派生检查（2026-12-27）

- 固定 GSI 为 `DP11.261030.003`。使用 [AppOS 暂存器](../../scripts/userspace/appos-apex-stage.rs)从原镜像取出 `libandroid_servers.so` 及其余 68 份新增动态库，另取 28 份系统配置。新增 97 份文件共 17,690,527 字节，不随 APK 分发。可用 `node scripts/userspace/system-server-deps.mjs STORE STAGED_ROOT NDK_LLVM_READELF` 对照原始内容存储、暂存前的目录与同版本 NDK。静态依赖闭包无法证明运行时链接器命名空间可访问所有库。
- 调试路径保留原版 [Zygote 的派生及身份切换](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/com_android_internal_os_Zygote.cpp#2138)。授权依据包括专用进程预算、启动映像、父子关系、APEX 命名空间、Guest 凭据和策略查询。限定单线程、顺序读完预加载清单、逐页清查描述符并关闭目录、重新确认两个已标记的套接字及匹配 Bionic 的进程派生参数。子进程不可再派生或替换映像。
- 只在 Guest 中按固定的 26 个附加组、GID 1000、UID 1000 核对身份。仅接受由原版 libselinux 写入当前线程属性的完整标签。每次执行前分别检查 `setcurrent` 和 `dyntransition`，顺序为 `zygote → system_server_startup → system_server`。不修改宿主身份或 SELinux。仅最终域可申请独立 Binder 角色 7，仍需通过原版服务管理器的服务名和策略校验。
- 证据按同一父子 PID 关联。打开系统服务库、启动次数属性、建立 Binder 连接和真正注册服务分别记录。超时后限时收尾，读管道或关闭管道超时会标记截断。状态属性和诊断输出均不代替桌面、触控与应用运行验证。
- `116afcae` 在完成预加载、枚举 62 项描述符后仍返回 `EAGAIN`。原版 [Bionic clone](https://android.googlesource.com/platform/bionic/+/refs/heads/main/libc/bionic/clone.cpp#102) 先临时将 TID 置为 -1。固定 GSI 的 `libc.so` 在偏移 `0x7cbe4` 写入该值，线程指针取自 `TPIDR_EL0+8`，子进程 TID 地址为该 pthread 基址加 16。仅对固定 GSI 校验这一 ABI，不采信客体地址作为身份。
- `35f965e5` 的早期请求因准备未完成而被拒，第二次在身份与挂载表检查处被拒。原版 [Zygote 初始化](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/com_android_internal_os_Zygote.cpp#2347)会执行一次 `unshare(CLONE_NEWNS)`，与固定 GSI 的 `libandroid_runtime.so` 偏移 `0x2bf35c` 相符。复用 arm64emu-user 的私有 BindTab，保留已授权的起始表，每个进程仅登记一次从指定表成功复制的结果。切换命名空间令牌不能登记来源。未执行宿主挂载。
- 属性服务的孙进程身份另受父进程、进程启动时间、存活状态、专用属性套接字和一次性登记约束。直接子进程沿用原有的 `waitid(WNOWAIT)` 活性检查。将正式域与两个前置域的 Binder、属性设置和 `system_server_dumper` 注册授权纳入 73 项平台策略检查。策略允许不表示发生对应操作。
- `e85f8c06` 首次实测原版 Zygote（24113）在私有挂载表中派生子进程 24877。子进程创建自己的挂载表，随后 `mkdirat("/sys/fs/cgroup/system/uid_1000")` 返回 `ENOENT`。子进程收到 SIGABRT，栈含固定版 `libandroid_runtime.so` 的 `0x16368c` 与 `0x2be688`，在 SpecializeCommon 内，尚未切换服务域。Zygote 经 `wait4` 收回该 PID，init 报告 Zygote 收到 SIGKILL。未授权本次诊断重启 Zygote。
- 对照 [AOSP 创建进程组的流程](https://android.googlesource.com/platform/system/core/+/master/libprocessgroup/processgroup.cpp#664)，在已验证子进程的 Guest 目录中预建空的 `/sys/fs/cgroup/system/uid_1000/pid_<子进程 PID>`。复用固定版 [AppOS cgtree](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/ukernel/service/src/cgtree.rs)，只在原版进程写入自身十进制 PID 且读回归属一致后报告入组。读取限定在自身作用域，未开放宿主 procfs 或 cgroupfs。空目录采用调试根的私有权限，尚未实现完整的权限映射、控制文件遍历、跨进程归属或资源限制。上游未提供 v2 的可选 memory 控制器，写入 `+memory` 的错误保留。
- `ba9dcef2` 中 Zygote 27583 派生 28343，写入 5 字节 PID，读回组归属并进入 `system_server_startup`。随后原版 libc 在 `__system_property_serial+4` 发生 SIGSEGV，子进程退出，父进程完成 wait4。对照 [Bionic 的属性访问重置](https://android.googlesource.com/platform/bionic/+/master/libc/system_properties/system_properties.cpp#74)，排查到切域时重查的多处属性区被暂存权限挡住。只对两个目标域且凭据、命名空间、入组记录均匹配的子进程，按原策略核对 `read/open/getattr/map`。属性区必须为私有根中单链接、所有者匹配、0400 的 128 KiB 文件，按标签限定，打开后重新核对设备号和 inode，不借用宿主属性。
- `ba9ffe8f` 中 30767 派生 31266，原版进程实际切到 `system_server` 域，连接并映射 Guest Binder，打开 `libandroid_servers.so`，`sys.system_server.start_count=1`，`start_elapsed` 和 `start_uptime` 均为 19982825。后续重复出现 `faccessat("/dev/binder", R_OK) = EACCES` 和连接 `/dev/socket/rpc_servicemanager` 失败。采样到子进程存活 116 秒，240 秒诊断超时，未见桌面。
- `2210dacd` 中 2147 派生 2731。修正最终域对原始 Guest Binder 节点的只读探测，匹配私有暂存树、设备号和 inode，并检查组归属、身份和策略，不访问宿主 Binder。原版服务管理器 1811 与子进程双向确认连接，子进程完成映射，观察到成功的 `faccessat` 和 `ioctl`。随后有 Zygote 与 AndroidRuntime 错误日志，服务管理器断开连接，父进程 wait4 收到 2731 并被杀死。未发现 `system_server_dumper` 注册回执。日志中 ART 的 SIGSEGV 后还有运行记录，不能单凭信号断言为原生崩溃。
- 服务注册判断只接收同一进程对的顺序记录。要求原版服务管理器已在同一个句柄进入轮询、子进程和管理器的 Binder 连接匹配、原生库已打开、管理器执行了目标类型的 add 授权、调用方收到对应 addService 的成功回复。调用名由原始接口和服务名的 String16 位置、对象表及单个本地强引用匹配。仅观察结果，不改写 Parcel，不把服务注册视为开机。系统服务子进程的系统调用参数脱敏，异常仅保留预先约定的分类和确定的框架行号。
- `8ed088f8` 中 4845 派生 5442，子进程运行约 9 秒，出现 `zygote_fatal_file_missing` 和 `java_file_missing`，均指向 `SystemServer.run` 第 1013 行。对照固定镜像的 `services.jar`，该行调用 `ApplicationSharedMemory.create()`，在创建系统上下文、初始化 Mainline 模块和注册 `system_server_dumper` 之前。
- [AOSP libcutils 的共享内存选型](https://android.googlesource.com/platform/system/core/+/refs/heads/main/libcutils/ashmem-dev.cpp#103)包含 `sys.use_memfd` 开关。本机 GSI 的 `libcutils.so`（SHA-256 前缀 `4a1fc367`）在 `0x12060` 查询该布尔值，`0x1208c` 为真时直接选择 memfd。为诊断树新增只读 `/system/etc/init/openavm-memfd.rc`，使用 Guest init 的 early-init 动作选择现有 arm64emu-user 的 memfd 与封印实现。无须提供宿主 ashmem，未修改原镜像，未伪造 Vendor API 级别或内核策略能力。按固定平台策略核对 init 可设置、vendor_init 及 system_server 不可设置、system_server 可读。
- `164498a2` 中 Guest init 解析并执行上述 early-init，读回 `sys.use_memfd=true`。7462 派生 8022，原版进程越过第 1013 行，首次确认 `system_server_dumper` 注册。日志第 384 行是服务管理器 7152 的 `allow_server_dumper_add`，第 385 行为 8022 的 `server_dumper_add_reply method=5 result=0`。随后出现 `BR_FAILED_REPLY` 和 Java 空指针，栈中 `SystemServer.run` 第 1067 行对应 `startBootstrapServices()`。没有执行到完整开机，单独的一次注册不能证明服务可持续调用。
- `8e8779b5` 中 9799 派生 10354，`system_server_dumper`、`protolog` 和 `protolog_configuration` 均收到正常注册回复。出现 `BR_FAILED_REPLY`，`startBootstrapServices` 第 1247 行报告空指针。对应 `PlatformCompat` 的构造，顺序与 [AOSP 的早期服务初始化](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/java/com/android/server/SystemServer.java#1152)相符。固定镜像中 `CompatConfig.loadConfigFiles` 第 149 行调用 `ApexManager.getActiveApexInfos`，后者在第 540 行查询 `apexservice` 并调用 `IApexService.getActivePackages`。该轮只观察到一次来自既有路径的活动包查询，失败请求未记录服务名，以上调用关系用于提出下一轮验证假设。
- 复用 AppOS Binder 已有的强引用中继。仅当服务管理器回应该角色对精确名称 `apexservice` 的同步无对象查询时，才允许返回一个由本次真实 apexd 角色持有的强句柄。快照助手与 apexd 共享安全标签，需另核对角色。非零目标仅允许接口 `android.apex.IApexService` 的同步无参方法 7，仍拒绝在管理器上使用方法 7 注册回调。接收方仅接受无对象应答。只记录方法、状态和返回数组声明的元素数，仍以引导和默认命名空间的实际清单与挂载记录核对激活结果。
- `3cf18a11` 中 12201 派生 12758，`sys.use_memfd=true`。`guest-START_INIT.log` 第 384–387 行确认 dumper 与两个 ProtoLog 名称注册。第 390–395 行依次记录服务管理器 11945 的 find 授权、客户端获取 `apexservice` 句柄、原版 apexd 11948 收到调用、12758 收到方法 7 的正常回复及数组声明的 44 项。第 396–397 行记录 `platform_compat`、`platform_compat_native` 注册正常。以上只证明这些请求在本次启动中完成，未对每个服务逐一调用。
- 第 414–425 行在 `SystemServer.run` 第 1067 行的 `startBootstrapServices` 第 1319 行报告 Java 运行时异常。核对同镜像 `services.jar`，该行调用 `ActivityManagerService.Lifecycle.startService`。子进程约 14 秒后退出，`init.svc.zygote=restarting`。尚未确定更深层的异常原因，不能从 `vold` 缺失或后续空指针直接归因。下一步应区分服务构造、初始化和 `onStart` 的失败，核对原始依赖和 SELinux 决策。
- 本批 10 个构建均在本机覆盖安装并保留原始 GSI。每轮核对 19 份同 ID 日志、4/44 个包的 XML 与挂载、691 份启动输入及对应策略判定。最后一轮 82 项策略判断与预期相符。每轮诊断均到达 240 秒上限，均未出现 `sys.boot_completed=1`。进程恢复、长稳与交互功能未通过验收。

### V2417A 的 ActivityManagerService 和电源服务（2026-12-27）

同一份 Android 17 DP11.261030.003 镜像。诊断保留经过筛选的系统框架类标识、方法所在阶段和行号，按原镜像的 framework.jar、services.jar 离线匹配。遇到异常链只记录最深层可确认的框架位置，不记录异常正文、任意类名或应用参数。

- `57018650` 在 `SystemServer` 第 1319 行启动 AMS，构造函数第 2928 行经 `MemInfoReader` 第 38 行调用 `Debug.getMemInfo` 失败。后续 `RuntimeInit` 第 166 行的空指针属于异常处理流程。
- `f5d0c732` 在同一子进程中得到 `event=meminfo_open`。实际临时目录内出现 `unsolzygotesocket`、`procstats` 和 `ifw`。随后 Guest 找不到 `android.system.suspend.ISystemSuspend/default`，出现 Binder 失败回执和 `exit_group=1`。没有捕获到直接证明退出指令的栈。
- 复用 [MemInfoSnapshot](../../crates/openavm-core/src/memory_gov.rs) 在受控派生时读取一次有界内存汇总。宿主文件在恢复 Guest 执行前关闭。仅为正式域、身份、挂载命名空间和进程组检查通过的子进程提供七项按 2 GiB 预算换算的只读数据。每次打开生成独立的密封文件，保留真实读取错误。该视图没有实时刷新，也不强制 2 GiB 配额。读取行为参考 [AOSP libmeminfo](https://android.googlesource.com/platform/system/memory/libmeminfo/+/refs/heads/main/sysmeminfo.cpp#95)。
- 后续版本复用 GSI 中的原版 `android.system.suspend-service`、RC 和 VINTF 片段。保留 Guest 的 `early_hal` 启动顺序，按原始标签、镜像身份、Guest UID/GID、唯一的附加组和虚拟能力检查控制一次执行。专用 Binder 角色与同为 UID 1000 的 `system_server` 分开，按实际注册成功的节点转交三种服务句柄。仅放行所需的同步唤醒锁获取和单次单向释放。保留宿主电源、BPF 和 Binder 隔离。[AOSP SystemSuspend](https://android.googlesource.com/platform/system/hardware/interfaces/+/refs/heads/main/suspend/1.0/default/main.cpp#106) 已提供缺少电源节点时的虚拟设备路径。
- `5371ef3b` 中，原版 `system_suspend` 在 PID 23240 下完成三项注册，框架 VINTF 里可查。原版 `system_server` PID 24165 在前五项服务注册后，依次收到 `batterystats`、`appops` 和 `dataloader_manager` 的成功回执。原版 AMS 启动路径已通过其最初的服务发布阶段。进程取得 `ISystemSuspend/default` 句柄后收到失败回执。此次额外保留了原版系统服务 JNI 库的异常采样，捕获到 `libandroid_servers.so + 0x9c49c`，位于 `disableAutoSuspend` 的对象解引用处。
- [AOSP 的 NDK 接口绑定](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/binder/ndk/ibinder.cpp#162)需要向真实的远程对象[查询接口名](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/binder/BpBinder.cpp#314)。只对已确认的原版 SystemSuspend 和未释放的 WakeLock 节点放行无参数的同步描述符查询，返回值由服务生成。
- `cf2d6fd6` 中 PID 26177 收到 3 次唤醒锁请求，PID 28084 均收到成功回执和真实句柄。随后 `power` 注册成功。取得唤醒锁不代表已验证主动释放、实际电耗或宿主休眠。Guest 后续尝试查询 `SurfaceFlingerAIDL`，服务管理器发起按需启动，`init` 两次报告缺少该接口。没有默认显示、Launcher 或开机完成证据。
- `31d50c35` 再次收到 9 项注册成功回执，随后 `suspend_control` 的 `registerCallback` 失败。其后仍有两次查找图形服务和两次按需启动失败。将原镜像符号与信号栈对齐，`libandroid_runtime.so + 0x278668` 调入 `SurfaceComposerClient::getCompositionPreference`。`libgui.so + 0x11cc34` 调用 `ComposerServiceAIDL::getComposerService`，在 `0x11cc40` 解引用返回对象时收到 SIGSEGV。普通查询回执不能证明取得了服务句柄。
- `05007461` 得到全部 3 次唤醒锁句柄后出现 `BR_FAILED_REPLY`，只能定位到 `android.os.BinderProxy` 第 693 行。该轮仅有 8 项注册成功回执，没有进入已确认的电源注册或图形查询阶段。后续诊断优先保留调用代理的框架位置。客户端和管理器完成连接时可能交换写日志的先后顺序，判定允许同一对身份的两条相邻记录互换，二者仍必须先于映射。
- `4308ab65` 又走到 `power` 注册和图形查询，另一次无名的管理器请求报告 `method=16` 和失败回执。原镜像 `android.os.IServiceManager.Stub` 的事务 16 是 `getServiceDebugInfo`，仅写接口令牌，返回服务信息数组。在 `services.jar` 中可查到 Watchdog、AudioService 和 CameraServiceProxy 调用，无法仅靠事务号判断此次调用方。框架 `ServiceManager` 捕获 `RemoteException` 后会记错并返回空值，因此这次调用失败不能证明 `05007461` 的退出原因。
- 新版在注册 `system_server` 角色时核实 `service_manager:list`，仅向该角色接通与 Guest 服务管理器之间的无参数同步事务 16。拒绝其他接口、额外参数、单向调用及返回句柄或文件。仅观察成功或失败回执，不记录查询到的服务名称、PID 列表和 Parcel 内容。界面区分 `init.svc.system_suspend` 对应的休眠服务进程、三次唤醒锁获得及框架 `power` 服务发布。
- `b3d80f5c` 核对 694 份文件和 108 项平台策略判定，原版 PID 9114 收到 9 项 addService 成功回执，框架电源注册成功。休眠回调与查询图形服务时的通知注册仍失败。两次请求按需启动均未找到接口，故障位置再次为 `libgui.so + 0x11cc40`。本轮未捕获事务 16 回执，仅本机适配器测试通过。子进程最后一次存活采样为 21 秒，退出时未捕获对应的 Zygote wait4。init 已回收 Zygote，诊断结束后应用 UID 仅剩宿主进程，未发现临时运行目录。
- 汇总 8 个不同的调试构建，最近 5 轮均有 3 次唤醒锁调用及句柄回执，其中 4 轮注册 `power` 并到达图形查询。8 轮均在 240 秒到达 init 诊断时限，开机完成属性都未设置。尚不能据此评估同一构建的启动成功率。
- GSI 原版 `surfaceflinger.rc` 声明 `class core animation`、`user system`、`group graphics drmrpc readproc` 和 `SYS_NICE`，没有声明供按需启动的 `interface aidl`。接入时须按原版核心服务启动，还要防止异常退出触发不受控的 Zygote 重启。平台策略离线测试已核对 `init → surfaceflinger` 的安全域切换、与 `system_server` 的双向 Binder 和 fd 使用权限、服务发布与查找。`surfaceflinger` 可查找 Composer 和 Allocator，不能以自身身份注册二者。当前平台策略无法解析两个默认 Vendor 域。未改变宿主策略或授予宿主能力。
- 运行 `node scripts/userspace/system-server-deps.mjs STORE STAGED_ROOT NDK_LLVM_READELF --surfaceflinger` 可复核图形服务静态依赖。在已准备 Zygote 和 SystemServer 的基线上，核验原版 ELF、206 个系统库、6 个 APEX 提供者和 RC。图形检查额外提供程序、RC 和 12 个系统库，共 7,595,201 字节。静态清单不能验证运行时动态加载、命名空间、图形 HAL 或首帧。

### V2417A 图形服务检查

在调试包中先验证并缓存平台策略。常规「运行诊断 → 运行 GSI 启动检查」用 `--stage-apex`，保留 Zygote 与系统服务测试。选择「含图形服务检查」才用 `--stage-apex-graphics`，增加 14 个文件。两条路径都使用同一份经 SAF 导入且核对过摘要的 GSI，均拒绝残留图形输入。图形检查保留原版 `onrestart`，因此图形进程失败可能提前结束 Zygote。每个进程的启动预算都有限，不循环重启。

- `0aeb3f8b` 核对 708 份文件、140 项策略判定、4 个引导和 44 个默认命名空间的 APEX。PID 11480 以 `u:r:surfaceflinger:s0` 执行，私有 hwbinder 打开、线程限制与映射成功，随后连接并映射框架 Binder。两个端点都复用 AppOS，前者没有硬件服务管理器。此时还没有注册 `SurfaceFlinger` 或 `SurfaceFlingerAIDL`。
- 原始程序报告 `gles_unavailable` 后收到 SIGABRT。`surfaceflinger + 0x322464` 是调用 `eglGetDisplay` 的返回地址。进程退出码 1，原版 init 向 Zygote PID 11479 发送 SIGKILL。两项属性均为 `restarting`，未派生 `system_server`。另有 `/dev/cpuctl/foreground/cgroup.procs` 缺失，导致 `HighPerformance` 配置失败。
- [EGL Loader](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/opengl/libs/EGL/Loader.cpp#458) 在 `dlopen` 之前检查 `R_OK`。宿主私有文件权限为 `0400`。对已验证的图形进程，按原始三个 ANGLE 路径、启动前记录的文件身份、标签和平台策略检查读取。属性区同样只读，并在打开前后核验文件身份。未改变宿主文件权限。打开三个库、取得 EGL 显示、成功初始化 EGL、注册合成服务和提交首帧分别验收。
- `e47940d5` 的 PID 13647 打开原版 `libEGL_angle.so`、`libGLESv2_angle.so` 和 `libGLESv1_CM_angle.so`，另有 `libvulkan.so` 打开记录。第二次 SIGABRT 的栈从 `surfaceflinger + 0x322560` 返回，上一层 `0x321cf8` 来自 `0x321cf4` 的断言。对照固定 GSI 的 ELF，断言字符串在 `0x4e1cb`，指向缺少合适的 EGLConfig。此前的 GLES 库查找错误未再出现。仍未注册合成服务。
- 常规对照 `696add29` 与 `e47940d5` 使用同一 APK。14 个图形输入均未暂存，另核对 694 项文件。Zygote PID 16923 派生 PID 17932。`sys.system_server.start_count=1`，实际注册 9 项服务，3 次唤醒锁获取成功，含 `power` 的注册回执。`suspend_control` 的方法 1 失败，`init` 两次未找到 `aidl/SurfaceFlingerAIDL`。`libgui.so + 0x11cc40` 的信号后子进程退出码 1，Zygote 的 `wait4` 确认回收。
- 图形检查 `dcccd4e5` 核对 708 份文件。PID 20771 再次打开三个 ANGLE 库，日志分类为 `egl_config_missing`，捕获同一断言位置。独立 Vulkan 检查在同轮已核实的 44 个 APEX 下调用 Guest `libvulkan.so`，创建与枚举结果均为 `VK_SUCCESS`，设备数为 **0**。这是独立进程的结果，不能证明 SurfaceFlinger 内部选择了何种后端。[AOSP Vulkan 回退实现](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/vulkan/libvulkan/stubhal.cpp#98)同样允许枚举成功但没有可用设备。未将宿主的 Mali 配置作为 Guest 设备。
- 最新复测 `ac97a655` 使用 `3F62EDE0…` 调试包。确认 4 和 44 个激活记录与实际挂载、140 项平台策略、14 项图形输入和 20 份同轮日志。PID 22878 再次打开三个 ANGLE 库与 Vulkan 加载器，报告 `egl_config_missing` 并收到 SIGABRT。独立 Vulkan 实例创建和枚举均返回 0，设备数仍为 0。没有 `sys.boot_completed=1`。
- 图形检查在同一轮 `init` 同时记录 SurfaceFlinger 退出码 1、Zygote 收到 SIGKILL 且两次重启均被拒绝后，才会主动结束。`ac97a655` 中 `START_INIT` 为 20.207 秒、`exit=143 timeout=false`，并记录 `graphicsStopped=both_restarts_refused`。这是失败后提前收尾，未缩短常规检查的 240 秒上限。结束后应用 UID 下仅余宿主进程，临时运行目录为 0。
- 图形服务注册要同时核对身份、Binder 映射、管理器许可及四字节无对象的成功回执。未收到回执、回复过长或有额外对象时不计成功。`guest-VULKAN.log` 的 `valid=true` 只表示独立检查进程正常退出且输出格式可核对。

#### V2417A 的软件 Vulkan 与 Android 图形缓冲区

2026-12-27 在同一份 SAF 导入的 `DP11.261030.003` 上测试，未更改镜像。使用 [Cuttlefish 的 ANGLE 和 pastel 组合](https://android.googlesource.com/device/google/cuttlefish/+/refs/heads/main/host/libs/vm_manager/crosvm_manager.cpp#79)。构建前按 [来源和许可](../../THIRD_PARTY.md#后端-b--可选的-guest-软件-vulkan-驱动) 取得对应 APEX，执行 `bash scripts/stage-guest-swiftshader.sh FILE.apex`。仅在带调试资源、通过平台策略核验且选择了图形检查的会话中写入一次性虚拟 Vendor。启动前检查五项长度与摘要，驱动在 `/vendor/lib64/hw`，四个私有依赖在 `/vendor/lib64`，使用 Guest 的 `same_process_hal_file` 标签。仅在完整写入后设置 `ro.hardware.vulkan=pastel`。所有目录由会话统一清理。

| 运行 | 证据与限制 |
| --- | --- |
| `b613fef0` | 只放驱动时，PID 25606 打开 `vulkan.pastel.so` 后仍报 EGLConfig 错误，独立枚举为 0。实际生成的默认 linkerconfig 让 sphal 搜索 Vendor HAL 目录，未向其共享平台 libhardware 和 libc++。|
| `63f217ec` | 补齐同版 libhardware、libc++、libcutils、libbase 后，PID 28743 在 ANGLE 查询 Vulkan 支持的表面格式时中止。独立探针首次枚举到 1 个 CPU 设备，创建逻辑设备并取得图形队列。|
| `325803cf` | PID 30771 报 `mapper_missing`。核对 `libvulkan.so+0x2eaac → libnativewindow.so+0x8f38 → libui.so+0x449ac → libui.so+0x46124` 及同一 PID 的 VINTF 诊断。独立探针有 `queue=1 readback=ok`。|
| `d4f46876` | 同一 APK 再次取得 `readback=ok`。PID 32168 报同一错误和调用栈。 |
| `9077117c` | 更新结果页后，PID 2652 仍报告同一错误，第三次离屏回读匹配。确认页面能展示回读和失败原因，按钮可见，详情能展开和收起。 |

后三次均核对五个 Vendor 文件的手机端摘要。五次检查均核对引导阶段 4 个、默认命名空间 44 个 APEX，140 项平台策略判定，14 项 SurfaceFlinger 输入文件。最后一次 `START_INIT` 在两项重启被拒绝后于 20.231 秒主动收尾。属性快照中 `apexd.status=ready`，`odsign.verification.success=0`，Zygote 和 SurfaceFlinger 均为 `restarting`，`sys.boot_completed` 未设置或为空。未通过完整启动。五次独立 CPU 整数滤波的吞吐损失中位数约 84.23%，不同调试包上的诊断样本不能代表原生 ARM64、图形或整机表现。

独立探针在 init 退出后复用 44 个已核对的 APEX 挂载，显式搜索 Guest 的 `/system/lib64:/vendor/lib64/hw`。它不复用已卸载的 sphal 命名空间。通过 `vkCmdClearColorImage` 把 4×4 线性 RGBA8 图像清为红色，提交、等待并按行距检查 16 个像素。仅在全部匹配时接受 `readback=ok`。此项没有执行应用绘制、合成或呈现。SurfaceFlinger 继续使用原版 linkerconfig 和自己的 SELinux 域。

早期图形检查的目标是验证真实的 [IAllocator 和 Gralloc5 Mapper](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/ui/Gralloc5.cpp#61)。当时的 VINTF 找不到 `android.hardware.graphics.allocator.IAllocator/default`，备用 Gralloc4 也未加载。[GraphicBufferMapper](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/libs/ui/GraphicBufferMapper.cpp#65) 初始化失败会触发致命断言。Cuttlefish 17174557 的分配服务使用 AIDL V3，Mapper 是 native 5.0。上游 [minigbm](https://android.googlesource.com/platform/external/minigbm/+/refs/heads/main/cros_gralloc/cros_gralloc_driver.cc) 默认要求 DRM。下述受限文件传递与线性分配暂时只用于独立诊断，尚未接入系统服务。禁止把宿主图形设备直接交给 Guest。

#### V2417A 的 Guest 线性缓冲区与 Binder 传递

`67550056` 在原版 Android 17 GSI 上运行。SurfaceFlinger PID 5544 仍报 `mapper_missing`，启动诊断于 20.219 秒结束。独立 Vulkan 离屏回读和首次 minigbm 校验均返回成功。

* 在 init 退出后，调试程序将 Cuttlefish 17174557 官方 Gralloc APEX 里的 `libminigbm_gralloc.so` 和 `libdrm.so` 按长度和摘要核验，放入独立目录。它们没有进入 SurfaceFlinger 的链接命名空间。来源和许可见 [THIRD_PARTY.md](../../THIRD_PARTY.md)。
* 复用 minigbm 的 [dumb buffer 实现](https://android.googlesource.com/platform/external/minigbm/+/refs/heads/main/dumb_driver.c#18)。`guest-drm.c` 仅给受控的单线程测试程序提供所需 DRM 操作。版本名 `vkms` 让上游选择线性分配路径。后端是限制尺寸变更的匿名内存，未加载内核 VKMS，未接触宿主 GPU，也不提供显示输出、硬件 DMA 或同步栅栏。
* 同一进程两次独立打开 Guest 标记，创建 4×4 ABGR8888 缓冲区，导出后经第二个打开实例重新导入。两个 minigbm 映射和一个直接共享映射逐像素双向校验。跨打开实例直接映射或导出句柄、导入设备标记、超宽和零宽分配均须失败。
* 另一项独立测试通过 AppOS Binder 的 `BINDER_TYPE_FD` 回复传递一个 16 KiB 缓冲区。两端调用 DRM 接口，使用继承的私有套接字和 `SCM_RIGHTS` 传送文件引用。仅接收符合所有者、读写模式、大小和封印要求的专用 memfd。接收方先完成 PRIME 导入并关闭收到的文件描述符，再验证并改写 16 个像素。发送方须在接收方退出后核对全部改写。该路径限于固定的调试程序，普通服务和生产 Binder 不开放通用文件传递。

| 运行记录 | 设备实际结果 |
| --- | --- |
| `302b33df` | Debug `8582320E…`。两次独立打开的 minigbm 校验成功。AppOS Broker 7882 协调进程 7885 和 7883 传递 1 个文件描述符并核对 16 个像素。原版 SurfaceFlinger PID 7776 在此前已报 `mapper_missing`。 |
| `ba5e9554` | Debug `8F47D8A5…`。Guest 链接器 `--list` 从指定目录解析了官方分配服务的 18 个直接依赖及 AIDL 库额外引入的 2 项。独立 minigbm、Vulkan 回读均成功。Broker 9780 和进程 9784、9782 再次通过双向像素校验。 |

三轮图形检查都核对了 4 和 44 个 APEX 的清单和挂载、140 项平台策略判定和 5 个软件 Vulkan 文件的设备摘要。最后一轮 Zygote PID 9666、SurfaceFlinger PID 9667 已启动，后者因 `mapper_missing` 收到 SIGABRT，两者重新启动均遭拒绝。检查在 20.203 秒主动收尾，`exit=143 timeout=false`，`sys.boot_completed` 为空。三次整数滤波 JIT 吞吐损失分别为 84.90%、82.36%、84.54%，不能代表整机或原生 ARM64 性能。

上述独立 `--list` 使用显式库目录，未执行服务入口、验证全部符号重定位或进入系统服务命名空间。

#### V2417A 的原版图形分配服务

在 Android 17 `DP11.261030.003` 的图形检查中，复用 Cuttlefish 17174557 的 `android.hardware.graphics.allocator-service.minigbm`、私有依赖和 VINTF 片段。仅在 Debug 检查的临时 Guest 根目录放置这些文件，按 SHA-256 校验来源。原版 init 以 system 用户启动服务，切换到 `hal_graphics_allocator_default`。分配器和 SurfaceFlinger 只能访问各自核验过的 Guest 库和受限的线性 DRM 接口。没有向 Guest 转交宿主图形设备。

默认平台策略与图形检查使用的策略分开缓存。后者由同一 GSI 的 `secilc` 编译平台输入和 `openavm-allocator.cil`，沿用平台的 HAL 属性和 neverallow。实测使用手机上预编译并核对摘要的缓存，首次运行时在应用内编译这份组合策略的路径尚待复测。图形分支先验证普通策略的 140 项决策，再核验组合策略，后者包含相同的基础用例。

| 运行记录 | 真机观测 |
| --- | --- |
| `fea1b205` | 分配器 PID 12427 打开 Guest DRM，servicemanager 的 SELinux 检查允许注册，但设备清单没有声明服务。原版 addService 返回 −3，分配进程退出，240 秒诊断超时。 |
| `f03617d3` | 补入 VINTF 片段后，分配器 PID 15593 收到注册成功回执。原版 SurfaceFlinger PID 15595 取得句柄，版本和 Mapper 后缀查询成功，此时没有 Mapper 驱动。 |
| `3e3b42c7` | 放入原版 Mapper 5、配套 XML 与 GSI 的分配器 V2 接口库，三个文件摘要正确。PID 18747 注册分配服务成功。PID 18748 查找 `mapper/minigbm` 时命中 `default_android_service`，Guest SELinux 拒绝查找，尚未打开 Mapper。 |
| `c5cf75a9` | 补全服务映射和 APEX 查询。分配器 PID 21268 注册成功。PID 21269 打开 Mapper 5、V2 接口库、minigbm 和 Guest DRM。12 次 `isSupported` 请求收到无异常回执，随后报 `composer_unavailable`。启动诊断运行 20.235 秒。 |
| `6d1841e2` | 不重装再次运行。分配器 PID 22524、SurfaceFlinger PID 22525，复现以上完整路径和相同的 12 次查询。启动诊断运行 20.188 秒。 |

新增的 Vendor 服务映射只包含 `mapper/minigbm`，使用平台已有的 `hal_graphics_mapper_service`。启动前核验该映射的内容、文件标签、只读模式和身份。Guest servicemanager 读取时继续校验身份和策略。AppOS Binder 对 SurfaceFlinger 发往服务管理器的 `updatableViaApex` 查询只接受该实例的同步、无对象请求。保留默认服务的拒绝规则。

后两次均使用 Debug `D80E3CCA…`，各有 184 项组合策略决策与预期一致，包含允许查找 Mapper、拒绝注册 Mapper 和拒绝查找默认服务。引导与常规命名空间的 APEX 分别为 4 个和 44 个，`apexd.status=ready`。方法 3 的回执记录异常码，不能据此判断每种格式的支持布尔值。尚未开放系统分配方法和通用 Binder 文件传递。

两次原版 servicemanager 都报告设备清单中缺少 `android.hardware.graphics.composer3.IComposer/default`，SurfaceFlinger 捕获 SIGABRT，Zygote 与 SurfaceFlinger 的重启请求均被拒绝，诊断随后受控停止（exit 143、未超时）。`odsign.verification.success=0`，`sys.boot_completed` 为空。此前在常规模式观察到的 system_server 进度不能并入这两次图形检查。两次整数滤波 JIT 吞吐损失分别为 82.49% 和 81.23%，未达 30% 目标，不能代表整机性能。

#### 合成服务候选与首帧验收

对照同版 [Cuttlefish 17174557](../../THIRD_PARTY.md#合成服务候选与-debug-私有检查) 的两个原始包。按服务入口递归检查 ELF 的 DT_NEEDED，并对照 `6d1841e2` 的 Vendor 链接配置和已部署文件摘要。数量包括服务本身。两个候选均有 14 个文件与当前图形分支内容相同，各有一个同名不同内容的 `android.hardware.graphics.allocator-V2-ndk.so`。调试分支保留已验证的 GSI V2 和 Mapper 依赖。

| 候选 | 包内 ELF | 可从配置匹配的外部库名 | 仍须验证 |
| --- | ---: | ---: | --- |
| drm_hwcomposer | 28 | 8 | 优先验证原版服务初始化、客户端创建及显示热插拔回调。无屏状态可能维持主显示的生命周期，无法作为可见帧证据。 |
| Ranchu | 36 | 9 | 官方二进制预期 virtio_gpu 设备和 DRM 原子显示控制，当前私有线性分配路径不具备这些功能。 |

名称和页对齐检查不能验证全部重定位或运行行为。先解决许可与加载隔离，再验证 Guest 内的受控分配、Binder 回调、缓冲区所有权和同步栅栏。可评估复用 AOSP [VirtualDisplaySurface](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/services/surfaceflinger/DisplayHardware/VirtualDisplaySurface.h) 的客户端合成路径。首帧验收要求宿主应用私有 Surface 收到可与 Guest 画面变化对应的真实图像，不能只检查服务注册、空显示的 present 返回值或离屏清屏。

#### V2417A 的原版合成服务

仅限 Debug 的「含图形服务检查」。在已授权的 Android 17 GSI 上，使用同一版 Cuttlefish 的 `android.hardware.composer.hwc3-service.drm`。原版程序、12 个库、VINTF 与原始 NOTICE 放在应用私有缓存 `openavm-composer-17174557`，未随 APK 分发。启动前按长度、摘要和文件类型核验，复用 14 个同内容文件和 GSI 的 V2 库。按需写入本轮 Guest 目录，退出后回收。清空缓存或更换设备后不能假定仍有这些输入。外部分发前须继续核对[许可和构建变体](../../THIRD_PARTY.md#合成服务候选与-debug-私有检查)。

| V2417A 会话前缀 | Guest 中的证据 |
| --- | --- |
| `ebdf8ee6` | 原版程序以独立域执行，管理器查询方法 9 失败，进程中止，诊断达到 240 秒上限。 |
| `cceea466` | 按平台策略加入分配器客户端属性与受限查询。取得分配器句柄，加载 Mapper，随后收到 SIGSEGV。该次没有指令偏移，原因未确认。 |
| `04e730ab`、`2f7dd2fb` | 查询早于分配器注册成功回执。查询未取得句柄，方法 7 被拒，随后在原版 libui 的初始化路径中止。 |
| `7fbd53ae`、`6819fc3f` | 分配器注册回执在前。Composer 取得句柄、绑定监听器并注册成功。SurfaceFlinger 收到 `createClient` 强句柄和热插拔回调，随后方法 27 返回成功。两次均为无屏模式，方法 2 的三次分配事务均失败，SurfaceFlinger 在同一位置中止。 |
| `00aba523` | 为原版 SurfaceFlinger 增加受限 `allocate2` 请求，实际捕获一个 1024×768、用途 0x1a00 的请求和两个 384×384、用途 0x300 的请求。均为单层、格式 1、数量 1、保留区 0。日志确认 `output_buffer_not_gpu_writable`，断言返回偏移为 `surfaceflinger+0x35aef0`。 |
| `5022b27f` | 在分配器工作线程捕获三条 236 字节的回复，每条状态均为 0，偏移 40 和 72 处各有一个 FD 对象。此时 AppOS 适配层仍拒绝文件交付。三次客户端均收到失败事务，`result=-5` 是运行器对失败事务的标记。 |
| `e39fd6eb` | 接入受限双 FD 交付后，已保存部分中有四组完整的提取、接收、客户端成功回执和两项 SurfaceFlinger 注册回执。进程中另按设备号和 inode 去重，确认五份像素文件及五份独立元数据。该次超出原 512 条记录上限，应用按截断处理，未计为完整验收。 |
| `c3de7bb8` | 放宽筛选记录容量，未触发截断。两项图形服务注册成功。五次分配均有成对交付和客户端成功回复，另有一次方法 2 事务失败。合成服务仍报告无屏模式。 |

修复后仅合成进程在独立的启动阶段等待已验证的分配器注册回执，使用本轮共享页和单调时钟，最长 5 秒。仍须通过原版服务管理器取得实际句柄。显示热插拔监听复用 Guest 的私有套接字对，独立于 ueventd。只接受经身份核验的合成进程主线程和原版监听参数，两端禁止写入。宿主 netlink、显示设备和物理热插拔均未接入。未注入显示事件。

#### 图形分配回程

在 AppOS 的原始同步事务上保存分配请求。只有已核验的 SurfaceFlinger 对已注册的 IAllocator 发起方法 2，声明可接收文件，且请求一张受限的单层位图，才允许检查配对回复。预检沿用 AppOS 拷贝的请求和回复，不重新解析可变地址。按 17174557 的 NativeHandle 校验对象数量、偏移、格式、尺寸、用途、行跨度和元数据。合法的错误回复仍是错误。

应用私有的 Unix 域通道沿用独立探针的 SCM_RIGHTS 传输。原版分配器的两个文件按像素、元数据顺序接收，前者按 16 KiB 对齐且最多 4 MiB，后者仅接受无自定义保留区的 11,372 字节。核对登记来源、匿名文件身份、所有者和尺寸封印。一次读写只允许一对，失败回滚。禁止向 Composer 或任意客户端传入其他文件。服务端回复、接收端实际取得两份文件、Mapper 导入、渲染和宿主可见画面分别验收。

图形启动检查最多保留 2,048 条或 188 KiB 筛选后的 ASCII 事件，另留 4 KiB 给进程摘要和截断标记。普通检查保持 512 条或 60 KiB。两者的原始错误尾部仍为 64 KiB。任一上限触发时，汇总拒绝以不完整事件证明服务注册。对系统分配服务只记录状态、缓冲规格及两个对象的布局，不记录描述符编号、像素或元数据内容。

#### V2417A 的显示事件接收器

`c3de7bb8` 的 24 份日志属于同一次启动。核对 4/44 包 XML 与实际挂载、140 项平台检查以及包含平台项的 246 项图形策略检查。检查环境为 V2417A、MT6989、API 36、4 KiB 页、SELinux Enforcing。调试缓存使用同一 GSI 的 `secilc` 编译的策略，保留 neverallow，应用冷缓存自动编译此组合的路径尚未单独验收。

1. 原版分配器 PID 15674、合成器 PID 15675 和 SurfaceFlinger PID 15676 均连接 Guest 的服务管理器 PID 14810。原版合成器处于无屏模式。SurfaceFlinger 取得合成客户端并收到热插拔回调，随后注册旧接口和 AIDL 接口。PID 15676 请求启动 `bootanim`，Guest init 没有相应的服务定义，未显示开机动画。
2. 前三次请求为两张 1024×768 和一张 384×384 的单层位图。按本轮角色和先后顺序核对，五次均有像素、元数据提取，接收端安装两份文件，客户端方法 2 返回 0。另外一次方法 2 返回失败事务，未取得失败请求的参数。运行约 9 秒和 50 秒两次抽查均有四份独立像素文件和四份对应大小的元数据，按设备号和 inode 去重。瞬时持有数量与累计交付次数分开统计。应用的分配服务摘要仍只核对服务查询，尚未展示成功交付次数。
3. Zygote PID 15673 派生 PID 16348 并切换到 `system_server` 域。已核对 `power` 注册、三次唤醒锁句柄、`SurfaceFlingerAIDL` 句柄、`getCompositionPreference` 方法 34 的成功回执及 `display` 注册。此前 `suspend_control` 的方法 1 失败。方法 78、19 和 2 的失败日志缺少已确认的远端接口，不能只凭编号断言目标。
4. `java_runtime` 的 `19a18084:145` 对应本机同版 framework.jar 中的 `android.view.DisplayEventReceiver.initNativeReceiver` 调用 `nativeInit`。后续 `java_null` 的 `cfa8c3a4:166` 对应 `RuntimeInit$KillApplicationHandler` 报告崩溃。类名摘要只供查找候选位置。优先核对 `createDisplayEventConnection`、返回 Binder 对象及 BitTube 通道。文件描述符授权必须与像素缓冲路径分离，不得放开任意套接字。
5. init 收到 Zygote 的 SIGKILL 退出，单次启动预算拒绝重新派生。最后回读 `init.svc.surfaceflinger=running`、`init.svc.zygote=restarting`、`odsign.verification.success=0`，`sys.boot_completed` 为空。240.124 秒后按时限结束，退出码 143。单独运行的 servicemanager 仍无法写入就绪属性并超时。宿主检查后没有本轮临时根目录或残留运行器。

#### 显示事件与屏幕枚举验证

继续使用同一份 Android 17 GSI 的 `libgui`、`libbinder`、原版 SurfaceFlinger 和 Cuttlefish Composer，不向宿主显示服务发起这些请求。使用同一 AppOS 驱动，按成功注册的 AIDL 节点、发送者、同步请求、接口和整个参数布局限制授权。以下记录不能用于判定桌面或图像已显示。

| V2417A 运行前缀 | 实测 |
| --- | --- |
| `e7bf565c` | 先前未标明远端的 78、19、2 已核实为合成器的叠加支持、开机显示模式和事件连接。三项调用成功，取得真实连接对象。后续 `stealReceiveChannel` 方法 1 失败，仍出现 `19a18084:145`。240.122 秒超时。该调试版重复检查了一条 fd 使用权限，去重后为 246 项。 |
| `8572fc96` | 由 PID 22918 创建 BitTube，服务管理器 PID 22710 提取和安装两个描述符，`system_server` PID 23221 收到方法 1 成功回包和两个对象，方法 6 枚举返回成功。随后方法 7 失败，`system_server` 退出码 1。Zygote 被回收且重启遭拒后于 161.216 秒结束。 |
| `15800ce4` | 试验关闭 Guest 着色器预热。临时 RC 与运行器固定声明不一致，身份校验拒绝启动，退出码 126。修复后仍执行精确字节比对，新增跨 Kotlin 和原生运行器的回归测试。 |
| `79f1af90` | 251 项不同的 Guest 策略决策匹配。PID 27883 收到两个描述符，方法 6 回报 1 个 Guest 显示器，7 返回非空令牌，12、13 静态与动态信息查询成功。方法 50 显示模式查询失败，`system_server` 退出码 1。155.119 秒后仅因 Zygote 重启被拒而停止。 |
| `253702d1` | 第二次在关闭预热后取得同一条显示查询链。方法 50 的驱动记录依次为签发令牌、发送成功、拒绝回复。LocalDisplayAdapter 报告缺少模式配置，Zygote 重启遭拒。149.305 秒结束。 |
| `44925ca6` | 更新显示模式回包检查后首次试跑。电源服务注册后、显示查询前出现 SIGABRT，147.272 秒停止。 |
| `76288daf` | 同一 APK 复测。合成器返回 136 字节，偏移 12 处为原显示令牌。客户端收到方法 50 成功回执与相同句柄，随后方法 54 失败。仍有 SIGABRT，151.299 秒停止。 |
| `e9aacee8` | 258 项不同策略决策符合预期。PID 6069 成功打开并映射独立的 Guest 硬件 Binder，再次读到显示模式。本轮未见 SIGABRT。方法 54 仍失败，但已进入包管理器初始化。159.371 秒后诊断停止，未完成开机。 |

数次 SIGABRT 的共同返回点为 `libandroid_runtime.so+0x186b58`，位于 HIDL 接口描述查询。给完成身份切换的指定子进程复用独立的 AppOS 设备，并按真实策略检查六项访问权限。该设备没有硬件服务管理器，不连接宿主 HAL。最后一轮的 `SystemServer.java:1401` 调用 `PackageManagerService.main`，异常内层框架标识 `7c7c5379:2473` 对应 `PackageManagerService`。这只证明进入该路径。还未确认异常的具体条件、包扫描结果或服务注册。方法 54 的亮度能力查询适配随后通过本机测试，未在该轮部署。

Guest 的 `LocalDisplayAdapter` 请求事件掩码 7、空图层，获得带稳定性字的独立强 Binder。仅该连接允许一次取通道。原版 BitTube 使用匿名 UNIX `SOCK_SEQPACKET` 套接字对。执行器跟踪创建和复制链，用套接字 cookie、端点顺序、创建进程和凭据核对来源。两个描述符复用 GuestFile 的事务交付和失败回滚。与像素文件分开验证，不允许通过同一路径传递其他套接字。调试策略新增五项套接字判定，另保留 fd 使用和 Binder 判定。主线程发布 `display` 和显示线程创建连接的先后可以交换，不能把注册时间当作事件交付的证明。

枚举仅在原版 SurfaceFlinger 返回单一物理 ID 后，允许用同一 ID 请求令牌及静态、动态信息。令牌只能回传给签发节点查询显示模式，重新枚举后旧授权失效。无屏合成器提供的逻辑输出不等于手机屏幕。仍需验证 VSync、实际帧交付以及触控。

对于这版 GSI，方法 50 的成功回包在偏移 12 处包含原显示令牌。[AppOS 事务限制](../../scripts/userspace/binder/transaction-policy.patch)核对当前枚举、请求、所有者、节点、强引用及对象标识，[回包检查](../../scripts/userspace/binder/display.rs)核对两组刷新率范围和可选字段的边界。只允许客户端已有的强句柄，不能增加第二个对象或换发新权限。客户端还须收到成功状态并确认同一非空句柄。驱动允许交付异常和空结果，单独的 `mode_policy result=11` 不能判定查询成功。首次授权用完后，重复枚举中复用已有节点的兼容性仍待验证。

仅限图形诊断，当对应 PID 的 SurfaceFlinger 请求开机动画后，若同一轮唯一的 Zygote 已被 init 回收并且重启明确遭拒，可提前停止。独立记录 `graphicsStopped=zygote_restart_refused`，保留原来两个服务均已退出的分支，普通启动诊断的时限和行为不变。

#### 可复用的图形组件

- 用 `bash scripts/check-appos-gsi.sh --test-compose` 校验已缓存的上游包，在本机直接编译运行其图形合成数据测试。Windows 使用 VS x64 开发环境，其他平台调用上游 `gfx/tests/run.sh`。17 项覆盖包拆分、异步合成、多显示和异常长度。该步骤没有编译 gfxstream 渲染器，不涉及手机上的缓冲分配或显示。
- [AppOS 图形入口](https://github.com/jacksonlin-labs/AppOS/blob/534fd482ab53791365a2f51b476595e8cfcac381/gfx/entry/appos_gfx.cpp)在这个版本中只启用 GLES，关闭 Vulkan 和 udmabuf。[gfxstream](https://android.googlesource.com/platform/hardware/google/gfxstream/+/refs/heads/main/README.md) 支持其他传输与 Vulkan，但此配置不能直接为 GSI 的 ANGLE 提供 Vulkan 设备。优先评估匹配版本的 Goldfish GLES 编码库、私有图形通道、图形缓冲分配和合成 HAL。先验证缓冲所有者、同步和释放，再验证 `Surface` 输出和触控。完整后端尚未构建或打包，详见[第三方清单](../../THIRD_PARTY.md)。
- [SwiftShader](https://github.com/google/swiftshader) 的独立 NDK 构建已在 ARM64 目标链接成功，只保留可验证的接口。缺少 Android 原生缓冲和同步扩展，未打包到手机。实机使用上面的官方版本，仍需验证 ANGLE 选择配置、缓冲交换和合成服务。软件渲染不能作为硬件加速或性能目标的证据。

### V2417A 预加载和派生前检查（2026-12-27）

- 复查 `5ce5dedb` 和 `89225146` 的 stderr，均有原版 [EGL Loader](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/opengl/libs/EGL/Loader.cpp#347) 找不到 GLES 实现的错误。旧日志只保存第一次信号，缺少信号返回记录，无法从这个 SIGSEGV 推断退出原因。对固定解释器按 NDK ARM64 布局检查信号帧，在同一线程、同一帧记录信号投递与恢复，独立保留 SIGABRT 和退出线程。日志仅列固定模块及偏移，不保存寄存器、栈内存或宿主地址。
- `6be001e9`、`ca422b85` 使用 273 个启动依赖，保留原版 EGL 预加载。仅在私有 Guest 中设置 `ro.hardware.egl=angle`，复用同一 GSI 的三项库。[AOSP 选择路径](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/opengl/libs/EGL/Loader.cpp#509)。两个 Zygote 均实际打开三库，早期 SIGSEGV 后均记录到重定向恢复执行。尚未验证 Vulkan 设备、渲染或帧显示。
- 第一轮在 [ART 单线程等待](https://android.googlesource.com/platform/art/+/refs/heads/main/runtime/runtime.cc#771)读取主线程状态时遇到缺失路径。为 Zygote 的精确 `/proc/<pid>/task/<pid>/stat` 复用执行器已有的 Guest 状态生成器。第二轮 PID 2645 读取成功，随后打开 `/proc/self/fd` 失败并收到 SIGABRT。同一版 `libandroid_runtime.so` 返回点对应 [FileDescriptorTable::Create](https://android.googlesource.com/platform/frameworks/base/+/master/core/jni/fd_utils.cpp#502)。这两轮未提供完整预加载清单，无法据此宣称完整预加载已经通过。
- 完整启动诊断延长至 150 秒，沿用宿主温控取消与退出清理。`1d098a4b` 核对 274 个启动依赖、81 个 JAR 和 221 个资源文件，首次带上原版 [ZygoteInit](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/com/android/internal/os/ZygoteInit.java#133) 所用的预加载清单和字体配置。PID 4623 已打开两者，随后主线程退出码为 0，init 记录服务重启。原版 [AndroidRuntime](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/AndroidRuntime.cpp#1325) 调用 Java main 后的退出码不能证明初始化成功。早期进程派生拒绝发生在读取 framework.jar 之前，也不能证明已派生 system_server。
- 新版将 Java 错误归类为固定事件。仅用类名的 32 位摘要在本地预加载清单中查找候选项，不作身份或授权依据。Zygote 的描述符表按 Guest 系统调用和已绑定套接字身份生成，枚举使用私有的已解除链接空目录作为句柄。单线程、只读，拒绝复制目录、超出固定表容量或访问未登记的宿主路径。真实套接字按 inode 还原两项 Guest 路径，普通文件另需私有根内的路径和 inode 一致。未透传宿主 procfs。
- 复测 `e0f3c731` 的 Zygote PID 6624 记录到 `preload_begin`、`preload_classes`、`preload_error_link class_id=7df78cb1` 和 `zygote_fatal_link`，随后主线程以 0 退出。摘要在固定清单中唯一匹配第 6062 行的 `android.net.rtp.RtpStream`。直接读取原版 `voip-common.jar` 的 DEX，确认该类的静态初始化会加载 `rtp_jni`。当时暂存目录缺失 `librtp_jni.so` 和 `libstagefright_amrnb_common.so`。
- 使用已有 SDK 中的 smali-dexlib2 3.0.9 检查引导类路径上 53 个 JAR、58 段 DEX。18,735 条预载项包含 774 个数组，匹配 17,828 个类定义，另 133 条未在这些 JAR 中找到。40 个类的静态初始化直接使用 8 种库，其中网络库由 tethering APEX 提供。再计入 WebView 的地址预留方法，补充 8 个系统库入口和 9 个传递依赖。命令 `node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF` 从固定清单重查类名、索引、摘要和 ELF 依赖。这里只验证静态依赖，不能证明运行时所有 JNI 注册、动态拼接的库名及 APEX 命名空间均正确。
- `cef285e8` 核验了 291 个文件。Zygote PID 8500 的致命链接异常已移动到第 11569 行的 `com.android.internal.dev.perfetto.sdk.PerfettoTrack`。从同一份 `framework.jar` 的 DEX 041 容器还原调用关系，该类通过 `PerfettoNativeMemoryCleaner` 触发 `PerfettoNativeLibrary.load()`，在此包名下选用 `libperfetto_framework_jni.so`。复用这份 70,320 字节的 GSI 原库，现有 6 项直接依赖已齐全。用 `node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT --class-id 07726f5a` 复查类名和原始行号，使用 `node --test scripts/userspace/zygotedeps.test.mjs` 检查跨语言一致性和歧义拒绝。
- `b6970ad3` 逐一核验 292 个 ELF（1 个入口、279 个系统库、12 个 APEX 库）、81 个 JAR、221 个资源文件、58 项策略判定及引导和默认清单。PID 10238 首次记录到 `opened=framework-res.apk`，130 秒时采到 6 个线程。两项致命链接错误未重现，150 秒诊断上限时 `init.svc.zygote=running`。没有证明 Java 预加载结束，也没有启动 system_server。
- `cef285e8` 核验了 291 个文件。Zygote PID 8500 的致命链接异常已移动到第 11569 行的 `com.android.internal.dev.perfetto.sdk.PerfettoTrack`。从同一份 `framework.jar` 的 DEX 041 容器还原调用关系，该类通过 `PerfettoNativeMemoryCleaner` 触发 `PerfettoNativeLibrary.load()`，在此包名下选用 `libperfetto_framework_jni.so`。复用这份 70,320 字节的 GSI 原库，现有 6 项直接依赖已齐全。用 `node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT --class-id 07726f5a` 复查类名和原始行号，使用 `node --test scripts/userspace/zygotedeps.test.mjs` 检查跨语言一致性和歧义拒绝。
- `b6970ad3` 逐一核验 292 个 ELF（1 个入口、279 个系统库、12 个 APEX 库）、81 个 JAR、221 个资源文件、58 项策略判定及引导和默认清单。PID 10238 首次记录到 `opened=framework-res.apk`，130 秒时采到 6 个线程。两项致命链接错误未重现，150 秒诊断上限时 `init.svc.zygote=running`。没有证明 Java 预加载结束，也没有启动 system_server。
- 对受限 Zygote 的普通跟踪仅省略成功的 `mprotect`、`clock_gettime` 和 `madvise`，保留其失败记录。宿主另保存 Keystore 和 Zygote 各至多 24 项调用名和错误码。固定事件最多 448 条或 60 KiB，超过任何一项都标记截断，不作为完整服务证据。
- 受温控的全量 init 检查现允许 240 秒，其余任务的限制不变。只针对打开原版 `/system/etc/preloaded-classes` 的 Zygote 主线程，在成功 `read` 后复核文件身份并按 1/16 的位置区间记录进度。`eof=1` 还需要非空请求返回零且当前位置等于文件长度。BufferedReader 会预读，清单 EOF、Java 类预加载结束、资源预加载以及 Zygote 等待连接要分别核实。原版 Android 17 的 `preloadClasses` 记录结束日志后还要关闭流、恢复身份，后续才是缓存类加载器、显式预加载资源、HAL、图形、WebView 等步骤。
- `b9f2a148` 首次把同一依赖集的诊断延至 240 秒。PID 12136 在预加载清单偏移 540672 和 598016 之间打开框架资源，文件长度 859812 字节。这与清单第 12313 行 `GsmAlphabet` 的静态初始化可能触发 `Resources.getSystem()` 相符，不能只凭文件打开确定调用方。最后观测到读取偏移 811008，未观测到 EOF。预加载报错 `preload_error_oom class_id=ed1a9021` 及 `zygote_fatal_oom`，清单上唯一匹配第 17859 行 `sun.security.util.ManifestEntryVerifier$SunProviderHolder`。这里是发生内存不足时正在初始化的类，不能据此判断该类存在缺陷。进程约 145 秒后以 0 退出，属性变成 restarting。
- 该镜像的 system、product 和 system_ext 属性中未见应用堆配置。核对原版 `libandroid_runtime.so` 的 `AndroidRuntime::startVm`，文件偏移 0x1b53c8–0x1b53e8 传入 `dalvik.vm.heapsize`、`-Xmx` 及缺省值 `16m`，同 [AOSP 启动参数](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/jni/AndroidRuntime.cpp#843) 一致。这是缺省值，前一轮没有直接测量运行时实际最大堆。对照版只在调试 Guest 的 Vendor 属性中采用 [AOSP 2 GiB 手机堆配置](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/build/phone-xhdpi-2048-dalvik-heap.mk#23)，通过 Guest getprop 分别回读全部 6 项。配置不会预分配 512 MiB 或修改宿主属性。
- `c4ec3492` 使用相同 GSI 和同一 240 秒上限，Guest getprop 逐项回读 8m、192m、512m、0.75、512k、8m。原版 init PID 13717 启动 Zygote PID 14080。预加载清单读到 859812/859812 且出现 EOF，按顺序记录 `preload_classes_done`、三项 ANGLE 打开、`preload_compat`、`preload_hooks_done` 和 `preload_end`，未再记录上述 OOM。仍有预载类缺失警告，不代表所有类都加载成功。重复的 logdw 写入不作为多次成功。日志的普通阶段记录存在限额，缺少等待连接事件不足以证明或排除 Zygote 已接受请求。
- 同一 PID 成功读取主线程 stat、打开私有 `/proc/self/fd`、枚举 62 项（包含标准流和目录本身），并通过 `getsockname` 返回两个正确的 Guest 套接字名。随后第二次 `fork=blocked thread=main` 紧邻 `clone(0x1200011, …) = -1 EAGAIN`。运行器 [avm_take_fork](../../scripts/userspace/guest-exec.c) 仍禁止 Zygote 创建子进程。后续带线程标志的 clone 不能证明 system_server 已派生。240 秒后诊断按上限退出，未设置 `sys.boot_completed`。没有交互桌面或应用运行证据。
- 使用与手机 SHA-256 一致的 Guest 平台策略离线核查 13 项访问决策。允许 zygote 自身 fork，拒绝直接向 system_server 动态切换，允许 `zygote → system_server_startup → system_server` 两段 dyntransition。启动域对 servicemanager 的 binder call 被拒，最终域允许。不得直接取消现有派生限制，应把子进程预算、身份、文件描述符清理和 Binder 接入绑定到实际的转换阶段。本组仅做了离线判定。后续实测见[派生检查](#v2417a-的-system_server-派生检查2026-12-27)。
- 本批 8 个不同版本的诊断均有 4/44 包 XML、58 项策略判定、81 个类路径 JAR 和相应 ELF 的核对记录。全部达到诊断上限，不能算作成功开机或长稳验收。两轮 240 秒检查中，执行器 RSS 采样最高值从约 324 MiB 增至 1382 MiB，包含解释器、映射和 Guest 内存。需继续验证更低堆上限和按需分配。最后一轮清理后无启动根或执行器残留。

### Keystore 启动阶段密钥
- 本轮精确匹配到 Keystore 的启动阶段密钥缺失错误。GSI 自带的 `vdc` 和 `vold` 分别有 10 和 29 个直接依赖，原版 vold 服务定义含启动失败重启和关键关机处理。集成时须将所有块设备、挂载、密钥和电源操作限定在 Guest。离线查询同一平台策略确认 vold 获准 `keystore2 early_boot_ended`，init、vdc、odsign 和 keystore 自身均被拒绝，不能跳过 vold 直接调用。
- 同一会话中原版 odsign 第一次查询缺失的密钥，Keystore 返回 [KEY_NOT_FOUND（7）](https://android.googlesource.com/platform/prebuilts/fullsdk/sources/+/refs/heads/androidx-xr-scenecore-release/android-35/android/system/keystore2/ResponseCode.java#17)。软件 KeyMint 生成接口回执无异常，Keystore 随后报告启动阶段密钥事件，调用方收到 LOCKED（2）。[启动阶段密钥处理](https://android.googlesource.com/platform/system/security/+/refs/heads/main/keystore2/src/super_key.rs#716)和[模块摘要上报独立化改动](https://android.googlesource.com/platform/system/security/+/fd5e51a23e452f7f1be2df338ba4837d6762fc42%5E1..fd5e51a23e452f7f1be2df338ba4837d6762fc42/)说明为什么模块摘要已提交仍可能缺少启动密钥。未手工设置任何成功属性。

### PPG_AN00 历史记录

2026-12-26，PPG_AN00，宿主 Android 17、ARM64、4 KiB 页。镜像 Android 17 API 37、`DP11.261030.003`，共 2,133,286,912 字节。init 直接依赖 19 个库。下面记录调试版一次完整诊断 `6992c688-c1ef-4d68-b61d-3718971bb449`，其中的服务 PID 和耗时仅对应这一轮。

[离线枚举](../../crates/openavm-userspace/examples/apex_inventory/README.md)发现 `/system/apex` 38 个、`/system_ext/apex` 6 个，共 44 个不同包，含 16 个直接 APEX 和 28 个 CAPEX。43 个载荷为 ext4，`com.android.virt` 为 EROFS。真机默认命名空间只测试了 6 个包，引导阶段的 3 个已计入这 6 个。其余 38 个未暂存，也未验证激活。

| 观察点 | 真机结果 |
| --- | --- |
| Toybox、链接器和属性 | build.prop 摘要一致。bootstrap 链接器列出 init 依赖。init 退出后独立 getprop 读回的系统指纹仍与 GSI 一致。未验证长期属性服务 |
| 挂载 | 验证 tmpfs 变更通知、回卷、普通描述符共存、失败不通知、关闭重开。复制后两个表的挂载互不影响，能切回和重进，错误类型、外部和已关闭句柄均被拒绝 |
| 独立 Binder 探针 | 两个解释器、16 KiB 只读接收区、一次管理器注册、8 次 BINDER_WRITE_READ。核对请求应答、句柄 1、缓冲区释放、管理器退出通知和失效句柄的 DEAD_REPLY |
| 策略 | 编译轮次 `63b24ff6-8ca6-4fc1-b6e6-927e1f3af0fb` 用时 539858 ms，得到 v33 平台策略。后续运行校验缓存、15 个平台决策和 3 个精简样例决策。精简策略 1571 字节，违反 neverallow 的反例以 255 退出 |
| 第二阶段 init | 跳过内核和第一阶段。观察到 vendor_init 和 ueventd 的执行回执，ueventd 实收 120 字节 Binder 事件，init 等到 `ro.cold_boot_done=true`，随后进入 init、late-init 和 post-fs-data。此属性仅表明设备冷启动完成 |
| init 启动服务 | PID 26887 通过 service_manager 的 add 权限查询，随后句柄 1 完成 manager_ext、looper、poll_add。init 识别其对端身份。诊断结束、独立服务测试之前读回 `init.svc.servicemanager=running`、`servicemanager.ready=true`。只代表诊断时的 Guest 属性，尚未验证独立客户端查询 |
| casefolding_remover | 由 init 启动，在虚拟 media_rw 身份下运行，init 通过 `ro.casefolding.adjusted=1` 等待点，进程正常退出。没有验证真实文件系统的大小写迁移 |
| init 启动 `apexd-bootstrap` | PID 26873 在引导命名空间挂载并激活 Runtime、i18n、tzdata 共 3 个包，正常退出，状态码 0 |
| init 启动 `apexd` | PID 26889 使用不同的挂载命名空间，激活上述 3 个及 `com.android.art`、`com.android.sdkext`、`com.android.os.statsd`。日志显示 `Activated 6 packages`，`init` 等待 `apexd.status=activated` 用时 5036 ms。随后读回 `init.svc.apexd-bootstrap=stopped`、`init.svc.apexd=running` 和 `apexd.status=activated`。未证明所有模块完成配置 |
| 原版服务间 Binder | PID 26887 接受 PID 26889 的连接。`apexservice` 注册时观察到 `allow_apex_add result=0`，包含服务名的两个事务回复首个状态字为 0（`method=5`、`method=14`）。未核实这两个编号各自对应的方法，也未从第三个进程查询或调用该服务 |
| 链接配置 | [init](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/builtins.cpp#1186) 子进程在 bootstrap 挂载中生成 86480 字节的 `ld.config.txt` 与 14329 字节的 `com.android.runtime/ld.config.txt`。均通过配置内容检查。独立检查缺少激活清单，仅生成 67213 字节的基础配置。运行完整模块配置后的命名空间尚未验证 |
| 当前启动等待点 | `init.rc` 第 998 行的激活等待已通过。下一项是第 1001 行等待 `keystore.module_hash.sent=true`。读回该属性为空或未设置，未见 `perform_apex_config` 之后的启动证据。20 秒后诊断终止，`init` 退出码 143，最后的动作仍为 `post-fs-data`。清理后未发现残留解释器或暂存目录，宿主 SELinux 保持 Enforcing |
| 其他错误 | 未找到 `vold` 服务和默认 fstab。`DM_DEV_CREATE`、loop 队列配置和部分 `restorecon` 操作报错。独立 getprop 提示找不到临时的 `/linkerconfig/ld.config.txt`。这些错误需分别处理，尚无证据表明其中某个是唯一阻塞 |
| 独立 servicemanager | 读取 [SELinux 状态页](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/cmds/servicemanager/Access.cpp#106)，注册上下文管理器并加入轮询。此时 init 已终止，写入 ready 属性失败，5 秒后超时终止 |
| 整机 | `init.svc.zygote` 和 `sys.boot_completed` 为空或未设置。尚无 Zygote、system_server、SurfaceFlinger、Launcher 或 `sys.boot_completed=1` 证据。图形、输入、网络、音频、应用安装运行和重启保留未验证 |

### 性能与稳定性

同机执行字节相同的 ARM64 程序，512 × 384 单通道整数滤波，每次 12 遍，关闭自动向量化。预热一次，测量 5 次取中位数，要求每次校验和均为 `2446537997223` 且 Guest 报告 JIT 已启用。原生耗时除以 Guest 耗时为相对吞吐量。目标至少 70%。两版各 3 轮，未锁频，未控制温度。

| 版本 | 每轮相对吞吐 | 三轮中位数 | Guest 耗时中位数 |
| --- | --- | ---: | ---: |
| 优化前 | 23.00%、22.82%、22.93% | 22.93% | 14.41 ms |
| 优化后 | 23.64%、22.80%、23.46% | 23.46% | 14.07 ms |

优化版此项吞吐损失约 76.54%，差值小且区间重叠，不能据此认定有稳定增益。此前六次检查均到达 post-fs-data，结束后未发现残余解释器和暂存目录，宿主保持 Enforcing。六次 init 均超时。未测长时间运行、整机卡顿、GPU 或 ART 吞吐，没有同机同负载的整机性能数据。

上表之外，本文记录的 `6992c688` 诊断中同一探针吞吐为 22.97%，损失 77.03%。该次结果只反映 CPU 整数滤波，未达到 70% 的目标。[原生 ARM64 加载器评估](native-arm64.md)现已在 V2417A 实测桌面与应用。缺少可代表整机性能的同负载对照。

## 交付顺序

1. 按原版 init.rc 第 681 行接入隔离的 `vdc → vold → KeystoreMaintenance.earlyBootEnded`。固定平台策略中只有所测调用方中的 vold 获准该操作。验证启动密钥缓存、odsign 与 odrefresh，分别核对 `odsign.key.done`、`odsign.verification.done` 与 `odsign.verification.success`。保持设备节点隔离和原始签名检查，补齐 `mainline_aconfigd_init`、默认 fstab 与 Vendor 策略。
2. 继续核实 `apexd.status=ready` 和运行中各服务实际使用的链接配置。复用 AppOS 索引减少重复暂存。验证原始 CAPEX 的更新路径、共享挂载、device-mapper 和 dm-verity。扩展 Guest Binder，独立查询 `apexservice`，验证多客户端、并发唤醒、退出通知和文件描述符传递。
3. 受限解释器只作为对照，保留单个 `system_server` 子进程的限制。优先复用 [AppOS 原生运行环境](native-arm64.md#appos-运行环境构建)，让同一镜像真正完成包扫描和应用进程派生，验证宿主可见的桌面首帧、触控、应用安装运行、关机重启与数据保留。
4. 按[功能清单](feature-map.md)逐项验收。在相同硬件和负载下测量冷启动、帧时间、后台恢复、内存、发热和稳定性，补充 16 KiB 真机。单独评估[原生 ARM64 执行方案](native-arm64.md)的许可证、普通应用权限和隔离条件。
