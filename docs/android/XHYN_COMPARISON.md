# XHYN IV 启动器、音频与天玑兼容对比

本次以 LibertyRecompAndroid `19d1267` 为基线。XHYN IV Test12 的完整源码检出在 `out/xhyn-iv-reference`，提交为 `025986d`。v442 Base English Test 2 的公开 Android 层检出在 `out/xhyn-test12`，提交为 `f2a3f60`。v442 Test 1 给既有 APK 加入启动器和局内菜单，Test 2 则在原有启动器上翻译界面、恢复 ISO/TU8 入口。公开的 v442 打包脚本依赖指定版本的基础 APK。两份发布的原生执行代码相同，因此 v442 的画面、性能和音频表现无法从新版启动器源码推导。 [Test12 源码](https://github.com/XHYN-PH/XHYN-IV-recomp/tree/025986db1a24aec73ebccc60aac4c235fd820da4) [v442 Android 层说明](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/0.9.24-xhyn-base-english-test2/os/android-stock/README.md)

| 项目 | XHYN Test12 | 当前实现及本次改动 |
| --- | --- | --- |
| 启动器 | 设置分类、搜索、说明、局内入口、手柄导航，区分即时和重启生效项。驱动包和故障报告也有独立入口。 | 沿用当前启动器的设置与日志流程。新增 Mali 540p 预设，并在启动前列出 GPU 缺少的 Vulkan 能力。 |
| 音频 | 默认开启恢复缓冲。欠载后从 2 块逐步增加到 6 块，稳定后回落。日志将空队列、恢复静音和生产间隔区分开。 | 保留批量转换、淡入淡出及较大的 AAudio 缓冲。恢复改按实际播放块计时，额外静音最多 6 块，Android 默认开启。每 10 秒记录 `empty_queue`、`refill_wait`、`guest_zero`，平台音频环欠载另看 SDL 的 `Audio playback underflow`。 |
| 管线 | 预热按预算分摊。先处理还没见过的着色器对及新的固定状态、顶点布局和附件组合。缓存保留已学习的配方，日志标出要求即时编译的慢管线。 | 已有配方回放、高频着色器启动预热、可调后台编译线程和卡顿环。首次游玩会遇到尚未学习的管线。 |
| 纹理与内存 | 纹理保留受设备内存预算约束。可选延长复用，有独立空闲额度，压力下可回收。准备阶段复用暂存和绑定结果，减少分配及重复查找。 | 已有准备绑定缓存和可选 CPU 解码纹理磁盘缓存。Mali 缺少 BC 纹理格式时走 CPU 解码，缓存命中可以省掉重复解码，上传体积仍取决于 GPU 实际使用的格式。 |
| 帧率与温控 | 显示刷新率请求跟随帧率上限。减少等待 GPU 时的空转，并提供 Android 性能提示、温控降级及回升。普通进入游戏避免开启重型采样。 | 有帧率上限、性能提示、温控和详细日志开关。本次 Mali 预设选择原生 540p、30 FPS、关闭抗锯齿、四分之一反射。 |

XHYN 公开发布记录没有给出持续帧率或音频耐久性的同机对照结果。 [Test12 版本记录与验证](https://github.com/XHYN-PH/XHYN-IV-recomp/releases/tag/0.5.9.3-xhyn-r2-test12) [XHYN 功能差异](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/main/docs/FORK-DIFFERENCES.md)

## 天玑兼容

Test12 的设备初始化仍要求 Vulkan 1.2 及 `shaderInt64`。常规 Mali / Immortalis 使用设备系统 Vulkan 驱动。旧固件上的 Vulkan 1.1 通过扩展启用描述符索引、缓冲区设备地址和动态渲染。缺少 `shaderInt64` 时，受支持的着色器操作使用两个 32 位整数表示地址。兼容层参考 ZMOD Liberty，并补充本项目时序着色器所用的 64 位乘法转换。查看 `files/last_launch.txt` 可确认 GPU、驱动和必需能力，实际要求见 [高级设置](ADVANCED.md#driver-selection-drivertxt)。 [Test12 设备检查](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/glue/rexglue-sdk-main/src/ui/vulkan/vulkan_device.cpp) [ZMOD 整数回退](https://github.com/prollynotzjay/ZMOD-Liberty/commit/00c7fc3bb6771827b0f87452cab3decedf5a9a71) [ZMOD Vulkan 1.1 扩展路径](https://github.com/prollynotzjay/ZMOD-Liberty/commit/5f15b361f024c8cfa7c8ba26deef629e48399c28)

### v9 设备路径复核

`DriverBridge` 负责选驱动，`last_launch.txt` 记录实际 GPU 与驱动能力。游戏实例继续请求引擎已支持的 Vulkan 1.3，逻辑设备根据物理设备报告的版本和特性启用对应功能。启动探针的实例版本用于读取设备能力。

| 实际设备能力 | v9 路径 |
| --- | --- |
| 支持 Vulkan 1.2 或 1.3 和 `shaderInt64` 的骁龙或天玑 | 按驱动版本使用现有渲染路径。满足队列和 timeline semaphore 条件时仍可分离离屏渲染队列。 |
| 支持 Vulkan 1.2 或 1.3，缺少 `shaderInt64` | 继续使用驱动版本，只对需要的着色器做整数转换。 |
| 旧固件报告 Vulkan 1.1，具有必需扩展和特性 | 通过扩展启用相关功能。高版本 SPIR-V 转为 1.3，离屏渲染走共用队列。 |
| 缺少必要扩展或硬件能力 | 启动报告列出缺项。 |

当前没有老天玑测试机，Vulkan 1.1 先保留离线核验状态。可先在现有骁龙上核对 v8/v9 同驱动、同分辨率的启动与画面，之后有老天玑时再补冷启动、出门、第一段驾车和前后台切换。

## 音频按故障环节验证

v9 的自适应恢复默认覆盖 Android，骁龙、天玑共用 [SDL 音频路径](../../glue/rexglue-sdk-main/src/audio/sdl/sdl_audio_driver.cpp)。保持目前的队列深度和低延迟模式设置，先用 v9 的 `audio_adaptive_rebuffer=true/false` 复测同一场景和输出设备。记录断声时间点，和同一时间段的帧间隔、管线等待及音频日志对齐。

| 观察到的证据 | 优先排查 |
| --- | --- |
| `empty_queue` 增长 | 游戏混音或生产线程来不及提交。对照提交间隔、调度及解码，检查是否和管线等待、场景加载或前后台切换同一时刻发生。 |
| `refill_wait` 增长 | 自适应策略正在插入恢复静音。比较恢复开关两组的重复短断次数与听感，避免只靠加深队列掩盖问题。 |
| 游戏队列有余量，SDL 出现 `Audio playback underflow` | 优先查 SDL/AAudio 输出环，记录实际回调请求、设备 burst 和错过的帧。用同一台手机的扬声器及蓝牙分别复测，缓冲调节看实际输出设备行为。 |
| 环境音或电台在固定片段短断，两类欠载都没有 | 对照 `guest_zero`、声音流和 XMA 循环边界。菜单或暂停期的零帧本身不能判定故障。 |

v10 补上了 XHYN 同类的 `max_producer_gap_ms` 和 AAudio 输出环欠载计数。接下来用这些统计定位复现时出问题的环节。v9 的恢复上限修复可减少恢复逻辑额外插入的静音，持续短断是否改善要由真机对照确认。

## 性能二次对齐与先后顺序

| 优先级 | XHYN Test12 可定位的差异 | 本项目的对齐方向 |
| --- | --- | --- |
| 1 | 帧录制前分配约 500 µs 软预算，优先尝试未见过的管线变体。签名包含着色器、固定状态与布局等，绘制仍使用精确的管线键。慢编译等待能定位到着色器和管线。 [帧录制实现](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/glue/rexglue-sdk-main/src/graphics/gta4_native/graphics_system.cpp#L30120-L30167) | 保留已有启动高频着色器预热和后台编译，先对齐游玩中的有限预算预准备。固定工作线程数，比较首次进街区的 `pso_wait`、长帧和首帧时间。 |
| 2 | 会话统计排除局内宿主菜单暂停边界，保存可回看的长帧记录。普通 Play 会关掉旧配置残留的重型采样。 [普通启动诊断策略](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/os/android/app/src/main/java/com/libertyrecomp/DebugLaunchOptions.java) | 复用本项目 16 条卡顿记录，补同一时间线及暂停边界过滤。保持 OSD 所需的轻量计数，通过诊断入口开启重型追踪。在每组 A/B 使用同样的采集级别。 |
| 3 | 请求和游戏帧率相匹配的显示模式，性能提示的目标时长也可随限帧变化。 [刷新率实现](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/os/android/app/src/main/java/com/libertyrecomp/DisplayRefresh.java) [性能提示实现](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/glue/rexglue-sdk-main/gta4-recomp/src/android/android_power.cpp) | 分开测显示节奏和 CPU 提示。先用 30 FPS 测基线，再针对设备支持的刷新率测 40 FPS。记录实际显示模式、P95/P99 帧间隔和温度。 |
| 4 | 延长空闲纹理保留是可选项，额外额度在多个 Vulkan heap 间共享，内存压力和分配恢复可跳过延长。 [空闲纹理预算实现](https://github.com/XHYN-PH/XHYN-IV-recomp/blob/025986db1a24aec73ebccc60aac4c235fd820da4/glue/rexglue-sdk-main/src/graphics/gta4_native/graphics_system.cpp#L20903-L20952) | 现有实现已有内存预算、分帧回收和解码磁盘缓存。先采集重复路段的淘汰、重新解码、上传与峰值内存，证实重复加载占长帧后再对齐延长保留。 |

音频复现和性能测试可以并行开展。性能对比先用现有骁龙的相同存档、路线、画质、帧率上限和驱动，分别记录首次进街区及暖缓存回跑。画质会影响负载，Mali 540p 预设只用于各自设备的试玩起点。

## 核验记录

| 证据 | 已确认的结果 |
| --- | --- |
| v9 APK，版本码 110 | arm64 NDK、728 处钩子检查、16 项 JNI 导出、Gradle 离线打包、V2 签名、16 KiB ZIP 对齐和 12 个包内原生库比对通过。SHA-256 `0A2956C52E66780281876C21950402CF0A63A0837B2D50FABFFCF33E34BD2FCF` 本轮重新核对一致。 |
| 着色器离线日志 `out/build/qa-xhyn-compat/shader-check-full.log` | 从 2,062 个原版变体与生成变体去重后，共 2,151 个执行整数回退、3 个仅转换版本并通过 Vulkan 1.1 的验证。另有 11 个模块无需转换。 |
| 本轮重跑 `audio-rebuffer.exe` | 通过递增、回落、小队列和大回调请求测试。包含 32 块请求时额外恢复静音上限的断言。 |
| 既有骁龙 v5 日志 `out/build/qa-touch/v5_opt1_clean_logcat.txt` | 3 个管线 worker、128 项启动预热耗时 21 ms。进入稳定播放后连续三个约 10 秒窗口中 `silent=0 guest_zero=0 queued=48`，启动阶段另有两个窗口出现较多 guest 零帧。该记录来自 v5 的短时联测，适用于复用测试场景与配置。 |
| v9 真机 | 此轮记录为代码、产物和主机测试核验。新旧天玑实机及跨处理器的长时间音频稳定性仍待实测。 |

## v10 分步实现与核验

1. **音频统计。** SDL 运行时按约 10 秒汇总 `producer_gap_samples`、`max_producer_gap_ms` 与 `submit_errors`。间隔从实际播放期间的相邻游戏提交计算，暂停时重置计时基线。AAudio 的 `output_underruns` 与 `output_missed_frames` 来自 SDL 输出环，未提供输出环计数的后端报告 `-1`。CMake 在构建目录生成带计数的 SDL 源文件。NDK 的 `SDL3-shared` 和 `rexruntime` 已编译链接，核对了两库的计数器和日志字段，音频恢复主机测试重跑通过。实际机型的音频数据待采集。
2. **帧内管线预准备。** 功能在流水录制线程开始录制时运行，从首段到后段交错抽样。最多探查 256 个位置、尝试准备 8 个不同变体，并在每次尝试前检查 500 µs 软预算。复用现有后台编译器和精确管线键，只探查已存在的附件。已就绪的变体按调度签名去重，真正的 draw 仍查找精确管线。使用「画面与运行设置 → 帧内管线预准备（测试）」或 `gta4_native_pipeline_lookahead=true` 开启，默认为关。Verbose info 日志每约 10 秒输出 `pipeline lookahead` 的尝试数、就绪数和耗时。主机测试通过了抽样分布、预算截止、重复候选和未就绪重试，GPU 插件、启动预热和后台编译池回归通过。
3. **v10 APK。** `out/build/qa-xhyn-v10/Liberty-xhyn-tuning-v10.apk`，版本码 111，SHA-256 `E562ED5764681B015F947291FC1CA18F1FD97CE8F56AF65B2162733633138B8F`。离线 Gradle、V2 签名及与 v9 同签名证书、16 KiB ZIP 对齐、ZIP CRC、12 个包内原生库比对通过。包内 Vulkan 代理、驱动包、时序着色器和默认启动参数与 v9 逐字节一致。ADB 未连接，待真机记录短断、长帧和管线等待的 A/B 结果。
