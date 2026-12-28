# 设备实测记录

## V2463A（iQOO Neo 10 Pro+，骁龙 8e）

首轮 host 实测结论如下。

- 非保护 VM 不可用。crosvm 走 Gunyah 后端，在 attach 三个 block device 后以 `ENODEV` 失败，设备的 `kvm-arm.mode=protected` 只接受 protected 请求。
- Shizuku shell 已确认三个 AVF 权限均为 `granted=true`，SELinux Enforcing 且没有对应 AVC 拒绝。
- `vm run-microdroid -p` 已成功启动 protected Microdroid VM。实例从 `STARTING` 进入 `payload started` 和 `payload is ready`，约 90 秒后正常关机，证明设备的 protected VM 通道实际可用。
- host 的 protected 配置现在应继续作为可用实验路径测试。Microdroid 空 payload 已验证，CordiHost 的 Debian 自定义 Guest 还需要单独验证内核、pvmfw 和厂商策略是否接受当前镜像。
- 设备没有可用的 GPU 虚拟化通道，因此 AVF gfxstream 和宿主 Surface 路径不可用。
- 设备内核和厂商 VM 策略受限，不能通过应用侧配置绕过上述限制。

### 兼容性判定

| 后端 | 结论 | 说明 |
| --- | --- | --- |
| 自托管 AVF | 不支持 | 需要可创建非保护自定义 VM，并能加载随 APK 提供的 Guest 内核 |
| 受保护 AVF（实验） | protected VM 已验证 | `run-microdroid -p` 已完整启动。CordiHost Debian Guest 是否接受当前自定义内核仍需 host 实测 |
| AVF gfxstream / 原生 Surface | 不支持 | 没有 GPU 虚拟化通道 |
| 软件模拟 | 可用 | 使用应用内 QEMU 和随 APK 提供的 ARM64 Guest，不依赖该机的 AVF 能力 |
| 本机兼容终端 | 可用 | 不依赖 AVF 或 Shizuku |

这台设备上的 protected VM 已由 `run-microdroid -p` 真实验证。现在在环境设置的 AVF 模式中选择「受保护 AVF（实验）」会发起 CordiHost Guest 的 protected 启动并记录完整日志，自动模式仍优先非保护路径。
