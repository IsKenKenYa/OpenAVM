# Android 17 Guest 联网验收

**AVM Network 1.4** 是手动运行的 Guest 测试应用。点「开始检查」后，工作线程最多等待 4 秒选取默认 [Network](https://developer.android.com/reference/android/net/Network)。没有默认网络时，五项均显示「没有可用的默认网络」，不发出测试请求。有网络时，各项共用同一网络，分别显示结果。切换网络后请重新检查；切网由主审在允许的环境验证，不要为了测试断开无线 ADB。

使用现有 JDK、Android SDK 37 与 Build Tools 37.0.0，在仓库根目录的 PowerShell 执行 `./scripts/guest-network/build.ps1`。脚本先离线运行 DNS 匹配和本地回环稳定性测试，再打包签名，不会联网。独立调试密钥保留在忽略的 `target/guest-network/` 目录。已有密钥时可用 `-OutputDirectory` 另存测试产物并沿用原签名。核对脚本输出的 SHA-256，只将 `guest-network.apk` 交给系统文件选择器。

在含 AppOS 的调试版中[导入独立 APK](../../docs/architecture/native-arm64.md#导入独立-apk)，核对包名 `org.openavm.guestnetwork`、目标实例和联网状态。在安装会话和普通启动后各检查一次。新实例默认联网，中国大陆网络检测地址默认关闭。开启该选项后重启对比，再关闭联网并重启确认离线。切换实例并切回，确认两项偏好独立保留。系统检测由原版 NetworkMonitor 执行，测试应用不调用检测网址。[历史记录](../../docs/architecture/native-arm64.md#受限联网)中的旧版未覆盖直连 TCP 和 UDP。

应用对 `example.com` 做系统解析并访问 `https://example.com/`，禁用 HTTP 缓存和重定向，保留系统证书链与主机名校验。另通过 TCP 和 UDP 各向[公共解析器](https://help.aliyun.com/zh/dns/public-dns-free-version-access-speed-limit-notification-dns) `223.5.5.5:53` 发送一次明文 DNS 查询。复用 [RFC 8484 §4.1.1](https://www.rfc-editor.org/rfc/rfc8484.html#section-4.1.1) 中的 `www.example.com` A 记录样例并随机化事务 ID。直连检查独立于系统 DNS，不改系统设置。对端可见公网出口 IP。应用不附加设备标识，不显示解析所得 IP、响应正文或原始异常消息。

| 检查 | 屏幕信息 | 判读 |
| --- | --- | --- |
| Default network · Android | 当前默认网络的 Internet 和 Validated 标志、DNS 服务器数量 | Validated 表示 Guest 系统的网络验证结果。4 秒后显示超时。 |
| DNS A · Skip Guest cache | 对 `example.com` 执行 A 查询，显示 DNS 响应码和 IPv4 数量 | 仅 `RCODE 0` 且 IPv4 数量大于零表示获得地址。6 秒后显示超时并取消查询。 |
| HTTPS and page title | HTTP 状态和前 16 KiB 正文的标题检查 | 仅 `HTTP 200 · Title matched` 表示此次 HTTPS 请求和 `<title>Example Domain</title>` 校验都成功。站点改版可能使标题校验失败。连接与单次读取超时各 5 秒，界面最迟 12 秒结束本项。 |
| TCP 53 · Direct DNS | TCP 建连结果与 DNS 回复分开显示 | `Connected` 表示套接字已连接。`DNS reply` 还要求收到匹配回复。界面最多等待 8 秒。 |
| UDP 53 · Direct DNS | 匹配的 DNS 回复及 RCODE | 只发送成功不计通过。界面最多等待 5 秒。 |

[Android DnsResolver](https://developer.android.com/reference/android/net/DnsResolver) 使用 `FLAG_NO_CACHE_LOOKUP` 和 `FLAG_NO_CACHE_STORE`。宿主或上游解析器仍可能命中缓存。直连两项分别绑定该网络，连接与单次读取超时为 3.5 秒。样例核对回复标志、事务 ID 和问题是否匹配，拒绝截断回复。它不会使用或验证答案中的地址。非零 RCODE 表示收到 DNS 错误回复。所在网络可能限制或重定向端口 53，单次失败不能确定原因。**HTTPS 200 只证明该 HTTPS 请求成功，不能代替 UDP 53、QUIC 或其他端口的结果。**

失败时显示异常类型及可用的系统错误码。超时或取消时会关闭正在阻塞的套接字或连接，未完成项显示超时或 Cancelled；返回桌面会取消本轮，上一轮结果不能覆盖新一轮。外部端点失败时，用同一台手机上的宿主应用或宿主网络环境访问同一端点作对照，不要扫描其他地址。

**回环稳定性（仅本机回环）** 点「运行回环检查」后只在 `127.0.0.1` 上建立临时 TCP/UDP 端点，不访问外部网络、不扫描网络、不依赖默认网络；主检查在离线会话仍不发出请求。该检查核对服务端关闭后观察 EOF 并重新连接、TCP 读超时、UDP 读超时、关闭套接字取消阻塞读取的耗时，以及重复 12 轮后 `/proc/self/fd` 数量增量（无该目录时尝试 `/dev/fd`；都不可用时显示「不支持」）。取消或返回桌面会立即关闭当前回环套接字并等待本轮退出，下一轮在新一轮开始前完成。结果只显示通过/失败与 FD 增量，不显示原始异常。它只覆盖 Guest 应用自身的套接字生命周期，不能替代 AppOS 转发和宿主服务进程在真机上的外部端点与 FD 验证。

## English quick check

Install `guest-network.apk` inside the Guest and open **AVM Network**. **Run checks** uses one selected Guest network for all five results. With no active network the app skips every request. The checks use Android validation, the system resolver and HTTPS for `example.com`, plus one direct DNS query for `www.example.com` over each of TCP and UDP to `223.5.5.5:53`. These direct queries are unencrypted. They do not change system DNS or send device identifiers.

Record each result separately. **Connected** alone confirms only TCP connection setup. **DNS reply** requires a matching transaction ID and question. A nonzero RCODE indicates a DNS error response. A timeout may reflect upstream filtering. **HTTP 200 does not prove UDP 53, QUIC or other ports.** When an external endpoint fails, compare the same endpoint from the host on the same phone; do not scan other addresses. Leave wireless ADB intact; network switching is verified by the reviewer.

**Run loopback checks** is local-only: it binds temporary endpoints on `127.0.0.1` to verify EOF and reconnect after a server close, TCP and UDP read timeouts, prompt cancellation by closing a blocked socket, and FD count stability over 12 cycles using `/proc/self/fd` (or `/dev/fd`; if neither is available it shows n/a). Cancel or leaving the app closes the current loopback sockets immediately and lets the run finish before another run starts. It makes no external requests, does not scan a network and does not need a default network; the main checks still send nothing when there is no default network. It covers only the Guest app's socket lifetime, not the AppOS forwarding service. The build runs local reply and loopback tests without contacting external services.
