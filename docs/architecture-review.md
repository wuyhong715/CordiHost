# CordiHost 架构审查

## 运行时边界

- AVF、protected AVF、PRoot 和本机终端现在是独立后端。自动模式只在 AVF 不可用时回到本机终端，PRoot 需要显式选择。
- PRoot 使用应用 UID 启动 Debian rootfs。PRoot 内的 root 身份不提升 Android host 权限，也不接触 Shizuku。
- AVF 使用 Guest 控制台和可选 virtio 专用端口。PRoot 使用 stdin/stdout bridge，避免额外 socket relay。
- PRoot 的网络直接继承 Android 应用网络。HostController 不创建 TUN 或 GuestNetwork，并从 Android ConnectivityManager 写入 Guest DNS。
- 外部 MCP 只绑定 `127.0.0.1`，一个动态端口提供 `/mcp/android` 和 `/mcp/linux`。端点使用独立 Bearer token，停止会话、关闭开关和 token 轮换都会立即撤销旧连接。

## 已完成的性能改进

- HostLog 使用有界队列和后台 writer，主线程不再同步打开和写入 JSONL。生命周期和错误事件在队列满时优先保留。
- Session 输出使用 64 KiB 缓冲，对键盘、控制包和小消息立即 flush，大块数据按批次 flush。
- 删除 QEMU TCG 启动路径和相关 APK 动态库，避免软件模拟长期占用的 CPU、内存和存储开销。
- AVF 和 PRoot 运行时从独立 Release 资产按需下载并校验。PRoot rootfs 只在版本哈希变化或 marker 缺失时解压，临时目录提交采用原子重命名。
- PRoot bridge 不启用 TUN、virtio display 或 file port。桌面、文件和 Agent 共用一条 stdio 控制流。
- DesktopLink 去除软件模拟专用轮询分支，AVF 与 PRoot 使用统一的损坏帧恢复和刷新节奏。

## 后续可测量项目

- 在真机记录 HostLog 队列丢弃数、MCP 请求延迟、PRoot rootfs 解压耗时和 Linux PTY 输入延迟。
- 对 JPEG/PATCH 解码、DesktopFrame 合并和 Compose 状态更新做基准，确保高频桌面流不会重新引入主线程阻塞。
- AVF 和 PRoot 已拆成独立下载包，选择 PRoot 时不会下载 AVF 稀疏系统盘。后续可继续拆分可选桌面组件。

## 验证结果

- `:app:testDebugUnitTest` 通过。
- Guest 和脚本 Python 文件通过 `py_compile`。
- `scripts/device-test.sh` 通过 `bash -n`。
- `scripts/check-apk.py` 的 native ELF、PRoot 依赖和 APK 外置运行时检查已更新。
- `DirectPreview` 的回环双向 socket relay、MCP token 隔离与轮换有单元测试覆盖。
