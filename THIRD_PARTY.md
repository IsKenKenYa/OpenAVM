# 第三方开源组件与许可证登记

本仓主代码遵循 Apache-2.0 许可证。以下列出本仓直接依赖或作为公开标准规范参考的上游开源生态及许可证归属：

| 组件 / 规范 | 许可证 | 使用方式 |
| --- | --- | --- |
| Android Open Source Project (AOSP) AVF / Cuttlefish / VINTF / `include/lmkd.h` | Apache-2.0 | 遵循公开标准接口与虚拟设备架构规范 |
| `google/gfxstream` | Apache-2.0 | GPU 命令流协议与移动驱动兼容规范参考 |
| `magma-gpu/rutabaga_gfx` (Kumquat / Broccolini) | BSD-3-Clause / MIT | UDS GPU 路由与进程隔离渲染架构参考 |
| `erofs/erofs-utils` (`liberofs`) | MIT（`liberofs` 双许可 GPL-2.0+ OR MIT） | 按 MIT 许可路径遵循 EROFS 超级块格式与 `mkfs.erofs` 构建规范 |
| `serde` / `serde_json` / `sha2` / `crc32fast` / `thiserror` / `jni` | MIT OR Apache-2.0 | Rust 工作区直接依赖 |
| AndroidX / Jetpack Compose / Material 3 / Kotlin Coroutines | Apache-2.0 | Android 宿主应用直接依赖 |
