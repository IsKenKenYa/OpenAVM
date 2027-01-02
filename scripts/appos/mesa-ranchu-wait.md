# Mesa Ranchu Vulkan 等待补丁（可选 ASG HAL）

`mesa-ranchu-wait.patch` 只修改 AOSP `external/mesa3d` 的
`src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp`，降低 Guest
Vulkan 在 ASG 环形缓冲等待回复时的 CPU 占用。它是可选候选，不替代既有
Goldfish 50 文件校验和 GLES 回退路径。

## 上游来源与许可

- 上游：[AOSP external/mesa3d](https://android.googlesource.com/platform/external/mesa3d/+/3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d)，
  固定提交 `3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d`。
- 文件头为 `Copyright 2020 Google` / `SPDX-License-Identifier: MIT`；补丁沿用
  MIT 声明和上游署名。Mesa 主体为 MIT，个别文件有其他许可；实际打包的
  `vulkan.ranchu.so` 及其全部链接组件的 NOTICE 必须按真实构建和链接清单核对，
  不能只复制本文件或伪造 NOTICE。
- 建议在共享 `THIRD_PARTY.md` 单列：Mesa guest Vulkan HAL / 本补丁，MIT，
  Copyright 2020 Google，固定提交 `3881e3b`；随调试包分发实际 HAL 时附实际
  NOTICE。测试源码和运行器为 OpenAVM 自有 AGPL-3.0-only。

## 补丁内容

- 空 ring 时改用 Mesa 自带 `ring_buffer_wait_read(..., 1, kWaitTimeoutUs)`，
  每个 50 ms 有界切片后重新检查 `in_error` 与 `host_state`；不再执行最多约
  5000 万次的 `ring_buffer_yield()` + `backoff()`，也不引入无唤醒的永久阻塞。
- 空 ring 时检查 `ring_config->in_error` 和 `host_state`：`EXIT` 返回 EOF（0），
  `ERROR` 或 `in_error` 返回错误（-1）。`isInError()` 使用原子读取。
- `ensureType1Finished()`、`ensureType3Finished()`、`writeFully()`、
  `writeFullyAsync()` 和 `type1Write()` 的等待/写入循环同样在 host EXIT/ERROR
  时退出，避免 `to_host` 环非空时仍自旋；等待环满时使用上游 yield/backoff。
- `readFully()` 把 `actual == 0` 改为 `actual <= 0`，负值错误立即返回 NULL。
- `trySize == 0` 直接返回 0，避免零长度读取在空 ring 上自旋。
- 保留原版“读到已发布数据后若已进入错误态则返回错误”的语义，未改变协议或
  正常回复的字节内容。

## 构建候选 HAL

需要完整 AOSP `external/mesa3d` 源码和 Soong 环境（本机当前没有，见下方缺失清单）：

```bash
cd /path/to/aosp
patch --batch --forward --fuzz=0 -p1 -d external/mesa3d \
  < /path/to/openavm/scripts/appos/mesa-ranchu-wait.patch
m vulkan.ranchu
```

产出 `vulkan.ranchu.so`（SONAME `vulkan.ranchu.so`）。不要将 LLNDK 桩、私有镜像、
设备记录或完整 Mesa 源码树放进 `openavm/` 或运行包；运行时依赖由 Guest 系统库
和已校验的 Goldfish 50 文件提供。保留该次构建的链接 map 和实际链接组件许可
清单（例如 `logs/licensing.tsv`），以核对 NEEDED、SONAME、`HMI` 和 NOTICE。

将候选构建放到本机任意可信目录，目录内至少包含：

- `vulkan.ranchu.so`：AArch64、LOAD 对齐不小于 16 KiB、SONAME 为
  `vulkan.ranchu.so`、导出 `OBJECT GLOBAL DEFAULT` 的 `HMI`、NEEDED 仅允许
  `goldfish-stage.py` 的 SYSTEM 集合加 Goldfish 50 文件中除自身外的 `.so`
  库（拒绝 XML、可执行文件、NOTICE 和自依赖），且必须包含
  `libOpenglCodecCommon.so`；SHA-256 不得等于库存 `vulkan.ranchu.so`；
  文件大小 0 < size ≤ 16 MiB。
- `NOTICE.txt`：非空、普通有界文件，包含该实际构建全部链接组件的许可。

暂存和构建：

```bash
export OPENAVM_RANCHU_VULKAN=/path/to/mesa-ranchu-guest75-candidate
export APPOS_READELF=/path/to/llvm-readelf
bash scripts/build-appos-runtime.sh
```

`egl-stage.py` 校验通过后写入 `mesa.ranchu` 与 `ASG_VULKAN`；
`build-appos-runtime.sh` 把 `NOTICE.txt` 复制为 `ranchu-vulkan-NOTICE.txt`。
`openavm_egl.rs` 仍先完整验证库存 Goldfish 50 文件（Vulkan profile），并仅在
`goldfish_vulkan()` 与 `goldfish_asg()` 均为真（ASG+Vulkan 协商、4 KiB 页、
驱动验证通过）且 `ASG_VULKAN` 存在时选用 Mesa HAL；无 HAL、pipe、GLES、缓存
缺失或校验失败均沿用原库存路径。`OPENAVM_RANCHU_GRALLOC` 是独立的可选 gralloc
配套，不与 Mesa HAL 混用来源。

## 测试

```bash
MESA_SRC=/path/to/aosp/external/mesa3d \
  python3 scripts/appos/mesa-ranchu-wait-test.py
python3 scripts/appos/egl-stage-test.py \
  StageTests.test_asg_driver_requires_its_own_notice_abi_and_vendor_dependencies -v
python3 scripts/appos/egl-stage-test.py -v
```

运行器先核对 10 个固定提交文件的 SHA-256（若 `MESA_SRC` 是 git 树还核对
HEAD），再只在临时目录复制并应用补丁，编译原版与等待版 `AddressSpaceStream`，覆盖：
部分回复、零长度读、`data-then-error`、空闲 CPU、唤醒延迟、`in_error`/
`host_state` 错误与 EOF 阻塞退出、`readFully` 部分回复后错误/EOF，以及
`to_host`/`to_host_large_xfer` 环非空时的 host EXIT/ERROR 退出。原版预期在
阻塞错误、`to_host` 退出和零长度读上超时，等待版必须退出并通过。可用 NDK 将
同一测试源码交叉编译为 ARM64 后推送 `/data/local/tmp` 做设备微测，测完删除临时文件。

2027-01-02 实测（宿主 macOS arm64；iQOO V2417A / PD2417，Android 16，aarch64；
以下为微基准，原始输出不入库，不替代三轮整机验收）：

- 宿主 300 ms 空闲：原版 286.08 ms CPU；等待版 12.50 ms（4.4%）。
- iQOO 300 ms 空闲（当前补丁重编）：原版 288.67 ms CPU；等待版 3 轮
  15.69 / 18.04 / 15.08 ms（5.2%–6.2%），唤醒延迟 0.75 / 2.11 / 2.24 ms
  （原版 0.01 ms）。
- 等待版错误/EOF 阻塞退出约 23.9–35.8 ms，`to_host` 环退出约 0.6–1.0 ms；
  原版在 800 ms 测试上限内不退出。
- 等待版部分回复、`readFully` 分段回复、零长度读、`to_host` 退出全部通过；
  `data-then-error` 与原版一样返回错误。

以上是 `AddressSpaceStream` 微基准，不是六场景整机验收，不能代替 P95/P99、
吞吐、应用数据和 ANR/崩溃检查。Mesa 校验用例覆盖缺 NOTICE、空 NOTICE、非 ARM64、
错误 SONAME、HMI 未定义、LOAD < 16 KiB、缺少 `libOpenglCodecCommon.so`、多余
依赖（含非库文件与自依赖）、无效 ranchu 时不残留 `mesa.ranchu`，并验证正例写入
`ASG_VULKAN` 且不泄露构建路径；另验证未提供 Mesa 时保留库存 Vulkan profile。
本机完整 `egl-stage-test.py` 共 24 项，新增 Mesa/无 Mesa/失败残留用例通过，仍有
12 个既有错误，原因是 gitignored 的 Debug probe 资产（`probes/swiftshader`、
`probes/allocator`、`probes/mapper`、`minigbm`、`licenses` 等）未生成；这些不是
本补丁引入，但需补齐资产后才能宣称全量通过。

## 当前缺失输入与未验证项

- 本机不存在 `target/mesa-ranchu-guest75/`（全盘未找到）：缺 `clean-original`、
  `clean-wait`、`wait/response-wait.patch`、`clean.py`、`logs/licensing.tsv`、
  链接 map。
- 本机没有完整 AOSP `external/mesa3d` 源码树和 Soong 构建环境，无法构建候选
  `vulkan.ranchu.so`，也无法生成真实 NOTICE 与链接清单。
- 缺 `target/appos/AppOS-534fd482ab53791365a2f51b476595e8cfcac381.tar.gz` 等
  AppOS/Goldfish 运行时缓存，无法构建并安装带候选 HAL 的调试 AppOS；因此
  原版/候选同机交替各 3 轮、实际加载驱动哈希、六项输出、应用数据、无新增
  ANR/崩溃/ASG 错误、CPU/延迟/P95/P99/吞吐对比均待验。

## 回退

未设置 `OPENAVM_RANCHU_VULKAN` 时不会嵌入候选 HAL，Guest 沿用库存 Goldfish/
GLES 路径。需要完全回退时，反向应用本目录 `mesa-ranchu-wait.patch` 和五个文件
的未提交 diff，并删除新增的 `mesa-ranchu-wait*` 文件；不要执行 `git reset`、
`git clean` 或全量重编。
