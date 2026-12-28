package io.github.cordihost

import io.github.cordihost.host.*
import org.junit.Assert.*
import org.junit.Test

class PolicyTest {
    @Test fun onlyUseFixedCpuCountsOnParsersThatAcceptAndValidateThem() {
        for ((valid, invalid) in listOf(0 to 0, 2 to 2, null to 2, 0 to null, 0 to 1)) {
            assertEquals(1, RuntimePolicy.fixedCpuLimit(8, valid, invalid))
        }
        assertEquals(8, RuntimePolicy.fixedCpuLimit(8, 0, 2))
        assertEquals("match_host", RuntimePolicy.topology(RuntimePolicy.MATCH_HOST, 1))
        assertEquals("one_cpu", RuntimePolicy.topology(1, 1))
        assertEquals("cpu_count=6", RuntimePolicy.topology(6, 8))
        for (count in listOf(-1, 2, 9, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { RuntimePolicy.topology(count, 1) }
        }
    }

    @Test fun existingInstallsKeepTheirNetworkChoiceAndNewInstallsGetInternet() {
        assertEquals(NetworkMode.INTERNET, RuntimePolicy.networkMode(null, false, false))
        assertEquals(NetworkMode.OFFLINE, RuntimePolicy.networkMode(null, true, false))
        assertEquals(NetworkMode.HTTPS, RuntimePolicy.networkMode(null, true, true))
        for (choice in NetworkMode.entries) {
            assertEquals(choice, RuntimePolicy.networkMode(choice.name, true, true))
        }
    }

    @Test fun diskSizeUsesLongOffsetsAndOnlyTheSupportedSet() {
        assertEquals(16L shl 30, RuntimePolicy.diskBytes(HostState().diskGiB))
        assertEquals(1L shl 40, RuntimePolicy.diskBytes(1024))
        for (gib in listOf(-4, 0, 1, 1000, 2048)) {
            assertThrows(IllegalArgumentException::class.java) { RuntimePolicy.diskBytes(gib) }
        }
    }

    @Test fun noAgentOrPortOnUnreadyOrOldGuests() {
        val older = HostState(phase = Phase.ACTIVE, backend = Backend.AVF)
        assertFalse(older.bridgeAvailable)
        assertFalse(older.previewAvailable)
        val active = older.copy(guestCapabilities = setOf("agent-v1", "preview-v1"))
        assertTrue(active.bridgeAvailable)
        assertTrue(active.previewAvailable)
        assertFalse(active.copy(phase = Phase.STOPPING).bridgeAvailable)
        assertFalse(active.copy(phase = Phase.IDLE).previewAvailable)
        assertTrue(older.copy(backend = Backend.NATIVE).bridgeAvailable)
    }

    @Test fun requestOnlyInForegroundAndOnce() {
        for (access in Access.entries) {
            assertEquals(access == Access.NEEDS_CONSENT, RuntimePolicy.shouldRequest(access, true, false))
            assertFalse(RuntimePolicy.shouldRequest(access, false, false))
            assertFalse(RuntimePolicy.shouldRequest(access, true, true))
        }
    }

    @Test fun nativeKernelMustMatchTheBundledLinuxImage() {
        assertEquals(Capability.OLD_ANDROID, RuntimePolicy.deviceLimit(34, "aarch64"))
        assertEquals(Capability.WRONG_ABI, RuntimePolicy.deviceLimit(35, "x86_64"))
        assertNull(RuntimePolicy.deviceLimit(35, "aarch64"))
    }

    @Test fun protectedOnlyAndKvmDoNotImplyCustomSupport() {
        val info = RuntimePolicy::parseVmInfo
        assertEquals(Capability.NO_VM, info(0, "VMs are not supported.\n/dev/kvm exists.").capability)
        val protected = info(0, "Only protected VMs are supported.")
        assertEquals(Capability.PROTECTED_ONLY, protected.capability)
        assertTrue(protected.protectedVm)
        assertFalse(protected.nonProtectedVm)
        assertFalse(info(1, "Only protected VMs are supported.").protectedVm)
        assertEquals(Capability.UNAVAILABLE, info(0, "/dev/kvm exists.").capability)
        assertEquals(Capability.UNAVAILABLE, info(1, "Both protected and non-protected VMs are supported.").capability)
        for (line in listOf("Only non-protected VMs are supported.", "Both protected and non-protected VMs are supported.")) {
            val parsed = info(0, "$line\nHypervisor version: 1.0")
            assertEquals(Capability.CUSTOM_CANDIDATE, parsed.capability)
            assertEquals(line.startsWith("Both"), parsed.protectedVm)
            assertTrue(parsed.nonProtectedVm)
        }
    }

    @Test fun protectedOnlyVmInfoRemainsUsableWithoutKvmNode() {
        val parsed = RuntimePolicy.parseVmInfo(
            0,
            "Only protected VMs are supported.\n" +
                "Hypervisor version: Gunyah\n/dev/kvm does not exist.\n/dev/gunyah exists."
        )
        assertEquals(Capability.PROTECTED_ONLY, parsed.capability)
        assertTrue(parsed.protectedVm)
        assertFalse(parsed.nonProtectedVm)
    }

    @Test fun autoPrioritizesAuthorizedAvfAndPinnedModeDoesNotDowngrade() {
        for (access in Access.entries) for (probe in Capability.entries) {
            val ready = access == Access.GRANTED && probe == Capability.CUSTOM_CANDIDATE
            assertEquals(Backend.NATIVE, RuntimePolicy.decide(Preference.NATIVE, access, probe))
            assertEquals(if (ready) Backend.AVF else null, RuntimePolicy.decide(Preference.AVF, access, probe))
            assertEquals(ready, RuntimePolicy.decide(Preference.AUTO, access, probe) == Backend.AVF)
        }
        assertNull(RuntimePolicy.decide(Preference.AUTO, Access.GRANTED, Capability.CHECKING))
        assertEquals(Backend.NATIVE, RuntimePolicy.decide(Preference.AUTO, Access.MISSING, Capability.NO_VM))
        assertEquals(Backend.PROTECTED, RuntimePolicy.decide(
            Preference.PROTECTED, Access.GRANTED, Probe(Capability.PROTECTED_ONLY, protectedVm = true)
        ))
        assertNull(RuntimePolicy.decide(Preference.PROTECTED, Access.GRANTED, Probe(Capability.PROTECTED_ONLY)))
    }
}
