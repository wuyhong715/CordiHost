# CordiHost

独立的 Android 图形 Linux 宿主。优先通过 Shizuku 授权的 Android Shell 调用设备上的 AVF，管理自己的 Debian ARM64 虚拟机。宿主和未来的 Agent 分开开发。

当前正在开发。GitHub Actions 会构建 Linux 镜像并在 QEMU 中检验终端、图形界面及输入。QEMU 结果只代表来宾系统，具体手机能否创建自定义虚拟机取决于 Android 版本、厂商权限和系统虚拟化组件。
