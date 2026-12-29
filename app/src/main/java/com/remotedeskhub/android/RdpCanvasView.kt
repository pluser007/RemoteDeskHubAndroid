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
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Interactive RDP desktop surface implementing Microsoft Remote Desktop's two
 * input modes:
 *  - TOUCH ("Direct touch"): finger is the pointer; tap = left click,
 *    tap & hold = right click, tap & drag = left-click drag.
 *  - TOUCHPAD ("Mouse pointer"): screen acts as a laptop trackpad;
 *    one-finger drag = relative pointer move, tap = left click at pointer,
 *    two-finger tap or one-finger hold = right click, double-tap & hold + drag
 *    = left-click drag, two-finger hold + drag = wheel, pinch = zoom.
 */
class RdpCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { FIT, EXACT }
    enum class InputMode { TOUCH, TOUCHPAD }
    enum class PointerAction { MOVE, DRAG_LEFT, DRAG_RIGHT, LEFT_DOWN, LEFT_UP, RIGHT_DOWN, RIGHT_UP, MIDDLE_DOWN, MIDDLE_UP, WHEEL_UP, WHEEL_DOWN }
    private enum class PadHold { RIGHT_CLICK, LEFT_DRAG, RIGHT_DRAG }

    var mode: Mode = Mode.FIT
        set(value) { field = value; panX = 0f; panY = 0f; zoom = 1f; recomputeImePan(); postInvalidate() }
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
    /** Global setting: two-finger pinch-to-zoom; when false two fingers only scroll / right-click. */
    var pinchZoomEnabled: Boolean = true
    var cursorMode = 1 // 0 server, 1 local, 2 both
    var onPointer: ((x: Int, y: Int, action: PointerAction) -> Unit)? = null

    @Volatile private var surface: Bitmap? = null
    private var remoteCursor: Bitmap? = null
    private var cursorHotX = 0
    private var cursorHotY = 0
    private var remoteX = 0
    private var remoteY = 0
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val wheelStep = 24f
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong() + 150L
    private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong().coerceAtLeast(300L)
    // A single tap's click is deferred by this window so that a following
    // "second tap and hold" does not turn into a Windows double-click (which
    // maximizes title bars / opens files and cancels the drag). The first click
    // is only emitted if no second tap arrives within the window; a genuine
    // quick double-tap synthesizes two clicks on the second release.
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
    private var padLastTapX = 0f
    private var padLastTapY = 0f
    private var padIgnoreRemaining = false
    private var padPendingClick = false
    private var padPendingClickX = 0
    private var padPendingClickY = 0

    private val padSingleClick = Runnable {
        if (padPendingClick && inputMode == InputMode.TOUCHPAD) {
            padPendingClick = false
            emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_DOWN)
            emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_UP)
            if (padClickCount++ < 12) {
                AppLogger.i("RdpCanvasView", "pad deferred single click -> LEFT at ($padPendingClickX,$padPendingClickY)")
            }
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

    fun setSurface(bmp: Bitmap?) {
        surface = bmp
        if (bmp != null) {
            if (!padInitialized) {
                padX = bmp.width / 2f
                padY = bmp.height / 2f
                padInitialized = true
            } else {
                padX = padX.coerceIn(0f, (bmp.width - 1).coerceAtLeast(1).toFloat())
                padY = padY.coerceIn(0f, (bmp.height - 1).coerceAtLeast(1).toFloat())
            }
        }
        recomputeImePan()
        postInvalidate()
    }

    fun getSurface(): Bitmap? = surface

    fun getPadPosition(): Pair<Int, Int> = padX.toInt() to padY.toInt()

    /** Update the remote typing position used to keep the input field visible above the IME. */
    fun setTypingPosition(x: Int, y: Int) {
        remoteX = x; remoteY = y
        padX = x.toFloat(); padY = y.toFloat()
        recomputeImePan()
        postInvalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeImePan()
    }

    /**
     * When the soft keyboard covers the lower part of the screen, shift the rendered desktop
     * upward so the current pointer / typing position lands in the remaining visible area.
     * This is a pure on-screen translation (panY offset): it never sends a monitor-layout
     * change or reconnects the RDP session, and toRemote()/onDraw() share imageRect() so
     * touch coordinates stay consistent with what is drawn. In portrait top-aligned mode the
     * desktop stays anchored at the top and only nudges up if the focus row is covered.
     */
    private fun recomputeImePan() {
        val bmp = surface
        if (imeInsetBottom <= 0 || bmp == null || height <= 0) { imePanY = 0f; return }
        val baseRect = imageRectIgnoringIme()
        val visibleH = (height - imeInsetBottom).coerceAtLeast(120).toFloat()
        val scale = baseRect.height() / bmp.height.toFloat().coerceAtLeast(1f)
        val focusY = if (inputMode == InputMode.TOUCHPAD) padY else remoteY.toFloat()
        val focusScreenY = baseRect.top + focusY * scale
        // Keep enough of the desktop on screen so it cannot shift completely away.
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

    private fun imageRectIgnoringIme(): RectF {
        val bmp = surface ?: return RectF(0f, 0f, 1f, 1f)
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val baseScale = if (mode == Mode.FIT) min(vw / bw, vh / bh) else 1f
        val s = baseScale * zoom
        val dw = bw * s; val dh = bh * s
        val left = (vw - dw) / 2f + panX
        val top = if (alignTop) panY else (vh - dh) / 2f + panY
        return RectF(left, top, left + dw, top + dh)
    }

    /**
     * RealVNC Viewer style (same as VncCanvasView): once zooming pushes the desktop
     * beyond the viewport, keep the remote mouse pointer centered in the visible area.
     * Dimensions that still fit are left centered (or top-aligned in portrait).
     */
    private fun centerOnCursor() {
        val bmp = surface ?: return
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
            AppLogger.i("RdpCanvasView", "centerOnCursor zoom=${"%.2f".format(zoom)} focus=($focusX,$focusY) pan=($panX,$panY)")
        }
        recomputeImePan()
        postInvalidate()
    }

    /** While zoomed, keep the trackpad pointer from drifting off-screen. */
    private fun ensureCursorVisible() {
        val bmp = surface ?: return
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val visibleH = (height - imeInsetBottom).coerceAtLeast(120).toFloat()
        val baseScale = if (mode == Mode.FIT) min(vw / bw, vh / bh) else 1f
        val s = baseScale * zoom
        val dw = bw * s
        val dh = bh * s
        if (dw <= vw && dh <= visibleH) return
        val baseLeft = (vw - dw) / 2f
        val baseTop = if (alignTop) 0f else (vh - dh) / 2f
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

    fun setCursor(pixels: IntArray, w: Int, h: Int, hotX: Int, hotY: Int) {
        if (w <= 0 || h <= 0 || w > 256 || h > 256 || pixels.size < w * h) return
        try {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            b.setPixels(pixels, 0, w, 0, 0, w, h)
            remoteCursor = b
            cursorHotX = hotX.coerceIn(0, w - 1)
            cursorHotY = hotY.coerceIn(0, h - 1)
            if (!cursorLogged) {
                cursorLogged = true
                AppLogger.i("RdpCanvasView", "server cursor received ${w}x${h} hot=($cursorHotX,$cursorHotY)")
            }
            if (cursorMode != 0) postInvalidate()
        } catch (_: Exception) {}
    }

    fun clearCursor() { remoteCursor = null; postInvalidate() }

    fun resetZoom() { zoom = 1f; panX = 0f; panY = 0f; recomputeImePan(); postInvalidate() }

    fun releaseButtons() {
        handler.removeCallbacksAndMessages(null)
        if (rightHeld) { emit(remoteX, remoteY, PointerAction.RIGHT_UP); rightHeld = false }
        if (leftHeld) { emit(remoteX, remoteY, PointerAction.LEFT_UP); leftHeld = false }
        if (mouseLeftHeld || mouseRightHeld) {
            emit(remoteX, remoteY, if (mouseLeftHeld) PointerAction.LEFT_UP else PointerAction.RIGHT_UP)
            mouseLeftHeld = false; mouseRightHeld = false
        }
        releasePadHold()
        resetGestures()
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

    private fun releasePadHold() {
        when (padHold) {
            PadHold.LEFT_DRAG -> emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_UP)
            PadHold.RIGHT_DRAG -> emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
            else -> {}
        }
        padHold = null
    }

    private fun imageRect(): RectF {
        val r = imageRectIgnoringIme()
        r.top += imePanY
        r.bottom += imePanY
        return r
    }

    private fun toRemote(sx: Float, sy: Float): Pair<Int, Int> {
        val r = imageRect()
        val bmp = surface
        val rw = bmp?.width ?: 1
        val rh = bmp?.height ?: 1
        val x = ((sx - r.left) / r.width().coerceAtLeast(1f) * rw).toInt().coerceIn(0, rw - 1)
        val y = ((sy - r.top) / r.height().coerceAtLeast(1f) * rh).toInt().coerceIn(0, rh - 1)
        return x to y
    }

    private fun emit(x: Int, y: Int, action: PointerAction) {
        remoteX = x; remoteY = y
        onPointer?.invoke(x, y, action)
    }

    private fun movePadPointer(dx: Float, dy: Float) {
        val bmp = surface ?: return
        padX = (padX + dx * padSensitivity).coerceIn(0f, (bmp.width - 1).coerceAtLeast(1).toFloat())
        padY = (padY + dy * padSensitivity).coerceIn(0f, (bmp.height - 1).coerceAtLeast(1).toFloat())
        padMoveCount++
        if (padMoveCount == 1 || padMoveCount % 25 == 0) {
            AppLogger.i("RdpCanvasView", "pad move #$padMoveCount d=(${dx.toInt()},${dy.toInt()}) " +
                "pad=(${padX.toInt()},${padY.toInt()}) bmp=${bmp.width}x${bmp.height}")
        }
        val action = when (padHold) {
            PadHold.LEFT_DRAG -> PointerAction.DRAG_LEFT
            PadHold.RIGHT_DRAG -> PointerAction.DRAG_RIGHT
            else -> PointerAction.MOVE
        }
        emit(padX.toInt(), padY.toInt(), action)
        if (zoom > 1.01f) ensureCursorVisible()
        // Critical: redraw the local pointer immediately. Remote screen updates may not
        // arrive while moving over a static desktop, so without this the cursor appears frozen.
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(24, 26, 30))
        val bmp = surface ?: return
        val r = imageRect()
        canvas.drawBitmap(bmp, null, r, paint)
        if (cursorMode != 0) {
            val scale = r.width() / bmp.width.toFloat().coerceAtLeast(1f)
            // Cursor scales together with the desktop on pinch zoom, never below 1:1.
            val cursorScale = maxOf(scale, zoom)
            // Prefer the server's real cursor shape (arrow / I-beam / hand, etc.),
            // positioned at the logical pointer. Fall back to a local arrow until the
            // server sends its first cursor bitmap.
            val px = if (inputMode == InputMode.TOUCHPAD) r.left + padX * scale
                     else r.left + remoteX * scale
            val py = if (inputMode == InputMode.TOUCHPAD) r.top + padY * scale
                     else r.top + remoteY * scale
            val c = remoteCursor
            if (c != null) {
                val left = px - cursorHotX * cursorScale
                val top = py - cursorHotY * cursorScale
                canvas.drawBitmap(c, null,
                    RectF(left, top, left + c.width * cursorScale, top + c.height * cursorScale), paint)
            } else {
                drawLocalPointer(canvas, px, py, zoom)
            }
        }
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

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> activePointers = 1
            MotionEvent.ACTION_POINTER_DOWN -> activePointers = e.pointerCount
            MotionEvent.ACTION_POINTER_UP -> activePointers = (e.pointerCount - 1).coerceAtLeast(1)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activePointers = 0
        }
        // SOURCE_MOUSE bitmask is unreliable on some Android skins (e.g. Lenovo ZUI
        // desktop/stylus mode sets it for finger touches), which made both modes fall
        // into absolute mouse handling and left the trackpad cursor frozen. Tool type
        // is authoritative: TOOL_TYPE_MOUSE only comes from a real pointer device.
        val src = e.source
        val isMouse = e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE &&
            (src and InputDevice.SOURCE_TOUCHSCREEN) == 0 &&
            (src and InputDevice.SOURCE_STYLUS) == 0 &&
            e.pointerCount < 2
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !inputLogged) {
            inputLogged = true
            AppLogger.i("RdpCanvasView", "first touch source=0x${e.source.toString(16)} " +
                "toolType=${e.getToolType(0)} mode=$inputMode isMouse=$isMouse")
        }
        if (e.actionMasked == MotionEvent.ACTION_MOVE && !moveLogged) {
            moveLogged = true
            AppLogger.i("RdpCanvasView", "first touch move mode=$inputMode isMouse=$isMouse " +
                "x=${e.x.toInt()} y=${e.y.toInt()} pad=(${padX.toInt()},${padY.toInt()})")
        }
        return when {
            isMouse -> handleMouseEvent(e)
            inputMode == InputMode.TOUCHPAD -> handleTouchpadMode(e)
            else -> handleTouchMode(e)
        }
    }

    private var inputLogged = false
    private var moveLogged = false
    private var cursorLogged = false
    private var padMoveCount = 0
    private var padClickCount = 0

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
            MotionEvent.ACTION_UP -> {
                if (mouseRightHeld) { emit(rx, ry, PointerAction.RIGHT_UP); mouseRightHeld = false }
                if (mouseLeftHeld) { emit(rx, ry, PointerAction.LEFT_UP); mouseLeftHeld = false }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mouseRightHeld) { emit(rx, ry, PointerAction.RIGHT_UP); mouseRightHeld = false }
                if (mouseLeftHeld) { emit(rx, ry, PointerAction.LEFT_UP); mouseLeftHeld = false }
            }
        }
        return true
    }

    /** Microsoft "Direct touch": finger is the pointer, sent straight to the remote PC. */
    private fun handleTouchMode(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                downTime = System.currentTimeMillis()
                moved = false; longPressed = false; twoFinger = false
                rightHeld = false; leftHeld = false; touchIgnoreRemaining = false
                val (rx, ry) = toRemote(e.x, e.y)
                handler.postDelayed(touchLongPress, longPressTimeout)
                emit(rx, ry, PointerAction.MOVE)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                twoFinger = true
                touchIgnoreRemaining = false
                handler.removeCallbacks(touchLongPress)
                if (rightHeld) { emit(remoteX, remoteY, PointerAction.RIGHT_UP); rightHeld = false }
                if (leftHeld) { emit(remoteX, remoteY, PointerAction.LEFT_UP); leftHeld = false }
                prevPinchDist = dist(e)
                pinchStartDist = prevPinchDist
                pinching = false
                val mid = mid(e); prevMidX = mid.first; prevMidY = mid.second
                wheelAccum = 0f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2 && twoFinger) {
                    val d = dist(e)
                    val mid = mid(e)
                    val prevZoom = zoom
                    // Same pinch handling as VncCanvasView: any finger-distance change
                    // zooms, and while zooming we suppress pan/wheel and keep the remote
                    // mouse pointer centered instead of fighting the zoom with scrolling.
                    if (pinchZoomEnabled && prevPinchDist > 10f) {
                        zoom = (zoom * (d / prevPinchDist).coerceIn(0.8f, 1.25f)).coerceIn(0.4f, 4f)
                    }
                    if (zoom != prevZoom) {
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
                    emit(rx, ry, if (rightHeld) PointerAction.DRAG_RIGHT else PointerAction.DRAG_LEFT)
                } else if (mode == Mode.EXACT && !longPressed) {
                    panX += e.x - lastX; panY += e.y - lastY
                    postInvalidate()
                } else {
                    if (moved && !longPressed) {
                        leftHeld = true
                        val (sx, sy) = toRemote(downX, downY)
                        emit(sx, sy, PointerAction.LEFT_DOWN)
                    }
                    emit(rx, ry, PointerAction.MOVE)
                }
                lastX = e.x; lastY = e.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                twoFinger = false; prevPinchDist = 0f
                pinchStartDist = 0f; pinching = false
                if (rightHeld || leftHeld) emit(remoteX, remoteY,
                    if (rightHeld) PointerAction.RIGHT_UP else PointerAction.LEFT_UP)
                rightHeld = false; leftHeld = false
                // Ignore the remaining finger so finishing a pinch does not start a drag.
                touchIgnoreRemaining = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(touchLongPress)
                val ignore = touchIgnoreRemaining
                touchIgnoreRemaining = false
                val (rx, ry) = toRemote(e.x, e.y)
                if (rightHeld) { emit(rx, ry, PointerAction.RIGHT_UP); rightHeld = false }
                if (leftHeld) { emit(rx, ry, PointerAction.LEFT_UP); leftHeld = false }
                if (!ignore && !longPressed && !twoFinger && !moved) {
                    emit(rx, ry, PointerAction.LEFT_DOWN)
                    emit(rx, ry, PointerAction.LEFT_UP)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(touchLongPress)
                if (rightHeld) { emit(remoteX, remoteY, PointerAction.RIGHT_UP); rightHeld = false }
                if (leftHeld) { emit(remoteX, remoteY, PointerAction.LEFT_UP); leftHeld = false }
                touchIgnoreRemaining = false
                pinchStartDist = 0f; pinching = false
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    /** Microsoft "Mouse pointer" (trackpad) gestures. */
    private fun handleTouchpadMode(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = System.currentTimeMillis()
                // Cancel a pending first-tap click: if a second touch follows in time,
                // sending that click first would make Windows see a double-click on the
                // second LEFT_DOWN and cancel the drag before any move arrives.
                val hadPendingClick = padPendingClick
                padPendingClick = false
                handler.removeCallbacks(padSingleClick)
                val dt = if (padTapCount == 1) now - padLastTapTime else Long.MAX_VALUE
                // In trackpad ("Mouse pointer") mode the finger position is NOT the
                // click position — the logical cursor lives at padX/padY. Requiring the
                // two touches to land near each other (as in absolute touch mode) broke
                // "second tap and hold" whenever the second finger landed elsewhere.
                val isDouble = padTapCount == 1 && dt <= doubleHoldWindow
                AppLogger.i("RdpCanvasView", "pad down (${e.x.toInt()},${e.y.toInt()}) " +
                    "isDouble=$isDouble dt=$dt tapCount=$padTapCount pendingClick=$hadPendingClick " +
                    "pad=(${padX.toInt()},${padY.toInt()})")
                resetGestures()
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downTime = now
                padTapCount = 0
                if (isDouble) {
                    // Second tap of a double-tap: press the left button once and hold so
                    // that subsequent moves are a genuine Windows left-button drag, not
                    // a double-click. Quick double-tap synthesizes the 2nd click on UP.
                    longPressed = true
                    padHold = PadHold.LEFT_DRAG
                    emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_DOWN)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    AppLogger.i("RdpCanvasView", "pad double-tap hold -> LEFT_DOWN at (${padX.toInt()},${padY.toInt()})")
                } else {
                    if (hadPendingClick) {
                        // Second touch came too late to be a double-tap: replay the
                        // cancelled first click so it is not lost.
                        emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_DOWN)
                        emit(padPendingClickX, padPendingClickY, PointerAction.LEFT_UP)
                        AppLogger.i("RdpCanvasView", "pad replay pending click -> LEFT at ($padPendingClickX,$padPendingClickY)")
                    }
                    // Do not move the pointer on plain touch-down: dragging moves it.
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
                val isDoubleTwoFinger = padTwoFingerTapCount == 1 && now - padTwoFingerLastTap <= doubleTapTimeout
                padTwoFingerTapCount = 0
                prevPinchDist = dist(e)
                pinchStartDist = prevPinchDist
                pinching = false
                val mid = mid(e); prevMidX = mid.first; prevMidY = mid.second
                wheelAccum = 0f
                if (isDoubleTwoFinger) handler.postDelayed(padTwoFingerDoubleHold, doubleHoldDelay)
                else handler.postDelayed(padTwoFingerHold, twoFingerHoldDelay)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2 && twoFinger) {
                    val d = dist(e)
                    val mid = mid(e)
                    // Cumulative pinch detection (same as VncCanvasView): compare with
                    // the gesture's starting finger distance so a slow/steady pinch is
                    // always recognized instead of being consumed by scrolling.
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
                    System.currentTimeMillis() - padTwoFingerStart < doubleTapTimeout) {
                    // Two-finger tap => right-click at the mouse pointer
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
                        // Quick double-tap (no drag): the first tap's click was deferred,
                        // so synthesize a second press/release to produce a real
                        // Windows double-click instead of two unrelated single clicks.
                        emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_DOWN)
                        emit(padX.toInt(), padY.toInt(), PointerAction.LEFT_UP)
                        AppLogger.i("RdpCanvasView", "pad double tap -> synthesized double-click at (${padX.toInt()},${padY.toInt()})")
                    }
                    // Consume the double-tap state so a subsequent tap is not read as
                    // another "second tap and hold" (which would break triple-clicks).
                    padTapCount = 0
                    AppLogger.i("RdpCanvasView", "pad double-tap hold -> LEFT_UP at (${padX.toInt()},${padY.toInt()}) dur=$tapDuration move=${totalMove.toInt()}")
                } else if (padHold == PadHold.RIGHT_DRAG) {
                    emit(padX.toInt(), padY.toInt(), PointerAction.RIGHT_UP)
                } else if (padHold == null && !longPressed && !twoFinger && !padIgnoreRemaining) {
                    // Single-finger tap => left-click where the pointer currently is.
                    // Defer emitting the click until doubleHoldWindow expires, so a
                    // following second tap-and-hold starts a clean left-button drag.
                    val tapDuration = now - downTime
                    val totalMove = abs(e.x - downX) + abs(e.y - downY)
                    val tapSlop = maxOf(touchSlop * 3f, 24f * resources.displayMetrics.density)
                    if (tapDuration <= 350L && totalMove <= tapSlop) {
                        padPendingClick = true
                        padPendingClickX = padX.toInt()
                        padPendingClickY = padY.toInt()
                        handler.postDelayed(padSingleClick, doubleHoldWindow)
                        if (padClickCount++ < 12) {
                            AppLogger.i("RdpCanvasView", "pad tap -> pending LEFT at ($padPendingClickX,$padPendingClickY) " +
                                "dur=$tapDuration move=${totalMove.toInt()} defer=$doubleHoldWindow")
                        }
                        padTapCount = 1
                        padLastTapTime = now
                        padLastTapX = e.x
                        padLastTapY = e.y
                    } else {
                        AppLogger.i("RdpCanvasView", "pad up not a tap dur=$tapDuration move=${totalMove.toInt()} " +
                            "limit=$tapSlop")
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

    private fun dist(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1)
        return sqrt(dx * dx + dy * dy)
    }

    private fun mid(e: MotionEvent): Pair<Float, Float> =
        if (e.pointerCount < 2) e.x to e.y else (e.getX(0) + e.getX(1)) / 2f to (e.getY(0) + e.getY(1)) / 2f
}
