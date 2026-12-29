# Microdroid 受保护虚拟机

## 适用范围

应用使用设备随附的 [Android Virtualization Framework](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/libs/framework-virtualization/README.md) 运行 APK 中的原生程序。该入口验证从创建、运行、双向通信到回收的完整流程。它不启动用户的 system.img，不包含桌面、应用框架、图形或音频链路。受保护 VM 的启动镜像受平台信任链约束，不能通过切换一个保护标志来引导任意自定义内核。[Android AVF 安全模型](https://source.android.com/docs/core/virtualization/security)

| 入口 | 条件 | 工作负载 |
| --- | --- | --- |
| Microdroid | 系统提供受保护 VM，应用有 `MANAGE_VIRTUAL_MACHINE`，设备允许该应用通过 AVF 运行受保护负载 | 随宿主 APK 签名的 Rust 动态库 |
| 自定义 GSI | 非受保护 VM、两项 VM 权限、可用的自定义镜像接口、已导入的整套镜像 | 外部内核、initramfs、system、vendor、实例数据盘 |
| [宿主内核后端](userspace.md) | GSI 用户态启动检查原型 | 仍需解决完整进程管理、文件视图、Binder、HAL 和显示等问题 |

这三个条件分开判断。启用受保护入口不会更改 GSI 启动策略，也不会绕过应用 UID、系统能力检查或镜像导入限制。

## 构建和操作

1. 在仓库根目录运行 `bash scripts/build-android-jni.sh`。脚本将 `libopenavm_jni.so` 和 `libopenavm_microdroid_payload.so` 放到宿主的 arm64-v8a 目录，两者均按 16 KiB 对齐。更新任一 Rust 组件后需重新执行。单独的 `build-guest-agent.sh` 用于 GSI Vendor。
2. 在 `host-app` 运行 `./gradlew :app:testDebugUnitTest :app:assembleDebug`。调试包启用 v3 签名。宿主仅加载 JNI 库，负载由 Microdroid 加载。可以使用 `apksigner verify --verbose`、`zipalign -c -P 16 4` 和 `readelf --dyn-syms --wide` 核对包、对齐和负载入口。
3. 安装调试包后，若需要开发授权，在已确认的目标设备上运行 `adb shell pm grant org.openavm android.permission.MANAGE_VIRTUAL_MACHINE`。回到应用点「重新探测」。仅运行 Microdroid 无需自定义镜像权限。
4. 点「快速自检」应看到两次往返、返回码 42 和正常停止。点「启动 Microdroid」会维持前台会话，计数应持续增加，点「停止虚拟机」或离开主页面会请求断开并关机。再次启动验证上次资源已回收。若系统不提供相应能力、权限或运行接口，需单独核对设备与系统版本。

## 会话与验收

宿主以应用 UID 调用 `VirtualMachineManager`。每轮为 `openavm_microdroid_check` 单独创建一台 1 vCPU、256 MiB 的受保护 VM。该名称只用于此临时模式。运行前检查同名实例状态，拒绝覆盖运行中的实例。等待和清理在 IO 协程中进行，单进程互斥，超时、取消或异常时也尝试回收。不会重建或删除 `openavm_default`。

Guest 从 [AVmPayload_main](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/libs/libvm_payload/include/vm_main.h) 进入，先检查固定协议向量，再在 AF_VSOCK 5500 上等待单个宿主会话。仅接收宿主 CID，接入等待 15 秒，读取空闲上限 30 秒，写入上限 2 秒。只接受 [OAVM v1 空心跳](avf-control.md)，不接受文件、系统命令或业务指令。

宿主在负载开始回调后主动连接，最多尝试 32 次，重试窗口 8 秒。系统同步连接调用本身可能超过窗口，迟到句柄会关闭。每个完整应答必须和发出的帧逐字节相同。前两次序号为 1、2，持续运行时随后每 3 秒探测一次。已建立连接的通信错误会终止本轮，避免重连掩盖故障。关闭连接后 Guest 只有在帧边界收到 EOF 且已经回显至少两个不同序号时才返回 42。

宿主还要求实际收到启动回调、至少两次有效应答、预期的退出码、正常关机回调，且全程无错误。`run()` 成功、独立进程出现或单个心跳都不足以判定通过。启动回调等待上限 60 秒，负载结束后关机等待上限 20 秒。

| Guest 返回值 | 含义 |
| --- | --- |
| 42 | 协议自检及双向会话通过 |
| 11–15 | 固定向量解码、内容校验、编码、字节比对或内部错误 |
| 20–23 | 创建套接字、绑定、监听或设置超时失败 |
| 24–26 | 接入超时、接入错误或对端 CID 不符合条件 |
| 27–31 | 读写超时、I/O 错误、截断、非法帧或不同序号的回显不足两次 |

## 已验证边界

在 ARM64 Android 17、4 KiB 宿主页、仅提供受保护 AVF 的 PPG_AN00 上，实测持续会话手动停止时确认 20 次往返，快速自检 2 次，切到后台自动停止 3 次。三个会话均返回 42 并正常关机。这些结果仅适用于该手机与本次构建。不能推断其他设备、16 KiB 宿主运行时、自定义 GSI 或宿主内核后端通过。
