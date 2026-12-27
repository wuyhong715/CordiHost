package io.github.cordihost

import io.github.cordihost.host.*
import io.github.cordihost.terminal.softwareCommand
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SoftwareCommandTest {
    private val software = HostState(
        preference = Preference.SOFTWARE, softwareCpu = 2, softwareCpuLimit = 4,
        softwareDiskGiB = 8, softwareCapacity = 4, diskGiB = 128, diskCapacity = 64
    )
    private val params = "console=hvc0 root=LABEL=cordiroot rw"

    private fun command(state: HostState = software, root: String = "/private/vm", boot: String = params) =
        softwareCommand(File("/apk/lib"), File(root), File("/cache/firmware"), boot, state)

    private fun gpuCommand() = softwareCommand(
        File("/apk/lib"), File("/private/vm"), File("/cache/firmware"), params, software,
        enableVirtioGpu = true
    )

    private fun List<String>.values(flag: String) = indices.filter { this[it] == flag }.map { this[it + 1] }

    @Test fun twoCoreDefaultLeavesCapacityForAndroidWithoutCappingExplicitChoices() {
        assertEquals(listOf(1, 1, 2, 2, 2), listOf(1, 2, 3, 4, 8).map(RuntimePolicy::defaultSoftwareCpus))
        assertEquals("2", command(software.copy(softwareCpuLimit = 2)).values("-smp").single())
    }

    @Test fun explicitSoftwareModeDoesNotDependOnShizukuOrAvf() {
        for (access in Access.entries) for (capability in Capability.entries) {
            assertEquals(Backend.SOFTWARE, RuntimePolicy.decide(Preference.SOFTWARE, access, capability))
        }
        assertEquals(Backend.NATIVE, RuntimePolicy.decide(Preference.AUTO, Access.MISSING, Capability.NO_VM))
        assertEquals(Backend.AVF, RuntimePolicy.decide(Preference.AUTO, Access.GRANTED, Capability.CUSTOM_CANDIDATE))
    }

    @Test fun separateVolumeAndProcessorSettingsSurviveModeChanges() {
        assertEquals(8, software.volumeGiB)
        assertEquals(4, software.installedGiB)
        assertEquals("2", command().values("-smp").single())
        val avf = software.copy(preference = Preference.AVF)
        assertEquals(128, avf.volumeGiB)
        assertEquals(64, avf.installedGiB)
        assertEquals(RuntimePolicy.MATCH_HOST, avf.processorCount)
        for ((state, expected) in listOf(
            software.copy(softwareCpuLimit = 1) to 1,
            software.copy(softwareCpu = 0) to 1,
            software.copy(softwareCpu = 8) to 4
        )) assertEquals(expected.toString(), command(state).values("-smp").single())
        for (memory in RuntimePolicy.memoryChoices) {
            assertEquals(memory.toString(), command(software.copy(memory = memory)).values("-m").single())
        }
    }

    @Test fun fixedHardwareUsesOnePrivateWritableDiskAndStdioConsole() {
        val args = command()
        assertEquals("/apk/lib/libcordiqemu.so", args.first())
        assertEquals("/cache/firmware", args.values("-L").single())
        assertEquals("virt", args.values("-machine").single())
        assertEquals("max", args.values("-cpu").single())
        assertEquals("tcg", args.values("-accel").single().substringBefore(','))
        assertTrue(args.containsAll(listOf("-no-user-config", "-nodefaults", "-no-reboot")))
        assertEquals("/private/vm/kernel", args.values("-kernel").single())
        assertEquals("/private/vm/initrd", args.values("-initrd").single())
        assertEquals("file=/private/vm/root.img,if=none,format=raw,id=root", args.values("-drive").single())
        assertEquals(listOf("virtio-blk-pci,drive=root", "virtio-serial-pci", "virtconsole,chardev=console"),
            args.values("-device"))
        assertEquals("stdio,id=console,signal=off", args.values("-chardev").single())
    }

    @Test fun virtioGpuIsExplicitAndKeepsTheDedicatedSerialBus() {
        val args = gpuCommand()
        assertEquals(
            listOf("virtio-blk-pci,drive=root", "virtio-gpu-pci", "virtio-serial-pci", "virtconsole,chardev=console"),
            args.values("-device")
        )
    }

    @Test fun optionalOutputPortsHaveDifferentFixedTypesAndPrivateSocketPaths() {
        val frames = File("/private/qemu/a")
        val replies = File("/private/qemu/b")
        fun ports(display: File?, files: File?) = softwareCommand(
            File("/apk/lib"), File("/private/vm"), File("/cache/firmware"), params, software, display, files
        )
        val both = ports(frames, replies)
        assertEquals(listOf("stdio,id=console,signal=off",
            "socket,id=frames,path=$frames,server=on,wait=off",
            "socket,id=replies,path=$replies,server=on,wait=off"), both.values("-chardev"))
        assertEquals(listOf("virtserialport,chardev=frames,name=io.github.cordihost.frames",
            "virtserialport,chardev=replies,name=io.github.cordihost.replies"), both.values("-device").takeLast(2))
        assertEquals(both.dropLast(4), ports(frames, null))
        assertEquals(command() + both.takeLast(4), ports(null, replies))
        assertThrows(IllegalArgumentException::class.java) { ports(frames, frames) }
        for (bad in listOf("relative", "/qemu,server=off", "/" + "界".repeat(36))) {
            assertThrows(IllegalArgumentException::class.java) { ports(File(bad), replies) }
            assertThrows(IllegalArgumentException::class.java) { ports(frames, File(bad)) }
        }
    }

    @Test fun onlyInternetEnablesGuestRoutingAndNoModeExposesHostServices() {
        for (mode in NetworkMode.entries) {
            val args = command(software.copy(networkMode = mode))
            assertEquals(if (mode == NetworkMode.INTERNET) "$params cordihost.public=1" else params,
                args.values("-append").single())
            for (flag in listOf("-display", "-monitor", "-serial", "-nic")) {
                assertEquals("none", args.values(flag).single())
            }
            assertFalse(args.any { it in setOf("-net", "-netdev", "-virtfs", "-fsdev", "-qmp", "-vnc", "-snapshot") })
        }
    }

    @Test fun invalidResourcesModesAndAmbiguousDriveOptionsAreRejected() {
        for (mode in Preference.entries - Preference.SOFTWARE) {
            assertThrows(IllegalArgumentException::class.java) { command(software.copy(preference = mode)) }
        }
        assertThrows(IllegalArgumentException::class.java) { command(software.copy(memory = 0)) }
        assertThrows(IllegalArgumentException::class.java) { command(software.copy(memory = 65536)) }
        assertThrows(IllegalArgumentException::class.java) { command(software.copy(softwareCpu = 5, softwareCpuLimit = 5)) }
        assertThrows(IllegalArgumentException::class.java) { command(root = "/private/vm,other") }
        assertThrows(IllegalArgumentException::class.java) { command(boot = "console=ttyS0") }
    }
}
