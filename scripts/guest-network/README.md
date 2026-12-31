# Android 17 Guest 联网验收

新实例的「虚拟机联网」应默认开启。安装时核对确认页状态并在同一会话点 Run checks，随后与普通启动对比。先用系统默认检测地址，再选「使用中国大陆网络检测地址（gstatic.cn）」对照。每次启动后点应用内的 Run checks，分别记录网络验证、DNS 和 HTTPS。手动停止，关闭联网并重启宿主，确认同一实例仍离线。切换实例检查设置隔离，切回后恢复联网，确认此前的检测地址偏好仍保留。系统探测由原版 NetworkMonitor 执行，测试应用不调用检测网址。详见[实测记录](../../docs/architecture/native-arm64.md#受限联网)。

使用现有 JDK、Android SDK 37 与 Build Tools 37.0.0，在仓库根目录的 PowerShell 执行 `./scripts/guest-network/build.ps1`。与 `guest-smoke` 一样，复用 SDK 自带的编译、打包及签名工具。独立调试密钥保留在忽略的 `target/guest-network/` 目录，仅将生成的 `guest-network.apk` 交给系统文件选择器。重新构建后先核对脚本输出的 SHA-256。

在包含 AppOS 的调试版 OpenAVM 中[导入独立 APK](../../docs/architecture/native-arm64.md#导入独立-apk)。包名为 `org.openavm.guestnetwork`，启动器显示 **AVM Network**。1.2 版在点按 **Run checks** 后先用工作线程选取一次 Guest 默认网络，最多等待 4 秒。离线时三项均显示 `No active network`，跳过 DNS 和 HTTPS。有网络时三项共用同一个 [Network](https://developer.android.com/reference/android/net/Network)，各自计时。切换网络后重新点按按钮即可检测新网络。

应用仅访问固定的 `https://example.com/`，关闭 HTTP 缓存和重定向，保留 Android 的证书链与主机名校验。请求使用固定的 User-Agent，不附加设备标识。界面不显示返回的 IP、响应正文或原始异常消息。

| 检查 | 屏幕信息 | 判读 |
| --- | --- | --- |
| Default network · Android | 当前默认网络的 Internet 和 Validated 标志、DNS 服务器数量 | Validated 表示 Guest 系统的网络验证结果。4 秒后显示超时。 |
| DNS A · Skip Guest cache | 对 `example.com` 执行 A 查询，显示 DNS 响应码和 IPv4 数量 | 仅 `RCODE 0` 且 IPv4 数量大于零表示获得地址。6 秒后显示超时并取消查询。 |
| HTTPS and page title | HTTP 状态和前 16 KiB 正文的标题检查 | 仅 `HTTP 200 · Title matched` 表示此次 HTTPS 请求和 `<title>Example Domain</title>` 校验都成功。站点改版可能使标题校验失败。连接与单次读取超时各 5 秒，界面最迟 12 秒结束本项。 |

[Android DnsResolver](https://developer.android.com/reference/android/net/DnsResolver) 查询指定 `FLAG_NO_CACHE_LOOKUP` 和 `FLAG_NO_CACHE_STORE`。这些标志仅作用于本次 Guest 查询。宿主或上游解析器仍可能命中缓存。HTTPS 独立使用系统解析和证书校验，三项结果可能不同。

失败时显示异常类型及可用的系统错误码。验证取消行为时，在点按 **Run checks** 后立即返回桌面，再打开应用重新检查。未完成项应显示 Cancelled，上一轮结果不能覆盖新一轮。平台调用可能在后台等待系统自身的超时。单个站点的结果不覆盖代理、网络切换、其他站点或其他应用的联网行为。
