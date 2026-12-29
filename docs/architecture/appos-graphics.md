# AppOS 宿主图形与输入

[构建脚本](../../scripts/appos/build-gfx.sh)为后端 B 生成 ARM64 共享库与归属通知。上游图形入口采用 GLES，关闭 Vulkan。它依赖配套的 Goldfish 图形设备、Guest 端驱动和输入设备。仅加载这两个库不能证明 Android 17 已有画面、触控或硬件加速。

## 来源和修改

| 组件 | 固定版本 | 用途与许可 |
| --- | --- | --- |
| [AppOS](https://github.com/jacksonlin-labs/AppOS/tree/534fd482ab53791365a2f51b476595e8cfcac381) | `534fd482ab53791365a2f51b476595e8cfcac381` | Apache-2.0，Copyright 2026 AppOS contributors。复用 `gfx/entry`、`gfx/patches/0001-android-ndk-cmake.patch`、构建和检查脚本，以及 `loader/app/jni/gfx_jni.c`。 |
| [Google gfxstream](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/) | `b09afb626f0c336eb2b239564e72ba659c57b794` | 主项目 Apache-2.0，保留各第三方目录的独立许可。应用 AppOS 固定的 Android CMake 补丁，编入其图形入口。 |
| Android NDK | 本机 r30，`30.0.16248370` | 构建目标 API 34。保留 NDK、工具链和 LLVM 通知。LLVM 运行库按 Apache-2.0 WITH LLVM-exception，Bionic 详见清单与原文。 |

OpenAVM 在临时目录调整构建工具发现、固定源码取用、并发数及 16 KiB ELF 段对齐。通过 `-ffile-prefix-map` 将源码根和 NDK 路径分别映射为 `AppOS` 与 `NDK`，避免把用户目录和临时目录写入诊断字符串。为适配新版 Ninja 的依赖格式，关闭 CMake 额外生成的链接器依赖清单，保留编译器依赖记录。上游 `bom.py --check` 逐项检查编译输入并另外列出 NDK 静态组件，`check_artifact.py` 复核动态依赖。工程额外核对两库的 LOAD 对齐和后端的四个导出。16 KiB 对齐不代表运行时能在 16 KiB 设备上执行。

## 六份头文件的许可核对

上游扫描器把匹配较短授权语句的文件标为 `ISC`。原文中实际包含以下三类宽松授权。按本仓 Apache-2.0 / MIT / BSD 兼容要求逐份判断，保留原文和版权归属，不将其重新标成 Apache-2.0。

| 构建输入 | 核对结果 | 分发要求 |
| --- | --- | --- |
| [X11](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/third_party/x11/include/X11/) 的 `X.h`、`Xutil.h`、`keysym.h`、`keysymdef.h` | The Open Group 与 Digital Equipment Corporation 的 MIT/X11 类授权，允许使用、复制、修改和分发。 | 保留两个权利人的完整版权与许可声明及免责声明，在随附文档中保留通知。未经书面授权不得借权利人名义宣传。 |
| NDK `sysroot/usr/include/inttypes.h` | Todd C. Miller，1997、2005。ISC，允许有偿或无偿使用、复制、修改和分发，属 BSD 类兼容条款。 | 保留版权与授权原文及免责声明。 |
| NDK `sysroot/usr/include/math.h` | Sun Microsystems，1993。SunPro 简短授权允许使用、复制、修改和分发。 | 完整保留 SunPro 声明。 |

上述六份授权均不要求公开衍生代码或采用特定项目许可证。构建脚本使用文件路径和完整 SHA-256 锁定已审阅的输入，在通知中保留其原始许可段落。若清单中的短式条目增减、头文件变化、出现未登记许可标签或新的第三方组件，停止生成可供打包的通知，先复核来源与条款。GLM 选择 MIT；Vulkan 头的双许可可选 Apache-2.0 或 MIT。完整上游许可文本覆盖的工具和产品范围大于实际二进制，应结合本次清单核对实际输入。

## 离线构建与 APK 归属通知

1. 使用已有的 `target/appos/AppOS-534fd482ab53791365a2f51b476595e8cfcac381.tar.gz`，SHA-256 为 `e51dbc3d3b21fa3259063d685ba67411869d3ee20660c81401c64377893803fd`。脚本从 `target/appos/gfxstream/upstream` 读取固定 Git 对象。首次缺少时，可经授权设置 `OPENAVM_FETCH_GFXSTREAM=1` 只取指定提交。脚本不安装开发工具。
2. 使用 Bash 运行 `bash scripts/appos/build-gfx.sh`。需要 Git、patch、NDK、Python、CMake 和 Ninja。Windows 可用 Git Bash、NDK 自带 Python 与已有的 Visual Studio CMake 和 Ninja。若不在 PATH，设置 `APPOS_CMAKE` 与 `APPOS_NINJA` 为两个程序的绝对路径。可设置 `OPENAVM_GFX_JOBS`，默认 6。
3. 仅在脚本成功结束后采用其输出目录。将同轮 `gfx/out/arm64-v8a/libapposgfx.so`、`libgfxstream_backend.so` 置入调试变体生成的 `jniLibs/arm64-v8a`。将同轮生成的 `assets` 目录作为调试变体的 Android assets 源目录，保留 `assets/openavm-licenses/appos-graphics.txt` 和 `assets/openavm-licenses/appos-graphics-bom.tsv` 两个 APK 路径。不得只复制库。通过工程许可页面或随附文档提供这些通知。保持当前主 APK、Release 选择逻辑及其他第三方声明独立。
4. 核对本次 `SHA256SUMS` 和 APK 中条目解压后的字节。确认 JNI 原生方法名和回调未被混淆。检查 `appos_gfx_start`、`appos_gfx_status`、`appos_gfx_set_window`、`appos_gfx_input` 全部存在。许可证资产不完整或无法验证时停止打包。

## 构建验证

使用 Windows 存量工具链与 NDK r30 实测。220 个 Ninja 步骤完成，原版清单记录 1,550 项。上游构建仍报告构建信息宏重定义与 `initLibrary` 的 C 链接返回类型警告。后端只依赖 `libc.so`、`libdl.so`、`liblog.so`、`libm.so` 和 `libnativewindow.so`。两库和两个通知文件的摘要及路径去标识均已复核。未知许可证、未登记第三方依赖、新增或缺失短授权文件、路径替换和摘要变化这六种负例均在生成资产前失败。以上检查不包含安装、渲染或输入。

## 连接边界

JNI 绑定 `com.jacksonlin.labs.appos.Main` 的静态方法，使用 `readback(int[])` 和 `gesture(int[])` 两个回调。复用上游的 `SurfaceView` 和 `gfxSetWindow` 热重绑逻辑。令 `gfxStart` 的名称与启动加载器的 `APPOS_GFX_HOST` 一致，每轮使用应用私有、不可预测的会话名，保留同 UID 对等方校验。触控与键盘经 `gfxInput` 传给 Guest 的 evdev。真实帧、输入命中和重新绑定仍需在 Android 17 上独立验证。

## PPG-AN00 独立 GLES 验证

2026-12-29 的 USB 实测使用调试包 `8664ff36`、4 KiB 页和已有 DP11 实例。独立进程直接调用 AppOS 的 C 导出，复用上游 `m3_06_probe`、Goldfish pipe 和 gfxstream，在 Guest 进程内运行 Cuttlefish 17174557 EGL/GLES 编码器。只获准加载固定测试文件。普通 Android 启动使用原显示栈。

首次测试 DMA 成功，EGL 初始化失败。[eglDisplay.cpp](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/guest/egl/eglDisplay.cpp) 还会动态加载 GLES 1 接口。补齐 `libGLESv1_CM_emulation.so` 并在探针的库搜索路径中加入 `/vendor/lib64/egl` 后，EGL 1.4 初始化成功。Guest 的 Renderer 为 `Android Emulator OpenGL ES Translator (Adreno (TM) 830)`。着色器、纹理、绘制、DMA 数据比对、原生 fence 和交换 fence 均成功。首个 480 × 800 Surface 以及替换后的 Surface 各有六处像素与预期匹配。宿主退出码 0。上游样例会保留最后一帧 600 秒，测试结束时仅终止并回收本次创建的子进程，日志中的子进程状态 9 来自这一步。

### 离线复现

1. 先准备包含当前补丁的 AppOS 调试运行时、已有 gfxstream 构建和 `target/appos/cf-store/blobs` 缓存。运行 `bash scripts/appos/build-gfx-probe.sh`。脚本按已验证的渲染库清单选择输入，编译两个小型测试程序，并从内核清单提取 8 个 Guest 库和 NOTICE。只在本机保留脚本输出的 tar。
2. 在 `host-app` 使用已有运行时参数 `-PopenavmAppOs=runtime.XXXXXXXX`，加上 `-PopenavmGfxProbe=true` 增量构建 `:app:assembleDebug`。检查签名和原生库对齐，指定目标设备安装。Release 和未开启参数的调试包不含这套测试宿主。
3. 确认 OpenAVM 已准备好 DP11 实例且虚拟机停止。以下命令使用 Bash，`SERIAL` 是已核对的目标序列号，`BUNDLE` 为第一步生成的 tar 路径。在空的应用私有缓存子目录内首次部署，同版本复测可跳过解包。

```bash
adb -s "$SERIAL" exec-in run-as org.openavm tar -C cache -xf - < "$BUNDLE"
base=$(adb -s "$SERIAL" shell pm path org.openavm | tr -d '\r' | sed -n 's/^package:\(.*\)\/base.apk$/\1/p')
test -n "$base" && adb -s "$SERIAL" shell run-as org.openavm "$base/lib/arm64/libopenavm_gfx_smoke.so"
```

探针的测试缓冲使用上游窗口样例和适配过的 `cb_handle` 布局。普通 Android 系统的 minigbm 与虚拟 DRM 目前只提供 CPU 线性缓冲。完整接入还要为真实窗口建立宿主颜色缓冲、生命周期和同步关系。优先对接 AOSP [Goldfish 分配器与 Mapper](https://android.googlesource.com/device/generic/goldfish/+/refs/heads/main/hals/gralloc/Android.bp) 并核对 Ranchu Composer 的编码器版本。当前 Cuttlefish 缓存内的 Ranchu Composer 与独立 EGL 有多份同名但摘要不同的库，不能混用。未验证完整桌面 GLES、Vulkan 或游戏帧率。
