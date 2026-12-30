package com.remotedeskhub.android

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.os.PowerManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Socket

class VncActivity : AppCompatActivity(), VncClient.Listener {
    private lateinit var cfg: Session
    private lateinit var canvas: VncCanvasView
    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private lateinit var floatingBar: LinearLayout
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
    private lateinit var floatingModeBtn: TextView
    private var imeVisible = false
    private var imeRequested = false
    private var imeFallback: Runnable? = null
    private var landscape = false
    private var fullscreen = false
    private var client: VncClient? = null
    private var tunnelSession: com.jcraft.jsch.Session? = null
    private var stopped = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val heldModifiers = HashSet<Int>()
    private var reconnectAttempts = 0
    @Volatile private var vncConnected = false
    private var wasInBackground = false
    private var lastResumeReconnectAt = 0L
    private var resumeReconnectCount = 0
    private val resumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var resumeReconnectTask: Runnable? = null
    // VNC passwords are truncated to 8 bytes and case-sensitive; desktop sessions are
    // often saved with different letter casing. Retry a few case variants on auth failure.
    private var basePassword = ""
    private var activePassword = ""
    private val triedPasswords = LinkedHashSet<String>()
    private var usedCaseFix = false
    private var suppressNextReconnect = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        landscape = AppPrefs.landscapeVnc(this)
        // Landscape only locks the orientation; it must not force fullscreen.
        requestedOrientation = if (landscape)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        @Suppress("DEPRECATION")
        cfg = intent.getSerializableExtra("session") as? Session ?: finish().let { return }
        fullscreen = cfg.fullScreen || cfg.rdpAutoFullScreen
        title = cfg.name
        basePassword = cfg.vncPassword.ifBlank { cfg.password }
        activePassword = basePassword
        triedPasswords.add(basePassword)
        AppLogger.i("VncActivity", "onCreate ${cfg.host}:${cfg.port} enc=${cfg.vncEncoding} " +
            "cursor=${cfg.vncCursorMode} sshTunnel=${cfg.sshTunnel} passLen=${basePassword.length}")

