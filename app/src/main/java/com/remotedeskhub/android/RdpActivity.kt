package com.remotedeskhub.android

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.android.material.appbar.MaterialToolbar

/** In-process RDP session activity backed by the bundled FreeRDP 3 native engine. */
class RdpActivity : AppCompatActivity(), RdpClient.Ui {

    private lateinit var cfg: Session
    private lateinit var activeCfg: Session
    private lateinit var canvas: RdpCanvasView
    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private lateinit var floatingBar: LinearLayout
    private lateinit var floatingModeBtn: TextView
    private lateinit var imeView: RemoteImeView
    private var toolbar: MaterialToolbar? = null
    private lateinit var backBtn: View
    private lateinit var menuBtn: View
    private lateinit var statusBar: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var modeBtn: TextView
    private lateinit var keyBar: View
    private lateinit var fullscreenBar: LinearLayout
    private lateinit var floatingImeBtn: TextView
    private var imeVisible = false
    private var imeRequested = false
    private var imeFallback: Runnable? = null
    private var imeSuppressUntil = 0L
    private var landscape = false
    private var fullscreen = false
    private var client: RdpClient? = null
    private var stopped = false
    private var connected = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val heldModifiers = HashSet<Int>()
    private var currentWidth = 0
    private var currentHeight = 0
    private val resizeHandler = Handler(Looper.getMainLooper())
    private var resizeRunnable: Runnable? = null
    private var lastSentWidth = 0
    private var lastSentHeight = 0
    private var lastAdaptiveReconnectAt = 0L
    private var adaptiveReconnectCount = 0
    private var wasInBackground = false
    private var lastResumeReconnectAt = 0L
    private var resumeReconnectCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        cfg = intent.getSerializableExtra("session") as? Session ?: finish().let { return }
        title = cfg.name
        AppLogger.i("RdpActivity", "onCreate ${cfg.host}:${cfg.port} inputModeCfg=${cfg.rdpInputMode}")

        landscape = AppPrefs.landscapeRdp(this)
        // Landscape only locks the orientation; it must not force fullscreen.
        // Fullscreen is driven solely by the session's "connect in fullscreen" option
        // or the in-session menu/floating toggle.
        fullscreen = cfg.rdpAutoFullScreen || cfg.fullScreen
        requestedOrientation = if (landscape)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        // Hardware back key, edge-swipe gesture and predictive back all ask for confirmation
        // in both fullscreen and non-fullscreen states.
        ImmersiveUi.installBackGuard(this)

