package io.github.cordihost

import io.github.cordihost.ui.BufferDamage
import io.github.cordihost.ui.Damage
import io.github.cordihost.ui.Projection
import org.junit.Assert.*
import org.junit.Test

class BufferDamageTest {
    private val projection = Projection(0f, 0f, 1f, 320, 256, 320, 256)
    private val a = Damage(10, 10, 15, 19)
    private val b = Damage(100, 101, 120, 130)
    private val c = Damage(40, 60, 50, 70)

    @Test fun eachBackBufferRepairsOnlyChangesSinceItWasLastDrawn() {
        val tracker = BufferDamage()
        assertNull(tracker.repair(1, projection, a))
        assertNull(tracker.repair(2, projection, a))
        assertEquals(Damage(8, 8, 122, 132), tracker.repair(2, projection, b))
        // The previous repair included a but its own change was only b.
        assertEquals(Damage(38, 58, 122, 132), tracker.repair(2, projection, c))
        assertEquals(Damage(8, 8, 122, 132), tracker.repair(3, projection, a))
        assertEquals(projection.project(c), tracker.repair(1, projection, c))
        assertNull(tracker.repair(0, projection, a))
        assertNull(tracker.repair(Int.MAX_VALUE, projection, a))
        assertNull(tracker.repair(-1, projection, a))
    }

    @Test fun projectionChangesAndTextureRebuildsInvalidateOlderBuffers() {
        for (next in listOf(projection.copy(top = 40f), projection.copy(left = -80f),
            projection.copy(scale = 1.2f), projection.copy(viewWidth = 260),
            projection.copy(bufferHeight = 512))) {
            val tracker = BufferDamage()
            assertNull(tracker.repair(0, projection, null))
            assertNotNull(tracker.repair(1, projection, a))
            assertNull(tracker.repair(1, next, b))
            assertNull(tracker.repair(2, next, c))
            assertNotNull(tracker.repair(2, next, c))
            assertNull(tracker.repair(1, next, null))
            assertNull(tracker.repair(2, next, b))
        }
    }

    @Test fun fractionalZoomAddsSamplingMarginsAndClipsToBufferBounds() {
        val view = Projection(8.5f, -2.5f, 1.25f, 200, 100, 400, 200)
        assertEquals(Damage(38, 16, 58, 46), view.project(a))
        assertEquals(Damage(0, 0, 320, 256), projection.project(Damage(0, 0, 320, 256)))
        assertEquals(0, view.project(Damage(260, 0, 265, 4)).width)
        assertEquals(0, view.copy(left = -200f).project(a).width)
        assertEquals(0, view.copy(top = -200f).project(a).height)
    }
}
