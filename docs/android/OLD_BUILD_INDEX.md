# 旧 Android 测试包代码索引

本记录用于保留旧测试版本的代码和包标识。功能持续演进，不能假定当前源码或其他 APK 与这些历史包逐字节一致。实际真机验证范围见仓库根目录的本地 AGENTS.md 和各 qa 目录的日志。

## 代码位置

- 触控布局、编辑器与性能（v2–v8）：提交 `19d1267`，后续改动 `fec124e`；`glue/rexglue-sdk-main/gta4-recomp/src/input/`、`os/android/app/src/main/java/com/libertyrecomp/TouchEditorActivity.java`。
- XHYN 兼容、管线调度、天玑驱动和 GPU 监测（v9–v12）：`fec124e`、`19d1267`；`glue/rexglue-sdk-main/src/graphics/gta4_native/`、`glue/rexglue-sdk-main/src/ui/vulkan/`、`os/android/app/src/main/java/com/libertyrecomp/GpuWatchdog.java`。
- 诱惑任务 Bink 分配修复（v14）：提交 `f40f038`；`glue/rexglue-sdk-main/gta4-recomp/src/android/android_bink_alloc.cpp`。
- 资料片直启、台球触控、音频调度（v16）：`fec124e`；`glue/rexglue-sdk-main/gta4-recomp/src/gta4_frontend_hooks.cpp`、`glue/rexglue-sdk-main/gta4-recomp/src/input/liberty_touch_overlay.cpp`、`glue/rexglue-sdk-main/src/audio/android_audio_thread.cpp`。

旧包主要为未提交工作区构建；列出的提交提供相关代码追溯，不代表可以从该提交精确重现旧 APK。原始日志、测试脚本、设备备份及诊断专用 APK 保留。

## 已清理的旧 APK

路径均相对 `out/build/`，SHA-256 在清理前计算。

| 文件 | 字节 | SHA-256 |
|---|---:|---|
| `qa-touch/Liberty-touch.apk` | 94706656 | `e18d8f5959f061072b886213c91cf4a1d246041039cd056e62322bfaf70f485c` |
| `qa-touch/Liberty-touch-v2.apk` | 94714596 | `930260432b8d776b1315c76b701129c42aee0cd7139d43068819478be6700e7a` |
| `qa-touch/Liberty-touch-v3.apk` | 94728736 | `964eef86dc721d5907b4394381ad9201cfcc72effd66fd59a28130bd00098e81` |
| `qa-touch/Liberty-touch-v4.apk` | 94753712 | `9f2940c5c79e106e0f6a8a98b0b15457dcd6d73d959fc387ab52fc3f24b6649f` |
| `qa-touch/Liberty-perf-v5.apk` | 94776448 | `25d6458a0d4eaa6fa74ac8c0d14f28a1f2d27e1bb898e2924c83c962ff904bf6` |
| `qa-touch/Liberty-touch-v6.apk` | 94797816 | `71ffff4ecb704233cd33a5155bac23912ca3706a4688f80e225b4483a9739433` |
| `qa-touch/Liberty-xhyn-touch-v7.apk` | 94853228 | `8f31a8fc97b047b804a95ae99fca36c55a64d1457ba48474ae149f5b1d0ae904` |
| `qa-touch/Liberty-xhyn-touch-v8.apk` | 94908564 | `dcf3f0d791db8988683a0d4aa1313889749611d49e12df96fd09ebd21f9e1bbd` |
| `qa-xhyn-compat/Liberty-xhyn-compat-v9.apk` | 94931336 | `0a2956c52e66780281876c21950402cf0a63a0837b2d50fabffcf33e34bd2fcf` |
| `qa-xhyn-v10/Liberty-xhyn-tuning-v10.apk` | 94938032 | `e562ed5764681b015f947291fc1ca18f1fd97ce8f56af65b2162733633138b8f` |
| `qa-pool-dimensity/Liberty-xhyn-dimensity-v11.apk` | 94938964 | `58e9050ff89b789ae06d6e1d1269a0d99556d16b2b8486b1905023cf03be8707` |
| `qa-gpu-watchdog/Liberty-xhyn-v12.apk` | 94946564 | `1d792ce85ace42b8555a178f1df955b81c4b62ccab55ee4c2f8c3c88315ae456` |
| `qa-lure-fix/Liberty-Lure-Fix-v14.apk` | 94947040 | `2a2e7e5a3e2815d2d264d0d1bd2792511196032c24b06957e380e3d4aaa09453` |
| `qa-episode-pool-audio/Liberty-Pool-DLC-Audio-v16.apk` | 94963624 | `d8594feed4e98f30a0405df4df47556bff3ae369e65ad737a5a3951e0f59f7ed` |
