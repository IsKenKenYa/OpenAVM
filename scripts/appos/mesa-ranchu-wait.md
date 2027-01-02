# 可选的 Mesa Ranchu Vulkan 驱动

启用本构建选项后，Guest 仅在 Vulkan 和 ASG 均已协商时加载替代 HAL。管道传输继续使用原版 Goldfish Vulkan 驱动。原版 50 个文件必须全部通过验证，包括原版驱动。没有可用的 Vulkan 包时仍按既有策略使用经核验的 GLES 包。

## 代码和等待策略

[上游 Mesa](https://android.googlesource.com/platform/external/mesa3d/+/3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d/) 固定在 `3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d`。仅修改 `src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp`，沿用 Copyright 2020 Google 和 MIT 许可。[宿主改动](gfx-asg.patch)基于 Apache-2.0 的 gfxstream。两侧复用 AEMU 已有的单生产者、单消费者回复环，无新增协议字段。

- 对短回复先按上游方式最多让出调度 4096 次。直接休眠会在密集 Vulkan 同步调用中产生大量调度开销。超过预算后每次最多请求等待 2 ms，醒来重新检查数据、退出及错误状态。实际唤醒可能受调度延迟影响。
- Linux 上双方共享同一个 memfd。空环时以读游标作为写游标的预期值执行共享 `FUTEX_WAIT`，若在进入等待前已发布数据，内核立即返回。宿主在每一段数据发布后 `FUTEX_WAKE`，避免长回复塞满环。旧宿主没有唤醒时依靠超时重查。不支持共享 futex 时使用 AEMU 环等待。
- 零长度读取立即完成。保留已有数据和错误同时到达时的错误语义。对端退出或报错时退出待发送和待接收循环。

## 准备驱动

从固定提交的干净源码根目录应用补丁。用绝对路径指定本仓库。

```bash
patch --batch --forward --fuzz=0 -p1 < "$OPENAVM/scripts/appos/mesa-ranchu-wait.patch"
```

已验证的交叉构建使用 Mesa 26.3.0-devel、[Android gfxstream b09afb62](https://android.googlesource.com/platform/hardware/google/gfxstream/+/b09afb626f0c336eb2b239564e72ba659c57b794/)、NDK r30、`aarch64-linux-android35`、平台 C++ ABI、Meson 1.10.2 和 Ninja 1.13.2。已有相同配置的构建树只需更新 AddressSpaceStream 对象、对应归档并重链接 HAL。保留链接图及真实输入的许可清单。不得将 LLNDK 接口桩打包到运行环境。

仓库接收外部构建产物。默认构建无需完整 Mesa 树。启用时将两个文件放在同一个受信任目录。

- `vulkan.ranchu.so` 应为 AArch64 共享库，LOAD 对齐至少 16 KiB，SONAME 同文件名，导出全局对象 `HMI`。必须依赖 `libOpenglCodecCommon.so`，其余依赖限于 [goldfish-stage.py](goldfish-stage.py) 中允许的系统库和已验证的 Goldfish 库。拒绝与原版驱动哈希相同的文件。
- `NOTICE.txt` 需要列出实际链接组件的许可和署名。两个文件均为非空普通文件，各不超过 16 MiB。构建脚本只检查通知文件的结构，打包者仍需核对许可内容。

在仓库根目录启用运行时构建。宿主也需应用本版本的 gfxstream 补丁。

```bash
export OPENAVM_RANCHU_VULKAN=/path/to/verified-hal
export APPOS_READELF=/path/to/llvm-readelf
bash scripts/build-appos-runtime.sh
```

[暂存脚本](egl-stage.py)校验后生成 `mesa.ranchu` 与 `ASG_VULKAN`。通知随 APK 放入 `assets/appos/ranchu-vulkan-NOTICE.txt`。取消该环境变量后重新生成运行时即可恢复原版驱动选择。

## 验证

使用未打补丁的固定源码树运行对照测试。测试器核验 10 个源码文件，在临时目录分别编译原版和修订版。覆盖分段读、零长度、无通知写入、空闲 CPU、唤醒、对端退出和错误。原版负例可能有意触发超时。

```bash
MESA_SRC=/path/to/pristine/mesa python3 scripts/appos/mesa-ranchu-wait-test.py
python3 scripts/appos/egl-stage-test.py -v
```

真机需另外核对实际映射的 HAL、`vulkan`、`asg`、`mesa` 和 `gralloc_pair`，以及应用绘制、动态效果和退出。等待测试不能代替桌面性能或长期稳定性验证。
