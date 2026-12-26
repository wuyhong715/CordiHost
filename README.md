# CordiHost

[![Android 和 Debian 验证](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml/badge.svg)](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml)

CordiHost 是独立开发的 Android 图形 Linux 宿主。手机端负责权限、虚拟机、终端和显示。Agent 作为普通 Linux 程序运行，通过内置的 `cordi` 命令或 MCP stdio 调用手机能力。宿主不绑定模型服务，也不预装特定 Agent。

<p align="center">
  <a href="docs/workspace.webp"><img src="docs/workspace.webp" width="14%" alt="没有安装 Shizuku 时的本机工作区"></a>
  <a href="docs/terminal.webp"><img src="docs/terminal.webp" width="14%" alt="ARM64 Debian 终端和中文文件"></a>
  <a href="docs/desktop.webp"><img src="docs/desktop.webp" width="69%" alt="横屏模式下的 IceWM 和 XTerm"></a>
</p>

以上是 Android 15 模拟器截图，点图可放大。终端和桌面连接到 QEMU 上运行的 ARM64 Debian，真机 AVF 支持情况仍需在设备上验证。

## 第一次使用

1. 从 [GitHub Actions](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml) 中选择一次成功运行，在 Artifacts 下载 `CordiHost-debug`。解压后安装 `CordiHost.apk`。目前提供调试签名测试包。**不同运行的签名可能不同。换包前先导出本机 HOME 与 Debian 的重要文件。**
2. 如需独立 Linux 内核，先安装并启动 [Shizuku](https://shizuku.rikka.app/zh-hans/guide/setup/)。CordiHost 首次在前台连接到运行中的 Shizuku 时会自动申请一次授权。确认弹窗后会检测系统权限和 AVF。拒绝后可手动重试，禁止再次询问时可在 Shizuku 的应用管理里恢复。
3. 在工作区选择运行方式。默认的「自动」优先尝试 AVF。若环境不满足条件，或来宾握手前启动失败，会显示原因并提供本机终端。选择「仅 AVF」会保留失败信息并停止。运行中断不会把未发送的命令转给本机。
4. 进入 Debian 后可点右上角的显示器图标启动图形桌面。轻触为左键，长按为右键，双指缩放和平移。桌面输入栏支持英文，终端支持 UTF-8。返回终端后图形应用保持运行。
5. 终端顶栏的文件夹图标可导入和导出文件。要把项目目录交给 Agent，在底栏点连接图标进入「Agent 与目录」。Debian 和本机各有独立的 `~/Share`。
6. 使用停止按钮结束会话。虚拟机会先请求来宾关机，超过 10 秒才显示强制停止的选项。强制停止可能损坏磁盘。

| 项目 | 自托管 AVF | 本机兼容终端 |
| --- | --- | --- |
| 条件 | Android 15+、ARM64 内核、允许自定义非保护虚拟机、Shizuku v13+ | Android 9+、ARM64 或 x86_64、较新的 Android System WebView |
| 系统 | Debian 13、独立 Linux 内核、可写 ext4 | 共享 Android 内核，应用 UID 下运行 Android 版 BusyBox 与原生 PTY |
| 终端 | Bash、Git、Python 3、venv、APT、SSH 客户端、rsync、tmux、C/C++ 构建工具 | ash、Git、curl、ripgrep、vi、awk、tar 等工具，BusyBox 加载失败时改用系统 Shell，也可打开已安装的 Termux 和 Termux:X11 |
| 桌面 | 按需启动 Xvfb、IceWM、XTerm，1024 × 640，软件渲染 | 内置终端不提供图形服务器 |
| 存储 | 默认 16 GiB 稀疏盘，按写入分配手机空间 | 应用私有 HOME，卸载即删除 |
| 权限 | 通过经用户授权的 Shizuku UserService 调用系统 vm | 无需 Shizuku、Root 或 ADB |

## 资源和网络

<p align="center">
  <a href="docs/resources.webp"><img src="docs/resources.webp" width="23%" alt="内存、处理器、稀疏盘和网络设置"></a>
  <a href="docs/folders.webp"><img src="docs/folders.webp" width="23%" alt="会话开关和系统授权的手机目录"></a>
  <a href="docs/preview.webp"><img src="docs/preview.webp" width="23%" alt="将来宾的 8765 端口映射到手机本机的 18765"></a>
  <a href="docs/browser.webp"><img src="docs/browser.webp" width="23%" alt="独立测试应用的 WebView 显示 Debian 提供的网页"></a>
</p>

停止会话后，从工作区右上角进入「环境设置」。以下配置只影响 Debian，原生终端直接使用 Android 的网络和资源。

- 内存提供 1 至 32 GiB 档位，默认 1.5 GiB，界面按手机物理内存筛选。CPU 默认匹配宿主，也可选单核。如果已授权的系统 `vm` 工具能解析并校验 `cpu_count=N`，设置中还可按宿主处理器数量指定核数。在来宾中用 `nproc` 和 `free -h` 检查实际资源。AVF 和厂商策略决定实际可用资源，请为 Android 和其他应用保留足够内存。
- 首次启动从 APK 解压 4 GiB 的稀疏镜像，再按设置扩容，至少需预留 2 GiB 实际空间。可选容量从 4 GiB 到 1 TiB。新版来宾在启动时扩展 ext4，已有磁盘只能增大。文件系统元数据也占空间，虚拟容量不代表手机剩余空间。用 `df -Th /` 检查来宾，用 `cordi status` 查看手机余量。
- **公网**是新安装的默认值。来宾的 `cordi0` 是虚拟机内部的 TUN，TCP、UDP 经控制台转给手机应用进程，默认 DNS 请求交给 Android 系统解析器。普通客户端可直接联网。手机端不解密 TLS。默认不转发到手机内网、环回和链路本地地址，不提供完整 ICMP 或公网入站。网络延迟和吞吐受手机网络、控制台和用户态转发限制。
- 默认虚拟 DNS 地址为 `198.18.0.2`，来宾可通过 UDP 或 TCP 查询。Android 仍按当前系统策略解析域名。在环境设置或 `cordi status` 的 `publicTraffic` 中可以查看当前会话的公网收发量和系统 DNS 查询次数。收发量按转发的 TCP、UDP 数据统计，不包括手机预览、系统解析器流量和 IP 协议开销，实际计费以运营商为准。
- **仅 HTTPS** 提供 `127.0.0.1:3128` 上的 CONNECT 代理，仅允许公网域名的 TCP 443。APT 已预配置，其他程序需支持 `HTTPS_PROXY`。**离线**关闭来宾外网。升级时沿用之前的网络选择，三种模式均可手动映射来宾本地服务。

在 Debian 里检查 DNS、无代理 HTTPS 以及本地 Web 服务。只在独立目录里提供准备公开预览的内容。

```sh
getent ahostsv4 deb.debian.org
curl --noproxy '*' -I https://deb.debian.org/debian/
mkdir -p ~/preview
echo 'Hello from Debian' > ~/preview/index.html
python3 -m http.server 8000 --bind 127.0.0.1 --directory ~/preview &
```

在「Agent 与目录 → 手机浏览器预览」里填写来宾端口 `8000`，手机端口留空即使用同一端口，冲突时可另选 1024 至 65535 的端口。点「添加映射」后点打开图标，或在手机浏览器中访问 `http://127.0.0.1:8000/`。启用 Android 工具后也可以运行 `cordi preview 8000` 并在手机上确认。

映射只监听手机的 IPv4 环回地址，不向局域网开放。**手机上其他应用也可能访问该端口**，请为敏感服务启用自身认证。关闭映射或结束会话会断开连接。原生终端与手机共享网络，直接使用本机地址即可。

## 在手机上确认自托管 AVF

1. 先启动 Shizuku，打开 CordiHost 并批准授权。在工作区选「仅 AVF」。看到「可尝试启动」说明设备通过初步检测，首次解压前建议预留 2 GiB 以上空间。
2. 点「启动虚拟机」，等到终端标题显示「Debian 13」。运行下面三条命令，检查架构、发行版和根文件系统。预期分别包含 `aarch64`、`Debian GNU/Linux 13` 和 `ext4`。

   ```sh
   uname -srm
   cat /etc/os-release
   df -Th /
   ```

3. 打开图形桌面，轻触 XTerm。点键盘图标，输入 `uname -srm` 后按 ↵，检查窗口中能否看到相同的内核版本。
4. 回到 Debian 终端，执行 `date >> ~/Share/boot-check.txt`。正常停止，重新启动后用 `cat ~/Share/boot-check.txt` 确认数据保留。

若启动按钮不可用或虚拟机退出，在切换模式前查看「环境设置 → 设备诊断」。记录 Android 版本、内核架构、Shizuku 与 AVF 状态、错误提示即可。分享诊断前请隐去个人路径和实例目录名。需要先用终端时，可返回工作区选择「本机」。

## 文件、目录和应用协作

**单次传输**。在终端点文件夹图标。可从 Android 多选文件导入当前子目录，点工作区文件时用系统选择器导出。其他应用也可从系统分享菜单选择 CordiHost。在手机上确认后，文件将导入当前会话的 `~/Share`，分享的文本会另存为 `.txt`。导入不会自动执行内容。

**目录授权**。在「Agent 与目录」点「选择手机目录」，通过 Android 系统选择器精确选择一个项目文件夹。默认只读。若要导出结果，先打开「为新授权允许写入」再选择目标文件夹。每个目录都有固定别名，如 d1。重新选择同一目录可更改权限。目录授权跨重启保留，随时可移除。

**会话开关**。启动环境后，在「Agent 与目录」打开「本次会话访问」。当前会话内所有程序都能调用已授权的工具，权限不绑定某个 Agent。关闭开关、撤销目录或结束会话会取消当前请求。会话结束后开关自动关闭。未打开时，仍可获取帮助、工具定义和基本运行状态。

示例假定 d1 是含 project 的只读目录，d2 是允许新建内容的目录。手机路径以目录别名开头，工作区路径相对于 `~/Share`。两个方向都可以递归复制目录。

```sh
cordi help
cordi status
cordi dirs
cordi ls d1
cordi read d1/project/README.md
cordi pull d1/project work
ls -la ~/Share/work
cordi mkdir d2/results
cordi write d2/results/note.txt '编译完成'
cordi push work d2/results/export
```

打开文件、分享副本、分享文本和启动浏览器需要在前台逐次确认。手机系统选择器决定由哪个应用继续。「选择器已打开」不代表对方已接收文件。文件通过临时只读 URI 共享，在手机缓存中会生成一份副本。

```sh
cordi open work/README.md
cordi share work/README.md
cordi send '项目准备好了'
cordi url https://www.debian.org/
cordi preview 8000
```

- 新版来宾与本机取消原有 32 MiB 单文件限制，文件按块传输，目录按名称每页最多 64 项。新版来宾与宿主之间用 SHA-256 校验文件。`cordi ls d1` 返回 `next` 时用 `cordi ls d1 '上页最后一个文件名'` 继续。`read`、`write` 和 `send` 用于不超过 24 KiB 的 UTF-8 文本，传输二进制或更大文件用 `pull` 和 `push`。
- 工作区不跟随符号链接，不复制特殊文件、硬链接、Unix 权限或时间戳。单段文件名最多 255 个 UTF-8 字节，路径最多 64 段、3072 字节。需保留 Git 工作树权限或链接时，可先用 tar 将项目打包为普通文件。
- 同名文件或目录会报错，不会合并覆盖。目录复制中断时保留此前完成的条目。直接导出到系统选择器选定的文档时，取消可能留下不完整文件。可用空间、文档提供方和文件系统本身的限制仍然适用。
- 原有磁盘不会被 APK 自动替换。旧来宾只提供其原有功能，包括 32 MiB 文件交换与 HTTPS 代理。先导出并核对资料，确认可恢复后再删除旧盘、启动新版来宾并导回数据。仅增大旧磁盘不会更新系统或自动扩展旧版 ext4。

## 接入 Codex、Claude Code 等 Agent

在同一终端中自行安装兼容当前 Linux 架构的 Agent。CLI 和 MCP 通过本地 Unix 套接字调用同一组 13 个工具，没有手机网络上的 MCP 监听端口。MCP 使用标准输入输出，程序为 `cordi`，参数为 `mcp`。在本机终端中要保留 `CORDI_SOCKET` 和工具搜索路径。AVF 的 Debian 可直接用 `/usr/local/bin/cordi`。

例如给 Codex 的 `~/.codex/config.toml` 加入以下配置。

```toml
[mcp_servers.cordihost]
command = "/usr/local/bin/cordi"
args = ["mcp"]
```

Claude Code 可在 Debian 终端执行以下命令。

```sh
claude mcp add --transport stdio cordihost -- /usr/local/bin/cordi mcp
```

也可直接检查工具发现。每个工具的名称为 `android_` 加上对应的命令，例如 `android_pull`。宿主不提供通用 Android Shell、特权命令或任意 Intent 工具。

```sh
echo '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' | cordi mcp
```

## 运行边界

- 系统 Shell 必须能使用 `MANAGE_VIRTUAL_MACHINE` 和 `USE_CUSTOM_VIRTUAL_MACHINE`。仅有 AVF 特性、系统 Linux 终端或 `/dev/kvm` 都不足以判定能启动。仅支持受保护虚拟机的设备无法使用这个自定义内核。请在「环境设置 → 设备诊断」看实际检测结果。
- 首版选用现成 Shizuku，宿主不保存 ADB 配对密钥。无线调试模式在设备重启后一般需要重新启动 Shizuku。若已启动的 Shizuku 使用 Root 身份，宿主还会要求单独确认。普通应用进程和本机 PTY 保持应用 UID。AVF 控制进程只在检测、磁盘管理或运行虚拟机时绑定，可以在 Shizuku 的应用管理中撤销授权。
- AIDL 只接受固定的探测、启动、停止、磁盘查询与删除操作。配置文件和可执行路径由服务生成。只读取 APK 内的已校验镜像。终端输入发往来宾串口或本机 PTY，不能用来操作 Shizuku Shell。来宾用户为 `cordi`，允许在虚拟机内使用 `sudo`。
- Debian 是非保护虚拟机。磁盘位于 `/data/local/tmp/cordihost-<应用UID>-<随机实例ID>/`，目录权限为 0700。有同等调试权限的工具仍可访问，系统清理临时目录也可能删除它。重要资料应另行备份。卸载应用不会自动删除此目录，卸载或更换签名前请先在设置中清理。不同 CI 调试签名可能无法覆盖安装。
- 本机兼容环境直接运行 APK 随附的原生工具，不依赖 PRoot。Git 提供内置命令和 HTTPS 传输，未附带 SSH、Perl 与外部 Git 脚本。它没有 Debian 的 glibc 和 apt，也不兼容整个 Termux 软件仓库。只运行可信命令，程序可使用手机网络并读写本应用自己的数据。设置里的网络选项只影响 Debian。
- 会话使用前台服务。在「环境设置 → 会话通知」可选开启通知，下次启动后可从通知栏返回或停止。应用被强制停止、系统回收或 Shizuku 意外退出仍可能导致中断。图形模式以按需 JPEG 帧传输，适合图形工具和轻量桌面，不支持 GPU 直通。

## 开发与验证

工作流位于 [host.yml](.github/workflows/host.yml)。完整构建、APK 打包和设备验收都通过 GitHub Actions 完成。本地只做定向编译和测试，Gradle 选项为 `--no-parallel --max-workers=1`，禁止同时执行多个本地编译任务。

- [guest](guest) 在 ARM64 临时容器中通过 Debian 签名仓库构建系统。QEMU 使用与 Android 相同的内核、initramfs、启动参数和 virtio-console，检查架构、PTY、尺寸变更、桌面键鼠和关机。已验收的镜像按来宾源码哈希缓存。
- [app](app/src/main) 用 Kotlin、Compose、AIDL 和离线 xterm.js 构建。APK 中的 `.chz` 是 gzip 数据，专用扩展名避免 Android 构建工具自动展开。CI 检查归档中的真实文件和哈希。首启动流式解压并校验 SHA-256，跳过零块分配，完成后才替换目标文件。
- [native/pty.c](native/pty.c) 通过 NDK 编译为独立进程。兼容终端与 AVF 使用独立输入通道。旧会话的输入、命令行和图形内容不写入诊断日志。
- [设备验收](app/src/androidTest) 在一次性 Android 模拟器中检查终端渲染、应用 UID、会话重建、本机 Git 操作、资源选择、启动失败降级和稀疏盘解压与复用。联合测试仅在测试包中将 VM 控制端替换为 QEMU，验证 Android 与真实 ARM64 Debian 之间的控制台、DNS、直接 HTTPS、代理和图形输入。单独测试 APK 中的 WebView 用另一个应用 UID 打开映射的来宾网页，交付包不含测试浏览器。
- 两种后端均往返传输 33 MiB 加 11 字节的测试文件并比较 SHA-256。系统目录选择器只对 CI 创建的临时项目确认授权。验收覆盖只读限制、重新授权、递归复制、中文 MCP 读取、拒绝覆盖、撤权、分享确认与取消。工作流还会在宿主之外核对导出的文件、关机后数据与 ext4 文件系统。**模拟器测试不能证明某台手机的 AVF、SELinux 或厂商策略允许创建虚拟机。**

## 参考资料

[Android AVF](https://source.android.com/docs/core/virtualization) · [Android 15 vm](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/android15-release/vm/src/main.rs) · [Android 16 QPR2 vm](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/android16-qpr2-release/android/vm/src/main.rs) · [Shizuku API](https://github.com/RikkaApps/Shizuku-API) · [第三方组件说明](THIRD_PARTY.md)
