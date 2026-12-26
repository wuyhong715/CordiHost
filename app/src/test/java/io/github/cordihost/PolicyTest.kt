package io.github.cordihost

import io.github.cordihost.host.*
import org.junit.Assert.*
import org.junit.Test

class PolicyTest {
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
        assertEquals(Capability.PROTECTED_ONLY, info(0, "Only protected VMs are supported.").capability)
        assertEquals(Capability.UNAVAILABLE, info(0, "/dev/kvm exists.").capability)
        assertEquals(Capability.UNAVAILABLE, info(1, "Both protected and non-protected VMs are supported.").capability)
        for (line in listOf("Only non-protected VMs are supported.", "Both protected and non-protected VMs are supported.")) {
            assertEquals(Capability.CUSTOM_CANDIDATE, info(0, "$line\nHypervisor version: 1.0").capability)
        }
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
    }
}
