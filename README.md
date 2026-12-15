# LibertyRecompAndroid · GTA IV 安卓汉化与音频优化

本项目 Fork 自 [vaduur/LibertyRecompAndroid](https://github.com/vaduur/LibertyRecompAndroid)，由 [froz3ncore](https://github.com/froz3ncore) 维护。上游将 Xbox 360 版《侠盗猎车手 IV》移植到 Android。本分支主要负责**在渲染阶段注入中文**，并针对高通平台改善音频播放。

## 汉化署名

| 工作 | 来源 |
| --- | --- |
| GTA IV 汉化文本 | **GTA4 无名汉化组** |
| Xbox 360 版汉化修缮 | **[一串猫](https://space.bilibili.com/147160348)**，感谢其对 Xbox 360 版汉化的修缮工作 |
| Android 渲染注入与适配 | 本分支负责文本匹配、中文字形图集、排版和手柄按键提示 |

运行时，游戏仍使用美版原始文件。本分支在绘制文本时匹配已有译文，从字体图集中取出相应字形，和英文、数字、按键图标一起绘制。中文资源包在本地生成，可在启动器中开关。

## 项目目标与进展

| 目标 | 当前进展 |
| --- | --- |
| 解决高通 8XX 平台的音频断音 | 已调整音频队列和预缓冲。在骁龙 8s Gen 4 上，主声音断音明显改善。环境音偶发中断及蓝牙音画延迟仍需测试。 |
| 支持中文 | 暂停菜单、简报和部分游戏提示已在真机显示。剧情字幕仍有漏译，标点和换行仍在调整。 |
| 内置修改器 | 已实现单机内置悬浮修改器（玩家/载具/世界/传送/设置五标签页，默认关闭，联机自动禁用，支持本体与双 DLC）。 |
| 支持 DLC | 已打通 TLAD 与 TBoGT 安装及双字节文字适配；支持从启动器直接扫描/检验 ISO、STFS 与 GOD 包。 |

## 构建和使用

1. 阅读 [Android 构建指南](docs/android/BUILDING.md)，准备 Android SDK、NDK、JDK 和编译工具。基础构建无需游戏文件。
2. 如需中文，在原生构建前按照 [中文资源打包说明](docs/android/BUILDING.md#full-chinese-pack) 从自备文件生成资源包。
3. 按照 [安装指南](docs/android/INSTALL.md) 安装游戏。请自行准备兼容的 Xbox 360 美版游戏及 TU8 更新。
4. 包含中文资源的构建会在 **Graphics settings** 显示 **中文全量（试验）**。勾选并保存后重新启动游戏即可。

本分支发布的是源码和工具，不随附游戏镜像、TU8、DLC、原始汉化文本或生成的汉化包。请勿将含有本地游戏或汉化资源的 APK 上传到仓库或 Releases。

## 上游与许可

- [Android 上游原始说明及完整致谢](README_ANDROID.md) · [Liberty Recompiled](https://github.com/OZORDI/LibertyRecomp) · [ReXGlue SDK](https://github.com/rexglue/rexglue-sdk)
- [Android 高级设置](docs/android/ADVANCED.md) · [移植说明](docs/android/PORTING.md) · [许可证](COPYING)

本项目为非官方社区项目，与 Rockstar Games 或 Take-Two Interactive 无隶属关系。游戏和汉化内容的权利归各自权利人所有。
