# 卡刷包分区准备

在「系统」页的「卡刷包检查」中点「选择」，通过系统文件选择器打开本机的 A/B OTA ZIP 或 payload.bin。默认只读取清单。需要核对签名时，先打开「完整校验」再选包。检查会读取整个 payload，若 ZIP 自带 OTA 证书，还会单独读取整包校验签名。可随时取消。

- **想检查另一个包**　已有提取结果时，含 AppOS 的 Debug 构建会提供「临时检查分区」。完成、失败或取消后释放临时分区，保留原有镜像和应用数据。原始文件不变。
- **想保留分区**　全量候选可以提取至空闲的对应槽位。已适配的 CP2A 六分区样本有独立槽位，可与现有提取结果共存。展开卡片可检查文件或移除分区。

## 数据和信任边界

- 通过 [SAF](../../host-app/app/src/main/java/org/openavm/storage/RomPackage.kt) 取得只读文档描述符，不申请持久授权。提取时重新打开同一 URI，复核头和清单的 SHA-256、属性及机型标识。检查过全文时再比对先前计算的 payload 摘要。
- [提取器](../../host-app/app/src/main/java/org/openavm/storage/OtaWriter.kt) 按数据偏移依次读取，保留每个操作的原始目标块顺序。跳过的分区数据仍计入 payload 校验。不使用 ZIP 内的路径写盘。仅提取存在且有内容的 system、system_ext、product、vendor、odm、mi_ext。不会提取 boot、刷写固件、挂载宿主分区或执行包内脚本。
- 接受 REPLACE、REPLACE_XZ、REPLACE_BZ 和 ZERO。按目标块限制解压输出，最多允许最后一块有零填充。XZ 主解码器限制 80 MiB。每个目标分区都必须提供 SHA-256。提取和临时检查总会核对整个 payload，操作哈希和 FILE_HASH 在声明时核对，ZIP 另查 payload 的 CRC。
- 手动完整校验复用 [Android RecoverySystem.verifyPackage](https://developer.android.com/reference/android/os/RecoverySystem#verifyPackage(java.io.File,%20android.os.RecoverySystem.ProgressListener,%20java.io.File))。在同一 SAF 描述符上，用 ZIP 中的 `META-INF/com/android/otacert` 生成单证书临时列表，校验结束或取消后释放。签名匹配时，详情显示包内证书的 SHA-256 供独立核对。无证书或原始 payload 保持未验签。此检查无法认证厂商身份，不更改设备信任、启动条件或系统分区。提取时重新校验 payload，不沿用验签结果授予执行权限。
- 只支持根目录未再次压缩的 payload.bin。文件上限 128 GiB，清单上限 16 MiB，目标分区合计最多 32 GiB。永久提取要求另留 1 GiB。拒绝需旧镜像的增量包、目标块重叠、缺失或越界，以及需额外生成校验树或纠错数据的分区。
- 部分更新不能保存或启动。仅对明确标记为部分更新、minor 为 7–9、无源分区或快照合并依赖、所选分区可独立完整重建的包开放临时检查。要求包含 system，逐项验证目标摘要和块覆盖。旧版本依赖、清除数据、降级或回滚标记会阻止临时检查。详见 [AOSP 清单定义](https://android.googlesource.com/platform/system/update_engine/+/refs/heads/main/update_metadata.proto) 和[本地判定](../../host-app/app/src/main/java/org/openavm/storage/OtaManifest.kt)。
- [存储](../../host-app/app/src/main/java/org/openavm/storage/PreparedRom.kt) 使用应用私有的 `no_backup/ota-images` 和 `no_backup/ota-framework`。每个槽位各保留一组结果。锁定后写入 `partial`，永久提取通过全部校验后，才在同一文件系统内原子改名为 `ready`。取消或失败时清理临时文件，进程异常退出后在下次读取时回收。通过「移除分区」二次确认释放，核对本次生成的标识，保留原始卡刷包、GSI 和 Guest 数据。
- 重启时检查目录、普通文件、分区长度和回执以恢复清单。额外文件、符号链接或缺失的分区均会阻止使用。回执只用于识别候选，不能替代启动前的完整校验。

### 导入前兼容性检查

分区文件检查回执升级为 `OPENAVM_PARTITIONS_V3`，在原有字段后追加 `abi`、`build`、`dups`、`art`。`abi` 取自 `/system/build.prop` 的 `ro.product.cpu.abi`，缺失或格式无效时回退 `ro.product.cpu.abilist` 首项，仍不可用则记 `na`；`build` 是系统构建号。宿主同时接受 V2 回执，旧回执的 ABI、构建号和重复计数保持未知，不能当作零或已确认。当前只把 `arm64-v8a` 视为可启动 ABI；已适配配置还要求 API 37 与对应构建号。ABI 只是属性提示，不替代逐 ELF 检查或运行时验证。

`dups` 统计重复 APEX 模块名多出的容器数，`art` 统计 ART 容器数，`overlaps` 仍是多个 APEX 声明同一原生库名的数量。`scan_extra` 与 `extract_selected` 会同时看到非 `/system/apex` 的容器，因此先按容器文件路径对两边去重，再按模块名和 ART 路径统计。CP2A 原始分区含两套 ART；去重后的检查模式预期为 `art=2` 与 `overlaps=7`，需用本机 CP2A 样本实测确认。只有固定六分区配置会在生成索引前排除 system_ext 的旧兼容包，因此这两项在该配置下不是错误。其他镜像出现重复 ART/APEX 时会在检查结果中明确列出，不会自动选择某个模块；ART 或库提供者清单未知时报告未知，不按零处理。缺分区、增量包、部分更新、无 system 数据、超出提取上限和空间不足分别给出原因；增量包仍需旧版分区，部分更新只按既有条件开放临时检查。

包内摘要、签名一致性和厂商身份分开记录：`payloadSha256`/`METADATA_HASH` 是包内摘要；`hasEmbeddedCertificate` 与 `signatureChecked` 区分“无证书”“有证书但未验签”“与包内证书一致”；厂商身份始终不认证。`verifyPackage` 只核对 ZIP 与包内证书的一致性，不改变设备信任、不授予安装权限，也不替代启动前校验。

重试同一份已校验卡刷包时，只有在分区行摘要一致，并且本次提供已声明或已计算的 payload 摘要且与已发布槽位匹配时，才复用该槽位，不重新解包、不覆盖；两者都未知或任何一项不一致的包在写入前拒绝。中断或取消仍只清理本次 `partial`，保留原 `ready`；两个槽位和 GSI 互不覆盖。只有选中的实例槽位会采用对应的固定配置。

检查结果只代表导入前准备。新 ROM 要在指定设备上取得原桌面、真实系统效果、应用安装运行和重启保留数据的证据后，才能列为可用；没有实体镜像或设备时只报告上述准备结果。合成夹具与离线检查不能代替这些证据。

### CP2A 存储复用

再次启动时，[校验程序](../../scripts/appos/openavm_gsi.rs)在同一把 AppOS 安装锁下检查两组独立输入。主线程校验六个原分区，一个 Rust 作用域线程校验已展开的元数据和全部 9,833 个内容文件。两组完整性检查均通过后才允许使用存储。只有一个可用处理器或无法创建线程时沿用串行检查。首次提取和 DP11 保持原路径。

V2417A 同一实例连续三次运行 `openavm-gsi`，每次均返回 `created=0`、`apex=39`。串行实耗 35.36、35.84、34.30 秒，并行实耗 17.67、17.33、16.82 秒。中位数缩短 51.0%。先测串行再测并行，未清理系统页缓存。该对照只覆盖启动前的存储校验。

## 解码与进度

沿用 XZ for Java 的单流校验和字典缓存。至少两个可用处理器、虚拟机堆剩余预算至少 128 MiB 时，可并行解码相邻的两个小型 REPLACE_XZ 操作。每个操作的压缩和输出长度均不超过 2 MiB。额外解码器的内存限制为 8 MiB，使用独立的输入、输出及复制缓冲区。字典超出额外解码器预算时，交回主解码器串行处理。其他错误仍使整个操作失败。只有主任务读取 SAF 和写入临时文件。

进度条按阶段更新。提取按需写入的目标块计数，跳过 ZERO 空洞。校验按实际字节计数，包含全部空洞。系统文件扫描没有预估百分比。

V2417A 上用 ART 在临时目录交替测试串行 A 和双路 B。取同一组 16 个 XZ 操作，每轮写出 32 MiB，顺序为 ABBAABBA，剔除首轮 A 和 B 后各取三次中位数。写入阶段耗时从 2,345 ms 降到 1,247 ms，连同校验从 2,376 ms 降到 1,277 ms。八轮输出摘要全部匹配。该测试只覆盖这组数据，未计入 SAF 选取、完整 ROM 扫描或 Guest 运行开销。

## 选择独立实例

提取完成或重新打开应用后，调用[已有的 Rust 镜像检查器](../../crates/openavm-storage/src/android_img.rs)，每个分区读取至多 128 KiB。显示分区名、格式、大小及 EROFS 块大小。未知格式和检查失败分别提示。仅凭 ext4 魔数或 EROFS 超级块不能判断系统可以启动。

启动需要含 AppOS 的 Debug 构建和匹配的镜像。展开卡刷包卡片，点「在首页使用」，选择「启动系统」或「安装应用」。安装弹窗会再次显示目标。首次建立系统副本需另留至少 5 GiB，CP2A 需另留 12 GiB。切换时恢复目标实例的[联网设置](native-arm64.md#受限联网)。普通启动与安装默认联网，中国大陆网络检测地址默认关闭。

| 选择 | 每次启动读取的镜像 | AppOS 系统副本、策略缓存和可写层 |
| --- | --- | --- |
| 原 GSI | `files/images/system-gsi.img` | `no_backup/appos-guest` |
| DP11 单分区 | `no_backup/ota-images/ready/system.img` | `no_backup/appos-ota` |
| CP2A 实验系统 | `no_backup/ota-framework/ready/` 下的六个镜像 | `no_backup/appos-framework` |

[原生入口](../../scripts/appos/openavm_gsi.rs)只接受上述固定组合。卡刷包需匹配本次提取标识及全部分区记录。每次启动都复核镜像和存储对象，核对索引及 APEX 清单。任一步失败即停止，不回退到另一份镜像。各实例共用宿主应用 UID 和前台预览通道，宿主串行运行，不能作为强隔离边界。移除分区只释放提取文件，保留独立实例和应用数据，可在存储统计中查看。

### 可选的厂商服务

CP2A 样本的原始 ODM 声明了 `IMTService/default`，设置向导依赖的设备状态组件会等待此服务。实验性虚拟 Vendor 只在六个分区和客户端 APK 均与已核验的输入相符、独立服务通过长度与摘要检查时发布对应 VINTF 声明和 init 服务。没有缓存时不声明该服务，向导仍可能卡住。缓存损坏时拒绝加载。DP11 不加载此服务。

在本机取[指定上游版本](../../THIRD_PARTY.md#可选的-guest-imtservice-兼容服务)的原始 `tools/mtdstub/mtdstub.c`，设置 `ANDROID_NDK_HOME`，运行 `bash scripts/appos/build-mtd-provider.sh /path/to/mtdstub.c /path/to/output`。输出目录须已存在且不含同名文件。仅在 Debug 应用的私有目录 `cache/openavm-mtd-4687ee7-16k/` 中放置生成的 `mtdstub`，不上传源文件或其他文件。

服务以 Guest 的 `nobody` 身份和独立 SELinux 域运行。CP2A 使用策略摘要区分缓存，旧策略留作回滚。验证时分开记录服务注册、向导完成、原版 HOME 进程和桌面操作。缺少物理 TEE，尚未验证账号、设备查找或激活功能。

### CP2A 的 ART 选择

仅为固定的 `CP2A.260605.016` 样本启用。六份 EROFS 镜像均须匹配[固定摘要](../../scripts/appos/openavm_source.rs)。运行时使用 system、system_ext、product 和 mi_ext，配合虚拟 Vendor。原 vendor 和 odm 保留供核验，不加载手机专用硬件驱动。

[分区适配器](../../scripts/appos/openavm_partitions.rs)在生成虚拟文件索引时核对两个 ART 容器的路径、来源和内容摘要。保留 system 的 Android 17 ART，在本次索引中排除 system_ext 的旧兼容包。原始分区和检查模式仍包含两份文件。主机离线展开得到 39 个 APEX，无同名候选。DP11 仍要求 44 个。展开成功只说明文件选择通过，启动还需验证策略、链接器、服务和桌面。

V2417A 真机通过 SAF 提取 12,857,094,144 字节，核验原 DP11 回执未变。首次建立副本耗时 76.1 秒，9,833 个内容对象和四份索引摘要与主机一致。镜像内的 secilc 用时 15.6 秒，输出与离线策略摘要一致。切换到下述 V5 入口后，原版 apexd 实际激活 39 个包，NetBpfLoad 返回成功。随后 netd 的套接字自检中止。这一阶段没有到达桌面。

### 软件 KeyMint

两套系统都要求 Binder 接口版本 5。CP2A 的软件实现依赖 `android.hardware.security.keymint-V5-ndk.so`，DP11 则依赖 V6。只带 DP11 入口时，CP2A 在 `vdc keymaster earlyBootEnded` 等待，链接器报告缺少 V6。

要构建 CP2A 调试引擎，先按 README 准备 DP11 入口，再对已核验的 CP2A 系统库目录运行 `bash scripts/build-keymint-probe.sh --framework "$CP2A_SYSTEM/lib64"`。脚本核对软件实现、V5 AIDL、libbinder_ndk 和 libc++ 的摘要，复用[同一服务入口](../../scripts/userspace/keymint-probe.cpp)生成另一份可执行文件。构建引擎时核对两个入口的摘要，启动时按实例目录和构建号选择。无 CP2A 入口时仍可使用 DP11。平台库始终来自运行中的镜像。

### 网络启动

CP2A 的 Tethering APEX 使用 128 字节的套接字存储，DP11 为 192 字节。用镜像内的 bpftool 检查 BTF，再由[已有适配器](../../scripts/appos/openavm_sockops.rs)核对程序摘要、映射类型、键值长度和重定位。复用 AppOS 的 Guest 映射以及 uBPF 解释器，执行镜像自己的权限表选择和套接字检查，不向宿主内核加载 BPF。

[离线用例](../../scripts/appos/ubpf-socket-test.c)支持传入 `--framework` 和已校验的 CP2A `netd@funcs.o`，覆盖新旧权限表、TCP 选项和创建者记录。两种 DP11 程序仍沿用原测试入口。V2417A 上 CP2A 的 `netd1shot` 自检以 0 退出，之后启动 SurfaceFlinger 及 Zygote。此结果尚未验证应用实际联网。

### 图形与系统服务

CP2A 显式指定媒体配置文件名。虚拟 Vendor 在该路径提供[原版 Goldfish 配置](../../scripts/appos/media_profiles_V1_0.xml)，供 Zygote 预加载。仅在 CP2A 的系统初始化阶段，使用 [Android 的投屏开关](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/display/DisplayManagerService.java)取消强制投屏，并[关闭着色器预热](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android17-release/services/surfaceflinger/SurfaceFlinger.cpp)，避免预热阶段创建不受支持的 YV12 纹理。运行时仍可使用 Vulkan。真实应用的 YV12 显示能力尚未验证。

CP2A 的音频服务在启动期间访问蓝牙适配器。缺少蓝牙功能声明时，系统服务曾因此反复退出。可选的 [Goldfish 测试缓存](../../scripts/appos/goldfish-radio-17096306.txt)提供同版蓝牙和 Wi-Fi 服务、依赖、VINTF、init 及功能声明。用本机已解包的 Vendor 生成缓存，按[桌面实验](appos-graphics.md#goldfish-桌面实验)的流程解入调试应用的私有缓存。

```shell
python3 scripts/appos/goldfish-stage.py "$VENDOR_ROOT" "$LLVM_READELF" --radios
```

仅 CP2A 加载该缓存。缺少缓存时不声明相应硬件，校验失败则终止本次挂载。网络依然走虚拟以太网，未桥接宿主无线设备。虚拟屏采用 SurfaceFlinger 的 `qemu.sf.lcd_density` 覆盖原系统的固定密度。软件渲染路径避免在 Zygote 里预加载图形连接。

V2417A 的 Vulkan 会话中已观察到两个 HAL 进程、`sys.boot_completed=1` 和系统设置向导。引导页触控、语言选择、息屏后唤醒并上滑恢复画面均已实测。约两分钟的采样中，system_server、SystemUI 和桌面进程出现后各自 PID 保持不变。会话在约 403 秒时手动停止。此时仍存在物理电话与 GNSS 服务报错。设置向导不算桌面验收，未据此判定应用安装、联网或蓝牙配对可用。

### 没有蜂窝调制解调器或厂商定位接口的实例

在 CP2A 上通过虚拟 Vendor 的 [组件配置](../../scripts/appos/openavm-components.xml)设置调制解调器、IMS 和专用 GNSS 组件的默认状态。使用 Android 17 [SystemConfig](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/SystemConfig.java) 和 [ScanPackageUtils](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/pm/ScanPackageUtils.java) 已有的 `component-override`。原分区、应用包和用户数据保留，平台定位提供程序不受该配置影响。DP11 不加载此文件。

V2417A 复测未再记录上述物理组件的启动异常。已使用宿主的文件选择器安装网络测试 APK，Guest 包管理器可查、摘要匹配，重启后仍在。设置向导查询设备状态时曾发生无响应，厂商温控程序也曾异常退出。包安装成功不能证明已进入桌面或能够访问网络。

## 检查系统文件

在含原生引擎的 Debug 包中，展开已保存的卡刷包并点「检查文件」。[PartitionAudit](../../host-app/app/src/main/java/org/openavm/storage/PartitionAudit.kt) 同样负责新包的临时检查。它调用 AppOS 的 ext4、EROFS 和 APEX 解包器，检查普通文件时将无需再读的内容解码到空输出流，保留系统属性、策略、清单和 APEX 等检查输入。临时结果不会生成可安装索引。详见[分区适配](../../scripts/appos/openavm_partitions.rs)和[流式读取补丁](../../scripts/appos/partition-stream.patch)。

临时检查需至少有目标分区大小加 2.5 GiB 的可用空间，其中 2 GiB 留给系统，扫描工作区至少 512 MiB、最多 16 GiB。流式解码另有 32 GiB 上限。实际扫描可能用完工作区，此时停止并清理。原生扫描阶段限时 15 分钟，不含提取和哈希校验。主机检查已提取的镜像可运行 `bash scripts/check-appos-partitions.sh <镜像目录> <新输出目录> --audit`。

| 样本 | 检查环境 | 文件系统条目 | 已展开 APEX | 待选文件 |
| --- | --- | ---: | ---: | ---: |
| 同一 DP11 的单分区 OTA，system 为 ext4 | V2417A 首页进入，API 37 | 7,164 | 44 | 0 |
| Cuttlefish 17174557 的 system、system_ext、product、vendor、odm，均为 EROFS | 主机离线检查，API 37 | 6,826 | 85 | 10 |
| Android 17 全量包，所选 6 个分区均为 EROFS | V2417A 与主机，API 37 | 20,219 | 43 | 0 |
| Android 15 部分更新，可独立还原 5 个 EROFS 分区 | V2417A 与主机，API 35 | 16,567 | 33 | 0 |
| Android 17 全量包，4 个 ext4 分区 | 主机离线检查，API 37 | 13,023 | 40 | 0 |

上述样本均找到平台 SELinux 策略及框架 VINTF 清单。真机检查结束后临时目录已移除。Cuttlefish 样本的 10 份同名候选均来自 vendor，涉及 Gatekeeper、Composer、KeyMint 和 Camera。保留这些文件，并逐个核对存储对象哈希，尚未根据硬件选择和激活。检查结果不能证明厂商签名可信、VINTF 兼容、策略可加载或 HAL 可以启动。真实厂商 ROM 还需要验证这些条件和设备代号，并分配独立可写层。

两次厂商包临时检查均从 SAF 选择，手机和主机的 payload 摘要、各目标分区 SHA-256 及文件检查结果一致。两次检查前后，原 DP11 的已保存回执摘要相同。部分更新的其他分区未展开，该结果不覆盖整个设备系统。

在 V2417A 上，两包均通过应用完整校验，详情中的证书指纹与单独校验结果一致。仅带证书、缺失签名的模拟 ZIP 校验失败。验签阶段取消后未留下临时证书。另用主机工具检查了这两包和 ext4 对照包的 116 个 APEX 及 53 个压缩容器，外层签名、各 APEX 内部公钥与哈希树匹配。Android 17 六分区样本另核对了 `vbmeta` 到 `vbmeta_system` 的公钥引用及 7 个分区的哈希树，包含只带占位属性的 `mi_product`。这些离线检查未覆盖完整引导链，应用内没有 AVB 验证。

两个 Android 17 全量样本还做了离线策略编译。按 [DP11 的编译参数](../../host-app/app/src/main/java/org/openavm/userspace/NativePolicy.kt)分别使用各自的 system、system_ext 和 product 策略、202604 映射与固定虚拟 Vendor。保留 neverallow，两份结果都通过 Starnix 的加载及服务注册允许、拒绝用例。运行时按实例校验策略摘要，CP2A 和 DP11 不可混用。软件 KeyMint 需要[按目标库单独检查链接](native-arm64.md#软件-keymint-与全部-apex)。

V2417A 离线复用 DP11 的 AOSP `libvintf`。DP11 对照和上述两套 Android 17 均用各自的系统 XML，搭配现有虚拟 Vendor、Goldfish 和软件 KeyMint 声明。设备与框架两个方向的静态检查均通过。将副本的设备 SELinux 版本改成不匹配的值，检查按预期拒绝。

另用 `hasAidlInstance` 核对框架侧 KeyMint 5/default。仅移除这份声明的副本仍通过前述矩阵检查，实例查询能区分缺失。图形设备清单声明了分配器和合成器，尚未确认 Gatekeeper、SecureClock 与 SharedSecret 可用。这次检查未加载原厂 Vendor、运行期 APEX、内核或 AVB 数据，不能验证服务注册或启动。

### APEX 原生库与启动依赖

分区检查回执 `OPENAVM_PARTITIONS_V3` 的 `overlaps` 统计由两个或更多不同 APEX 模块声明提供的原生库名数。只检查 system、system_ext 和 product 中的模块，核对载荷内清单的名称与版本。同名模块的重复声明只计一次。清单不可用或超出读取预算时报告 `na`，不能当作零。此提示不会选择模块或改变启动条件。

六分区 Android 17 样本中，两套 ART 声明了相同的 7 个库，DP11 对照为 0。在 V2417A 上用 DP11 的 AOSP 工具和临时目录模拟激活列表。把两套 ART 同时列为活动模块时，`linkerconfig` 因 `libandroidio.so` 冲突退出。各自单独列入时都生成 19 份配置，DP11 生成 20 份。严格模式在对照和样本上均报告缺失 `libdexfiled.so`。实际启用哪套 ART 仍需确认。

仅列入主 ART 时，`derive_classpath` 生成的 94 个不同 JAR 路径都能解析，其中 10 个在 system_ext。对 20 个关键 ELF 文件检查直接依赖与 16 KiB 对齐均通过，严格符号检查通过 19 个。`libart.so` 要求的两个带版本 zlib 符号只有同名全局导出，DP11 对照也有该差异。上述结果不能证明运行时链接成功或已进入桌面。

## 可复验的样本

使用现有 Python 3.11+ 在仓库根目录运行 `python scripts/ota-fixture.py`，文件保存在忽略的 `target/v2417a-native/ota-check`。通过系统文件选择器选取，保持原件。合成包不含有效厂商签名，禁止用于刷机。

| 样本 | V2417A 实测 |
| --- | --- |
| OpenAVM-OTA-BAD.zip | 清单和容器均合法，故意改错 system 分区摘要。拒绝发布并清空临时目录 |
| OpenAVM-OTA-LAB.zip | 混合四类操作、逆序目标与非连续区间。独立生成的五个 1 MiB 分区与 `partitions.sha256` 全部匹配。boot 未落盘。覆盖安装后仍可查看和移除 |
| JVM ZIP64 | Windows NTFS 稀疏文件中识别 4 GiB + 4096 字节的替换操作，截短一字节的反例被拒绝。这项测试只在电脑读取清单 |

以下新增负例只由 `python scripts/ota-fixture.py` 在主机生成，并在 JVM 解析测试中验证分类或失败路径；**未在 V2417A 上实测**，真机结果待验：

| 样本 | 预期行为（主机 JVM 已验证，真机待验） |
| --- | --- |
| OpenAVM-OTA-INCREMENTAL.zip | 元数据声明旧版依赖，识别为增量包，不能提取或临时检查 |
| OpenAVM-OTA-NOSYSTEM.zip | 缺少 system 分区，报告缺失原因且不能提取 |
| OpenAVM-OTA-DUPLICATE.zip | 清单重复声明 system，在清单解析阶段拒绝 |
| OpenAVM-OTA-PARTIAL.zip | minor 7 且直接覆盖全部目标块的部分更新，只允许临时检查 |
| OpenAVM-OTA-OPDATA-BAD.zip | 外层摘要合法，单个操作数据被改错；提取在操作摘要处失败并清理临时目录 |

若已有同一份 DP11 原镜像，可运行 `python scripts/ota-fixture.py --dp11 <system.img>` 将其封装为合成压缩包。该命令只接受固定大小和 SHA-256 的镜像，输出到同一测试目录，拒绝覆盖已有大包。只供本地检验，不分发用户镜像。

V2417A 上实测从系统文件选择器打开 1,091,659,226 字节的测试 ZIP。首次取消曾被误报为读取失败。修复后在进度显示已写入 84 MiB 时取消，界面与临时目录均确认撤销。重新提取用时约 105 秒（从点击到观察到成功，含轮询间隔）。输出 system.img 为 2,133,286,912 字节，手机自带 cmp 对比原 GSI 无差异，两个文件的 SHA-256 均为 `2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554`。这是原版 Android 17 GSI 数据与合成 OTA 容器，不能据此推断已支持 HyperOS。

### V2417A 独立实例实测

使用同一份 DP11 重新生成上述测试 ZIP 并经 SAF 提取，校验输出后覆盖安装含双实例选择的调试版。首次启动前，原实例有三个测试应用，卡刷包实例尚无这些应用。四次运行都观察到 `sys.boot_completed=1`，操作后从 OpenAVM 停止，日志为 `stop=USER`。记录的时长从启动 Guest init 起算，包含静置和操作时间，不能当作启动耗时或帧率。

| 场景 | init 运行时长 | 实际观察 |
| --- | ---: | --- |
| 首次启动 | 88.113 秒 | 独立建立系统副本，编译策略，进入 Launcher3，打开 WebView Browser Tester |
| 单独安装 | 124.244 秒 | 在目标确认框核对 AVM Notes，安装回执 VERIFIED，包记录与 APK 哈希一致。点击应用切换笔记。原实例三份 APK 路径与摘要保持不变 |
| 普通重启 | 71.568 秒 | 不带安装请求，应用仍在。打开后再次点按切换成功 |
| 覆盖更新后重启 | 182.108 秒 | 正确显示 system 为 ext4，复用独立数据。97 次采样内 system_server 和 SystemUI 的 PID 各自保持不变，Launcher3 出现后 96 次采样 PID 相同 |

覆盖更新后首次尝试打开抽屉时，前一帧仍为锁屏，滑动完成了解锁。另一次桌面滑动未打开抽屉，原因未确认。再次按主页后长、短上滑均能打开抽屉。该结果不覆盖长期稳定性、首次手势成功率、整机性能或设备厂商 ROM。

切回「原 GSI」后，启动日志为 `slot=gsi`，观察到启动完成和 191 帧连续画面。原有三个测试应用都在，既有 AVM Network 实际打开，离线启动时报告无默认网络。两套实例停止后，界面按分配块统计提取分区为 2.14 GB，独立实例为 3.79 GB。原 GSI 与独立实例的文件分开存放，空间占用会相加。
