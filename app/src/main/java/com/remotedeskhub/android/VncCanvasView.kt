package com.remotedeskhub.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Interactive VNC desktop surface. Mirrors RdpCanvasView's two global input modes:
 *  - TOUCH ("Direct touch"): finger is the pointer; tap = left click,
 *    tap & hold = right click, tap & drag = left-click drag.
 *  - TOUCHPAD ("Mouse pointer"): screen acts as a laptop trackpad;
 *    one-finger drag = relative pointer move, tap = left click at pointer,
 *    double-tap & hold + drag = left-click drag, two-finger tap = right click,
 *    two-finger drag = wheel, pinch = zoom.
 */
class VncCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { FIT, EXACT }
    enum class InputMode { TOUCH, TOUCHPAD }
    private enum class PointerAction { MOVE, DRAG_LEFT, DRAG_RIGHT, LEFT_DOWN, LEFT_UP, RIGHT_DOWN, RIGHT_UP, WHEEL_UP, WHEEL_DOWN }
    private enum class PadHold { RIGHT_CLICK, LEFT_DRAG, RIGHT_DRAG }

    var mode: Mode = Mode.FIT
        set(value) { field = value; panX = 0f; panY = 0f; zoom = 1f; recomputeImePan(); invalidate() }
    var inputMode: InputMode = InputMode.TOUCH
        set(value) { field = value; resetGestures(); recomputeImePan(); postInvalidate() }
    /** Bottom inset occupied by the soft keyboard; 0 when hidden. */
    var imeInsetBottom: Int = 0
        set(value) {
            if (field == value) return
            field = value
            recomputeImePan()
            postInvalidate()
        }
    /** Portrait sessions align the desktop to the top instead of centering it vertically. */
    var alignTop: Boolean = false
        set(value) { field = value; recomputeImePan(); postInvalidate() }
    private var imePanY = 0f
    var mouseTracking = false
    var pinchZoomEnabled: Boolean = true
    var cursorMode = 1 // 0 server, 1 local, 2 both
    var onPointer: ((x: Int, y: Int, buttonMask: Int) -> Unit)? = null

    @Volatile private var bitmap: Bitmap? = null
    private val bmpLock = Any()
    private var remoteCursor: Bitmap? = null
    private var cursorHotX = 0
    private var cursorHotY = 0
    private var remoteX = 0
    private var remoteY = 0
    private var lastPointerButtons = 0
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val wheelStep = 24f
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong() + 150L
    private val doubleHoldWindow = 400L
    private val doubleHoldDelay = 280L
    private val twoFingerHoldDelay = 300L
    private val padSensitivity = 1.25f
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    // Shared gesture state
    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var downTime = 0L
    private var moved = false
    private var longPressed = false
    private var twoFinger = false
    private var rightHeld = false
    private var leftHeld = false
    private var prevPinchDist = 0f
    private var pinchStartDist = 0f
    private var pinching = false
    private var prevMidX = 0f; private var prevMidY = 0f
    private var wheelAccum = 0f
    private var touchIgnoreRemaining = false
    private var activePointers = 0
    private var mouseLeftHeld = false
    private var mouseRightHeld = false
    private var lastCenterLogAt = 0L

    // Trackpad ("Mouse pointer") state
    private var padX = 0f
    private var padY = 0f
    private var padInitialized = false
    private var padHold: PadHold? = null
    private var padTwoFingerHeld = false
    private var padTwoFingerMoved = false
    private var padTwoFingerStart = 0L
    private var padTwoFingerTapCount = 0
    private var padTwoFingerLastTap = 0L
    private var padTapCount = 0
    private var padLastTapTime = 0L
    private var padIgnoreRemaining = false
    private var padPendingClick = false
    private var padPendingClickX = 0
    private var padPendingClickY = 0

    private val padSingleClick = Runnable {
        if (padPendingClick && inputMode == InputMode.TOUCHPAD) {
            padPendingClick = false
            emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_DOWN)
            emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_UP)
        }
    }

    private val touchLongPress = Runnable {
        if (activePointers == 1 && !moved && !twoFinger && inputMode == InputMode.TOUCH) {
            longPressed = true
            rightHeld = true
            emit(remoteX, remoteY, PointerAction.RIGHT_DOWN)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    private val padLongPress = Runnable {
        if (activePointers == 1 && !moved && !twoFinger && inputMode == InputMode.TOUCHPAD && padHold == null) {
            longPressed = true
            padHold = PadHold.RIGHT_CLICK
            emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_DOWN)
            emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    private val padTwoFingerHold = Runnable {
        if (activePointers >= 2 && twoFinger && !padTwoFingerMoved && inputMode == InputMode.TOUCHPAD) {
            padTwoFingerHeld = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    private val padTwoFingerDoubleHold = Runnable {
        if (activePointers >= 2 && twoFinger && !padTwoFingerMoved && inputMode == InputMode.TOUCHPAD) {
            padHold = PadHold.RIGHT_DRAG
            padTwoFingerHeld = true
            emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_DOWN)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    fun setFrameSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        synchronized(bmpLock) {
            val old = bitmap
            if (old != null && old.width == w && old.height == h) return
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        if (!padInitialized) {
            padX = w / 2f; padY = h / 2f
            padInitialized = true
        } else {
            padX = padX.coerceIn(0f, (w - 1).coerceAtLeast(1).toFloat())
            padY = padY.coerceIn(0f, (h - 1).coerceAtLeast(1).toFloat())
        }
        recomputeImePan()
        postInvalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeImePan()
    }

    /** Shift the desktop so the last pointer/typing position stays visible above the soft keyboard.
     *  In portrait top-aligned mode the desktop stays anchored at the top and only nudges up
     *  by the minimum needed if the focus row would be covered by the keyboard. */
    private fun recomputeImePan() {
        val bmp = synchronized(bmpLock) { bitmap }
        if (imeInsetBottom <= 0 || bmp == null || height <= 0) { imePanY = 0f; return }
        val baseRect = imageRectIgnoringIme()
        val visibleH = (height - imeInsetBottom).coerceAtLeast(120).toFloat()
        val scale = baseRect.height() / bmp.height.toFloat().coerceAtLeast(1f)
        val focusY = if (inputMode == InputMode.TOUCHPAD) padY else remoteY.toFloat()
        val focusScreenY = baseRect.top + focusY * scale
        val minPan = 60f - baseRect.bottom
        if (alignTop) {
            val safeBottom = visibleH - 48f
            imePanY = if (focusScreenY > safeBottom) (safeBottom - focusScreenY).coerceAtLeast(minPan) else 0f
            return
        }
        val targetY = visibleH * 0.55f
        val maxPan = (visibleH - 40f) - baseRect.top
        imePanY = (targetY - focusScreenY).coerceIn(minPan, maxPan)
    }

    /**
     * RealVNC Viewer style: once zooming pushes the desktop beyond the viewport,
     * keep the remote mouse pointer centered in the visible area so the user can
     * always see/click where the cursor is. Dimensions that still fit are left
     * centered (or top-aligned in portrait) instead of being panned off-screen.
     */
    private fun centerOnCursor() {
        val bmp = synchronized(bmpLock) { bitmap } ?: return
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val visibleH = (height - imeInsetBottom).coerceAtLeast(120).toFloat()
        val baseScale = if (mode == Mode.FIT) min(vw / bw, vh / bh) else 1f
        val s = baseScale * zoom
        val dw = bw * s
        val dh = bh * s
        val focusX = if (inputMode == InputMode.TOUCHPAD) padX else remoteX.toFloat()
        val focusY = if (inputMode == InputMode.TOUCHPAD) padY else remoteY.toFloat()
        val baseLeft = (vw - dw) / 2f
        val baseTop = if (alignTop) 0f else (vh - dh) / 2f
        val left = if (dw > vw) (vw / 2f - focusX * s).coerceIn(vw - dw, 0f) else baseLeft
        val top = if (dh > visibleH) (visibleH / 2f - focusY * s).coerceIn(visibleH - dh, 0f) else baseTop
        panX = left - baseLeft
        panY = top - baseTop
        val now = System.currentTimeMillis()
        if (now - lastCenterLogAt > 400L) {
            lastCenterLogAt = now
            AppLogger.i("VncCanvasView", "centerOnCursor zoom=${"%.2f".format(zoom)} focus=($focusX,$focusY) pan=($panX,$panY)")
        }
        recomputeImePan()
        postInvalidate()
    }

    /** While zoomed, keep the trackpad pointer from drifting off-screen. */
    private fun ensureCursorVisible() {
        val bmp = synchronized(bmpLock) { bitmap } ?: return
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val vw = width.toFloat().coerceAtLeast(1f)
        val visibleH = (height - imeInsetBottom).coerceAtLeast(120).toFloat()
        val baseScale = if (mode == Mode.FIT) min(vw / bw, height.toFloat().coerceAtLeast(1f) / bh) else 1f
        val s = baseScale * zoom
        val dw = bw * s
        val dh = bh * s
        if (dw <= vw && dh <= visibleH) return
        val baseLeft = (vw - dw) / 2f
        val baseTop = if (alignTop) 0f else (height.toFloat() - dh) / 2f
        val margin = 48f * resources.displayMetrics.density
        var left = baseLeft + panX
        var top = baseTop + panY
        val cx = left + padX * s
        val cy = top + padY * s + imePanY
        if (dw > vw) {
            if (cx < margin) left += margin - cx
            else if (cx > vw - margin) left -= cx - (vw - margin)
            left = left.coerceIn(vw - dw, 0f)
        }
        if (dh > visibleH) {
            if (cy < margin) top += margin - cy
            else if (cy > visibleH - margin) top -= cy - (visibleH - margin)
            top = top.coerceIn(visibleH - dh, 0f)
        }
        panX = left - baseLeft
        panY = top - baseTop
        recomputeImePan()
        postInvalidate()
    }

    private fun imageRectIgnoringIme(): RectF {
        val bmp = synchronized(bmpLock) { bitmap } ?: return RectF(0f, 0f, 1f, 1f)
        val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
        val vw = width.toFloat().coerceAtLeast(1f); val vh = height.toFloat().coerceAtLeast(1f)
        val baseScale = if (mode == Mode.FIT) min(vw / bw, vh / bh) else 1f
        val s = baseScale * zoom
        val dw = bw * s; val dh = bh * s
        val left = (vw - dw) / 2f + panX
        val top = if (alignTop) panY else (vh - dh) / 2f + panY
        return RectF(left, top, left + dw, top + dh)
    }

    fun updateRegion(x: Int, y: Int, w: Int, h: Int, fb: IntArray, fbWidth: Int) {
        synchronized(bmpLock) {
            val bmp = bitmap ?: return
            val sx = max(0, x); val sy = max(0, y)
            val ex = min(bmp.width, x + w); val ey = min(bmp.height, y + h)
            if (sx >= ex || sy >= ey) return
            val rw = ex - sx; val rh = ey - sy
            val pixels = IntArray(rw * rh)
            for (r in 0 until rh) {
                System.arraycopy(fb, (sy + r) * fbWidth + sx, pixels, r * rw, rw)
            }
            bmp.setPixels(pixels, 0, rw, sx, sy, rw, rh)
        }
        postInvalidate()
    }

    fun setCursor(pixels: IntArray, w: Int, h: Int, hotX: Int, hotY: Int) {
        if (w <= 0 || h <= 0 || w > 256 || h > 256) return
        try {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            b.setPixels(pixels, 0, w, 0, 0, w, h)
            remoteCursor = b
            cursorHotX = hotX.coerceIn(0, w - 1)
            cursorHotY = hotY.coerceIn(0, h - 1)
            if (cursorMode != 0) postInvalidate()
        } catch (_: Exception) {}
    }

    fun resetButtons() {
        handler.removeCallbacksAndMessages(null)
        if (lastPointerButtons != 0) sendPointer(remoteX, remoteY, 0)
        releasePadHold()
        resetGestures()
    }

    fun resetZoom() {
        zoom = 1f
        panX = 0f
        panY = 0f
        recomputeImePan()
        postInvalidate()
    }

    private fun imageRect(): RectF {
        val r = imageRectIgnoringIme()
        r.top += imePanY
        r.bottom += imePanY
        return r
    }

    private fun toRemote(sx: Float, sy: Float): Pair<Int, Int> {
        val r = imageRect()
        val rw = synchronized(bmpLock) { bitmap?.width ?: 1 }
        val rh = synchronized(bmpLock) { bitmap?.height ?: 1 }
        val x = ((sx - r.left) / r.width().coerceAtLeast(1f) * rw).toInt().coerceIn(0, rw - 1)
        val y = ((sy - r.top) / r.height().coerceAtLeast(1f) * rh).toInt().coerceIn(0, rh - 1)
        return x to y
    }

    private fun sendPointer(x: Int, y: Int, buttons: Int) {
        remoteX = x; remoteY = y
        lastPointerButtons = buttons
        onPointer?.invoke(x, y, buttons)
    }

    /** Translate high-level pointer actions into RFB button-mask messages. */
    private fun emit(x: Int, y: Int, action: PointerAction) {
        when (action) {
            PointerAction.MOVE -> sendPointer(x, y, 0)
            PointerAction.DRAG_LEFT -> sendPointer(x, y, 0x01)
            PointerAction.DRAG_RIGHT -> sendPointer(x, y, 0x02)
            PointerAction.LEFT_DOWN -> sendPointer(x, y, 0x01)
            PointerAction.LEFT_UP -> sendPointer(x, y, 0)
            PointerAction.RIGHT_DOWN -> sendPointer(x, y, 0x02)
            PointerAction.RIGHT_UP -> sendPointer(x, y, 0)
            // RFB PointerEvent button masks: bit 0=left, 1=middle, 2=right,
            // bit 3 (0x08)=button 4 / wheel up, bit 4 (0x10)=button 5 / wheel down.
            // Sending 0x04/0x05 instead produced a right click (or left+right)
            // rather than scrolling on X11/TigerVNC servers.
            PointerAction.WHEEL_UP -> { sendPointer(x, y, 0x08); sendPointer(x, y, 0) }
            PointerAction.WHEEL_DOWN -> { sendPointer(x, y, 0x10); sendPointer(x, y, 0) }
        }
    }

    private fun movePadPointer(dx: Float, dy: Float) {
        val bmp = synchronized(bmpLock) { bitmap } ?: return
        padX = (padX + dx * padSensitivity).coerceIn(0f, (bmp.width - 1).coerceAtLeast(1).toFloat())
        padY = (padY + dy * padSensitivity).coerceIn(0f, (bmp.height - 1).coerceAtLeast(1).toFloat())
        val action = when (padHold) {
            PadHold.LEFT_DRAG -> PointerAction.DRAG_LEFT
            PadHold.RIGHT_DRAG -> PointerAction.DRAG_RIGHT
            else -> PointerAction.MOVE
        }
        emit(padX.toInt(), padY.toInt(), action)
        if (zoom > 1.01f) ensureCursorVisible()
        postInvalidate()
    }

    private val pointerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pointerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        strokeJoin = Paint.Join.ROUND
    }
    private val pointerPath = android.graphics.Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, 24f)
        lineTo(6f, 18.5f)
        lineTo(10.5f, 27.5f)
        lineTo(14f, 25.8f)
        lineTo(9.5f, 17f)
        lineTo(17.5f, 17f)
        close()
    }

    private fun drawLocalPointer(canvas: Canvas, px: Float, py: Float, scale: Float) {
        canvas.save()
        canvas.translate(px, py)
        if (scale != 1f) canvas.scale(scale, scale)
        canvas.drawPath(pointerPath, pointerStroke)
        canvas.drawPath(pointerPath, pointerFill)
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(24, 26, 30))
        val bmp = synchronized(bmpLock) { bitmap } ?: return
        val r = imageRect()
        canvas.drawBitmap(bmp, null, r, paint)
        if (cursorMode != 0) {
            val scale = r.width() / bmp.width.toFloat().coerceAtLeast(1f)
            // The cursor belongs to the remote desktop, so it must scale with pinch zoom
            // just like the framebuffer. Never shrink it below its native 1:1 size.
            val cursorScale = maxOf(scale, zoom)
            val px = if (inputMode == InputMode.TOUCHPAD) r.left + padX * scale
                     else r.left + remoteX * scale
            val py = if (inputMode == InputMode.TOUCHPAD) r.top + padY * scale
                     else r.top + remoteY * scale
            val c = remoteCursor
            if (c != null) {
                // Draw the server cursor bitmap into a scaled destination rect so its
                // hotspot stays exactly at (px, py) at every zoom level.
                val left = px - cursorHotX * cursorScale
                val top = py - cursorHotY * cursorScale
                canvas.drawBitmap(c, null,
                    RectF(left, top, left + c.width * cursorScale, top + c.height * cursorScale), paint)
            } else {
                drawLocalPointer(canvas, px, py, zoom)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> activePointers = 1
            MotionEvent.ACTION_POINTER_DOWN -> activePointers = e.pointerCount
            MotionEvent.ACTION_POINTER_UP -> activePointers = (e.pointerCount - 1).coerceAtLeast(1)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activePointers = 0
        }
        val src = e.source
        val isMouse = e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE &&
            (src and InputDevice.SOURCE_TOUCHSCREEN) == 0 &&
            (src and InputDevice.SOURCE_STYLUS) == 0 &&
            e.pointerCount < 2
        return when {
            isMouse -> handleMouseEvent(e)
            inputMode == InputMode.TOUCHPAD -> handleTouchpadMode(e)
            else -> handleTouchMode(e)
        }
    }

    /** Physical mouse / OTG pointer: absolute positioning with real buttons. */
    private fun handleMouseEvent(e: MotionEvent): Boolean {
        val (rx, ry) = toRemote(e.x, e.y)
        padX = rx.toFloat()
        padY = ry.toFloat()
        postInvalidate()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if ((e.buttonState and MotionEvent.BUTTON_SECONDARY) != 0) {
                    mouseRightHeld = true; emit(rx, ry, PointerAction.RIGHT_DOWN)
                } else {
                    mouseLeftHeld = true; emit(rx, ry, PointerAction.LEFT_DOWN)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val action = when {
                    mouseRightHeld -> PointerAction.DRAG_RIGHT
                    mouseLeftHeld -> PointerAction.DRAG_LEFT
                    else -> PointerAction.MOVE
                }
                emit(rx, ry, action)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mouseRightHeld) { emit(rx, ry, PointerAction.RIGHT_UP); mouseRightHeld = false }
                if (mouseLeftHeld) { emit(rx, ry, PointerAction.LEFT_UP); mouseLeftHeld = false }
            }
        }
        return true
    }

    /** Direct touch: finger is the pointer. */
    private fun handleTouchMode(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                downTime = System.currentTimeMillis()
                moved = false; longPressed = false; twoFinger = false
                rightHeld = false; leftHeld = false; touchIgnoreRemaining = false
                val (rx, ry) = toRemote(e.x, e.y)
                handler.postDelayed(touchLongPress, longPressTimeout)
                sendPointer(rx, ry, 0)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                twoFinger = true
                touchIgnoreRemaining = false
                handler.removeCallbacks(touchLongPress)
                if (rightHeld || leftHeld) sendPointer(remoteX, remoteY, 0)
                rightHeld = false; leftHeld = false
                prevPinchDist = dist(e)
                pinchStartDist = prevPinchDist
                pinching = false
                val mid = mid(e); prevMidX = mid.first; prevMidY = mid.second
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2 && twoFinger) {
                    val d = dist(e)
                    val mid = mid(e)
                    val prevZoom = zoom
                    if (pinchZoomEnabled && prevPinchDist > 10f) {
                        zoom = (zoom * (d / prevPinchDist).coerceIn(0.8f, 1.25f)).coerceIn(0.4f, 4f)
                    }
                    if (zoom != prevZoom) {
                        // Pinch zoom: anchor the view on the remote mouse pointer.
                        centerOnCursor()
                    } else {
                        val dy = prevMidY - mid.second
                        if (mode == Mode.EXACT) {
                            panX += mid.first - prevMidX
                            panY += mid.second - prevMidY
                        } else {
                            wheelAccum += dy
                            val notches = (wheelAccum / wheelStep).toInt()
                            if (notches != 0) {
                                wheelAccum -= notches * wheelStep
                                repeat(abs(notches).coerceAtMost(6)) {
                                    val (rx, ry) = toRemote(mid.first, mid.second)
                                    emit(rx, ry, if (notches > 0) PointerAction.WHEEL_UP else PointerAction.WHEEL_DOWN)
                                }
                            }
                        }
                    }
                    prevPinchDist = d; prevMidX = mid.first; prevMidY = mid.second
                    postInvalidate()
                    return true
                }
                if (touchIgnoreRemaining) return true
                if (abs(e.x - downX) > touchSlop || abs(e.y - downY) > touchSlop) {
                    moved = true
                    handler.removeCallbacks(touchLongPress)
                }
                val (rx, ry) = toRemote(e.x, e.y)
                if (rightHeld || leftHeld) {
                    sendPointer(rx, ry, if (rightHeld) 0x02 else 0x01)
                } else if (mode == Mode.EXACT && !longPressed) {
                    panX += e.x - lastX; panY += e.y - lastY
                    postInvalidate()
                } else {
                    if (moved && !longPressed) {
                        leftHeld = true
                        val (sx, sy) = toRemote(downX, downY)
                        sendPointer(sx, sy, 0x01)
                    }
                    sendPointer(rx, ry, if (leftHeld) 0x01 else 0)
                }
                lastX = e.x; lastY = e.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                twoFinger = false; prevPinchDist = 0f
                pinchStartDist = 0f; pinching = false
                if (rightHeld || leftHeld) sendPointer(remoteX, remoteY, 0)
                rightHeld = false; leftHeld = false
                // Ignore the remaining finger until all fingers are lifted, otherwise
                // finishing a two-finger scroll would turn into an accidental left drag.
                touchIgnoreRemaining = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(touchLongPress)
                val ignore = touchIgnoreRemaining
                touchIgnoreRemaining = false
                val (rx, ry) = toRemote(e.x, e.y)
                if (rightHeld || leftHeld) sendPointer(rx, ry, 0)
                rightHeld = false; leftHeld = false
                if (!ignore && !longPressed && !twoFinger && !moved) {
                    sendPointer(rx, ry, 0x01)
                    sendPointer(rx, ry, 0)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(touchLongPress)
                sendPointer(remoteX, remoteY, 0)
                rightHeld = false; leftHeld = false; touchIgnoreRemaining = false
                pinchStartDist = 0f; pinching = false
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    /** Trackpad ("Mouse pointer") gestures, aligned with RdpCanvasView. */
    private fun handleTouchpadMode(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = System.currentTimeMillis()
                val hadPendingClick = padPendingClick
                padPendingClick = false
                handler.removeCallbacks(padSingleClick)
                val dt = if (padTapCount == 1) now - padLastTapTime else Long.MAX_VALUE
                val isDouble = padTapCount == 1 && dt <= doubleHoldWindow
                resetGestures()
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downTime = now
                padTapCount = 0
                if (isDouble) {
                    longPressed = true
                    padHold = PadHold.LEFT_DRAG
                    emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_DOWN)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                } else {
                    if (hadPendingClick) {
                        emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_DOWN)
                        emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_UP)
                    }
                    handler.postDelayed(padLongPress, longPressTimeout)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                twoFinger = true
                padPendingClick = false
                handler.removeCallbacks(padSingleClick)
                handler.removeCallbacks(padLongPress)
                releasePadHold()
                padTwoFingerHeld = false; padTwoFingerMoved = false
                padTwoFingerStart = System.currentTimeMillis()
                val now = padTwoFingerStart
                val isDoubleTwoFinger = padTwoFingerTapCount == 1 && now - padTwoFingerLastTap <= doubleHoldWindow
                padTwoFingerTapCount = 0
                prevPinchDist = dist(e)
                pinchStartDist = prevPinchDist
                pinching = false
                val mid = mid(e); prevMidX = mid.first; prevMidY = mid.second
                if (isDoubleTwoFinger) handler.postDelayed(padTwoFingerDoubleHold, doubleHoldDelay)
                else handler.postDelayed(padTwoFingerHold, twoFingerHoldDelay)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2 && twoFinger) {
                    val d = dist(e)
                    val mid = mid(e)
                    // Compare against the distance at gesture start (cumulative), not just
                    // the previous frame: at 60Hz a single frame's ratio rarely exceeds a
                    // fixed threshold, which made pinch zoom almost impossible to trigger.
                    // Once recognized, stay in pinch mode until all fingers lift.
                    val cumulative = if (pinchStartDist > 10f) d / pinchStartDist else 1f
                    val frameRatio = if (prevPinchDist > 10f) d / prevPinchDist else 1f
                    val pinchNow = pinching || abs(cumulative - 1f) > 0.05f || abs(frameRatio - 1f) > 0.06f
                    if (pinchZoomEnabled && padHold == null && pinchNow) {
                        pinching = true
                        padTwoFingerMoved = true
                        handler.removeCallbacks(padTwoFingerHold)
                        handler.removeCallbacks(padTwoFingerDoubleHold)
                        zoom = (zoom * frameRatio.coerceIn(0.8f, 1.25f)).coerceIn(0.4f, 4f)
                        centerOnCursor()
                    } else {
                        val mdx = mid.first - prevMidX
                        val mdy = mid.second - prevMidY
                        if (abs(mdx) + abs(mdy) > touchSlop) {
                            padTwoFingerMoved = true
                            handler.removeCallbacks(padTwoFingerHold)
                            handler.removeCallbacks(padTwoFingerDoubleHold)
                        }
                        if (padHold == PadHold.RIGHT_DRAG) {
                            movePadPointer(mdx, mdy)
                        } else if (padTwoFingerHeld || mode == Mode.FIT) {
                            wheelAccum -= mdy
                            val notches = (wheelAccum / wheelStep).toInt()
                            if (notches != 0) {
                                wheelAccum -= notches * wheelStep
                                repeat(abs(notches).coerceAtMost(6)) {
                                    emit(padX.toInt(), padY.toInt(),
                                        if (notches > 0) PointerAction.WHEEL_UP else PointerAction.WHEEL_DOWN)
                                }
                            }
                        } else {
                            panX += mdx; panY += mdy
                        }
                    }
                    prevPinchDist = d; prevMidX = mid.first; prevMidY = mid.second
                    postInvalidate()
                    return true
                }
                if (padIgnoreRemaining) { lastX = e.x; lastY = e.y; return true }
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (abs(e.x - downX) > touchSlop || abs(e.y - downY) > touchSlop) {
                    moved = true
                    handler.removeCallbacks(padLongPress)
                }
                if (moved) movePadPointer(dx, dy)
                lastX = e.x; lastY = e.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                handler.removeCallbacks(padTwoFingerHold)
                handler.removeCallbacks(padTwoFingerDoubleHold)
                val held = padHold
                if (held == null && !padTwoFingerMoved && !padTwoFingerHeld &&
                    System.currentTimeMillis() - padTwoFingerStart < doubleHoldWindow) {
                    emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_DOWN)
                    emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
                    padTwoFingerTapCount = 1
                    padTwoFingerLastTap = System.currentTimeMillis()
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                } else if (held == PadHold.RIGHT_DRAG) {
                    emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
                    padHold = null
                }
                twoFinger = false; padTwoFingerHeld = false
                pinching = false; pinchStartDist = 0f
                padIgnoreRemaining = true
                val idx = e.actionIndex
                if (e.pointerCount >= 2) {
                    val other = if (idx == 0) 1 else 0
                    lastX = e.getX(other); lastY = e.getY(other)
                    downX = lastX; downY = lastY
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(padLongPress)
                handler.removeCallbacks(padTwoFingerHold)
                handler.removeCallbacks(padTwoFingerDoubleHold)
                val now = System.currentTimeMillis()
                if (padHold == PadHold.LEFT_DRAG) {
                    emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_UP)
                    val tapDuration = now - downTime
                    val totalMove = abs(e.x - downX) + abs(e.y - downY)
                    val tapSlop = maxOf(touchSlop * 3f, 24f * resources.displayMetrics.density)
                    if (tapDuration <= 280L && totalMove <= tapSlop) {
                        emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_DOWN)
                        emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_UP)
                    }
                    padTapCount = 0
                } else if (padHold == PadHold.RIGHT_DRAG) {
                    emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
                } else if (padHold == null && !longPressed && !twoFinger && !padIgnoreRemaining) {
                    val tapDuration = now - downTime
                    val totalMove = abs(e.x - downX) + abs(e.y - downY)
                    val tapSlop = maxOf(touchSlop * 3f, 24f * resources.displayMetrics.density)
                    if (tapDuration <= 350L && totalMove <= tapSlop) {
                        padPendingClick = true
                        padPendingClickX = padX.toInt()
                        padPendingClickY = padY.toInt()
                        handler.postDelayed(padSingleClick, doubleHoldWindow)
                        padTapCount = 1
                        padLastTapTime = now
                    }
                }
                padHold = null
                twoFinger = false; padTwoFingerHeld = false; padIgnoreRemaining = false
                pinching = false; pinchStartDist = 0f
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(padLongPress)
                handler.removeCallbacks(padTwoFingerHold)
                handler.removeCallbacks(padTwoFingerDoubleHold)
                handler.removeCallbacks(padSingleClick)
                padPendingClick = false
                releasePadHold()
                twoFinger = false; padTwoFingerHeld = false; padIgnoreRemaining = false
                pinching = false; pinchStartDist = 0f
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun releasePadHold() {
        when (padHold) {
            PadHold.LEFT_DRAG -> emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_UP)
            PadHold.RIGHT_DRAG -> emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
            else -> {}
        }
        padHold = null
    }

    private fun resetGestures() {
        handler.removeCallbacksAndMessages(null)
        moved = false; longPressed = false; twoFinger = false
        rightHeld = false; leftHeld = false
        padHold = null; padTwoFingerHeld = false; padTwoFingerMoved = false
        padIgnoreRemaining = false; touchIgnoreRemaining = false
        prevPinchDist = 0f; pinchStartDist = 0f; pinching = false; wheelAccum = 0f
        padPendingClick = false
    }

    private fun dist(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1)
        return sqrt(dx * dx + dy * dy)
    }

    private fun mid(e: MotionEvent): Pair<Float, Float> =
        if (e.pointerCount < 2) e.x to e.y else (e.getX(0) + e.getX(1)) / 2f to (e.getY(0) + e.getY(1)) / 2f
}
