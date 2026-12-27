package io.github.cordihost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import io.github.cordihost.host.DesktopFrame
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue

/** Only generate a flat copy for independent pixel assertions and artifacts. */
internal fun DesktopFrame.snapshot(): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    .also { draw(Canvas(it), null) }

/** The empty Thunar frame, the blue Android dock icon and the mountain
 * wallpaper must not satisfy the file-manager readiness check. */
internal fun visibleFolders(frame: Bitmap): Boolean {
    val image = Bitmap.createScaledBitmap(frame, 160, 240, true)
    val pixels = IntArray(image.width * image.height)
    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
    if (image !== frame) image.recycle()
    return pixels.count {
        val r = Color.red(it)
        val g = Color.green(it)
        val b = Color.blue(it)
        r in 81..184 && g in 138..213 && b > 221 && b - g >= 24 && b - r > 64
    } > 125
}

internal fun captureDiagnostic(name: String) {
    val test = InstrumentationRegistry.getInstrumentation()
    runCatching {
        val screen = test.uiAutomation.takeScreenshot() ?: return
        try {
            test.targetContext.openFileOutput(name, Context.MODE_PRIVATE).use {
                screen.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            screen.recycle()
        }
    }
}

/** A visible Compose node can still be behind the launch screen or a pending
 * WebView compositor frame. Inspect the screenshot, not just the view tree. */
internal fun captureRenderedScreen(name: String, contentReady: (Bitmap) -> Boolean = { true }) {
    val test = InstrumentationRegistry.getInstrumentation()
    val deadline = SystemClock.elapsedRealtime() + 30000
    do {
        SystemClock.sleep(600)
        val screen = test.uiAutomation.takeScreenshot() ?: continue
        try {
            val sample = Bitmap.createScaledBitmap(screen, 360, 800, true)
            val pixels = IntArray(360 * 800)
            sample.getPixels(pixels, 0, 360, 0, 0, 360, 800)
            if (sample !== screen) sample.recycle()
            val region = when (name) {
                "android-desktop.png" -> if (screen.width > screen.height) 150 until 600 else 321 until 465
                "exchange.png" -> 200 until 620
                "consent.png", "incoming.png", "desktop-file-copy.png" -> 305 until 520
                "preview.png" -> 490 until 755
                "browser.png" -> 40 until 400
                "home.png" -> 130 until 450
                else -> 120 until 320
            }
            var bright = 0
            var dark = 0
            for (y in region) for (x in 5 until 355) {
                val color = pixels[y * 360 + x]
                val light = Color.red(color) + Color.green(color) + Color.blue(color)
                if (light > 370) bright++
                if (light in 20..260) dark++
            }
            val finalAttempt = SystemClock.elapsedRealtime() >= deadline
            val ready = bright > 80 && dark > 4000 && contentReady(screen)
            if (ready || finalAttempt) {
                test.targetContext.openFileOutput(name, Context.MODE_PRIVATE).use {
                    assertTrue(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                assertTrue("$name did not render: highlights=$bright shadows=$dark", ready)
                return
            }
        } finally {
            screen.recycle()
        }
    } while (SystemClock.elapsedRealtime() < deadline)
    error("Unable to capture $name")
}
