# Android 17 Guest 联网验收

**AVM Network 1.3** 是手动运行的 Guest 测试应用。点「开始检查」后，工作线程最多等待 4 秒选取默认 [Network](https://developer.android.com/reference/android/net/Network)。没有默认网络时，五项均显示「没有可用的默认网络」，不发出测试请求。有网络时，各项共用同一网络，分别显示结果。切换网络后请重新检查。

使用现有 JDK、Android SDK 37 与 Build Tools 37.0.0，在仓库根目录的 PowerShell 执行 `./scripts/guest-network/build.ps1`。脚本先用合成回复离线检查 DNS 匹配逻辑，再打包签名，不会联网。独立调试密钥保留在忽略的 `target/guest-network/` 目录。已有密钥时可用 `-OutputDirectory` 另存测试产物并沿用原签名。核对脚本输出的 SHA-256，只将 `guest-network.apk` 交给系统文件选择器。

在含 AppOS 的调试版中[导入独立 APK](../../docs/architecture/native-arm64.md#导入独立-apk)，核对包名 `org.openavm.guestnetwork`、目标实例和联网状态。在安装会话和普通启动后各检查一次。新实例默认联网，中国大陆网络检测地址默认关闭。开启该选项后重启对比，再关闭联网并重启确认离线。切换实例并切回，确认两项偏好独立保留。系统检测由原版 NetworkMonitor 执行，测试应用不调用检测网址。[历史记录](../../docs/architecture/native-arm64.md#受限联网)中的旧版未覆盖直连 TCP 和 UDP。

应用对 `example.com` 做系统解析并访问 `https://example.com/`，禁用 HTTP 缓存和重定向，保留系统证书链与主机名校验。另通过 TCP 和 UDP 各向[公共解析器](https://help.aliyun.com/zh/dns/public-dns-free-version-access-speed-limit-notification-dns) `223.5.5.5:53` 发送一次明文 DNS 查询。复用 [RFC 8484 §4.1.1](https://www.rfc-editor.org/rfc/rfc8484.html#section-4.1.1) 中的 `www.example.com` A 记录样例并随机化事务 ID。直连检查独立于系统 DNS，不改系统设置。对端可见公网出口 IP。应用不附加设备标识，不显示解析所得 IP、响应正文或原始异常消息。

| 检查 | 屏幕信息 | 判读 |
| --- | --- | --- |
| Default network · Android | 当前默认网络的 Internet 和 Validated 标志、DNS 服务器数量 | Validated 表示 Guest 系统的网络验证结果。4 秒后显示超时。 |
| DNS A · Skip Guest cache | 对 `example.com` 执行 A 查询，显示 DNS 响应码和 IPv4 数量 | 仅 `RCODE 0` 且 IPv4 数量大于零表示获得地址。6 秒后显示超时并取消查询。 |
| HTTPS and page title | HTTP 状态和前 16 KiB 正文的标题检查 | 仅 `HTTP 200 · Title matched` 表示此次 HTTPS 请求和 `<title>Example Domain</title>` 校验都成功。站点改版可能使标题校验失败。连接与单次读取超时各 5 秒，界面最迟 12 秒结束本项。 |
| TCP 53 · Direct DNS | TCP 建连结果与 DNS 回复分开显示 | `Connected` 表示套接字已连接。`DNS reply` 还要求收到匹配回复。界面最多等待 8 秒。 |
| UDP 53 · Direct DNS | 匹配的 DNS 回复及 RCODE | 只发送成功不计通过。界面最多等待 5 秒。 |

[Android DnsResolver](https://developer.android.com/reference/android/net/DnsResolver) 使用 `FLAG_NO_CACHE_LOOKUP` 和 `FLAG_NO_CACHE_STORE`。宿主或上游解析器仍可能命中缓存。直连两项分别绑定该网络，连接与单次读取超时为 3.5 秒。样例核对回复标志、事务 ID 和问题是否匹配，拒绝截断回复。它不会使用或验证答案中的地址。非零 RCODE 表示收到 DNS 错误回复。所在网络可能限制或重定向端口 53，单次失败不能确定原因。

失败时显示异常类型及可用的系统错误码。验证取消行为时，在点按 **Run checks** 后立即返回桌面，再打开应用重新检查。未完成项应显示 Cancelled，上一轮结果不能覆盖新一轮。平台调用可能在后台等待系统自身的超时。单个站点的结果不覆盖代理、网络切换、其他站点或其他应用的联网行为。

## English quick check

Install `guest-network.apk` inside the Guest and open **AVM Network**. **Run checks** uses one selected Guest network for all five results. With no active network the app skips every request. The checks use Android validation, the system resolver and HTTPS for `example.com`, plus one direct DNS query for `www.example.com` over each of TCP and UDP to `223.5.5.5:53`. These direct queries are unencrypted. They do not change system DNS or send device identifiers.

Record each result separately. **Connected** alone confirms only TCP connection setup. **DNS reply** requires a matching transaction ID and question. A nonzero RCODE indicates a DNS error response. A timeout may reflect upstream filtering. Repeat with networking disabled and after switching instances. The build runs local reply tests without contacting external services.
