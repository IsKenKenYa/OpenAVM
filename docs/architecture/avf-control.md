# AVF 控制通道

本文描述配套 GSI 代理的常驻会话。[Microdroid 模式](microdroid.md)复用同一心跳线格式、Guest 监听器、来源检查和宿主传输逻辑，在独立虚拟机中只接受心跳。两种会话的启动条件、重试预算与结束方式不同。

## 连接与就绪

1. `AvfLaunchSpecBuilder` 将同一个端口写入宿主规格的 `vsock_ports.control_port` 和内核参数 `androidboot.openavm.vsock_ctrl`，默认 5500。Android init 通过 `ro.boot.openavm.vsock_ctrl` 把端口作为唯一参数传给代理。旧的 `openavm.vsock_ctrl` 不会生成启动属性，升级时需同步更新宿主与 Vendor。
2. `openavm-guest-agent` 随 Guest 的 `core` 服务启动，仅在 Guest 监听 AF_VSOCK 流套接字。只接受宿主 CID，一次服务一个会话。其他 CID 的连接直接关闭。首帧读取的空闲超时为 5 秒，之后为 60 秒。
3. 宿主在 `vm.run()` 成功后从后台调用 [VirtualMachine.connectVsock](https://android.googlesource.com/platform/packages/modules/Virtualization/+/HEAD/libs/framework-virtualization/src/android/system/virtualmachine/VirtualMachine.java#2060)。每轮连续失败最多尝试 12 次，等待时间从 250 毫秒倍增至 4 秒。每次读、写各有 2 秒预算，系统连接调用本身可能阻塞。停止或替换实例时取消会话，迟到的句柄也会关闭。
4. 首帧必须是 OAVM v1 的空心跳。Guest 校验后原样回送 20 字节；宿主逐字节比对后开放控制通道。每 15 秒发一次新心跳，写失败、应答超时或不匹配都会撤销就绪状态并重连。重连不重发业务指令。

## OAVM v1 心跳

沿用 [VsockFrame](../../crates/openavm-protocol/src/vsock_frame.rs) 的小端帧头。序号为 1 的示例为 `4f 41 56 4d 01 01 04 00 01 00 00 00 00 00 00 00 00 00 00 00`。

| 字段 | 字节偏移 | 取值 |
| --- | --- | --- |
| Magic / 版本 | 0–4 | ASCII `OAVM`，版本 1 |
| 通道 / 标志 | 5–7 | `Control` (1)，仅 `HEARTBEAT` (4) |
| 序号 | 8–11 | 原样回送宿主的 32 位序号 |
| 负载长度 / CRC32C | 12–19 | 均为零 |

握手后，控制端口也可接收无标志的 Control 和 Display 帧，单帧负载上限 4096 字节。代理消费完整帧并校验 CRC32C，记录暂不支持的指令，不发送成功回执。错误帧会终止当前连接，监听器继续服务。该上限只适用于控制端口。心跳不提供身份认证或业务执行确认。

## 构建与验证

从仓库根目录运行。需要 Rust 的 `aarch64-linux-android` 目标、Android SDK / NDK、带 SELinux 支持的 `mkfs.erofs` 和已构建的 Guest Vendor 文件。

```bash
cargo test -p openavm-guest-agent
bash scripts/build-guest-agent.sh
bash guest-vendor/scripts/build-vendor-erofs.sh \
  --hal-dir /path/to/vendor-runtime \
  --guest-agent target/aarch64-linux-android/release/openavm-guest-agent \
  --file-contexts /path/to/file_contexts
```

- `--hal-dir` 仍须提供七项 HAL 和设备配套的 Vendor 文件。省略 `--guest-agent` 时使用其中的 `bin/openavm-guest-agent`。
- `--file-contexts` 提供路径标签，需覆盖 `/vendor/bin/openavm-guest-agent`。标签本身不提供授权。外部 Vendor 策略还需声明 init 到代理的域转换，满足目标系统的 Vsock 监听和收发限制。需在对应的 AOSP 构建中校验策略。参见 [init 服务的域检查](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/service.cpp#84) 和 [Android 16 的 Vsock 限制](https://android.googlesource.com/platform/system/sepolicy/+/android16-qpr2-release/private/domain.te#2335)。
- 真机验收时经 SAF 导入配套镜像，检查前台通知在心跳往返后才显示已确认。使用调试 Guest 重启代理，验证宿主能检测到断开并重新握手。重试期间停止实例，确认旧会话不再发布就绪通知。主机流测试不覆盖 AVF 权限、SELinux 策略、真实 AF_VSOCK 或完整 GSI 启动。
