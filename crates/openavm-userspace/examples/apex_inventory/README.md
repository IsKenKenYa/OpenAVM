# Android 17 APEX 离线清单

[Rust 示例](../apex_inventory.rs)只读检查后端 B 当前核对过的 `DP11.261030.003` 系统镜像。输入 SHA-256 必须为 `2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554`。清单不挂载分区、不写入镜像或解包文件、不执行 Guest 程序。文件摘要用于复测，不能代替 APEX 或 AVB 验签。

## 离线运行

在仓库根目录执行。输出是按分区路径排序的 UTF-8 TSV，第一行为列名。基本模式只需已缓存的 Rust 工作区依赖。

```bash
cargo run --offline --locked --release -p openavm-userspace --example apex_inventory -- system.img > basic.tsv
cargo test --offline --locked -p openavm-userspace --example apex_inventory
```

完整模式需要 PATH 中已有的 JDK 和本机已有的 `com.google.protobuf:protobuf-java:3.25.5`。脚本核对 JAR 的 SHA-256 为 `8540247fad9e06baefa8fb45eb313802d019f485f14300e0f9d6b556ed88e753`。该主机组件采用 BSD-3-Clause，来源见 [Protocol Buffers v25.5](https://github.com/protocolbuffers/protobuf/tree/v25.5/java)。未将 JAR 加入构建或 APK。未取得匹配的 JAR 时仍可运行基本模式。

```bash
cargo run --offline --locked --release -p openavm-userspace --example apex_inventory -- system.img /path/to/protobuf-java-3.25.5.jar > packages.tsv
```

PowerShell 7.4 以上可从现有 Gradle 缓存选择该 JAR，不需要下载或重新安装。

```powershell
$cache = "$HOME/.gradle/caches/modules-2/files-2.1/com.google.protobuf/protobuf-java/3.25.5"
$jar = Get-ChildItem -LiteralPath $cache -Filter protobuf-java-3.25.5.jar -Recurse | Select-Object -First 1
if ($jar) {
    cargo run --offline --locked --release -p openavm-userspace --example apex_inventory -- system.img $jar.FullName > packages.tsv
    if ($LASTEXITCODE -eq 0) {
        Import-Csv packages.tsv -Delimiter "`t" | Group-Object filesystem,original_method,payload_offset
    }
}
```

## 数据含义

- `path` 来自镜像内各分区的 `apex` 目录。只统计顶层分区，从而避免再次枚举 `/system/system_ext` 之类的别名。大小和偏移以字节计。短横线表示不适用或当前模式未检查，已检查的空列表留空。
- `package_*` 是磁盘上的原包。`original_*` 描述 CAPEX 中的 `original_apex` 成员，其偏移相对 CAPEX 起点。`apex_*` 描述解压后的 APEX，直接 APEX 与外包相同。`payload_*` 描述其中的 `apex_payload.img`，偏移相对 APEX 起点。不能用这个偏移从压缩的 CAPEX 外包直接挂载。
- 工作区的 `zip` 关闭了压缩特性。基本模式读取 CAPEX 中央目录中声明的原包大小。完整模式通过独立的[主机工具](Decode.java)复用 JDK 的 `ZipInputStream` 解开 `original_apex`。Rust 再核对长度、计算摘要并解析内部 ZIP。输入包和解压后的单个包均限 128 MiB。只在所有行处理成功后输出表格。
- 完整模式用 protobuf-java 读取内外层 [ApexManifest](https://android.googlesource.com/platform/system/apex/+/refs/heads/main/proto/apex_manifest.proto) 的模块名、版本、字段 16 与字段 15，并要求这四项一致。`absent` 表示未编码该字段。引导时实际选择的包还须由原版 `apexd --bootstrap` 的日志确认。
- `filesystem` 按载荷超级块标记分类。ext4 由 `ext4-view` 遍历，按普通文件目录项累计逻辑长度，不追踪符号链接。EROFS 仅识别类型。`classpaths` 和 `init_scripts` 是 `/etc/classpaths/*.pb` 和 `/etc/*.rc` 文件名。`zygote_inputs` 列出 JAR 及选定的 ART、SDK Extensions 程序和库，不能由这些文件名推断系统已启动或所有依赖已满足。

## 固定样本复测结果

| 项目 | 离线结果 |
| --- | --- |
| 分区 | `/system/apex` 38 个，`/system_ext/apex` 6 个 |
| 容器 | 16 个直接 APEX，28 个 CAPEX 均以 DEFLATE 压缩原包。44 个载荷在内层 APEX 中均为 Stored，偏移均为 16384 |
| 体积 | 外包合计 519962624 字节，全部展开为 APEX 后合计 767963136 字节。28 个 CAPEX 单独解出的 APEX 合计 425619456 字节 |
| 文件系统 | 43 个 ext4，合计 2272 个普通文件目录项、695287713 个逻辑字节及 29 个符号链接。另有 `com.android.virt` 的 EROFS 载荷 74321920 字节 |
| 引导标记 | 所有包的字段 15、16 均未编码，含已在设备引导诊断中激活的 Runtime |
| 类路径 | 28 个 ext4 包含类路径文件，其中 22 个来自 CAPEX。26 个包有 bootclasspath.pb，22 个包有 systemserverclasspath.pb，两者有重叠 |
| ART | `com.android.art.capex` 版本 374399999，解压后 46620672 字节，载荷 46432256 字节。含 `lib64/libart.so`、`bin/dalvikvm64`、`bin/art_boot` 和 `javalib/service-art.jar` 等 |
| SDK Extensions | `com.android.sdkext.apex` 提供 `derive_classpath` 和 `derive_sdk` 的程序及服务定义 |

原版 `init.rc` 在 post-fs-data 阶段先等待 `apexd.status=activated` 及 `keystore.module_hash.sent=true`，随后执行模块配置、类路径生成、ART 启动准备及系统签名服务。Zygote 启动还等待 `odsign.verification.done=1`。本工具只核实磁盘内容，完整激活、服务运行和桌面验收见[后端 B 记录](../../../../docs/architecture/userspace.md)。
