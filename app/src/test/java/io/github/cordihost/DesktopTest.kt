package io.github.cordihost

import android.view.KeyEvent
import io.github.cordihost.host.*
import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.ui.DesktopKeys
import io.github.cordihost.ui.DesktopViewport
import io.github.cordihost.ui.Pixel
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DesktopTest {
    @Test fun pendingWindowQueriesNeverPileUpBehindSlowDesktopApps() {
        val sent = mutableListOf<String>()
        var accepting = true
        val link = DesktopLink({ sent.add(it.decodeToString().split(' ')[1]); accepting }) {}
        repeat(100) { link.requestWindows(it * 100L) }
        assertEquals(listOf("WINDOWS"), sent)
        assertTrue(link.input("X", "key a"))
        link.requestWindows(10000)
        assertEquals(listOf("WINDOWS", "X", "WINDOWS"), sent)
        link.receive(Packet("WINDOWS", "[]".toByteArray()))
        link.requestWindows(10001)
        link.reset()
        accepting = false
        link.requestWindows(10002)
        accepting = true
        link.requestWindows(10003)
        link.requestWindows(10004)
        assertEquals(5, sent.count { it == "WINDOWS" })
    }

    @Test fun oneOutstandingFrameWhileTheEmulatedDesktopIsStarting() {
        val requests = mutableListOf<String>()
        val link = DesktopLink({ requests.add(it.decodeToString().split(' ')[1]); true }) {}
        fun request(at: Long, force: Boolean = false) = link.requestFrame(force, true, watch = true, now = at)
        request(100, true)
        for (time in 101L..60099L step 4000) request(time)
        assertEquals(listOf("FRAME"), requests)
        request(60100)
        assertEquals(listOf("FRAME", "FRAME"), requests)
        link.receive(Packet("JPEG", byteArrayOf()))
        request(60200)
        link.hidden()
        assertEquals(listOf("FRAME", "FRAME", "FRAME", "UNWATCH"), requests)
    }

    @Test fun directTouchDoubleClicksRespectTheCurrentZoomAndAdjacentTargets() {
        val v = DesktopViewport()
        v.layout(360, 600, 720, 1200)
        val first = Pixel(100, 120)
        val nearby = Pixel(110, 124)
        val adjacent = Pixel(120, 120)
        assertEquals(first, v.secondTap(first, nearby, 9f))
        assertEquals(adjacent, v.secondTap(first, adjacent, 16f))
        v.transform(80f, 90f, 0f, 0f, 4f)
        assertEquals(nearby, v.secondTap(first, nearby, 9f))
        assertEquals(3, DesktopKeys.pointerModifiers(KeyEvent.META_SHIFT_RIGHT_ON or KeyEvent.META_CTRL_ON))
        assertEquals(1, DesktopKeys.pointerModifiers(KeyEvent.META_SHIFT_ON))
        assertEquals(2, DesktopKeys.pointerModifiers(KeyEvent.META_CTRL_LEFT_ON))
        assertEquals(0, DesktopKeys.pointerModifiers(KeyEvent.META_ALT_ON or KeyEvent.META_META_ON))
    }

    @Test fun textSharedFromAndroidUsesAnOptionalLocalName() {
        assertTrue(textFileName("").matches(Regex("shared-[0-9]+[.]txt")))
        assertEquals("旅行手记.txt", textFileName(" 旅行手记 "))
        assertEquals("N.TXT", textFileName("N.TXT"))
        assertEquals("auto.sh.txt", textFileName("auto.sh"))
        for (name in listOf("sub/note", "bad\u0000", "超".repeat(90), ".cordi-incoming-one")) {
            assertThrows(IllegalArgumentException::class.java) { textFileName(name) }
        }
    }

    @Test fun desktopViewersRequireNewGuestAndRecognizedDocuments() {
        val legacy = HostState(backend = Backend.AVF, phase = Phase.ACTIVE, guestCapabilities = setOf("surface-v1"))
        assertFalse(legacy.desktopDocuments)
        val ready = legacy.copy(guestCapabilities = legacy.guestCapabilities + "document-v1")
        assertTrue(ready.desktopDocuments)
        assertFalse(ready.copy(phase = Phase.STOPPING).desktopDocuments)
        assertFalse(ready.copy(backend = Backend.NATIVE).desktopDocuments)
        assertEquals(DesktopViewer.EDITOR, DesktopViewer.forFile(SharedFile("文档 2026.Md", 3)))
        assertEquals(DesktopViewer.IMAGES, DesktopViewer.forFile(SharedFile("-青岚.JPEG", 31)))
        assertNull(DesktopViewer.forFile(SharedFile("目录.jpg", 0, true)))
        assertNull(DesktopViewer.forFile(SharedFile("image.png.desktop", 92)))
        assertNull(DesktopViewer.forFile(SharedFile("foo", 0)))
    }

    @Test fun unchangedFramesReducePollingAndNewInputRestoresTheInteractiveRate() {
        val link = DesktopLink({ true }) { fail(it) }
        assertEquals(78L, link.interval(true))
        assertEquals(50L, link.interval(false))
        repeat(10) { link.receive(Packet("JPEG", byteArrayOf())) }
        assertEquals(145L, link.interval(true))
        repeat(20) { link.receive(Packet("JPEG", byteArrayOf())) }
        link.input("WINDOWS")
        assertEquals(320L, link.interval(false))
        link.input("X", "key a")
        assertEquals(50L, link.interval(false))
    }
    @Test fun letterboxIsIgnoredButDragReleaseIsClamped() {
        val v = DesktopViewport()
        assertNull(v.point(0f, 0f))
        v.layout(1600, 640, 1024, 640)
        assertNull(v.point(287f, 80f))
        assertNull(v.point(1312f, 80f))
        assertEquals(Pixel(0, 0), v.point(288f, 0f))
        assertEquals(Pixel(512, 320), v.point(800f, 320f))
        assertEquals(Pixel(1023, 639), v.point(1800f, 900f, true))
        assertNull(v.point(Float.NaN, 50f))
    }

    @Test fun pinchKeepsItsAnchorAndClampsTheVisibleArea() {
        val v = DesktopViewport()
        v.layout(1280, 800, 1280, 800)
        val anchor = v.point(355f, 270f)
        v.transform(355f, 270f, 0f, 0f, 2f)
        assertEquals(anchor, v.point(355f, 270f))
        v.transform(120f, 90f, 10000f, 10000f, 50f)
        assertEquals(5f, v.zoom, 0.001f)
        assertEquals(Pixel(0, 0), v.point(0f, 0f))
        v.reveal(1000f, 720f)
        assertTrue(v.left + v.scale * 1000f in 0f..1280f)
        assertTrue(v.top + v.scale * 720f in 0f..800f)
        v.layout(400, 600, 720, 1024)
        assertEquals(1f, v.zoom, 0f)
        assertEquals(Pixel(360, 512), v.point(200f, 300f))
        v.transform(20f, 30f, 0f, 0f, Float.NaN)
        assertEquals(1f, v.zoom, 0f)
    }

    @Test fun longPhonesUseTheAvailableWidthInBothOrientations() {
        assertEquals(DesktopMode.PHONE, DesktopMode.automatic(411, 914))
        assertEquals(DesktopMode.PANORAMA, DesktopMode.automatic(914, 411))
        assertEquals(DesktopMode.PORTRAIT, DesktopMode.automatic(700, 1000))
        assertEquals(DesktopMode.STANDARD, DesktopMode.automatic(916, 700))
        assertEquals(DesktopMode.WIDE, DesktopMode.automatic(1280, 840))
    }

    @Test fun allSizesRoundTripForBothInputDevices() {
        for (mode in DesktopMode.entries) {
            for (area in listOf(411 to 780, 2000 to 1136, 873 to 340, 480 to 130)) {
                val v = DesktopViewport()
                v.layout(area.first, area.second, mode.width, mode.height)
                assertEquals(Pixel(mode.width / 2, mode.height / 2),
                    v.point(area.first / 2f, area.second / 2f))
                for (x in 1 until mode.width step 19) for (y in 1 until mode.height step 39) {
                    assertEquals(Pixel(x, y), v.point(v.left + x * v.scale, v.top + y * v.scale))
                }
            }
        }
    }

    @Test fun keyboardLeavesAndroidNavigationAlone() {
        val key = DesktopKeys::command
        assertEquals("key A", key(KeyEvent.KEYCODE_A, 65, 0, true))
        assertEquals("chord 3 c", key(KeyEvent.KEYCODE_C, 99, 3, true))
        assertEquals("chord 2 s", key(KeyEvent.KEYCODE_S, 0, 2, true))
        assertEquals("chord 4 Tab", key(KeyEvent.KEYCODE_TAB, 9, 4, true))
        assertEquals("key F12", key(KeyEvent.KEYCODE_F12, 0, 0, true))
        assertEquals("key Return", key(KeyEvent.KEYCODE_NUMPAD_ENTER, 13, 0, true))
        assertEquals("key Delete", key(KeyEvent.KEYCODE_FORWARD_DEL, 0, 0, true))
        assertEquals("key BackSpace", key(KeyEvent.KEYCODE_DEL, 8, 0, false))
        assertNull(key(KeyEvent.KEYCODE_A, 97, 2, false))
        for (code in listOf(KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP)) {
            assertNull(key(code, 0, 0, true))
        }
    }

    @Test fun unsignedPatchBoundsRejectTruncatedOrOffscreenUpdates() {
        fun header(x: Int, y: Int) = ByteBuffer.allocate(9)
            .putShort(1024).putShort(640).putShort(x.toShort()).putShort(y.toShort()).array()
        assertThrows(IllegalArgumentException::class.java) { PatchBounds.parse(ByteArray(8)) }
        val corner = PatchBounds.parse(header(1023, 639))
        assertTrue(corner.fits(1, 1))
        assertFalse(corner.fits(1, 2))
        assertFalse(corner.fits(0, 0))
        assertFalse(PatchBounds.parse(header(-1, -1)).fits(1, 1))
        assertTrue(PatchBounds.parse(header(0, 0)).fits(1024, 640))
    }

    @Test fun windowsAndFramePayloadsUseTheirOwnBounds() {
        assertTrue(validDesktopText("汉".repeat(2730)))
        assertFalse(validDesktopText("汉".repeat(2731)))
        assertFalse(validDesktopText("word\u0000"))
        val bytes = ByteArray(45000) { it.toByte() }
        for (type in listOf("WINDOWS", "PATCH", "TEXT", "SUBMIT", "TABIN")) {
            val payload = if (type == "PATCH" || type == "WINDOWS") bytes else bytes.copyOf(4100)
            val packet = "CH1 $type " + Base64.getEncoder().encodeToString(payload) + "\n"
            val received = mutableListOf<Packet>()
            if (type == "PATCH" || type == "WINDOWS") {
                ConsoleCodec.read(packet.byteInputStream()) { received.add(it) }
                assertArrayEquals(payload, received.single().body)
            } else assertArrayEquals(packet.toByteArray(), ConsoleCodec.guest(type, payload))
        }
        val sample = """{"id":4294967295,"title":" 文本\n\u202e窗口 ","program":"Mousepad","active":true}"""
        val windows = decodeWindows("[$sample,$sample]")
        assertEquals(DesktopWindow(4294967295L, "文本窗口", "Mousepad", true), windows.single())
        val hidden = sample.replace("\"active\":true", "\"maximized\":true,\"minimized\":true")
        assertEquals(windows.single().copy(active = false, minimized = true, maximized = true),
            decodeWindows("[$hidden]").single())
        assertThrows(IllegalArgumentException::class.java) { decodeWindows("[${List(25) { sample }.joinToString()}]") }
    }

    @Test fun clipboardOnlyCompletesMatchingForegroundRequest() = runBlocking {
        var last = byteArrayOf()
        val link = DesktopLink({ last = it; true }) { fail(it) }
        val result = async(start = CoroutineStart.UNDISPATCHED) { link.readClipboard() }
        val token = Base64.getDecoder().decode(String(last).trim().substringAfterLast(' '))
        assertEquals(8, token.size)
        val mismatch = token.clone().apply { this[0] = (this[0] + 1).toByte() }
        link.receive(Packet("CLIP", mismatch + "old".toByteArray()))
        link.receive(Packet("CLIP", token + ByteArray(8193)))
        assertFalse(result.isCompleted)
        link.receive(Packet("CLIP", token + "今天".toByteArray()))
        assertEquals("今天", result.await())
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { link.readClipboard() }
        link.cancelClipboard()
        link.receive(Packet("CLIP", token + "old".toByteArray()))
        assertNull(cancelled.await())
    }
}
