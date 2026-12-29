# Android 17 Guest 联网验收

新实例普通启动时「虚拟机联网」应默认开启。先用系统默认检测地址，再选「使用中国大陆网络检测地址（gstatic.cn）」对照。每次启动后点应用内的 Run checks，分别记录网络验证、DNS 和 HTTPS。手动停止，关闭联网并重启宿主，确认同一实例仍离线。切换实例检查设置隔离，切回后恢复联网，确认此前的检测地址偏好仍保留。系统探测由原版 NetworkMonitor 执行，测试应用不调用检测网址。详见[实测记录](../../docs/architecture/native-arm64.md#受限联网)。

使用现有 JDK、Android SDK 37 与 Build Tools 37.0.0，在仓库根目录的 PowerShell 执行 `./scripts/guest-network/build.ps1`。与 `guest-smoke` 一样，复用 SDK 自带的编译、打包及签名工具。独立调试密钥保留在忽略的 `target/guest-network/` 目录，仅将生成的 `guest-network.apk` 交给系统文件选择器。重新构建后先核对脚本输出的 SHA-256。

在包含 AppOS 的调试版 OpenAVM 中[导入独立 APK](../../docs/architecture/native-arm64.md#导入独立-apk)。包名为 `org.openavm.guestnetwork`，启动器显示 **AVM Network**。点 **Run checks** 后才开始三个互不依赖的检查。应用仅访问固定的 `https://example.com/`，关闭 HTTP 缓存和重定向，保留 Android 的证书链与主机名校验。请求使用固定的 User-Agent，不附加设备标识。界面不显示返回的 IP、响应正文或原始异常消息。

| 检查 | 屏幕信息 | 判读 |
| --- | --- | --- |
| Default network | 当前默认网络的 Internet 和 Validated 标志、DNS 服务器数量 | 这是 Guest 系统给出的网络视图，不能单独证明已连通。4 秒后显示超时。 |
| DNS | Android 默认解析器返回的 IPv4 和 IPv6 数量 | 至少一个地址才代表此次解析有结果，可能命中系统缓存。6 秒后显示超时。 |
| HTTPS and page title | HTTP 状态和前 16 KiB 正文的标题检查 | 仅 `HTTP 200 · Title matched` 表示此次 HTTPS 请求和 `<title>Example Domain</title>` 校验都成功。站点改版可能使标题校验失败。连接与单次读取超时各 5 秒，界面最迟 12 秒结束本项。 |

失败时显示异常类型及可用的系统错误码。离开应用会取消未完成的检查，忽略迟到结果。平台调用可能在后台等待系统自身的超时。重复验证时请在前台重新点按按钮。单个站点的结果不覆盖代理、网络切换、其他站点或其他应用的联网行为。
