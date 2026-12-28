package io.github.cordihost.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.view.ViewConfiguration
import androidx.core.graphics.withTranslation
import io.github.cordihost.host.DesktopFrame
import io.github.cordihost.host.HostController
import io.github.cordihost.host.Graphics
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.truncate

/** The display remains an ordinary, focusable Android view. No pointer capture,
 * accessibility service or global keyboard listener is needed for hot-plug. */
@SuppressLint("ViewConstructor")
internal class DesktopSurface(context: Context, private val host: HostController) : FrameLayout(context) {
    private val meter = host.performance
    private var requested: Boolean? = null
    private var layer: DesktopGlView? = null
    private val viewport = DesktopViewport()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursor = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val pointer = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_ARROW)
    private var frame: DesktopFrame? = null
    private var modern = false
    private var pad = false
    private var mouseButtons = 0
    private var modifiers = 0
    private var last = Pixel(0, 0)
    private var cx = 0f
    private var cy = 0f
    private var showCursor = false
    private var scrollV = 0f
    private var scrollH = 0f

    private var first: Pixel? = null
    private var startX = 0f
    private var startY = 0f
    private var touchX = 0f
    private var touchY = 0f
    private var dragging = false
    private var moved = false
    private var multi = false
    private var pinch = false
    private var span = 0f
    private var firstSpan = 0f
    private var previousTap = -1000L
    private var padDrag = false
    private var nativeView: SurfaceView? = null
    private var nativeCursor: View? = null

    init {
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setDefaultFocusHighlightEnabled(false)
    }

    /** Present the crosvm Android display surface in this view. The regular
     * image compositor remains available as the fallback path. */
    fun nativeDisplay(enabled: Boolean) {
        if (enabled == (nativeView != null)) return
        if (!enabled) {
            nativeView?.let { removeView(it) }
            nativeCursor?.let { removeView(it) }
            nativeView = null
            nativeCursor = null
            host.clearDisplaySurface()
            meter.renderer(Graphics())
            redraw()
            return
        }
        layer?.let { removeView(it) }
        layer = null
        meter.renderer(Graphics("gfxstream", active = true))
        // Native scanout does not produce DesktopFrame callbacks, so keep the
        // Android cursor state in sync explicitly instead of relying on show().
        showCursor = pad
        val view = SurfaceView(context).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            setOnTouchListener { _, event -> this@DesktopSurface.onTouchEvent(event) }
            setOnGenericMotionListener { _, event -> this@DesktopSurface.onGenericMotionEvent(event) }
            setOnHoverListener { _, event -> this@DesktopSurface.onHoverEvent(event) }
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    if (!host.attachDisplaySurface(holder.surface)) {
                        nativeDisplay(false)
                    }
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    val resized = viewport.width != width || viewport.height != height
                    viewport.layout(this@DesktopSurface.width, this@DesktopSurface.height, width, height)
                    if (resized) {
                        cx = width / 2f
                        cy = height / 2f
                        last = padPixel()
                    }
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    host.clearDisplaySurface()
                }
            })
        }
        nativeView = view
        val cursorOverlay = object : View(context) {
            init {
                isFocusable = false
                isClickable = false
                setWillNotDraw(false)
            }

            override fun onDraw(canvas: Canvas) {
                if (showCursor) drawCursor(canvas)
            }
        }
        nativeCursor = cursorOverlay
        addView(view, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(cursorOverlay, 1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        viewport.layout(width, height, width, height)
        invalidate()
    }

    /** Update pointer-overlay mode when native scanout is active. The bitmap
     * path receives this through show(), while the Surface path has no frame
     * callback to carry the trackpad flag. */
    fun trackpad(enabled: Boolean) {
        pad = enabled
        if (nativeView != null) {
            showCursor = enabled
            nativeCursor?.invalidate()
            invalidate()
        }
    }

    fun accelerate(enabled: Boolean) {
        if (enabled == requested) return
        requested = enabled
        layer?.let { removeView(it) }
        meter.renderer(Graphics())
        layer = if (!enabled) null else DesktopGlView(context, meter) { failed ->
            if (failed === layer) {
                layer = null
                removeView(failed)
                meter.renderer(Graphics(fallback = true))
                invalidate()
            }
        }.also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        redraw()
    }

    private fun redraw(overlay: Boolean = true) {
        nativeCursor?.invalidate()
        val image = frame ?: return
        val gl = layer
        if (gl != null && width > 0 && height > 0) {
            gl.show(DesktopScene(image, viewport.left, viewport.top, viewport.scale, width, height))
        }
        if (gl == null || overlay) invalidate()
    }

    fun show(bitmap: DesktopFrame, workstation: Boolean, trackpad: Boolean) {
        val resized = viewport.width != bitmap.width || viewport.height != bitmap.height
        val overlay = pad != trackpad || resized
        if (overlay) {
            cancelInput()
            showCursor = trackpad
        }
        pad = trackpad
        modern = workstation
        frame = bitmap
        viewport.layout(width, height, bitmap.width, bitmap.height)
        if (resized) {
            cx = bitmap.width / 2f
            cy = bitmap.height / 2f
            last = padPixel()
        }
        redraw(overlay)
    }

    fun fit() {
        viewport.fit()
        redraw()
    }

    fun zoomIn() {
        viewport.transform(width / 2f, height / 2f, 0f, 0f, 1.5f)
        redraw()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != w || oldh != h) cancelInput()
        viewport.layout(w, h, viewport.width, viewport.height)
        redraw()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (nativeView != null) {
            return
        }
        val image = frame ?: return
        val scale = viewport.scale
        val left = viewport.left
        val top = viewport.top
        if (layer == null) {
            canvas.withTranslation(left, top) {
                scale(scale, scale)
                image.draw(this, paint)
            }
            meter.drawn(image.revision, image.decodeStarted)
        }
        if (showCursor) {
            drawCursor(canvas, left + cx * scale, top + cy * scale)
        }
    }

    private fun drawCursor(canvas: Canvas, x: Float = leftCursor(), y: Float = topCursor()) {
        cursor.style = Paint.Style.STROKE
        cursor.strokeWidth = 4f * density
        cursor.color = 0xcc0c161a.toInt()
        canvas.drawCircle(x, y, 7 * density, cursor)
        cursor.strokeWidth = 2f * density
        cursor.color = 0xff96ffdc.toInt()
        canvas.drawCircle(x, y, 7 * density, cursor)
        cursor.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 1.7f * density, cursor)
    }

    private fun leftCursor() = viewport.left + cx * viewport.scale
    private fun topCursor() = viewport.top + cy * viewport.scale

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon = pointer

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isFocused && !event.isSystem) {
            val command = DesktopKeys.map(event, modern)
            if (command != null) {
                if (event.action == KeyEvent.ACTION_DOWN) host.desktopInput(command)
                return true
            }
            if (modern && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed &&
                event.unicodeChar in 160..0x10ffff) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    host.sendDesktopText(String(Character.toChars(event.unicodeChar)), false)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dispatch(action: String, pixel: Pixel, button: Int = 1) {
        last = pixel
        val suffix = if (modifiers != 0 && "pointer-v2" in host.state.value.guestCapabilities &&
            (action != "move" || dragging || mouseButtons != 0)) " $modifiers" else ""
        host.desktopInput("$action ${pixel.x} ${pixel.y} $button$suffix")
    }

    private fun cancelInput() {
        modifiers = 0
        if (dragging) dispatch("up", last)
        if (mouseButtons != 0) changeButtons(0, last)
        dragging = false
        first = null
        multi = false
        padDrag = false
        previousTap = -1000L
        scrollV = 0f
        scrollH = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelInput()
    }

    override fun onDetachedFromWindow() {
        cancelInput()
        nativeDisplay(false)
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        super.performClick()
        dispatch("click", last)
        return true
    }

    private fun changeButtons(next: Int, point: Pixel) {
        val changed = next xor mouseButtons
        fun transition(flag: Int, x11: Int) {
            if (changed and flag != 0) dispatch(if (next and flag != 0) "down" else "up", point, x11)
        }
        transition(MotionEvent.BUTTON_PRIMARY, 1)
        transition(MotionEvent.BUTTON_TERTIARY, 2)
        transition(MotionEvent.BUTTON_SECONDARY, 3)
        mouseButtons = next
    }

    private fun scroll(point: Pixel, vertical: Float, horizontal: Float) {
        if (!vertical.isFinite() || !horizontal.isFinite()) return
        fun steps(signed: Float, positive: Int, negative: Int): Float {
            val count = truncate(signed).toInt().coerceIn(-12, 12)
            repeat(abs(count)) { dispatch("click", point, if (count > 0) positive else negative) }
            return signed - truncate(signed)
        }
        scrollV = steps(scrollV + vertical, 4, 5)
        if (modern) scrollH = steps(scrollH + horizontal, 7, 6)
    }

    private fun MotionEvent.mouse() = isFromSource(InputDevice.SOURCE_MOUSE) ||
        getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

    private fun mouseEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        previousTap = -1000L
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelInput()
            return true
        }
        val p = viewport.point(event.x, event.y, mouseButtons != 0) ?: return false
        if (showCursor) {
            showCursor = false
            invalidate()
        }
        cx = p.x.toFloat()
        cy = p.y.toFloat()
        modifiers = DesktopKeys.pointerModifiers(event.metaState)
        when (action) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_MOVE ->
                if (p != last) dispatch("move", p)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {
                if (first != null || multi) {
                    cancelInput()
                    modifiers = DesktopKeys.pointerModifiers(event.metaState)
                }
                requestFocus()
                // Android can deliver both DOWN/UP and BUTTON_PRESS/RELEASE.
                // Track the mask so a physical click only reaches X11 once.
                val mask = when (action) {
                    MotionEvent.ACTION_UP -> 0
                    MotionEvent.ACTION_DOWN -> event.buttonState.takeIf { it != 0 } ?: MotionEvent.BUTTON_PRIMARY
                    MotionEvent.ACTION_BUTTON_PRESS -> event.buttonState or event.actionButton
                    else -> event.buttonState and event.actionButton.inv()
                }
                changeButtons(mask and 7, p)
            }
            MotionEvent.ACTION_SCROLL -> scroll(p, event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                event.getAxisValue(MotionEvent.AXIS_HSCROLL))
            else -> return false
        }
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean =
        if (event.mouse() && mouseEvent(event)) true else super.onHoverEvent(event)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        if (event.mouse() && mouseEvent(event)) true else super.onGenericMotionEvent(event)

    private fun padPixel() = Pixel(cx.roundToInt(), cy.roundToInt())

    private fun pair(event: MotionEvent, begin: Boolean) {
        val x = (event.getX(0) + event.getX(1)) / 2
        val y = (event.getY(0) + event.getY(1)) / 2
        val distance = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1)).coerceAtLeast(1f)
        if (begin) {
            if (dragging) dispatch("up", last)
            dragging = false
            multi = true
            pinch = viewport.zoom > 1f
            firstSpan = distance
            previousTap = -1000L
            scrollV = 0f
            scrollH = 0f
        } else {
            val dx = x - touchX
            val dy = y - touchY
            if (abs(distance - firstSpan) > slop) pinch = true
            if (pinch) {
                viewport.transform(touchX, touchY, dx, dy, distance / span.coerceAtLeast(1f))
                redraw()
            } else {
                val p = if (pad) padPixel() else viewport.point(x, y)
                if (p != null) scroll(p, dy / (27 * density), -dx / (27 * density))
            }
        }
        touchX = x
        touchY = y
        span = distance
    }

    private fun singleMove(event: MotionEvent) {
        val origin = first ?: return
        if (!moved && hypot(event.x - startX, event.y - startY) > slop) {
            moved = true
            if (!pad || padDrag) {
                dragging = true
                dispatch("down", origin)
            }
        }
        if (moved) {
            val p = if (pad) {
                val speed = 1.15f / viewport.scale.coerceAtLeast(.1f)
                cx = (cx + (event.x - touchX) * speed).coerceIn(0f, viewport.width - 1f)
                cy = (cy + (event.y - touchY) * speed).coerceIn(0f, viewport.height - 1f)
                viewport.reveal(cx, cy)
                redraw()
                padPixel()
            } else viewport.point(event.x, event.y, true) ?: return
            if (p != last) dispatch("move", p)
        }
        touchX = event.x
        touchY = event.y
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.mouse()) return mouseEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && mouseButtons != 0) cancelInput()
        modifiers = DesktopKeys.pointerModifiers(event.metaState)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                parent?.requestDisallowInterceptTouchEvent(true)
                moved = false
                multi = false
                dragging = false
                touchX = event.x
                touchY = event.y
                startX = touchX
                startY = touchY
                val twice = event.eventTime - previousTap in 0L..ViewConfiguration.getDoubleTapTimeout().toLong()
                previousTap = -1000L
                padDrag = pad && twice
                first = if (pad) padPixel() else viewport.point(touchX, touchY)?.let {
                    if (twice && modifiers == 0) viewport.secondTap(last, it, 9f * density) else it
                }
                showCursor = pad
                nativeCursor?.invalidate()
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 2) pair(event, true)
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 2) pair(event, false)
                else if (!multi && event.pointerCount == 1) singleMove(event)
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val target = first
                if (!multi && target != null) {
                    if (dragging) {
                        dispatch("up", if (pad) padPixel() else viewport.point(event.x, event.y, true) ?: last)
                    } else if (!moved) {
                        last = target
                        if (event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()) {
                            dispatch("click", target, 3)
                        } else {
                            performClick()
                            if (modifiers == 0) previousTap = event.eventTime
                        }
                    }
                }
                first = null
                dragging = false
                multi = false
            }
            MotionEvent.ACTION_CANCEL -> cancelInput()
        }
        return true
    }
}
