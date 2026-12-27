# 随包组件

宿主与外部程序分开构建。对应源码和许可说明可从以下位置获取。

| 组件 | 获取方式与许可 |
| --- | --- |
| AndroidX、Kotlin、Gradle Wrapper | 由 Gradle 构建配置与锁定版本指定，主要为 Apache-2.0。Gradle Wrapper 使用官方发行包及 SHA-256 校验。 |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | MIT，Android 使用 API 与 Provider。Shizuku 管理器由用户单独安装。 |
| [xterm.js 与 fit 插件](https://github.com/xtermjs/xterm.js) | MIT，版本和完整性摘要见 [package-lock.json](web/package-lock.json)。许可证随 APK 放在 assets/terminal。 |
| [BusyBox](https://github.com/termux/termux-packages/tree/master/packages/busybox) | 使用 Termux 官方 Android 版本，独立进程，GPL-2.0。在打包时调整 SONAME 和运行时搜索路径以适配 APK 安装目录。校验值见 [termux-assets.json](scripts/termux-assets.json)，对应 [BusyBox 1.38.0 源码](https://busybox.net/downloads/busybox-1.38.0.tar.bz2)。 |
| [Git](https://git-scm.com/)、[curl](https://curl.se/)、[ripgrep](https://github.com/BurntSushi/ripgrep) | 使用 Termux 官方构建，均作为独立进程运行。Git 使用 GPL-2.0，curl 使用 curl 许可证，ripgrep 使用 MIT 或 Unlicense。 |
| 兼容终端的库与证书 | 包括 libandroid-selinux、PCRE2、libcurl、libiconv、nghttp2、nghttp3、ngtcp2、libssh2、OpenSSL、zlib、zstd 和 CA 证书。归档、版本和 SHA-256 见 [termux-assets.json](scripts/termux-assets.json)。APK 的 `assets/terminal/licenses/` 保留各包的许可声明。源码、配置和补丁见 [Termux 打包仓库](https://github.com/termux/termux-packages/tree/master/packages)。[适配脚本](scripts/android-tools.py) 记录库文件改名和查找路径调整。 |
| [QEMU 11.1.4](https://download.qemu.org/qemu-11.1.4.tar.xz) | 软件模拟使用 Termux 的 `qemu-system-aarch64-headless`，作为独立应用进程运行，GPL-2.0。APK 内文件名为 `libcordiqemu.so`，许可证位于 `assets/terminal/licenses/qemu-GPL-2.0.txt`。[对应构建脚本和 Android 补丁](https://github.com/termux/termux-packages/tree/1a8bab60b7c0b9ec9fcecefd9f7f5d452af85f36/packages/qemu-system-x86-64-headless) 包含多个模拟目标，其中包括 AArch64。 |
| QEMU 动态库 | 随包提供实际加载需要的库，包括 GLib、Pixman、libfdt、GnuTLS、GStreamer、PulseAudio 等。每个架构均从[锁定清单](scripts/termux-assets.json)逐包校验。对应[软件包源码地址及补丁](https://github.com/termux/termux-packages/tree/6f33d420d7071d3ae03abe24ceaba20b5535b69d/packages)和版权说明可按包名查询。附带运行时依赖不代表开启音频或远程桌面服务。 |
| Debian GNU/Linux | 软件包清单写入 assets/guest/packages.txt。各软件包的版权说明保存在来宾系统 /usr/share/doc 中。源包可通过 [Debian Sources](https://sources.debian.org/) 或 [Debian Snapshot](https://snapshot.debian.org/) 按清单版本获取。 |
| [libxcb](https://sources.debian.org/src/libxcb/) 和 [libjpeg-turbo](https://sources.debian.org/src/libjpeg-turbo/) | 来宾内的 [X11 抓图模块](guest/capture.c) 动态链接 Debian 提供的 libxcb、libxcb-shm 和 libturbojpeg。对应版本和许可见来宾的包清单与各包 copyright 文件。 |
| Linux 内核 | 使用 Debian linux-image-arm64 的原版内核与模块，GPL-2.0，源码与打包配置见 [Debian Linux 源包](https://sources.debian.org/src/linux/)。 |
| [HevSocks5Tunnel 2.21.0](https://github.com/heiher/hev-socks5-tunnel/tree/2.21.0) | MIT，使用上游静态 ARM64 Linux 可执行文件。构建时核对固定 SHA-256，[许可](guest/hev-socks5-tunnel.LICENSE)保存在来宾系统。仅在 Debian 内提供 TUN 转换。 |

软件模拟从随包的 Linux 内核和 initramfs 直接引导，无需额外分发 `qemu-common` 中其他架构的固件。宿主测试另用 GitHub Actions 运行器中的 QEMU，Android SDK、NDK 和 Docker 用于构建或验证。

清单更新时，使用 [Termux 自动构建公钥](https://github.com/termux/termux-packages/blob/6f33d420d7071d3ae03abe24ceaba20b5535b69d/packages/termux-keyring/termux-autobuilds.gpg)核对 `termux-main/dists/stable/InRelease`，再按 SHA-256 核对两个架构的 Packages 和 Contents 索引。此次签名密钥指纹为 `CC72CF8BA7DBFA0182877D045A897D96E57CF20C`。工作流只接受清单内的 SHA-256，并在打包后再次检查 QEMU 的整条动态链接依赖链及 16 KiB 对齐。
