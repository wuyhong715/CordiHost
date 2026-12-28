# 设备实测记录

## V2463A（iQOO Neo 10 Pro+，骁龙 8e）

首轮 host 实测结论如下。

- 非保护 VM 不可用。
- Shizuku shell 可以确认设备提供 protected VM 能力。
- host 现在可以显式以 protected 配置尝试启动，但 protected VM 不能替代 CordiHost 所需的自定义 Guest 内核。当前镜像预计会因内核签名、pvmfw 或厂商策略被拒绝，必须以启动日志为准。
- 设备没有可用的 GPU 虚拟化通道，因此 AVF gfxstream 和宿主 Surface 路径不可用。
- 设备内核和厂商 VM 策略受限，不能通过应用侧配置绕过上述限制。

### 兼容性判定

| 后端 | 结论 | 说明 |
| --- | --- | --- |
| 自托管 AVF | 不支持 | 需要可创建非保护自定义 VM，并能加载随 APK 提供的 Guest 内核 |
| 受保护 AVF（实验） | 可发起尝试，未证明可用 | host 已接入 protected 配置，但当前 Guest 内核和设备策略仍可能拒绝启动 |
| AVF gfxstream / 原生 Surface | 不支持 | 没有 GPU 虚拟化通道 |
| 软件模拟 | 可用 | 使用应用内 QEMU 和随 APK 提供的 ARM64 Guest，不依赖该机的 AVF 能力 |
| 本机兼容终端 | 可用 | 不依赖 AVF 或 Shizuku |

这台设备上的 `protected VM 可用` 只表示系统具备受保护虚拟机能力。现在选择「受保护 AVF（实验）」会真实发起一次 protected 启动尝试并记录完整日志，自动模式仍不会选择它，也不会把它误报为非保护自托管 AVF。
