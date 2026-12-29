# CordiHost

[![Android 和 Debian 验证](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml/badge.svg)](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml)

CordiHost 把一台 Debian 13 电脑装进 Android。手机竖着用手指操作，横过来接键盘和鼠标，打开的文件、窗口和终端都留在同一次会话中。可在虚拟机里安装 Linux 软件、写代码、运行本地服务，也可以把 Codex、Claude Code 等 Agent 作为普通 Linux 程序使用。宿主独立开发，不绑定模型或 Agent。

**0.7.2** 修复部分 vivo 安装器无法识别签名的问题，并把 AVF 与 PRoot Debian 运行时移出 APK，改为首次按需下载和 SHA-256 校验。继续支持 PRoot Debian、protected AVF 实验路径、统一 URL 的双 MCP、限时锁屏运行、Android 端 OpenGL ES 桌面合成和 AVF gfxstream 实验路径。[如何读数和复测](docs/performance.md)

首次公开发布请参阅[发布指南](docs/releasing.md)。

<p align="center">
  <a href="docs/workspace.webp"><img src="docs/workspace.webp" width="14%" alt="CordiHost 工作区"></a>
  <a href="docs/terminal.webp"><img src="docs/terminal.webp" width="14%" alt="ARM64 Debian 终端和底栏的锁屏运行按钮"></a>
  <a href="docs/desktop.webp"><img src="docs/desktop.webp" width="69%" alt="横屏下的 IceWM 和 XTerm"></a>
</p>

## 第一次使用