        // Keep the soft keyboard from resizing the canvas (that would trigger adaptive
        // resolution changes / reconnects while the user is typing).
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        val density = resources.displayMetrics.density
        root = FrameLayout(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        if (!landscape) {
            toolbar = MaterialToolbar(this).apply {
                title = "${cfg.name} (RDP · FreeRDP ${com.freerdp.freerdpcore.services.LibFreeRDP.getVersion()})"
                setTitleTextColor(resources.getColor(android.R.color.white, theme))
                setBackgroundColor(resources.getColor(R.color.primary, theme))
            }
            setSupportActionBar(toolbar)
            supportActionBar?.setDisplayHomeAsUpEnabled(true)
            content.addView(toolbar)
        }

        // The info bar MUST have a fixed height. When it wrapped its content, status
        // text changes (handshake -> connected -> WxH) resized the canvas, which
        // triggered adaptive monitor-layout / reconnect, which changed the status
        // text again -> endless reconnect loop until the server firewall banned us.
        val barHeight = (46 * 0.6f * density).toInt()
        statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(resources.getColor(R.color.primary, theme))
        }
        // Back arrow lives on the left of the info bar whenever the title toolbar is hidden.
        backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((16 * density).toInt(), 0, (10 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { ImmersiveUi.confirmExit(this@RdpActivity) }
        }
        statusBar.addView(backBtn, LinearLayout.LayoutParams(-2, -1))
        statusView = TextView(this).apply {
            text = "正在连接 ${cfg.host}:${cfg.port} ..."
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 0, 8, 0)
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(resources.getColor(android.R.color.white, theme))
        }
        statusBar.addView(statusView, LinearLayout.LayoutParams(0, -1, 1f))
        // Fixed fullscreen buttons: 1:1 pixel-perfect, fit window, exit fullscreen.
        fullscreenBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        fun fsButton(label: String, click: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            setTextColor(resources.getColor(R.color.primary, theme))
            setBackgroundResource(android.R.drawable.btn_default_small)
            setOnClickListener { click() }
        }
        fullscreenBar.addView(fsButton("1:1点对点") {
            canvas.mode = RdpCanvasView.Mode.EXACT
            Toast.makeText(this, "1:1 点对点", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        fullscreenBar.addView(fsButton("适应窗口") {
            canvas.mode = RdpCanvasView.Mode.FIT
            Toast.makeText(this, "适应窗口", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        fullscreenBar.addView(fsButton("退出全屏") { toggleFullscreen() },
            LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        statusBar.addView(fullscreenBar, LinearLayout.LayoutParams(-2, -1))
        modeBtn = TextView(this).apply {
            textSize = 12.5f
            gravity = Gravity.CENTER
            minWidth = (112 * density).toInt()
            setTextColor(resources.getColor(R.color.primary, theme))
            setBackgroundResource(android.R.drawable.btn_default_small)
            // Disable extra font padding and apply our own padding AFTER the 9-patch
            // background (otherwise the background's vertical insets override ours and
            // clip the label in the slimmer 60% landscape info bar). The larger bottom
            // padding nudges the text slightly upward so the full glyph height shows.
            setIncludeFontPadding(false)
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), (5 * density).toInt())
            setOnClickListener { toggleInputMode() }
        }
        statusBar.addView(modeBtn, LinearLayout.LayoutParams((112 * density).toInt(), -1).apply {
            leftMargin = 4
            rightMargin = 6
            topMargin = (2 * density).toInt()
            bottomMargin = (2 * density).toInt()
        })
        menuBtn = TextView(this).apply {
            text = "⋮"
            textSize = 20f
            gravity = Gravity.CENTER
            // Inset further from the right edge so curved/cutout phone corners
            // don't clip or swallow the three-dot menu button.
            setPadding((8 * density).toInt(), 0, (26 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { v ->
                val pm = PopupMenu(this@RdpActivity, v)
                buildOptionsMenu(pm.menu)
                pm.setOnMenuItemClickListener { item -> handleOption(item); true }
                pm.show()
            }
        }
        statusBar.addView(menuBtn, LinearLayout.LayoutParams(-2, -1).apply {
            rightMargin = (6 * density).toInt()
        })
        content.addView(statusBar, LinearLayout.LayoutParams(-1, barHeight))

        canvas = RdpCanvasView(this).apply {
            cursorMode = 1
            pinchZoomEnabled = AppPrefs.rdpPinchZoom(this@RdpActivity)
            alignTop = !landscape
        }
        keyBar = buildVirtualKeys(vertical = landscape)
        if (landscape) {
            // Shortcut keys stacked vertically along the right edge of the screen.
            val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            body.addView(canvas, LinearLayout.LayoutParams(0, -1, 1f))
            body.addView(keyBar, LinearLayout.LayoutParams((58 * density).toInt(), -1))
            content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            content.addView(canvas, LinearLayout.LayoutParams(-1, 0, 1f))
            content.addView(keyBar)
        }

        // Fullscreen floating bar: centered at top, scaled to 80% of the original button size.
        floatingBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
        }
        fun floatingBtn(label: String, click: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 10.4f // 80% of 13f
            gravity = Gravity.CENTER
            minWidth = (78 * density).toInt() // four buttons fit on a narrow screen
            setPadding((6 * density).toInt(), (3 * density).toInt(), (6 * density).toInt(), (3 * density).toInt())
            setTextColor(Color.WHITE)
            // Neutral translucent rounded button: visible as a button over any desktop,
            // without a blue fill.
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 6 * density
                setColor(Color.argb(150, 32, 34, 38))
                setStroke((1 * density).toInt(), Color.argb(90, 255, 255, 255))
            }
            setOnClickListener { click() }
        }
        floatingBar.addView(floatingBtn("退出全屏") { toggleFullscreen() },
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        floatingBar.addView(floatingBtn("重置缩放") { canvas.resetZoom() },
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        floatingModeBtn = floatingBtn("触摸板模式") { toggleInputMode() }
        floatingBar.addView(floatingModeBtn,
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        floatingImeBtn = floatingBtn("键盘") { toggleRemoteIme() }
        floatingBar.addView(floatingImeBtn,
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        root.addView(floatingBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // Invisible soft-keyboard sink: forwards IME text/keys to the remote desktop.
        imeView = RemoteImeView(this).apply {
            onCommitText = { text ->
                client?.sendText(text)
                AppLogger.i("RdpActivity", "ime commit text len=${text.length}")
            }
            onKeyEvent = { event -> client?.sendKeyEvent(event) }
        }
        root.addView(imeView, FrameLayout.LayoutParams(1, 1))

        setContentView(root)
        applyFullscreenUi()

        canvas.onPointer = { x, y, action ->
            client?.let { c ->
                when (action) {
                    RdpCanvasView.PointerAction.MOVE -> c.sendMove(x, y)
                    RdpCanvasView.PointerAction.DRAG_LEFT -> c.sendDragMove(x, y, RdpClient.MouseButton.LEFT)
                    RdpCanvasView.PointerAction.DRAG_RIGHT -> c.sendDragMove(x, y, RdpClient.MouseButton.RIGHT)
                    RdpCanvasView.PointerAction.LEFT_DOWN -> c.sendButton(x, y, RdpClient.MouseButton.LEFT, true)
                    RdpCanvasView.PointerAction.LEFT_UP -> c.sendButton(x, y, RdpClient.MouseButton.LEFT, false)
                    RdpCanvasView.PointerAction.RIGHT_DOWN -> c.sendButton(x, y, RdpClient.MouseButton.RIGHT, true)
                    RdpCanvasView.PointerAction.RIGHT_UP -> c.sendButton(x, y, RdpClient.MouseButton.RIGHT, false)
                    RdpCanvasView.PointerAction.MIDDLE_DOWN -> c.sendButton(x, y, RdpClient.MouseButton.MIDDLE, true)
                    RdpCanvasView.PointerAction.MIDDLE_UP -> c.sendButton(x, y, RdpClient.MouseButton.MIDDLE, false)
                    RdpCanvasView.PointerAction.WHEEL_UP -> c.sendScroll(true)
                    RdpCanvasView.PointerAction.WHEEL_DOWN -> c.sendScroll(false)
                }
            }
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "remotedeskhub:rdp")
        wakeLock?.acquire(30 * 60 * 1000L)

        activeCfg = cfg.copy()
        applyInputMode(
            if (AppPrefs.rdpInputMode(this) == 1) RdpCanvasView.InputMode.TOUCHPAD else RdpCanvasView.InputMode.TOUCH
        )
        if (cfg.rdpAdaptWindow) {
            // Wait for the first layout pass so the initial requested desktop size
            // already matches the actual viewport, then follow later size changes.
            canvas.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                scheduleAdaptiveResize(v.width, v.height)
            }
            canvas.post {
                if (stopped || canvas.width <= 0 || canvas.height <= 0) return@post
                val (w, h) = adaptiveSize(canvas.width, canvas.height)
                activeCfg.width = w
                activeCfg.height = h
                lastSentWidth = w
                lastSentHeight = h
                AppLogger.i("RdpActivity", "adapt initial desktop ${w}x${h}")
                startClient()
            }
        } else {
            startClient()
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        applyFullscreenUi()
        AppLogger.i("RdpActivity", "fullscreen=$fullscreen landscape=$landscape")
    }

    /**
     * Session-local portrait/landscape switch. Only changes this activity's
     * requestedOrientation and rebuilds its view tree; never writes the global
     * RDP landscape preference, and keeps the live FreeRDP connection intact.
     */
    private fun toggleOrientation() {
        landscape = !landscape
        requestedOrientation = if (landscape)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        rebuildLayoutForOrientation()
        Toast.makeText(this,
            if (landscape) "已切换横屏（仅本次连接，不影响全局设置）"
            else "已切换竖屏（仅本次连接，不影响全局设置）", Toast.LENGTH_SHORT).show()
        AppLogger.i("RdpActivity",
            "temporary orientation landscape=$landscape global=${AppPrefs.landscapeRdp(this)}")
    }

    private fun rebuildLayoutForOrientation() {
        // Release any latched modifier keys before discarding the old key bar.
        heldModifiers.toList().forEach { client?.sendKey(it, false) }
        heldModifiers.clear()
        val density = resources.displayMetrics.density
        val keysVisible = keyBar.visibility
        // Reuse the live canvas / status views / floating bar / IME sink so the
        // connection, framebuffer, zoom and pointer callbacks survive rotation.
        for (v in listOf(statusBar, floatingBar, imeView, keyBar, toolbar)) {
            (v?.parent as? ViewGroup)?.removeView(v)
        }
        (canvas.parent as? ViewGroup)?.removeView(canvas)

        root = FrameLayout(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        if (!landscape) toolbar?.let { content.addView(it) }
        content.addView(statusBar, LinearLayout.LayoutParams(-1, (46 * 0.6f * density).toInt()))
        canvas.alignTop = !landscape
        keyBar = buildVirtualKeys(vertical = landscape)
        keyBar.visibility = keysVisible
        if (landscape) {
            val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            body.addView(canvas, LinearLayout.LayoutParams(0, -1, 1f))
            body.addView(keyBar, LinearLayout.LayoutParams((58 * density).toInt(), -1))
            content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            content.addView(canvas, LinearLayout.LayoutParams(-1, 0, 1f))
            content.addView(keyBar)
        }
        root.addView(floatingBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        root.addView(imeView, FrameLayout.LayoutParams(1, 1))
        setContentView(root)
        applyFullscreenUi()
    }

    /**
     * In landscape or fullscreen, hide the phone's status/navigation bars so the
     * info bar occupies the top blue strip and the canvas fills the whole screen
     * (including the left cutout/navigation strip). Only the info bar is padded for
     * the camera cutout. The fullscreen action buttons show whenever fullscreen is on.
     */
    private fun applyFullscreenUi() {
        // Always drop the extra title toolbar and the phone status bar: portrait sessions
        // previously stacked 3 blue bars, wasting vertical space above the desktop.
        toolbar?.visibility = View.GONE
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        // Fullscreen removes the whole info/status bar and the right-side shortcut keys;
        // only the centered floating buttons remain at the top.
        statusBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        keyBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        floatingBar.visibility = if (fullscreen) View.VISIBLE else View.GONE
        backBtn.visibility = View.VISIBLE
        menuBtn.visibility = View.VISIBLE
        fullscreenBar.visibility = View.GONE // merged into the centered floating bar
        // The info bar always spans the full width (no blank margins on either side).
        // In landscape non-fullscreen make it slimmer (60% of the normal height) to give
        // the desktop more vertical room.
        val lp = statusBar.layoutParams as LinearLayout.LayoutParams
        if (lp.width != -1 || lp.gravity != Gravity.NO_GRAVITY) {
            lp.width = -1
            lp.gravity = Gravity.NO_GRAVITY
            statusBar.layoutParams = lp
        }
        val density = resources.displayMetrics.density
        val baseBarH = (46 * density).toInt()
        // Both portrait and landscape use the compact 60% info-bar height so the
        // top layout is consistent; the phone status bar stays visible in portrait
        // non-fullscreen (hideStatusBar=false) and is padded seamlessly in blue.
        val barH = if (!fullscreen) (baseBarH * 0.6f).toInt() else baseBarH
        ImmersiveUi.apply(this, root, statusBar, immersive = true,
            baseBarHeightPx = barH,
            topOverlay = floatingBar,
            hideStatusBar = fullscreen || landscape,
            onImeVisibility = { visible, bottomPx -> onImeVisibilityChanged(visible, bottomPx) })
        invalidateOptionsMenu()
    }

    /**
     * Soft keyboard shown/hidden: scroll the typing position into the remaining visible
     * space without changing the RDP desktop resolution. Any debounced adaptive resize
     * triggered by the keyboard appearance is cancelled so it cannot renegotiate or reconnect.
     */
    private fun onImeVisibilityChanged(visible: Boolean, bottomPx: Int) {
        if (imeVisible == visible && (!visible || canvas.imeInsetBottom == bottomPx)) return
        imeVisible = visible
        canvas.imeInsetBottom = if (visible) bottomPx else 0
        floatingImeBtn.text = if (visible) "收起键盘" else "键盘"
        if (visible) {
            // IME attached: cancel the pending fallback toggle so it cannot close us.
            imeFallback?.let { imeView.removeCallbacks(it) }
            imeFallback = null
            resizeRunnable?.let { resizeHandler.removeCallbacks(it) }
            resizeRunnable = null
        } else {
            // Dismissed by the user (IME hide button / Back): allow the next menu tap to show again.
            imeRequested = false
        }
        AppLogger.i("RdpActivity", "ime visible=$visible bottom=$bottomPx")
    }

    private fun showRemoteIme() {
        imeRequested = true
        imeSuppressUntil = System.currentTimeMillis() + 3000L
        imeView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imeFallback?.let { imeView.removeCallbacks(it) }
        // The three-dot PopupMenu may still own window focus when this runs; wait 100ms
        // for the popup to dismiss and the main window to regain focus before showing IME.
        val show = Runnable {
            if (!imeRequested) return@Runnable
            imeView.requestFocus()
            imm.showSoftInput(imeView, InputMethodManager.SHOW_FORCED)
            AppLogger.i("RdpActivity", "showRemoteIme focused=${imeView.isFocused} winFocus=${window.decorView.hasWindowFocus()} accepting=${imm.isAcceptingText}")
            val fallback = Runnable {
                if (!imeVisible && imeRequested) {
                    imeView.requestFocus()
                    imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                    AppLogger.i("RdpActivity", "showRemoteIme fallback toggleSoftInput focused=${imeView.isFocused}")
                }
            }
            imeFallback = fallback
            imeView.postDelayed(fallback, 500)
        }
        imeFallback = show
        imeView.postDelayed(show, 100)
    }

    /** Explicit keyboard toggle (floating button / menu), never triggered by a mouse click. */
    private fun toggleRemoteIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (imeVisible || imeRequested) {
            imeRequested = false
            imeFallback?.let { imeView.removeCallbacks(it) }
            imeFallback = null
            imm.hideSoftInputFromWindow(imeView.windowToken, 0)
            imeView.clearFocus()
            AppLogger.i("RdpActivity", "hideRemoteIme")
        } else {
            showRemoteIme()
        }
    }

    private fun toggleInputMode() {
        val next = if (canvas.inputMode == RdpCanvasView.InputMode.TOUCH)
            RdpCanvasView.InputMode.TOUCHPAD else RdpCanvasView.InputMode.TOUCH
        applyInputMode(next, showHint = true)
    }

    /** Session-local mode switch: never writes the global RDP input-mode preference. */
    private fun applyInputMode(mode: RdpCanvasView.InputMode, showHint: Boolean = false) {
        canvas.inputMode = mode
        val label = if (mode == RdpCanvasView.InputMode.TOUCH) "触摸模式" else "触摸板模式"
        modeBtn.text = label
        floatingModeBtn.text = label
        if (showHint) {
            val hint = if (mode == RdpCanvasView.InputMode.TOUCHPAD)
                "触摸板模式（仅本次连接）：单指拖动移动光标，轻点左键，双击第二下按住拖动=左键拖拽，双指轻点右键/上下滑动滚轮"
            else "触摸模式（仅本次连接）：手指即指针，长按右键，按住拖动=左键拖拽"
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
        }
        if (mode == RdpCanvasView.InputMode.TOUCHPAD) {
            val (px, py) = canvas.getPadPosition()
            val ok = client?.sendMove(px, py) ?: false
            AppLogger.i("RdpActivity", "inputMode=$mode syncPad=($px,$py) sendMove=$ok")
        } else {
            AppLogger.i("RdpActivity", "inputMode=$mode")
        }
    }

    /** Match desktop resolution to the viewport: bounded and even (RDP requires even dims). */
    private fun adaptiveSize(w: Int, h: Int): Pair<Int, Int> {
        var cw = w.coerceIn(320, 3840)
        var ch = h.coerceIn(240, 2560)
        cw -= cw % 2
        ch -= ch % 2
        return cw to ch
    }

    private fun imeActive(): Boolean = imeVisible || System.currentTimeMillis() < imeSuppressUntil

    private fun scheduleAdaptiveResize(w: Int, h: Int) {
        if (stopped || !cfg.rdpAdaptWindow || imeActive() || w <= 0 || h <= 0) return
        resizeRunnable?.let { resizeHandler.removeCallbacks(it) }
        val task = Runnable { applyAdaptiveResize() }
        resizeRunnable = task
        resizeHandler.postDelayed(task, 600) // debounce rotation / split-screen
    }

    private fun applyAdaptiveResize() {
        if (stopped || !cfg.rdpAdaptWindow || !connected || imeActive()) return
        val c = client ?: return
        val (w, h) = adaptiveSize(canvas.width, canvas.height)
        if (w <= 0 || h <= 0) return
        if (w == currentWidth && h == currentHeight) return
        if (w == lastSentWidth && h == lastSentHeight) return
        lastSentWidth = w
        lastSentHeight = h
        AppLogger.i("RdpActivity", "adaptive monitor layout -> ${w}x${h}")
        Thread {
            val ok = runCatching { c.sendMonitorLayout(w, h) }.getOrDefault(false)
            AppLogger.i("RdpActivity", "adaptive monitor layout ${w}x${h} ok=$ok")
            if (!ok) runOnUiThread { reconnectForAdaptiveSize(w, h) }
        }.start()
    }

    /**
     * Fallback for servers without Display Control: renegotiate by reconnecting at the
     * new size. Throttled and capped so a viewport oscillation can never produce a
     * reconnect storm (which gets the client banned by the server firewall).
     */
    private fun reconnectForAdaptiveSize(w: Int, h: Int) {
        if (stopped || !cfg.rdpAdaptWindow || imeActive()) return
        val now = System.currentTimeMillis()
        val gap = now - lastAdaptiveReconnectAt
        if (gap < 5000L) {
            AppLogger.i("RdpActivity", "adaptive reconnect throttled ${w}x${h} gap=${gap}ms")
            return
        }
        if (adaptiveReconnectCount >= 3) {
            AppLogger.i("RdpActivity", "adaptive reconnect cap reached ($adaptiveReconnectCount), keep ${currentWidth}x${currentHeight}")
            return
        }
        lastAdaptiveReconnectAt = now
        lastResumeReconnectAt = now
        adaptiveReconnectCount++
        resumeReconnectCount++
        activeCfg.width = w
        activeCfg.height = h
        connected = false
        AppLogger.i("RdpActivity", "adaptive fallback reconnect ${w}x${h} #$adaptiveReconnectCount")
        status("窗口尺寸变化，正在重新协商桌面分辨率 ${w}×${h} ...")
        client?.disconnect()
        startClient()
    }

    private fun buildVirtualKeys(vertical: Boolean): View {
        val keys = linkedMapOf<String, Int>(
            "Ctrl" to 0xA2, "Alt" to 0xA4, "Shift" to 0xA0, "Win" to 0x5B,
            "Tab" to 0x09, "Esc" to 0x1B, "Enter" to 0x0D, "⌫" to 0x08, "Del" to (0x2E or 0x10000),
            "←" to (0x25 or 0x10000), "↑" to (0x26 or 0x10000), "↓" to (0x28 or 0x10000), "→" to (0x27 or 0x10000),
            "Home" to (0x24 or 0x10000), "End" to (0x23 or 0x10000),
            "PgUp" to (0x21 or 0x10000), "PgDn" to (0x22 or 0x10000),
            "F1" to 0x70, "F2" to 0x71, "F3" to 0x72, "F4" to 0x73, "F5" to 0x74,
            "F6" to 0x75, "F7" to 0x76, "F8" to 0x77, "F9" to 0x78, "F10" to 0x79,
            "F11" to 0x7A, "F12" to 0x7B
        )
        val row = LinearLayout(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        val modifiers = setOf("Ctrl", "Alt", "Shift", "Win")
        for ((label, vk) in keys) {
            val btn = TextView(this).apply {
                text = label
                textSize = if (vertical) 12f else 13f
                gravity = Gravity.CENTER
                setTextColor(resources.getColor(R.color.text_primary, theme))
                setPadding(if (vertical) 4 else 18, if (vertical) 12 else 16, if (vertical) 4 else 18, if (vertical) 12 else 16)
                setBackgroundResource(android.R.drawable.btn_default_small)
                setOnClickListener {
                    if (label in modifiers) {
                        if (heldModifiers.contains(vk)) {
                            heldModifiers.remove(vk)
                            client?.sendKey(vk, false)
                        } else {
                            heldModifiers.add(vk)
                            client?.sendKey(vk, true)
                        }
                    } else {
                        client?.sendKey(vk, true)
                        client?.sendKey(vk, false)
                        heldModifiers.toList().forEach { client?.sendKey(it, false) }
                        heldModifiers.clear()
                    }
                }
            }
            val lp = if (vertical) LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 6 }
                     else LinearLayout.LayoutParams(-2, -2).apply { rightMargin = 6 }
            row.addView(btn, lp)
        }
        return if (vertical) ScrollView(this).apply {
            addView(row)
            isVerticalScrollBarEnabled = false
        } else HorizontalScrollView(this).apply {
            addView(row)
            isHorizontalScrollBarEnabled = false
        }
    }

    private fun status(text: String) {
        runOnUiThread { statusView.text = text }
    }

    private fun startClient() {
        if (stopped) return
        val c = RdpClient(this, activeCfg, this)
        client = c
        c.connect()
    }

    override fun onPreConnect() = status("正在握手 ${cfg.host}:${cfg.port} ...")

    // FreeRDP delivers all JNI callbacks on its own native connection thread;
    // any Toast / View manipulation must be marshalled to the main looper.
    override fun onConnected() = runOnUiThread {
        connected = true
        resumeReconnectCount = 0
        statusView.text = "已连接 · ${cfg.host}:${cfg.port} · FreeRDP 内嵌引擎"
        Toast.makeText(this, "RDP 已连接", Toast.LENGTH_SHORT).show()
        AppLogger.i("RdpActivity", "onConnected ${cfg.host}:${cfg.port}")
        if (canvas.inputMode == RdpCanvasView.InputMode.TOUCHPAD) {
            val (px, py) = canvas.getPadPosition()
            client?.sendMove(px, py)
        }
        if (cfg.rdpAdaptWindow) applyAdaptiveResize()
    }

    override fun onFailure(message: String) {
        if (stopped) return
        connected = false
        AppLogger.e("RdpActivity", "onFailure $message")
        runOnUiThread {
            if (stopped || isFinishing || isDestroyed) return@runOnUiThread
            statusView.text = "连接失败：$message"
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        if (!wasInBackground && !message.contains("认证") && !message.contains("取消")) {
            scheduleResumeReconnect("failure")
        }
    }

    override fun onDisconnected() {
        connected = false
        if (!stopped) {
            status("连接已断开")
            if (!wasInBackground) scheduleResumeReconnect("disconnected")
        }
    }

    override fun onStop() {
        super.onStop()
        wasInBackground = true
    }

    override fun onResume() {
        super.onResume()
        applyFullscreenUi() // re-hide transient system bars after returning from background
        val was = wasInBackground
        wasInBackground = false
        if (!stopped && was && !connected) scheduleResumeReconnect("resume")
    }

    /** Throttled reconnect after returning from another app or an unexpected drop. */
    private fun scheduleResumeReconnect(reason: String) {
        if (stopped || wasInBackground) return
        val now = System.currentTimeMillis()
        val gap = now - lastResumeReconnectAt
        if (gap < 5000L) {
            AppLogger.i("RdpActivity", "resume reconnect throttled ($reason) gap=${gap}ms")
            return
        }
        if (resumeReconnectCount >= 3) {
            AppLogger.i("RdpActivity", "resume reconnect cap reached ($reason)")
            return
        }
        lastResumeReconnectAt = now
        resumeReconnectCount++
        AppLogger.i("RdpActivity", "resume auto reconnect ($reason) #$resumeReconnectCount")
        resizeRunnable?.let { resizeHandler.removeCallbacks(it) }
        val task = Runnable {
            if (stopped || wasInBackground || connected) return@Runnable
            status("连接已断开，正在自动重连 ...")
            client?.disconnect()
            currentWidth = 0
            currentHeight = 0
            startClient()
        }
        resizeRunnable = task
        resizeHandler.postDelayed(task, 1200)
    }

    /**
     * FreeRDP calls OnSettingsChanged once at connect time (gdi_init_ex), before
     * OnConnectionSuccess; OnGraphicsResize only fires on later desktop resizes.
     * The surface bitmap must be created on OnSettingsChanged too, otherwise
     * getSurface() stays null and every OnGraphicsUpdate is discarded.
     */
    private fun ensureSurface(width: Int, height: Int, bpp: Int) {
        if (width <= 0 || height <= 0) return
        val existing = canvas.getSurface()
        if (existing != null && existing.width == width && existing.height == height &&
            (bpp > 16) == (existing.config == Bitmap.Config.ARGB_8888)) return
        val bmp = try {
            Bitmap.createBitmap(width, height, if (bpp > 16) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565)
        } catch (_: Exception) {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        canvas.setSurface(bmp) // field is @Volatile; safe from the FreeRDP thread
        currentWidth = width
        currentHeight = height
        AppLogger.i("RdpActivity", "surface created ${width}x${height} bpp=$bpp config=${bmp.config}")
    }

    override fun onGraphicsResize(width: Int, height: Int, bpp: Int) {
        ensureSurface(width, height, bpp)
        runOnUiThread {
            statusView.text = "已连接 · ${width}×${height} · ${bpp}bpp · ${cfg.host}:${cfg.port}"
        }
        AppLogger.i("RdpActivity", "onGraphicsResize ${width}x${height} bpp=$bpp")
    }

    override fun onGraphicsUpdate(x: Int, y: Int, width: Int, height: Int) = canvas.postInvalidate()

    override fun getSurface(): Bitmap? = canvas.getSurface()

    override fun invalidate() = canvas.postInvalidate()

    override fun onCursor(pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) =
        runOnUiThread { canvas.setCursor(pixels, width, height, hotX, hotY) }

    override fun onCursorDefault() = runOnUiThread { canvas.clearCursor() }

    override fun onReconnecting() = status("正在自动重连 ...")

    override fun onSettingsChanged(width: Int, height: Int, bpp: Int) {
        ensureSurface(width, height, bpp)
        status("已连接 · ${width}×${height} · ${bpp}bpp · ${cfg.host}:${cfg.port}")
    }

    override fun onClipboardText(text: String) {
        runOnUiThread {
            runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("rdp", text))
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && heldModifiers.isEmpty()) return super.onKeyDown(keyCode, event)
        return client?.sendKeyEvent(event) ?: super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return client?.sendKeyEvent(event) ?: super.onKeyUp(keyCode, event)
    }

    private fun buildOptionsMenu(menu: Menu) {
        menu.add(0, 1, 0, "适应窗口")
        menu.add(0, 2, 0, "1:1 点对点")
        menu.add(0, 9, 0, if (fullscreen) "退出全屏" else "全屏")
        menu.add(0, 3, 0, "虚拟按键：开")
        menu.add(0, 4, 0, "软键盘")
        menu.add(0, 5, 0, "发送剪贴板")
        menu.add(0, 6, 0, "重置缩放")
        menu.add(0, 7, 0, "断开连接")
        menu.add(0, 8, 0, "切换触摸/触摸板模式")
        menu.add(0, 11, 0, if (landscape) "切换竖屏（仅本次）" else "切换横屏（仅本次）")
    }

    private fun handleOption(item: MenuItem) {
        when (item.itemId) {
            android.R.id.home -> { ImmersiveUi.confirmExit(this); return }
            1 -> canvas.mode = RdpCanvasView.Mode.FIT
            2 -> canvas.mode = RdpCanvasView.Mode.EXACT
            9 -> toggleFullscreen()
            3 -> {
                keyBar.visibility = if (keyBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                item.title = "虚拟按键：${if (keyBar.visibility == View.VISIBLE) "开" else "关"}"
            }
            4 -> toggleRemoteIme()
            5 -> {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    client?.sendClipboard(text)
                    Toast.makeText(this, "已发送剪贴板文本", Toast.LENGTH_SHORT).show()
                } else Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            }
            6 -> canvas.resetZoom()
            7 -> ImmersiveUi.confirmExit(this)
            8 -> toggleInputMode()
            11 -> toggleOrientation()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val show = !landscape && !fullscreen
        if (show) buildOptionsMenu(menu)
        return show
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        handleOption(item)
        return true
    }

    override fun onDestroy() {
        stopped = true
        connected = false
        resizeRunnable?.let { resizeHandler.removeCallbacks(it) }
        canvas.releaseButtons()
        client?.disconnect()
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
