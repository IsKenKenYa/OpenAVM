# Guest SELinux 策略查询

提供独立调试工具和解释器可链接的静态库，只读取受信任的 Guest policydb。应用只传入刚编译的产物或重新核验了固定长度和 SHA-256 的平台缓存。查询模块不挂载 selinuxfs，不向宿主内核加载策略，也不为运行中的进程分配身份。调用方核实输入文件与 Guest 身份。任意外部策略和用户提供的上下文不能用作授权依据。

## 构建

在仓库根目录运行。首次需使用 Gitiles、crates.io、Bash、curl、OpenSSL、tar、Rust 和 Android 交叉编译工具链。后续可设置 `OPENAVM_POLICY_OFFLINE=1` 限制为已有缓存。独立的 Cargo 工作区、下载缓存与构建产物均位于 `target/starnix-study/`，不改主工程的 Cargo 依赖。

```bash
bash scripts/userspace/policy/build.sh --test
bash scripts/userspace/policy/build.sh --android
bash scripts/userspace/policy/build.sh --static
```

测试使用上游 [AOSP 参考策略](https://fuchsia.googlesource.com/fuchsia/+/4645d72643025b0b9fa56d86d2afd4fa3fc389ff/src/starnix/lib/selinux/testdata/policies/aosp_sepolicy)，版本 30，SHA-256 为 `445003de6bd7202edd38124077b9a2ee8eff77e5c5cadf4238362623eb188bb7`。仅用于本地测试，不打包进 APK。真实 GSI 另用其编译产物验收。

Android PIE 写入 `build/aarch64-linux-android/release/openavm-policy-query`，静态库写入同目录下的 `libopenavm_policy.a`。分发任一产物时随附 `licenses/` 下的声明。独立命令每次调用都重新解析策略，应在后台运行并由父进程设置超时，不适合直接用于每次 Binder 事务。

## 解释器接口

接口定义见 [guest-policy.h](guest-policy.h)。解释器在创建线程或派生 Guest 前，用宿主已核对摘要的完整字节调用 `avm_policy_load`。策略解析并通过上游校验后才发布，原始缓冲区可以随后释放。一个进程仅支持一份只读策略，派生时继承。替换策略需重新启动进程。未加载、非法上下文、无此类或权限均返回负值。调用方必须将 Guest 输入复制到有界的宿主内存，检查字符串没有内嵌 NUL，并为所有字符串补上结束符。

- `avm_policy_valid` 核验上下文语法和策略约束。`avm_policy_permits` 仅在返回 0 时授权指定单个权限。明确拒绝为 -13，无效输入为 -22。
- `avm_policy_class` 与 `avm_policy_perm` 返回从 1 开始的编号。`avm_policy_perm_name` 反查编号，包含继承权限。`avm_policy_access` 返回 0 表示计算完成，调用方须逐位检查输出访问向量。第 n 项权限对应 `1u << (n - 1)`。
- `avm_policy_create` 和 `avm_policy_create_id` 使用上游无文件名的创建类型计算，再次验证输出。进程切换还需要另查执行、入口点和域切换权限。此接口不负责身份认证，也不支持基于文件名的特殊类型切换或 ioctl 扩展权限。

可另将 `OPENAVM_POLICY_TEST_V33` 指向已校验的 Android 17 平台策略绝对路径，再次运行 `--test`。此路径仅用于本地测试。除原有 AOSP 测试外，接口测试会使用该份 v33 策略验证 init 到 servicemanager 和 casefolding_remover 的类型计算、管理器注册和服务增查授权以及拒绝路径。

## 只读协议

```text
openavm-policy-query POLICY
openavm-policy-query POLICY SOURCE_CONTEXT TARGET_CONTEXT CLASS PERMISSION
```

| 退出码 | 标准输出（单行） | 含义 |
| --- | --- | --- |
| 0 | `VALID` | 只传文件时，已完成全文件解析和上游校验，未作授权决策 |
| 0 | `ALLOW` | 显式查询的权限在策略计算得到的访问向量中 |
| 1 | `DENY` | 策略未授予该权限 |
| 2 | `INVALID` | 文件、参数、上下文、类或权限无效。原因写入标准错误 |

只有显式完整查询正常结束且精确返回 `ALLOW` 才能作为这一条规则的允许证据。未提供策略、缺少上下文、超时、崩溃、异常退出或结果不符均应拒绝。普通访问向量查询不涵盖扩展 ioctl 权限、进程切换或身份认证。

## 上游与许可

固定 [Fuchsia Starnix SELinux](https://fuchsia.googlesource.com/fuchsia/+/4645d72643025b0b9fa56d86d2afd4fa3fc389ff/src/starnix/lib/selinux/) 提交 `4645d72643025b0b9fa56d86d2afd4fa3fc389ff`，[BSD-2-Clause](https://fuchsia.googlesource.com/fuchsia/+/4645d72643025b0b9fa56d86d2afd4fa3fc389ff/LICENSE)。Gitiles 归档的元数据可能变化，按 [逐文件清单](starnix.sha256) 校验每个实际使用的文件，再进行构建适配。保留上游的解析、验证、约束、类型边界与访问向量计算，复用初始 SID 枚举、字节串类型和派生宏。只读、单进程查询不需要 Fuchsia 内核 RCU 存储，因而移除 `RcuDroppable` 派生。未引入未加载策略时允许全部请求的 `SecurityServer` 路径。

适配代码采用 Apache-2.0。第三方 Rust 依赖版本和摘要见 [Cargo.lock](Cargo.lock)，保留各包 MIT 许可及 unicode-ident 配套 Unicode 数据声明。