1. 选择一次成功的 [GitHub Actions 构建](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml)，在 Artifacts 下载 `CordiHost-debug`。解压后安装 `CordiHost.apk`。正式 Release APK 只包含应用和 manifest，AVF/PRoot 运行时会按选择单独下载，因此安装包保持在几十 MB。当前提供的调试包签名可能不同，换包前请先从旧应用导出重要文件。
2. 如果手机支持自定义 AVF，先启动 [Shizuku](https://shizuku.rikka.app/zh-hans/guide/setup/)。CordiHost 首次在前台连接到运行中的 Shizuku 时会申请一次授权。拒绝后可手动重试，禁止再次询问时可在 Shizuku 的应用管理里恢复。
3. 默认「自动」优先用 AVF。AVF 不可用时可在首页选择「PRoot Debian」获得完整 Linux 用户空间，也可以继续使用「本机终端」。PRoot 无需 Shizuku，但首次启动会从 GitHub Release 下载并校验对应的 Debian rootfs，再解压到应用私有空间。
4. 选定 Debian 后，点「启动桌面」、任一应用图标或「启动到终端」。AVF 第一次要部署和校验系统盘，PRoot 第一次要解压 rootfs，之后直接启动。在性能较低的设备上，先出现壁纸，再陆续出现任务栏、终端和应用窗口。看到「正在打开」时请稍等，轻点提示可以隐藏它。终端顶栏的显示器可返回桌面。
5. 按返回键从桌面回到终端，再回到工作区。这样切换不会关闭程序。要结束会话，请先保存文档，点停止按钮并等待 Debian 关机。超过 10 秒才提供强制停止，强制中断可能损坏磁盘。

| 运行方式 | 设备和权限 | 可用环境 | 数据位置 |
| --- | --- | --- | --- |
| 自托管 AVF | Android 15+、ARM64 内核、允许自定义非保护虚拟机、经用户授权的 Shizuku v13+ | 硬件虚拟化，独立内核、完整 Debian 桌面和终端 | `/data/local/tmp` 的独立实例目录 |
| PRoot Debian | Android 9+、ARM64 或 x86_64，无需 Shizuku、Root 或 ADB | 完整 Debian 用户空间、桌面、终端和 Agent。使用应用 UID 直连网络，不提供 GPU 直通 | 应用私有空间的 rootfs 和工作区 |
| 本机 | Android 9+、ARM64 或 x86_64，无需额外权限 | 共享 Android 内核，原生 PTY、BusyBox、Git、curl、ripgrep、vi 等，另有 Termux 和 Termux:X11 入口 | 应用私有 HOME |

三种环境互相独立。**自动模式不会擅自启动 PRoot。** AVF 不可用或在握手前启动失败时可使用本机终端。选择「仅 AVF」会保留失败信息并停止。运行中断不会把命令转发给其他环境。内置终端需要较新的 Android System WebView。

## 锁屏运行

三种环境都在用户启动后使用前台服务。切换应用、锁屏或移除最近任务卡片时，CordiHost 不会主动关机。离开桌面会暂停请求画面，Linux 程序可以继续执行。返回时可从通知或应用图标回到会话。

- 默认「省电」允许系统休眠。在工作区点闪电按钮可为下一次启动设定时长。运行中可从终端底栏的闪电按钮、「桌面设置 → 锁屏运行」或「环境设置 → 锁屏运行」更改。
- 选择 30 分钟、2 小时或 8 小时，宿主会申请让 CPU 在熄屏时继续工作。启动前选择会从前台服务就绪时开始计时，包含首次部署和开机。运行中选择会重新计时。设置只对这一次有效，结束会话、启动失败或到时都会释放唤醒锁。
- 「恢复省电」会结束 CPU 唤醒并保留会话。「停止会话」会结束当前环境，请先保存文件。允许会话通知后可在通知栏查看倒计时并执行这两个操作。拒绝通知权限也能使用锁屏运行。
- 保持 CPU 唤醒会增加耗电和发热。深度休眠、系统电池策略和厂商后台限制仍会影响 CPU 或网络。可在锁屏运行面板查看后台限制和电池优化状态，按需打开系统设置。应用不会自动申请豁免，系统强行停止、重启、内存回收或 Shizuku 断开仍可能中断任务，重要文件请及时保存。

[查看锁屏运行和桌面图形设置](docs/performance.md#找到两个开关)　·　[在手机上复测](docs/performance.md#在-debian-中复测锁屏和桌面)

## 桌面和应用

<p align="center">
  <a href="docs/files.webp"><img src="docs/files.webp" width="48%" alt="Thunar 文件管理器与 XTerm"></a>
  <a href="docs/editor.webp"><img src="docs/editor.webp" width="48%" alt="Mousepad 中文桌面"></a>
  <a href="docs/images.webp"><img src="docs/images.webp" width="48%" alt="Ristretto 打开青岚图片"></a>
  <a href="docs/software.webp"><img src="docs/software.webp" width="48%" alt="中文软件中心"></a>
</p>

上面四张图来自真正启动的 ARM64 Debian。带 Android 状态栏的图片来自 Android 15 模拟器。点击图片可放大。CI 使用 QEMU 做 Guest smoke，真机 AVF 和不同品牌的键鼠兼容性需在对应设备上验证。

- **文件和文字**　「文件」打开 Thunar，左侧「手机共享」指向 `~/Share`。用 Android 工具栏的文件夹按钮导入文件。点文件右侧的「更多操作 → 用 Mousepad 编辑」，在编辑器按 Ctrl+S 将内容保存到 Debian。也可在 Thunar 中双击文件打开。回到文件交换后点文件名，选择手机上的保存位置即可导出。文档只在你主动操作时与手机传输。
- **图片**　「图片」打开 Ristretto 和随系统附带的青岚示例。看自己的图片可先导入 `~/Share`，在文件交换中点「更多操作 → 用 Ristretto 查看」，或从 Thunar 打开。桌面应用菜单还提供压缩包、计算器和任务管理器。
- **打开和切换**　竖屏底部有五个常用入口。顶栏的方格按钮打开更多应用，叠窗按钮按标题切换现有窗口，点每行右侧的按钮可最小化、最大化或还原。点已最小化的窗口名称可以重新显示。「全部应用」可查找系统中安装了桌面入口的程序。全屏时按返回键或点顶部按钮恢复工具栏。
- **终端**　桌面内的 XTerm 和 Android 终端标签分别运行。内置终端最多同时开 8 个 PTY，`Ctrl+Shift+T` 新建，`Ctrl+Tab` 和 `Ctrl+Shift+Tab` 切换。关闭 Debian 的最后一个标签仍可继续用桌面。本机模式关闭最后一个标签会结束会话。
- **开发**　Debian 预装 Bash、Git、Python 3、venv、APT、SSH 客户端、rsync、tmux 和 C/C++ 构建工具。Debian 使用轻量初始化程序和 D-Bus 会话，依赖完整 systemd 系统服务、GPU 或特定硬件的软件可能无法使用。

### GPU 图形加速

「桌面设置」和「环境设置 → 桌面图形」默认使用「GPU 优先」。宿主用独立显示层和 OpenGL ES 纹理合成 Debian 桌面，局部更新只上传变化区域。捏合、平移和适应屏幕可复用纹理。PRoot 与自托管 AVF 共用这一显示路径，PRoot 不提供 GPU 直通。

如果出现黑屏、驱动异常或耗电增加，可以随时选「兼容模式」使用 Android Canvas。初始化或提交失败时会自动回退。实际渲染器可在桌面设置中查看。SwiftShader 等软件渲染器仍由 CPU 执行。兼容路径由 Debian 内的 Xvfb 运行桌面，支持 AVF gfxstream 的设备会按下一节尝试 Xorg modesetting 原生 Surface。

ARM64 QEMU smoke 会额外挂载一个 `virtio-gpu-pci` 设备验证来宾 DRM 链路。系统盘的 initramfs 预加载 `virtio_gpu` DRM 驱动，`cordi` 用户加入 `video` 和 `render` 组。来宾把 DRM、Xorg modesetting、EGL、GLX 和 Vulkan 用户态组件分别声明为能力，只有匹配的 DRM card、render 节点和 `/dev/dri` 字符设备存在时才会发布对应标记。性能面板会分别显示这些状态，组件存在不等于每个应用已经成功创建图形上下文。

AVF 的「gfxstream + 宿主 Surface（实验）」会在能力标记齐全时尝试 Xorg modesetting，并把 crosvm 的原生显示 Surface 交给 Android 渲染。Xorg 成功连接后才报告原生 Surface 已启用。宿主 Surface、DRM 节点或 Xorg 初始化失败时，来宾会清除原生配置并回退到 Xvfb 帧传输，Android 端仍可使用 OpenGL ES 合成。PRoot 和不支持 gfxstream 的 AVF 继续使用兼容显示路径。AVF 设备是否提供 virtio-gpu 和 gfxstream 取决于设备厂商的虚拟机配置。

### 触屏、键鼠和中文

<p align="center">
  <a href="docs/touch.webp"><img src="docs/touch.webp" width="16%" alt="竖屏下在触屏应用栏打开文件管理器"></a>
  <a href="docs/keyboard.webp"><img src="docs/keyboard.webp" width="80%" alt="横屏下的终端和已用手机输入与硬键保存的中文文档"></a>
</p>

[Android 验收截图来源](https://github.com/wuyhong715/CordiHost/actions/runs/52003335097)。横屏里用手机输入中文，再用键盘输入年份并保存。竖屏里保留同一份文档和窗口。

| 操作 | 用法 |
| --- | --- |
| 直接触屏 | 轻点左键，长按后松开为右键。双击打开文件时允许少量指尖偏移。按住拖动选中文字或移动窗口。双指滚动，捏合缩放，放大后双指平移。 |
| 触控板 | 在「桌面设置」切换。单指移动指针，轻点左键，长按右键，双击并按住拖动。 |
| 外接键鼠 | 直接用鼠标左右键、中键、拖拽和滚轮。按住 Ctrl 点击可多选，Shift 点击可连续选择。点进桌面后可用键盘打字和按组合键，Android 保留的快捷键仍由系统处理。两种触摸模式下均可随时切回键鼠。 |
| 手机键盘 | 点目标输入框，再点顶栏键盘。中文完成组词后点「发送」，点 ↵ 会额外回车。可用方向键、Esc、Tab 和 Ctrl 组合键。中文通过 Linux 剪贴板粘贴，会更改其中的内容。 |
| 剪贴板 | 在「桌面设置 → 剪贴板」选择方向，核对预览后确认。手机和 Linux 之间不会自动同步。每次最多 8 KiB 普通文本，向 Shell 粘贴换行可能执行命令。 |
| 屏幕 | 自动适应横竖屏，也可从八种分辨率中选择，最高 1920 × 1080。旋转时系统保留上一帧，出现分辨率切换提示时请稍候，待画面恢复后再操作。分辨率越高，帧传输量和耗电通常越高。 |

外接键盘操作 Debian 桌面时，按住 `Ctrl+Alt` 再按以下字母可打开常用程序。

| T | E | M | A | P |
| --- | --- | --- | --- | --- |
| XTerm 终端 | Thunar 文件 | Mousepad 文本 | 全部应用 | 任务管理器 |

### 安装软件

<p align="center">
  <a href="docs/installed.webp"><img src="docs/installed.webp" width="24%" alt="软件中心筛选出已安装的 Geany，提供打开和移除操作"></a>
  <a href="docs/geany.webp"><img src="docs/geany.webp" width="24%" alt="从软件中心启动 Geany 后选中刚输入的两行文字"></a>
</p>

图中是[在 Android 15 模拟器上验证](https://github.com/wuyhong715/CordiHost/actions/runs/52010366907)的安装结果。初始系统盘不含 Geany。测试通过 APT 安装后，在软件中心查找并打开它，输入两行文字再复制回读。

在联网的 Debian 中打开「软件中心」。可搜索精选的 13 款软件，例如 Geany、Firefox ESR 和 LibreOffice Writer。点安装后先核对软件包名称，确认后在新终端查看下载量、依赖和安装进度。遇到 APT 确认提示，按屏幕指示操作。安装完成按回车回到软件中心。在已安装的精选软件旁点「打开」即可启动。也可按 Ctrl+F，输入名称，结果唯一且已安装时按回车打开。

要找其他包，切到「软件源」，首次使用点「更新索引」，再输入至少两个字符的包名前缀，点「查找」。每次最多列出 32 项。软件中心在更新成功后最多复用 6 小时的索引。软件源配置或索引文件变化、仓库声明的有效期更早结束时会提前刷新。需要最新列表时仍可随时点「更新索引」。精选软件可从界面单独移除，保留依赖。其他包可在终端管理。例如试装 `tree` 并列出主目录。

```sh
sudo apt update
sudo apt install tree
tree -L 1 ~
```

## 资源和网络

<p align="center">
  <a href="docs/resources.webp"><img src="docs/resources.webp" width="23%" alt="内存、处理器、稀疏盘和网络设置"></a>
  <a href="docs/folders.webp"><img src="docs/folders.webp" width="23%" alt="会话开关和系统授权的手机目录"></a>
  <a href="docs/preview.webp"><img src="docs/preview.webp" width="23%" alt="将来宾的 8765 端口映射到手机本机的 18765"></a>
  <a href="docs/browser.webp"><img src="docs/browser.webp" width="23%" alt="独立测试应用的 WebView 显示 Debian 提供的网页"></a>
</p>

停止会话后，从工作区右上角进入「环境设置」。以下配置只影响 Debian，原生终端直接使用 Android 的网络和资源。

- 内存提供 1 至 32 GiB 档位，默认 1.5 GiB，界面按手机物理内存筛选。AVF 的 CPU 默认匹配宿主，也可选单核。如果已授权的系统 `vm` 工具能解析并校验 `cpu_count=N`，设置中还可按宿主处理器数量指定核数。在来宾中用 `nproc` 和 `free -h` 检查实际资源。AVF 和厂商策略决定实际可用资源，请为 Android 和其他应用保留足够内存。
- 首次从 GitHub Release 下载并校验 AVF 运行时，再解压初始容量为 4 GiB 的稀疏系统盘，默认扩到 16 GiB。AVF 系统盘可选容量从 4 GiB 到 1 TiB。PRoot 使用独立的应用私有 rootfs，不提供虚拟磁盘容量设置。新版来宾在启动时扩展 ext4，已有磁盘只能增大。文件系统元数据也占空间，虚拟容量不代表手机剩余空间。用 `df -Th /` 检查来宾，用 `cordi status` 查看手机余量。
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

在「Agent 与目录 → 本地 Web UI」里填写来宾端口 `8000`，手机端口留空即使用同一端口，冲突时可另选 1024 至 65535 的端口。点「添加映射」后点浏览器图标，或在手机浏览器中访问 `http://127.0.0.1:8000/`。启用 Android 工具后也可以运行 `cordi preview 8000` 并在手机上确认。

### 全屏 Web UI

端口映射建立后，点端口行的全屏按钮可以在 CordiHost 内打开本地 Web UI。页面由 Android WebView 直接合成，使用手机的硬件图形管线或系统软件渲染器，不经过 Debian 的 Xvfb、截图、压缩和 OpenGL ES 桌面层。JavaScript、DOM 存储、Cookie 和网页文件选择均可用，适合 DeepSeek Harness 等本地 Web 应用。

全屏页面只允许顶层文档继续访问当前映射的 `127.0.0.1` 端口，外部顶层跳转会被拦截。页面的子资源仍按 WebView 的网络策略加载，因此本地 Web 应用可以访问自己的远程 API。端口只绑定手机回环地址，结束会话或关闭映射后立即失效。按返回键可退出全屏，工具栏中可以刷新页面或改用系统浏览器打开。

映射只监听手机的 IPv4 环回地址，不向局域网开放。**手机上其他应用也可能访问该端口**，请为敏感服务启用自身认证。关闭映射或结束会话会断开连接。原生终端与手机共享网络，直接使用本机地址即可。

## 在手机上确认自托管 AVF

1. 先启动 Shizuku，打开 CordiHost 并批准授权。在工作区选「仅 AVF」。看到「可尝试启动」说明设备通过初步检测，首次解压前建议预留 3 GiB 以上空间。
2. 点「启动到终端」，等到终端标题显示「Debian 13」。运行下面三条命令，检查架构、发行版和根文件系统。预期分别包含 `aarch64`、`Debian GNU/Linux 13` 和 `ext4`。

   ```sh
   uname -srm
   cat /etc/os-release
   df -Th /
   ```

3. 打开图形桌面，轻触 XTerm。点键盘图标，输入 `uname -srm` 后按 ↵，检查窗口中能否看到相同的内核版本。
4. 回到 Debian 终端，执行 `date >> ~/Share/boot-check.txt`。正常停止，重新启动后用 `cat ~/Share/boot-check.txt` 确认数据保留。

若启动按钮不可用或虚拟机退出，在切换模式前查看「环境设置 → 设备诊断」。记录 Android 版本、内核架构、Shizuku 与 AVF 状态、错误提示即可。分享诊断前请隐去个人路径和实例目录名。需要先用终端时，可返回工作区选择「本机」。

已完成的真机首轮记录见 [设备实测记录](docs/device-validation.md)。其中 V2463A（iQOO Neo 10 Pro+，骁龙 8e）只能提供受保护 VM，不能运行自定义 Guest 内核，也没有 GPU 虚拟化通道。该设备应在 AVF 设置中尝试受保护 AVF，或使用 PRoot Debian。

## 文件、目录和应用协作

<p align="center">
  <a href="docs/phone-copy.webp"><img src="docs/phone-copy.webp" width="14%" alt="在手机应用中打开只读副本，或在 Debian 中编辑"></a>
  <a href="docs/phone-edit.webp"><img src="docs/phone-edit.webp" width="14%" alt="在 Ristretto 和 Mousepad 中打开从手机导入的湖心岛图片和旅行手记"></a>
  <a href="docs/linux-share.webp"><img src="docs/linux-share.webp" width="68%" alt="从手机导入的两个文件出现在 Thunar 的共享目录中，旁边的 XTerm 保持运行"></a>
</p>

中图来自[内置 Debian 桌面验收](https://github.com/wuyhong715/CordiHost/actions/runs/52010366907)。用系统选择器同时导入一篇笔记和一张图片，在看图时编辑笔记，然后导出到另一个手机文件夹。导出图片和原图逐字节相同，笔记只多了新输入的一行。左右两图来自[较早的构建](https://github.com/wuyhong715/CordiHost/actions/runs/52005791372)，展示文件操作菜单和触屏拖动后的共享目录。

**手动传输**　点桌面或终端工具栏的文件夹图标，选择「从手机导入」可多选文件，点文件名可保存到手机。桌面的「在桌面查看共享目录」会打开 Thunar。其他应用也可从系统分享菜单选择 CordiHost。在手机上确认后，文件将导入当前会话的 `~/Share`，分享的文本可手动命名或留空自动生成 `.txt` 文件。导入不会自动执行内容。新版 Debian 支持按块压缩导入，适合源码和日志等文件。对已压缩的数据可自动回到原始传输，保存前仍校验文件。

在新版 Debian 桌面里，常见文本、代码和图片文件可从文件右侧的「更多操作」直接在 Linux 打开。此操作只使用指定的文本编辑器或看图程序。文件夹和其他格式可以从 Thunar 打开。

**交给手机应用**　点文件名右侧的「更多操作」，选择「用手机应用打开」或「分享副本」。这两项手动操作无需开启 Agent 权限。手机缓存需要能放下这份副本，系统只给所选应用临时读取该文件的权限，编辑结果不会自动写回。下次准备新副本时会清理超过一天的旧缓存。

**目录授权**　从桌面设置、工作区或终端进入「Agent 与目录」，点「选择手机目录」，通过 Android 系统选择器精确选择一个项目文件夹。默认只读。若要导出结果，先打开「为新授权允许写入」再选择目标文件夹。每个目录都有固定别名，如 d1。重新选择同一目录可更改权限。目录授权跨重启保留，随时可移除。

**会话开关**　启动环境后，在「Agent 与目录」打开「本次会话访问」。当前会话内所有程序都能调用已授权的工具，权限不绑定某个 Agent。关闭开关、撤销目录或结束会话会取消当前请求。会话结束后开关自动关闭。未打开时，仍可获取帮助、工具定义和基本运行状态。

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
- AVF 旧系统盘不会被新版 APK 自动替换。锁屏运行和手机端 GPU 合成可直接用于已有的 Debian 桌面。旧来宾会按能力协商兼容控制台、文件和桌面通道。要使用新版系统，先导出并核对资料，确认可恢复后再删除旧盘、启动新版来宾并导回数据。仅增大旧盘不会更新系统，也不会为过旧系统补上 ext4 扩容功能。

## 接入 Codex、Claude Code 等 Agent

在同一终端中自行安装兼容当前 Linux 架构的 Agent。CLI 和 stdio MCP 通过本地 Unix 套接字调用 Android 工具，程序为 `cordi`，参数为 `mcp`。PRoot 和 AVF 会话还可以在「Agent 与目录 → 外部 MCP」开启统一 URL 服务。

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

### 外部 MCP URL

开启外部 MCP 后，CordiHost 只监听 `127.0.0.1`，同一个端口提供两个 Streamable HTTP 地址。设置页会显示完整 URL、独立 Bearer token，并提供复制和重新生成。将 URL 与 token 一起填入同机 Agent 的 HTTP MCP 配置。

```json
{
  "mcpServers": {
    "cordihost-android": {
      "url": "http://127.0.0.1:PORT/mcp/android",
      "headers": { "Authorization": "Bearer ANDROID_TOKEN" }
    },
    "cordihost-linux": {
      "url": "http://127.0.0.1:PORT/mcp/linux",
      "headers": { "Authorization": "Bearer LINUX_TOKEN" }
    }
  }
}
```

`/mcp/android` 复用 Android 目录、分享和预览工具，并保留手机确认。`/mcp/linux` 控制当前 PRoot 或 AVF Linux 会话中的命令、PTY、文件和桌面。Linux MCP 的 root 权限只存在于 Guest 或 PRoot 用户空间，不能操作 Android host。停止会话、关闭开关或重新生成 token 后，旧 URL 立即失效。

## 运行边界

- 系统 Shell 必须能使用 `MANAGE_VIRTUAL_MACHINE` 和 `USE_CUSTOM_VIRTUAL_MACHINE`。仅有 AVF 特性、系统 Linux 终端或 `/dev/kvm` 都不足以判定能启动。默认 AVF 使用非保护虚拟机。设备只提供 protected VM 时，可在「环境设置 → 自托管 AVF → AVF 模式」中选择「受保护 AVF（实验）」。设备提供的 protected 通道已经过 Microdroid 验证，CordiHost 自定义 Guest 仍需以启动日志确认内核和厂商策略是否接受。
- 首版选用现成 Shizuku，宿主不保存 ADB 配对密钥。无线调试模式在设备重启后一般需要重新启动 Shizuku。若已启动的 Shizuku 使用 Root 身份，宿主还会要求单独确认。普通应用进程和本机 PTY 保持应用 UID。AVF 控制进程只在检测、磁盘管理或运行虚拟机时绑定，可以在 Shizuku 的应用管理中撤销授权。
- AIDL 只接受固定的探测、启动、停止、磁盘查询与删除操作。配置文件和可执行路径由服务生成。运行时从对应 GitHub Release 资产下载并通过 SHA-256 校验后才使用。终端输入发往来宾串口或本机 PTY，不能用来操作 Shizuku Shell。来宾用户为 `cordi`，允许在虚拟机内使用 `sudo`。
- AVF 默认使用非保护虚拟机。磁盘位于 `/data/local/tmp/cordihost-<应用UID>-<随机实例ID>/`，目录权限为 0700。有同等调试权限的工具仍可访问，系统清理临时目录也可能删除它。受保护模式使用同一工作区目录，但 protected VM 的实例密钥与非保护实例不同，切换模式时可能需要重新校验或重新创建虚拟机。重要资料应另行备份。卸载应用不会自动删除此目录，卸载或更换签名前请先在设置中清理。不同 CI 调试签名可能无法覆盖安装。
- PRoot Debian 以应用 UID 运行完整 Debian 用户空间，标准输入输出直接连接控制台桥接。root 身份仅在 PRoot 用户空间内有效，不能访问 Android host 权限。网络直接继承应用网络，停止会话会关闭所有进程。升级时会自动删除旧版本的软件模拟磁盘。
- 本机兼容环境直接运行 APK 随附的原生工具，不依赖 PRoot。Git 提供内置命令和 HTTPS 传输，未附带 SSH、Perl 与外部 Git 脚本。它没有 Debian 的 glibc 和 apt，也不兼容整个 Termux 软件仓库。只运行可信命令，程序可使用手机网络并读写本应用自己的数据。设置里的网络选项只影响 Debian。
- 图形模式使用 Xvfb、IceWM 和 XTest，前台按需请求 JPEG 整帧与 PNG/JPEG 变化区域。适合编辑、文件管理和轻量桌面，不提供 GPU 直通、音频转发或公网桌面监听。
- 设备诊断会把探测、权限、镜像准备、`vm run` 进程退出码、VMM 日志尾部、stderr 尾部和 Guest 控制包写入应用私有的 JSONL 日志。日志在「环境设置 → 设备诊断 → 导出完整诊断日志」保存，文件会轮换保留最近几次运行。分享前请检查其中的设备信息和错误路径。

## 开发与验证

工作流位于 [host.yml](.github/workflows/host.yml)。完整构建、APK 打包和设备验收都通过 GitHub Actions 完成。本地只做定向编译和测试，Gradle 选项为 `--no-parallel --max-workers=1`，禁止同时执行多个本地编译任务。

- [guest](guest) 在 ARM64 临时容器中通过 Debian 签名仓库构建系统。QEMU 使用与 Android 相同的内核、initramfs、启动参数和 virtio-console，检查架构、PTY、尺寸变更、桌面键鼠和关机。已验收的镜像按来宾源码哈希缓存。
- [性能对照](docs/performance.md) 分开记录 Linux 的抓图、压缩、等待变化和 Android 的局部合成。工作流保留原始样本，并在 ARM64 来宾内验证共享内存、像素裁剪和 JPEG 编码。
- [app](app/src/main) 用 Kotlin、Compose、AIDL 和离线 xterm.js 构建。APK 中的 `.chz` 是 gzip 数据，专用扩展名避免 Android 构建工具自动展开。CI 检查归档中的真实文件和哈希。初始系统盘采用 Android sparse v1 的 RAW 与 DONT_CARE 数据块。新版按 512 KiB 分段压缩，首次部署时可并行解压，按序流式校验 SHA-256、逻辑长度和数据块边界，跳过零块，仅在写入成功后替换目标文件。CI 另用 AOSP `simg2img` 还原 APK 中的磁盘，比对原始 SHA-256 后引导 Linux。
- [native/pty.c](native/pty.c) 通过 NDK 编译为独立进程。兼容终端与 Debian 使用独立输入通道。旧会话的输入、命令行和图形内容不写入诊断日志。
- [设备验收](app/src/androidTest) 在一次性 Android 模拟器中检查终端渲染、应用 UID、会话重建、本机 Git 操作、资源选择、启动失败降级和稀疏盘解压与复用。`console` 组通过测试专用控制端连接运行器上的 ARM64 Debian，验证 DNS、直接 HTTPS、代理、触屏和键鼠事件、中文编辑与保存、窗口管理、剪贴板、用 APT 安装 `tree` 和 Geany，以及从软件中心打开 Geany，输入两行文字后复制回读。单独测试 APK 中的 WebView 用另一个应用 UID 打开映射的来宾网页，交付包不含测试浏览器。
- 本机终端、共享控制台 Debian 和内置 QEMU 均往返传输 33 MiB 加 11 字节的测试文件并比较 SHA-256。系统目录选择器只对 CI 创建的临时项目确认授权。验收覆盖只读限制、重新授权、递归复制、中文 MCP 读取、拒绝覆盖、撤权、分享确认与取消。桌面流程还检查关闭 Agent 访问时，从手机导入文本、用 Mousepad 编辑、交给 Android 选择器的副本内容和单文件授权标志。工作流还会在宿主之外核对导出的文件、关机后数据与 ext4 文件系统。**模拟器测试不能证明某台手机的 AVF、SELinux 或厂商策略允许创建虚拟机。**

## 参考资料

[Android AVF](https://source.android.com/docs/core/virtualization) · [Android 15 vm](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/android15-release/vm/src/main.rs) · [Android 16 QPR2 vm](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/android16-qpr2-release/android/vm/src/main.rs) · [Shizuku API](https://github.com/RikkaApps/Shizuku-API) · [第三方组件说明](THIRD_PARTY.md)
