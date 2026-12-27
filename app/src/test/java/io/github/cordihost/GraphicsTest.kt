package io.github.cordihost

import io.github.cordihost.host.Graphics
import io.github.cordihost.host.Performance
import io.github.cordihost.host.watchInterval
import org.junit.Assert.*
import org.junit.Test

class GraphicsTest {
    @Test fun fasterPacingRequiresAnActiveHardwarePath() {
        for (graphics in listOf(Graphics(), Graphics("Adreno"), Graphics(fallback = true),
            Graphics("ANGLE (Google, Vulkan 1.3 SwiftShader Device)", true),
            Graphics("Mesa llvmpipe", true), Graphics("softpipe", true), Graphics(active = true))) {
            assertEquals(66L, watchInterval(true, graphics))
            assertEquals(33L, watchInterval(false, graphics))
        }
        for (driver in listOf("Adreno (TM) 740", "Mali-G78", "ANGLE (Qualcomm, Vulkan)")) {
            val graphics = Graphics(driver, true)
            assertEquals(33L, watchInterval(true, graphics))
            assertEquals(17L, watchInterval(false, graphics))
        }
    }

    @Test fun zoomAndRecreationCountAsSwapsButDoNotDuplicateGuestDraws() {
        val meter = Performance()
        val graphics = Graphics("Example", true)
        meter.renderer(graphics)
        meter.swapped(1, 0L, true, 1, 10000, 10000, 2000000L)
        meter.swapped(1, 0L, false, 0, 0, 10000, 1000000L)
        meter.swapped(3, 0L, false, 2, 100, 10000, 3000000L)
        meter.swapped(3, 0L, true, 3, 10100, 10000, 4000000L)
        meter.drawn(2, 0L)
        val stats = meter.snapshot()
        assertEquals(2L, stats.displayed)
        assertEquals(4L, stats.texture.swaps)
        assertEquals(2L, stats.texture.rebuilds)
        assertEquals(6L, stats.texture.uploads)
        assertEquals(80800L, stats.texture.bytes)
        assertEquals(120000L, stats.texture.fullBytes)
        assertEquals(2000L, stats.texture.submitP50Us)
        assertEquals(4000L, stats.texture.submitP95Us)
        assertEquals(graphics, stats.texture.graphics)
    }
}
