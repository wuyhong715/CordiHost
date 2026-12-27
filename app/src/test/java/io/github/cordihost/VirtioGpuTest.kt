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
}
