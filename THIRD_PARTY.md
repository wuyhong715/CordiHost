# 随包组件

宿主与外部程序分开构建。对应源码和许可说明可从以下位置获取。

| 组件 | 获取方式与许可 |
| --- | --- |
| AndroidX、Kotlin、Gradle Wrapper | 由 Gradle 构建配置与锁定版本指定，主要为 Apache-2.0。Gradle Wrapper 使用官方发行包及 SHA-256 校验。 |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | MIT，Android 使用 API 与 Provider。Shizuku 管理器由用户单独安装。 |
| [xterm.js 与 fit 插件](https://github.com/xtermjs/xterm.js) | MIT，版本和完整性摘要见 [package-lock.json](web/package-lock.json)。许可证随 APK 放在 assets/terminal。 |
| [BusyBox](https://github.com/termux/termux-packages/tree/master/packages/busybox) | 使用 Termux 官方 Android 版本，独立进程，GPL-2.0。在打包时调整 SONAME 和运行时搜索路径以适配 APK 安装目录。校验值见 [termux-assets.json](scripts/termux-assets.json)，对应 [BusyBox 1.38.0 源码](https://busybox.net/downloads/busybox-1.38.0.tar.bz2)。 |
| [libandroid-selinux](https://github.com/termux/termux-packages/tree/master/packages/libandroid-selinux)、[PCRE2](https://github.com/termux/termux-packages/tree/master/packages/pcre2) | BusyBox 的原生依赖，同一仓库按 SHA-256 固定，分别遵循原项目许可。 |
| Debian GNU/Linux | 软件包清单写入 assets/guest/packages.txt。各软件包的版权说明保存在来宾系统 /usr/share/doc 中。源包可通过 [Debian Sources](https://sources.debian.org/) 或 [Debian Snapshot](https://snapshot.debian.org/) 按清单版本获取。 |
| Linux 内核 | 使用 Debian linux-image-arm64 的原版内核与模块，GPL-2.0，源码与打包配置见 [Debian Linux 源包](https://sources.debian.org/src/linux/)。 |

工作流中的 QEMU、Android SDK、NDK、GitHub Actions 和 Docker 用于构建、测试，不作为来宾程序分发。
