# CordiHost

[![Android 和 Debian 验证](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml/badge.svg)](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml)

CordiHost 是独立开发的 Android 图形 Linux 宿主。手机端负责权限、虚拟机、终端和显示。未来的 Agent 可以作为普通 Linux 程序安装，宿主没有绑定某一家模型服务，也不包含聊天客户端。

<p align="center">
  <a href="docs/workspace.webp"><img src="docs/workspace.webp" width="14%" alt="没有安装 Shizuku 时的本机工作区"></a>
  <a href="docs/terminal.webp"><img src="docs/terminal.webp" width="14%" alt="ARM64 Debian 终端和中文文件"></a>
  <a href="docs/desktop.webp"><img src="docs/desktop.webp" width="69%" alt="横屏模式下的 IceWM 和 XTerm"></a>
</p>

以上是 Android 15 模拟器截图，点图可放大。终端和桌面连接到 QEMU 上运行的 ARM64 Debian，真机 AVF 支持情况仍需在设备上验证。

## 第一次使用

1. 从 [GitHub Actions](https://github.com/wuyhong715/CordiHost/actions/workflows/host.yml) 中选择一次成功运行，在 Artifacts 下载 `CordiHost-debug`。解压后安装 `CordiHost.apk`。目前提供调试签名测试包。
2. 如需独立 Linux 内核，先安装并启动 [Shizuku](https://shizuku.rikka.app/zh-hans/guide/setup/)。CordiHost 首次在前台连接到运行中的 Shizuku 时会自动申请一次授权。确认弹窗后会检测系统权限和 AVF。拒绝后可手动重试，禁止再次询问时可在 Shizuku 的应用管理里恢复。
3. 在工作区选择运行方式。默认的「自动」优先尝试 AVF。若环境不满足条件，或来宾握手前启动失败，会显示原因并提供本机终端。选择「仅 AVF」会保留失败信息并停止。运行中断不会把未发送的命令转给本机。
4. 进入 Debian 后可点右上角的显示器图标启动图形桌面。轻触为左键，长按为右键，双指缩放和平移。桌面输入栏支持英文，终端支持 UTF-8。返回终端后图形应用保持运行。
5. 点击终端顶栏的文件夹图标，用系统文件选择器导入文件，或将结果保存到手机。Debian 和本机各有独立的 `~/Share` 目录。
6. 使用停止按钮结束会话。虚拟机会先请求来宾关机，超过 10 秒才显示强制停止的选项。强制停止可能损坏磁盘。

| 项目 | 自托管 AVF | 本机兼容终端 |
| --- | --- | --- |
| 条件 | Android 15+、ARM64 内核、允许自定义非保护虚拟机、Shizuku v13+ | Android 9+、ARM64 或 x86_64、较新的 Android System WebView |
| 系统 | Debian 13、独立 Linux 内核、可写 ext4 | 共享 Android 内核，应用 UID 下运行 Android 版 BusyBox 与原生 PTY |
| 终端 | Bash、Git、Python 3、APT | ash、Git、curl、ripgrep、vi、awk、tar 等工具，BusyBox 加载失败时改用系统 Shell，也可打开已安装的 Termux 和 Termux:X11 |
| 桌面 | 按需启动 Xvfb、IceWM、XTerm，1024 × 640，软件渲染 | 内置终端不提供图形服务器 |
| 存储 | 4 GiB 稀疏磁盘，首次启动建议至少留出 2 GiB 可用空间 | 应用私有 HOME，卸载即删除 |
| 权限 | 通过经用户授权的 Shizuku UserService 调用系统 vm | 无需 Shizuku、Root 或 ADB |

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

## 把项目带进工作区

在手机上把项目打成一个压缩包，从文件交换窗口选择「从手机导入」。例如导入自己打包的 `project.tar.gz` 后，在对应终端运行以下命令。

```sh
mkdir -p ~/project
tar -xzf ~/Share/project.tar.gz -C ~/project
cd ~/project
git status
```

要带回改动，可以将结果打包放进 `~/Share`。打开文件交换窗口，点文件名后选择手机上的保存位置。

```sh
tar -czf ~/Share/result.tar.gz -C ~/project .
```

单文件上限为 32 MiB。窗口列出最近修改的 32 个合规普通文件，不跟随符号链接。导入不会覆盖同名文件。只授予本次选择的文档访问权限，虚拟机不会获得 Android 目录或文档 URI。停止会话会中断传输。旧的来宾系统如果没有文件接口会隐藏入口，升级 APK 时不会重装已有的虚拟磁盘。

## 运行边界

- 系统 Shell 必须能使用 `MANAGE_VIRTUAL_MACHINE` 和 `USE_CUSTOM_VIRTUAL_MACHINE`。仅有 AVF 特性、系统 Linux 终端或 `/dev/kvm` 都不足以判定能启动。仅支持受保护虚拟机的设备无法使用这个自定义内核。请在「环境设置 → 设备诊断」看实际检测结果。
- 首版选用现成 Shizuku，宿主不保存 ADB 配对密钥。无线调试模式在设备重启后一般需要重新启动 Shizuku。若已启动的 Shizuku 使用 Root 身份，宿主还会要求单独确认。普通应用进程和本机 PTY 保持应用 UID。AVF 控制进程只在检测、磁盘管理或运行虚拟机时绑定，可以在 Shizuku 的应用管理中撤销授权。
- AIDL 只接受固定的探测、启动、停止、磁盘查询与删除操作。配置文件和可执行路径由服务生成。只读取 APK 内的已校验镜像。终端输入发往来宾串口或本机 PTY，不能用来操作 Shizuku Shell。来宾用户为 `cordi`，允许在虚拟机内使用 `sudo`。
- Debian 是非保护虚拟机。磁盘位于 `/data/local/tmp/cordihost-<应用UID>-<随机实例ID>/`，目录权限为 0700。有同等调试权限的工具仍可访问，系统清理临时目录也可能删除它。重要资料应另行备份。卸载应用不会自动删除此目录，卸载或更换签名前请先在设置中清理。不同 CI 调试签名可能无法覆盖安装。
- 在「环境设置」中可选择允许 Debian 通过手机网络访问公网域名的 TCP 443 端口。默认关闭，应用会记住选择，代理只在会话内生效。来宾有环回地址上的 HTTP CONNECT 代理，手机端按解析结果限制目的地址。APT 已配置代理，其他软件需要支持 `HTTPS_PROXY`。不提供通用网卡、局域网访问、入站端口、UDP 或完整 DNS。手机端不终止 TLS。
- 本机兼容环境直接运行 APK 随附的原生工具，不依赖 PRoot。Git 提供内置命令和 HTTPS 传输，未附带 SSH、Perl 与外部 Git 脚本。它没有 Debian 的 glibc 和 apt，也不兼容整个 Termux 软件仓库。只运行可信命令，程序可使用手机网络并读写本应用自己的数据。设置里的 HTTPS 开关只影响 Debian。
- 会话使用前台服务。在「环境设置 → 会话通知」可选开启通知，下次启动后可从通知栏返回或停止。应用被强制停止、系统回收或 Shizuku 意外退出仍可能导致中断。图形模式以按需 JPEG 帧传输，适合图形工具和轻量桌面，不支持 GPU 直通。

## 开发与验证

工作流位于 [host.yml](.github/workflows/host.yml)。完整构建、APK 打包和设备验收都通过 GitHub Actions 完成。本地只做定向编译和测试，Gradle 选项为 `--no-parallel --max-workers=1`，禁止同时执行多个本地编译任务。

- [guest](guest) 在 ARM64 临时容器中通过 Debian 签名仓库构建系统。QEMU 使用与 Android 相同的内核、initramfs、启动参数和 virtio-console，检查架构、PTY、尺寸变更、桌面键鼠和关机。已验收的镜像按来宾源码哈希缓存。
- [app](app/src/main) 用 Kotlin、Compose、AIDL 和离线 xterm.js 构建。APK 中的 `.chz` 是 gzip 数据，专用扩展名避免 Android 构建工具自动展开。CI 检查归档中的真实文件和哈希。首启动流式解压并校验 SHA-256，跳过零块分配，完成后才替换目标文件。
- [native/pty.c](native/pty.c) 通过 NDK 编译为独立进程。兼容终端与 AVF 使用独立输入通道。旧会话的输入、命令行和图形内容不写入诊断日志。
- [设备验收](app/src/androidTest) 在一次性 Android 模拟器中检查终端文字渲染、应用 UID、会话重建、本机 Git 操作、启动失败降级和稀疏盘解压与复用。联合测试仅在测试包中将 VM 控制端替换为 QEMU，覆盖 Android 与真实 ARM64 Debian 之间的控制台协议。**这项测试不能证明某台手机的 AVF、SELinux 或厂商策略允许创建虚拟机。**

## 参考资料

[Android AVF](https://source.android.com/docs/core/virtualization) · [AOSP vm](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/android16-qpr2-release/android/vm/src/run.rs) · [Shizuku API](https://github.com/RikkaApps/Shizuku-API) · [第三方组件说明](THIRD_PARTY.md)
