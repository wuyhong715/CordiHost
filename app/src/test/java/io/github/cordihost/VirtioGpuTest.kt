package io.github.cordihost

import io.github.cordihost.host.Backend
import io.github.cordihost.host.HostState
import io.github.cordihost.host.Phase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtioGpuTest {
    @Test fun capabilityIsReportedOnlyForAnActiveGuest() {
        val cap = setOf("surface-v1", "virtio-gpu-v1")
        assertTrue(HostState(backend = Backend.SOFTWARE, phase = Phase.ACTIVE, guestCapabilities = cap).virtioGpuAvailable)
        assertTrue(HostState(backend = Backend.AVF, phase = Phase.ACTIVE, guestCapabilities = cap).virtioGpuAvailable)
        assertFalse(HostState(backend = Backend.NATIVE, phase = Phase.ACTIVE, guestCapabilities = cap).virtioGpuAvailable)
        assertFalse(HostState(backend = Backend.SOFTWARE, phase = Phase.IDLE, guestCapabilities = cap).virtioGpuAvailable)
        assertFalse(HostState(backend = Backend.SOFTWARE, phase = Phase.ACTIVE, guestCapabilities = setOf("surface-v1")).virtioGpuAvailable)
    }

    @Test fun graphicsMarkersStaySeparateFromNativeRuntimeState() {
        val cap = setOf("surface-v1", "drm-v1", "egl-userspace-v1", "vulkan-userspace-v1", "native-display-v1")
        val pending = HostState(backend = Backend.AVF, phase = Phase.ACTIVE,
            avfGfxstream = true, guestCapabilities = cap)
        assertTrue(pending.drmAvailable)
        assertTrue(pending.eglAvailable)
        assertTrue(pending.vulkanAvailable)
        assertTrue(pending.nativeDisplayAvailable)
        assertFalse(pending.nativeDisplayActive)

        val active = pending.copy(nativeDisplayActive = true)
        assertTrue(active.nativeDisplayActive)
        val failed = pending.copy(nativeDisplayFailed = true)
        assertTrue(failed.nativeDisplayAvailable)
        assertTrue(failed.nativeDisplayFailed)
    }
}