        ImmersiveUi.installBackGuard(this)

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        val density = resources.displayMetrics.density
        root = FrameLayout(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        if (!landscape) {
            toolbar = MaterialToolbar(this).apply {
                title = "${cfg.name} (VNC)"
                setTitleTextColor(resources.getColor(android.R.color.white, theme))
                setBackgroundColor(resources.getColor(R.color.primary, theme))
            }
            setSupportActionBar(toolbar)
            supportActionBar?.setDisplayHomeAsUpEnabled(true)
            content.addView(toolbar)
        }

        statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(resources.getColor(R.color.primary, theme))
        }
        backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((16 * density).toInt(), 0, (10 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { ImmersiveUi.confirmExit(this@VncActivity) }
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
            canvas.mode = VncCanvasView.Mode.EXACT
            Toast.makeText(this, "1:1 点对点", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        fullscreenBar.addView(fsButton("适应窗口") {
            canvas.mode = VncCanvasView.Mode.FIT
            Toast.makeText(this, "适应窗口", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        fullscreenBar.addView(fsButton("退出全屏") { toggleFullscreen() },
            LinearLayout.LayoutParams(-2, -1).apply { leftMargin = 4; topMargin = 4; bottomMargin = 4 })
        statusBar.addView(fullscreenBar, LinearLayout.LayoutParams(-2, -1))
        modeBtn = TextView(this).apply {
            text = "触摸模式"
            textSize = 12.5f
            gravity = Gravity.CENTER
            minWidth = (112 * density).toInt()
            setTextColor(resources.getColor(R.color.primary, theme))
            setBackgroundResource(android.R.drawable.btn_default_small)
            // Same compact button styling as RDP: disable font padding and apply our
            // padding after the 9-patch background so the label never clips in the
            // slimmer 60% landscape info bar; bottom padding nudges text upward.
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
                val pm = PopupMenu(this@VncActivity, v)
                buildOptionsMenu(pm.menu)
                pm.setOnMenuItemClickListener { item -> handleOption(item); true }
                pm.show()
            }
        }
        statusBar.addView(menuBtn, LinearLayout.LayoutParams(-2, -1).apply {
            rightMargin = (6 * density).toInt()
        })
        content.addView(statusBar, LinearLayout.LayoutParams(-1, (46 * 0.6f * density).toInt()))

        canvas = VncCanvasView(this).apply {
            pinchZoomEnabled = AppPrefs.vncPinchZoom(this@VncActivity)
            alignTop = !landscape
            cursorMode = cfg.vncCursorMode
            inputMode = if (AppPrefs.vncInputMode(this@VncActivity) == 1)
                VncCanvasView.InputMode.TOUCHPAD else VncCanvasView.InputMode.TOUCH
            onPointer = { x, y, mask ->
                if (mask == 0x08 || mask == 0x10) {
                    AppLogger.i("VncActivity", "wheel ${if (mask == 0x08) "up" else "down"} at ($x,$y)")
                }
                client?.sendPointer(x, y, mask)
            }
        }
        modeBtn.text = if (canvas.inputMode == VncCanvasView.InputMode.TOUCH) "触摸模式" else "触摸板模式"
        keyBar = buildVirtualKeys(vertical = landscape)
        if (landscape) {
            val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            body.addView(canvas, LinearLayout.LayoutParams(0, -1, 1f))
            body.addView(keyBar, LinearLayout.LayoutParams((58 * density).toInt(), -1))
            content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            content.addView(canvas, LinearLayout.LayoutParams(-1, 0, 1f))
            content.addView(keyBar)
        }

        // Fullscreen floating bar: centered at top, 80% button size.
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
        floatingModeBtn = floatingBtn(if (canvas.inputMode == VncCanvasView.InputMode.TOUCH) "触摸模式" else "触摸板模式") {
            toggleInputMode()
        }
        floatingBar.addView(floatingModeBtn,
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        floatingImeBtn = floatingBtn("键盘") { toggleRemoteIme() }
        floatingBar.addView(floatingImeBtn,
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 3; rightMargin = 3 })
        root.addView(floatingBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        imeView = RemoteImeView(this).apply {
            onCommitText = { text ->
                for (ch in text) {
                    val sym = if (ch.code <= 0xFF) ch.code else 0x01000000 or ch.code
                    client?.sendKey(sym, true)
                    client?.sendKey(sym, false)
                }
                AppLogger.i("VncActivity", "ime commit text len=${text.length}")
            }
            onKeyEvent = { event ->
                val sym = KeysymMapper.map(event.keyCode, event.unicodeChar)
                if (sym != 0) {
                    val down = event.action == KeyEvent.ACTION_DOWN
                    client?.sendKey(sym, down)
                }
            }
        }
        root.addView(imeView, FrameLayout.LayoutParams(1, 1))

        setContentView(root)
        applyFullscreenUi()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "remotedeskhub:vnc")
        wakeLock?.acquire(30 * 60 * 1000L)

        connect()
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        applyFullscreenUi()
        AppLogger.i("VncActivity", "fullscreen=$fullscreen landscape=$landscape")
    }

    /**
     * Session-local portrait/landscape switch. Only changes this activity's
     * requestedOrientation and rebuilds its view tree; never writes the global
     * VNC landscape preference, and keeps the live RFB connection intact.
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
        AppLogger.i("VncActivity",
            "temporary orientation landscape=$landscape global=${AppPrefs.landscapeVnc(this)}")
    }

    private fun rebuildLayoutForOrientation() {
        heldModifiers.toList().forEach { client?.sendKey(it, false) }
        heldModifiers.clear()
        val density = resources.displayMetrics.density
        val keysVisible = keyBar.visibility
        // Reuse the live canvas / status views / floating bar / IME sink so the
        // RFB stream, framebuffer, zoom and pointer callbacks survive rotation.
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

    private fun toggleInputMode() {
        val next = if (canvas.inputMode == VncCanvasView.InputMode.TOUCH)
            VncCanvasView.InputMode.TOUCHPAD else VncCanvasView.InputMode.TOUCH
        applyInputMode(next, showHint = true)
    }

    /** Session-local mode switch: never writes the global VNC input-mode preference. */
    private fun applyInputMode(mode: VncCanvasView.InputMode, showHint: Boolean = false) {
        canvas.inputMode = mode
        val label = if (mode == VncCanvasView.InputMode.TOUCH) "触摸模式" else "触摸板模式"
        modeBtn.text = label
        floatingModeBtn.text = label
        if (showHint) {
            val hint = if (mode == VncCanvasView.InputMode.TOUCHPAD)
                "触摸板模式（仅本次连接）：单指拖动移动光标，轻点左键，双击第二下按住拖动=左键拖拽，双指轻点右键/上下滑动滚轮"
            else "触摸模式（仅本次连接）：手指即指针，长按右键，按住拖动=左键拖拽"
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
        }
        AppLogger.i("VncActivity", "inputMode=$mode")
    }

    private fun applyFullscreenUi() {
        // Always drop the extra title toolbar and the phone status bar: portrait sessions
        // previously stacked 3 blue bars, wasting vertical space above the desktop.
        toolbar?.visibility = View.GONE
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        statusBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        keyBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        floatingBar.visibility = if (fullscreen) View.VISIBLE else View.GONE
        backBtn.visibility = View.VISIBLE
        menuBtn.visibility = View.VISIBLE
        fullscreenBar.visibility = View.GONE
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

    private fun onImeVisibilityChanged(visible: Boolean, bottomPx: Int) {
        if (imeVisible == visible && (!visible || canvas.imeInsetBottom == bottomPx)) return
        imeVisible = visible
        canvas.imeInsetBottom = if (visible) bottomPx else 0
        floatingImeBtn.text = if (visible) "收起键盘" else "键盘"
        if (visible) {
            imeFallback?.let { imeView.removeCallbacks(it) }
            imeFallback = null
        } else {
            imeRequested = false
        }
        AppLogger.i("VncActivity", "ime visible=$visible bottom=$bottomPx")
    }

    private fun showRemoteIme() {
        imeRequested = true
        imeView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imeFallback?.let { imeView.removeCallbacks(it) }
        // Wait for the PopupMenu to dismiss and the main window to regain focus.
        val show = Runnable {
            if (!imeRequested) return@Runnable
            imeView.requestFocus()
            imm.showSoftInput(imeView, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
            AppLogger.i("VncActivity", "showRemoteIme focused=${imeView.isFocused} winFocus=${window.decorView.hasWindowFocus()} accepting=${imm.isAcceptingText}")
            val fallback = Runnable {
                if (!imeVisible && imeRequested) {
                    imeView.requestFocus()
                    imm.toggleSoftInput(android.view.inputmethod.InputMethodManager.SHOW_FORCED, 0)
                    AppLogger.i("VncActivity", "showRemoteIme fallback toggleSoftInput focused=${imeView.isFocused}")
                }
            }
            imeFallback = fallback
            imeView.postDelayed(fallback, 500)
        }
        imeFallback = show
        imeView.postDelayed(show, 100)
    }

    private fun toggleRemoteIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (imeVisible || imeRequested) {
            imeRequested = false
            imeFallback?.let { imeView.removeCallbacks(it) }
            imeFallback = null
            imm.hideSoftInputFromWindow(imeView.windowToken, 0)
            imeView.clearFocus()
            AppLogger.i("VncActivity", "hideRemoteIme")
        } else {
            showRemoteIme()
        }
    }

    private fun buildVirtualKeys(vertical: Boolean): View {
        val keys = linkedMapOf<String, Int>(
            "Ctrl" to 0xFFE3, "Alt" to 0xFFE9, "Shift" to 0xFFE1,
            "Tab" to 0xFF09, "Esc" to 0xFF1B, "Enter" to 0xFF0D, "⌫" to 0xFF08,
            "←" to 0xFF51, "↑" to 0xFF52, "↓" to 0xFF54, "→" to 0xFF53,
            "Home" to 0xFF50, "End" to 0xFF57, "PgUp" to 0xFF55, "PgDn" to 0xFF56,
            "Del" to 0xFFFF, "F1" to 0xFFBE, "F2" to 0xFFBF, "F3" to 0xFFC0, "F4" to 0xFFC1,
            "F5" to 0xFFC2, "F6" to 0xFFC3, "F7" to 0xFFC4, "F8" to 0xFFC5,
            "F9" to 0xFFC6, "F10" to 0xFFC7, "F11" to 0xFFC8, "F12" to 0xFFC9
        )
        val row = LinearLayout(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        for ((label, sym) in keys) {
            val btn = TextView(this).apply {
                text = label
                textSize = if (vertical) 12f else 13f
                gravity = Gravity.CENTER
                setTextColor(resources.getColor(R.color.text_primary, theme))
                setPadding(if (vertical) 4 else 18, if (vertical) 12 else 16, if (vertical) 4 else 18, if (vertical) 12 else 16)
                setBackgroundResource(android.R.drawable.btn_default_small)
                setOnClickListener {
                    if (label in setOf("Ctrl", "Alt", "Shift")) {
                        if (heldModifiers.contains(sym)) { heldModifiers.remove(sym); client?.sendKey(sym, false) }
                        else { heldModifiers.add(sym); client?.sendKey(sym, true) }
                    } else {
                        client?.sendKey(sym, true)
                        client?.sendKey(sym, false)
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

    private fun connect() {
        if (stopped) return
        client?.stop()
        client = null
        vncConnected = false
        try { tunnelSession?.disconnect() } catch (_: Exception) {}
        tunnelSession = null
        AppLogger.i("VncActivity", "connect ${cfg.host}:${cfg.port} attempt=$reconnectAttempts passLen=${activePassword.length}")
        lifecycleScope.launch {
            status(if (reconnectAttempts > 0) "正在重连（第 $reconnectAttempts/6 次）..." else "正在连接 ${cfg.host}:${cfg.port} ...")
            val result = withContext(Dispatchers.IO) { openSocket() }
            if (stopped) { result.second?.close(); return@launch }
            if (result.first != null) {
                onError(result.first!!)
                return@launch
            }
            val sock = result.second ?: return@launch
            reconnectAttempts = 0
            val c = VncClient(sock, activePassword,
                cfg.vncEncoding, cfg.vncCompressLevel, cfg.vncQualityLevel, this@VncActivity)
            client = c
            c.cursorMode = cfg.vncCursorMode
            c.start()
        }
    }

    /** Pair(errorMessage?, socket?) */
    private fun openSocket(): Pair<String?, Socket?> {
        return try {
            if (cfg.sshTunnel) {
                status("正在建立 SSH 隧道至 ${cfg.host}:${cfg.sshTunnelPort} ...")
                val (session, localPort) = SshClient.openVncTunnel(cfg, cfg.port)
                tunnelSession = session
                status("SSH 隧道已建立，连接本地端口 $localPort ...")
                null to Socket("127.0.0.1", localPort)
            } else {
                null to Socket(cfg.host, cfg.port).apply { soTimeout = 0 }
            }
        } catch (e: Exception) {
            AppLogger.e("VncActivity", "openSocket failed: ${e.message}", e)
            (e.message ?: "连接失败") to null
        }
    }

    override fun onConnected(width: Int, height: Int, name: String) {
        vncConnected = true
        reconnectAttempts = 0
        resumeReconnectCount = 0
        AppLogger.i("VncActivity", "onConnected $name ${width}x${height}")
        runOnUiThread {
            canvas.setFrameSize(width, height)
            status("已连接 · $name · ${width}×${height}")
            if (usedCaseFix) {
                Toast.makeText(this@VncActivity, "已自动匹配密码大小写，建议在会话设置中保存正确密码", Toast.LENGTH_LONG).show()
            }
        }
        if (usedCaseFix) {
            basePassword = activePassword
            triedPasswords.clear()
            triedPasswords.add(basePassword)
            usedCaseFix = false
        }
    }

    override fun onFrameUpdated(x: Int, y: Int, w: Int, h: Int) {
        val c = client ?: return
        runOnUiThread {
            synchronized(c.framebufferLock) {
                canvas.updateRegion(x, y, w, h, c.framebuffer, c.frameWidth)
            }
        }
    }

    override fun onCursorShape(pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) {
        runOnUiThread { canvas.setCursor(pixels, width, height, hotX, hotY) }
    }

    override fun onDesktopSize(width: Int, height: Int) {
        runOnUiThread { canvas.setFrameSize(width, height); status("桌面尺寸已变化：${width}×${height}") }
    }

    override fun onStatus(text: String) = status(text)

    private fun nextCaseVariant(): String? {
        val swapped = basePassword.map { c ->
            when (c) {
                in 'a'..'z' -> c.uppercaseChar()
                in 'A'..'Z' -> c.lowercaseChar()
                else -> c
            }
        }.joinToString("")
        val candidates = listOf(
            basePassword.uppercase(java.util.Locale.ROOT),
            basePassword.lowercase(java.util.Locale.ROOT),
            swapped
        )
        return candidates.firstOrNull { it != basePassword && !triedPasswords.contains(it) }
    }

    override fun onError(message: String) {
        if (stopped) return
        vncConnected = false
        AppLogger.w("VncActivity", "VNC error: $message")
        if (message.contains("认证失败") || message.contains("密码")) {
            suppressNextReconnect = true
            val variant = if (message.contains("认证失败")) nextCaseVariant() else null
            if (variant != null) {
                activePassword = variant
                triedPasswords.add(variant)
                usedCaseFix = true
                AppLogger.i("VncActivity", "auth failed; retry with password case variant #${triedPasswords.size}")
                runOnUiThread {
                    status("密码大小写不匹配，正在重试...")
                }
                lifecycleScope.launch {
                    delay(350)
                    if (!stopped && !vncConnected) connect()
                }
                return
            }
            runOnUiThread {
                status("连接错误：$message")
                Toast.makeText(this@VncActivity, "VNC 密码错误（仅前 8 位有效），请在会话设置中更新密码", Toast.LENGTH_LONG).show()
            }
            return
        }
        // A bogus "unsupported encoding" is RFB stream desynchronisation (the value is
        // actually pixel/compressed bytes read as a rect header), not a server feature
        // we lack. Reconnect quietly with a fresh full-frame request instead of popping
        // up an alarming error toast.
        val desync = message.contains("不支持的 VNC 编码") || message.contains("未知 RFB 消息类型")
        runOnUiThread {
            if (desync) {
                status("画面同步异常，正在重新连接 ...")
            } else {
                status("连接错误：$message")
                Toast.makeText(this@VncActivity, message, Toast.LENGTH_LONG).show()
            }
        }
        if (message.contains("认证") || message.contains("不是 VNC")) return
        scheduleResumeReconnect(if (desync) "desync" else "error")
    }

    override fun onDisconnected() {
        vncConnected = false
        if (!stopped) {
            if (suppressNextReconnect) {
                suppressNextReconnect = false
                return
            }
            runOnUiThread { status("连接已断开") }
            if (!wasInBackground) scheduleResumeReconnect("disconnected")
        }
    }

    override fun onStop() {
        super.onStop()
        wasInBackground = true
    }

    override fun onResume() {
        super.onResume()
        applyFullscreenUi()
        val was = wasInBackground
        wasInBackground = false
        if (!stopped && was && !vncConnected) scheduleResumeReconnect("resume")
    }

    /** Throttled reconnect after returning from another app or an unexpected drop. */
    private fun scheduleResumeReconnect(reason: String) {
        if (stopped || wasInBackground) return
        val now = System.currentTimeMillis()
        val gap = now - lastResumeReconnectAt
        if (gap < 5000L) {
            AppLogger.i("VncActivity", "resume reconnect throttled ($reason) gap=${gap}ms")
            return
        }
        if (resumeReconnectCount >= 3) {
            AppLogger.i("VncActivity", "resume reconnect cap reached ($reason)")
            return
        }
        lastResumeReconnectAt = now
        resumeReconnectCount++
        reconnectAttempts++
        AppLogger.i("VncActivity", "resume auto reconnect ($reason) #$resumeReconnectCount")
        resumeReconnectTask?.let { resumeHandler.removeCallbacks(it) }
        val task = Runnable { if (!stopped && !wasInBackground && !vncConnected) connect() }
        resumeReconnectTask = task
        resumeHandler.postDelayed(task, 1200)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && heldModifiers.isEmpty()) return super.onKeyDown(keyCode, event)
        val sym = KeysymMapper.map(keyCode, event.unicodeChar)
        if (sym != 0) { client?.sendKey(sym, true); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val sym = KeysymMapper.map(keyCode, event.unicodeChar)
        if (sym != 0) { client?.sendKey(sym, false); return true }
        return super.onKeyUp(keyCode, event)
    }

    private fun buildOptionsMenu(menu: Menu) {
        menu.add(0, 1, 0, "适应窗口")
        menu.add(0, 2, 0, "1:1 点对点")
        menu.add(0, 9, 0, if (fullscreen) "退出全屏" else "全屏")
        menu.add(0, 3, 0, "鼠标跟踪：关")
        menu.add(0, 4, 0, "虚拟按键：开")
        menu.add(0, 6, 0, "软键盘")
        menu.add(0, 10, 0, "切换触摸/触摸板模式")
        menu.add(0, 5, 0, "断开连接")
        menu.add(0, 11, 0, if (landscape) "切换竖屏（仅本次）" else "切换横屏（仅本次）")
    }

    private fun handleOption(item: MenuItem) {
        when (item.itemId) {
            android.R.id.home -> { ImmersiveUi.confirmExit(this); return }
            1 -> { canvas.mode = VncCanvasView.Mode.FIT; item.isChecked = true }
            2 -> { canvas.mode = VncCanvasView.Mode.EXACT }
            9 -> toggleFullscreen()
            10 -> toggleInputMode()
            3 -> { canvas.mouseTracking = !canvas.mouseTracking; item.title = "鼠标跟踪：${if (canvas.mouseTracking) "开" else "关"}" }
            4 -> { keyBar.visibility = if (keyBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                   item.title = "虚拟按键：${if (keyBar.visibility == View.VISIBLE) "开" else "关"}" }
            6 -> toggleRemoteIme()
            5 -> ImmersiveUi.confirmExit(this)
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
        resumeReconnectTask?.let { resumeHandler.removeCallbacks(it) }
        client?.stop()
        try { tunnelSession?.disconnect() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
