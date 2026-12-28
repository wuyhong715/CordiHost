package io.github.cordihost.avf

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Configuration shared by the AVF gfxstream launcher and its guest marker. */
internal data class AvfDisplaySpec(
    val width: Int,
    val height: Int,
    val dpi: Int = 320,
    val refreshRate: Int = 60
) {
    init {
        require(width in 320..8192 && height in 240..8192)
        require(dpi in 72..960 && refreshRate in 1..240)
    }
}

internal object AvfGfxstream {
    const val NATIVE_DISPLAY_PARAM = "cordihost.native_display=1"
    val contextTypes = arrayOf("gfxstream-vulkan", "gfxstream-composer")

    fun frameworkAvailable(): Boolean = runCatching {
        Class.forName("android.system.virtualmachine.VirtualMachineManager")
        Class.forName("android.system.virtualmachine.VirtualMachineCustomImageConfig\$GpuConfig")
    }.isSuccess
}

/** Reflection-only AVF framework runner. It keeps hidden framework classes out
 * of the APK's compile-time API surface while still using the official
 * VirtualMachineCustomImageConfig path on Android releases that expose it. */
internal class AvfGfxstreamRunner(
    private val context: Context,
    private val root: File,
    private val params: String,
    private val memoryMiB: Int,
    private val cpuCount: Int,
    private val topology: String,
    private val internet: Boolean,
    private val display: AvfDisplaySpec
) {
    data class Console(val input: OutputStream, val output: InputStream, val close: () -> Unit)

    fun start(): Console {
        check(AvfGfxstream.frameworkAvailable()) { "此 Android 版本没有 AVF gfxstream API" }
        val customBuilder = new("android.system.virtualmachine.VirtualMachineCustomImageConfig\$Builder")
        call(customBuilder, "setName", "CordiHost")
        call(customBuilder, "setKernelPath", File(root, "kernel").path)
        call(customBuilder, "setInitrdPath", File(root, "initrd").path)
        params.split(Regex("\\s+")).filter(String::isNotEmpty).forEach { call(customBuilder, "addParam", it) }
        if (internet) call(customBuilder, "addParam", "cordihost.public=1")
        call(customBuilder, "addParam", AvfGfxstream.NATIVE_DISPLAY_PARAM)
        call(customBuilder, "useNetwork", internet)
        call(customBuilder, "useAutoMemoryBalloon", true)
        val diskClass = Class.forName("android.system.virtualmachine.VirtualMachineCustomImageConfig\$Disk")
        val disk = diskClass.getMethod("RWDisk", String::class.java).invoke(null, File(root, "root.img").path)
        call(customBuilder, "addDisk", disk)
        call(customBuilder, "setGpuConfig", gpuConfig())
        call(customBuilder, "setDisplayConfig", displayConfig())
        call(customBuilder, "useTouch", true)
        call(customBuilder, "useKeyboard", true)
        call(customBuilder, "useMouse", true)
        val custom = call(customBuilder, "build")

        val configBuilder = new("android.system.virtualmachine.VirtualMachineConfig\$Builder", context)
        call(configBuilder, "setProtectedVm", false)
        call(configBuilder, "setMemoryBytes", memoryMiB.toLong() * 1024L * 1024L)
        call(configBuilder, "setConsoleInputDevice", "hvc0")
        call(configBuilder, "setCustomImageConfig", custom)
        call(configBuilder, "setDebugLevel", staticInt("android.system.virtualmachine.VirtualMachineConfig", "DEBUG_LEVEL_FULL"))
        call(configBuilder, "setVmOutputCaptured", true)
        call(configBuilder, "setVmConsoleInputSupported", true)
        call(configBuilder, "setConnectVmConsole", false)
        call(configBuilder, "setCpuTopology", cpuTopology())
        val config = call(configBuilder, "build")

        val manager = Class.forName("android.system.virtualmachine.VirtualMachineManager")
            .getConstructor(Context::class.java).newInstance(context)
        val vm: Any = manager.javaClass.getMethod("getOrCreate", String::class.java, config.javaClass)
            .invoke(manager, "CordiHost-gfxstream", config)
            ?: error("AVF VirtualMachineManager returned no VM")
        // Reuse the persisted AVF VM identity while applying the current
        // display size and resource configuration on every launch.
        call(vm, "setConfig", config)
        call(vm, "run")
        val input = call(vm, "getConsoleInput") as OutputStream
        val output = call(vm, "getConsoleOutput") as InputStream
        return Console(input, output) {
            runCatching { call(vm, "stop") }
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    private fun gpuConfig(): Any {
        val builder = new("android.system.virtualmachine.VirtualMachineCustomImageConfig\$GpuConfig\$Builder")
        call(builder, "setBackend", "gfxstream")
        call(builder, "setContextTypes", AvfGfxstream.contextTypes)
        call(builder, "setRendererUseEgl", false)
        call(builder, "setRendererUseGles", false)
        call(builder, "setRendererUseGlx", false)
        call(builder, "setRendererUseSurfaceless", true)
        call(builder, "setRendererUseVulkan", true)
        return call(builder, "build")
    }

    private fun displayConfig(): Any {
        val builder = new("android.system.virtualmachine.VirtualMachineCustomImageConfig\$DisplayConfig\$Builder")
        call(builder, "setWidth", display.width)
        call(builder, "setHeight", display.height)
        call(builder, "setHorizontalDpi", display.dpi)
        call(builder, "setVerticalDpi", display.dpi)
        call(builder, "setRefreshRate", display.refreshRate)
        return call(builder, "build")
    }

    private fun cpuTopology(): Int {
        val config = Class.forName("android.system.virtualmachine.VirtualMachineConfig")
        return when {
            topology == "match_host" -> staticInt(config.name, "CPU_TOPOLOGY_MATCH_HOST")
            cpuCount <= 1 -> staticInt(config.name, "CPU_TOPOLOGY_ONE_CPU")
            else -> staticInt(config.name, "CPU_TOPOLOGY_MATCH_HOST")
        }
    }

    private fun new(name: String, vararg args: Any?): Any {
        val type = Class.forName(name)
        val constructor = type.constructors.firstOrNull { it.parameterTypes.size == args.size }
            ?: error("AVF constructor unavailable: $name")
        return constructor.newInstance(*args)
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any {
        val method = target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == args.size
        } ?: error("AVF method unavailable: $name")
        return method.invoke(target, *args) ?: target
    }

    private fun staticInt(className: String, field: String): Int =
        Class.forName(className).getField(field).getInt(null)
}
