package com.remotedeskhub.android

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SshActivity : AppCompatActivity() {
    private lateinit var cfg: Session
    private lateinit var root: LinearLayout
    private lateinit var infoBar: LinearLayout
    private lateinit var terminal: TerminalView
    private lateinit var inputEt: EditText
    private lateinit var statusTv: TextView
    private lateinit var bottomBar: LinearLayout
    private var baseBarH = 0
    private var effectiveFontSize = 14
    private var client: SshClient? = null
    private var ctrlHeld = false
    private var altHeld = false
    @Volatile private var alive = true
    @Volatile private var sshConnected = false
    @Volatile private var imeVisible = false
    private var imeFallback: Runnable? = null
    private var wasInBackground = false
    private var lastReconnectAt = 0L
    private var autoReconnectCount = 0
    private val resumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var resumeReconnectTask: Runnable? = null
    // Remote PTY grid is sized for the full keyboard-free viewport once (and on real
    // configuration changes such as rotation); showing/hiding the soft keyboard only
    // changes on-screen drawing and never sends a PTY SIGWINCH.
    private var sysBottom = 0
    private var ptyCols = 80
    private var ptyRows = 24
    private var ptyWidthPx = 0
    private var ptyHeightPx = 0
    private var ptyInitialized = false

    /** Show the phone status bar permanently, tinted to match the blue info bar. */
    private fun applyStatusBar() {
        window.statusBarColor = resources.getColor(R.color.primary, theme)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.statusBars())
        controller.isAppearanceLightStatusBars = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the phone keyboard always visible, and handle it via insets padding instead
        // of adjustResize/adjustPan (which on some OEMs pushes the whole layout off the top).
        // With adjustNothing + decor=false, the top bars stay pinned and the terminal shrinks
        // to the remaining space above the keyboard; the PTY rows/cols follow that space.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // SSH stays portrait like RDP's vertical layout; no landscape lock.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        @Suppress("DEPRECATION")
        cfg = intent.getSerializableExtra("session") as? Session ?: finish().let { return }
        effectiveFontSize = if (cfg.sshFontSize in 10..28) cfg.sshFontSize else AppPrefs.sshFontSize(this)

        // Keep the phone status bar visible so time/battery/signal stay shown without
        // pulling down. Color it the same blue as the info bar (and pad the info bar by
        // the status-bar inset) so they form one continuous blue header with no black gap.
        applyStatusBar()

        // Keyboard is permanently shown in SSH; system Back asks to exit the session.
        ImmersiveUi.installBackGuard(this)

        val density = resources.displayMetrics.density
        baseBarH = (42 * density).toInt()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Single fixed-height blue info bar (RDP-style): back arrow, status text, ⋮ menu.
        infoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(resources.getColor(R.color.primary, theme))
        }
        infoBar.addView(TextView(this).apply {
            text = "←"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((16 * density).toInt(), 0, (10 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { ImmersiveUi.confirmExit(this@SshActivity) }
        }, LinearLayout.LayoutParams(-2, -1))
        statusTv = TextView(this).apply {
            text = "正在连接 ${cfg.host}:${cfg.port} ..."
            gravity = Gravity.CENTER_VERTICAL
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 8, 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
        }
        infoBar.addView(statusTv, LinearLayout.LayoutParams(0, -1, 1f))
        infoBar.addView(TextView(this).apply {
            text = "⋮"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((8 * density).toInt(), 0, (26 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { v -> showMenu(v) }
        }, LinearLayout.LayoutParams(-2, -1).apply { rightMargin = (6 * density).toInt() })
        root.addView(infoBar, LinearLayout.LayoutParams(-1, baseBarH))

        terminal = TerminalView(this)
        terminal.setFontSize(effectiveFontSize.toFloat())
        root.addView(terminal, LinearLayout.LayoutParams(-1, 0, 1f))

        // Match RDP's virtual-key buttons: bordered small button, primary text color.
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        val buttons = listOf("Ctrl", "Alt", "Esc", "Tab", "Enter", "⌫", "←", "↑", "↓", "→", "F1", "F2", "F3", "F4", "SFTP")
        for (label in buttons) {
            keyRow.addView(TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(resources.getColor(R.color.text_primary, theme))
                setPadding(18, 16, 18, 16)
                setBackgroundResource(android.R.drawable.btn_default_small)
                setOnClickListener { onVirtualKey(label) }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = 6 })
        }
        bottomBar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottomBar.addView(HorizontalScrollView(this).apply {
            addView(keyRow)
            isHorizontalScrollBarEnabled = false
        })

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 1, 6, 3)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        // Replace the default accent-colored underline (which sits right on the glyphs)
        // with a black rule placed just below the typed letters' bottom edge.
        val underline = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                strokeWidth = 2f
            }
            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                canvas.drawLine(b.left.toFloat(), b.bottom - 1f, b.right.toFloat(), b.bottom - 1f, paint)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
            override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
        }
        inputEt = EditText(this).apply {
            hint = "输入命令，回车发送"
            textSize = 13f
            setPadding(8, 2, 8, (10 * density).toInt())
            background = underline
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND || (event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER)) {
                    sendText(v.text.toString() + "\r")
                    v.setText("")
                    true
                } else false
            }
        }
        inputRow.addView(inputEt, LinearLayout.LayoutParams(0, -2, 1f))
        inputRow.addView(Button(this).apply {
            text = "发送"
            textSize = 12f
            setPadding(10, 2, 10, 2)
            setOnClickListener { sendText(inputEt.text.toString() + "\r"); inputEt.setText("") }
        })
        bottomBar.addView(inputRow)
        root.addView(bottomBar)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val cutout = insets.displayCutout
            val l = maxOf(bars.left, cutout?.safeInsetLeft ?: 0)
            val t = maxOf(bars.top, cutout?.safeInsetTop ?: 0)
            val r = maxOf(bars.right, cutout?.safeInsetRight ?: 0)
            val kb = ime.bottom
            val b = maxOf(kb, bars.bottom)
            sysBottom = bars.bottom
            imeVisible = kb > 0
            if (imeVisible) {
                imeFallback?.let { inputEt.removeCallbacks(it) }
                imeFallback = null
            }
            // Cutout inset pads only the info bar; root should not double-pad the top.
            infoBar.setPadding(l, t, r, 0)
            val targetH = baseBarH + t
            if (infoBar.layoutParams.height != targetH) {
                infoBar.layoutParams.height = targetH
                infoBar.requestLayout()
            }
            // Bottom padding shrinks the terminal to the space above the keyboard.
            // The terminal draws its cursor bottom-aligned inside that space; the PTY
            // size stays fixed so an IME toggle never sends SIGWINCH to the shell.
            v.setPadding(l, 0, r, b)
            if (!ptyInitialized) ensurePtySize()
            terminal.postInvalidate()
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        showKeyboard()
        connect()
    }

    /** Size the remote PTY from the keyboard-free viewport and the configured font size. */
    private fun ensurePtySize(force: Boolean = false): Boolean {
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return false
        // infoBar.height already includes the top cutout inset (sysTop), so do not
        // subtract sysTop a second time.
        val chrome = infoBar.height + bottomBar.height
        val availH = maxOf(h - sysBottom - chrome, (terminal.cellHeightPx() * 10).toInt())
        val cols = maxOf(20, (w / terminal.cellWidthPx()).toInt())
        val rows = maxOf(10, (availH / terminal.cellHeightPx()).toInt())
        val changed = !ptyInitialized || cols != ptyCols || rows != ptyRows || w != ptyWidthPx || availH != ptyHeightPx
        if (!changed) return true
        ptyCols = cols
        ptyRows = rows
        ptyWidthPx = w
        ptyHeightPx = availH
        ptyInitialized = true
        terminal.buffer.resize(cols, rows)
        AppLogger.i("SshActivity", "pty grid ${cols}x${rows} px=${w}x${availH} font=${effectiveFontSize}sp force=$force")
        if (client != null) client?.resize(cols, rows, w, availH)
        return true
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        root.post { ensurePtySize(force = true) }
    }

    /** Keep the phone keyboard permanently shown for command input. */
    private fun showKeyboard() {
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imeFallback?.let { inputEt.removeCallbacks(it) }
        inputEt.requestFocus()
        inputEt.post {
            inputEt.requestFocus()
            imm.showSoftInput(inputEt, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
            val fallback = Runnable {
                if (!imeVisible) {
                    imm.toggleSoftInput(android.view.inputmethod.InputMethodManager.SHOW_FORCED, 0)
                    AppLogger.i("SshActivity", "showKeyboard fallback toggleSoftInput")
                }
            }
            imeFallback = fallback
            inputEt.postDelayed(fallback, 450)
        }
    }

    @Volatile private var connecting = false

    private fun connect(auto: Boolean = false) {
        if (!alive || connecting) return
        ensurePtySize()
        // Snapshot the grid handed to connectShell; if layout settles before the shell
        // is ready, sync the final size once right after connection succeeds.
        val startCols = ptyCols
        val startRows = ptyRows
        val startW = ptyWidthPx
        val startH = ptyHeightPx
        connecting = true
        statusTv.text = if (auto) "正在自动重连 ${cfg.host}:${cfg.port} ..."
                        else "正在连接 ${cfg.host}:${cfg.port} ..."
        val old = client
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    old?.disconnect()
                    val c = SshClient(cfg)
                    c.onWriteFailed { e ->
                        // Runs on SshClient's background I/O thread.
                        AppLogger.w("SshActivity", "sendText write failed: ${e.message}")
                        sshConnected = false
                        runOnUiThread {
                            statusTv.text = "连接已断开"
                            if (!wasInBackground) scheduleAutoReconnect("write failed")
                        }
                    }
                    c.connectShell(
                        startCols, startRows, startW, startH,
                        onData = { bytes -> terminal.buffer.feed(bytes); terminal.postInvalidate() },
                        onExit = {
                            sshConnected = false
                            AppLogger.i("SshActivity", "shell exit")
                            runOnUiThread {
                                statusTv.text = "SSH 会话已结束"
                                if (!wasInBackground) scheduleAutoReconnect("shell exit")
                            }
                        }
                    )
                    null to c
                } catch (e: Exception) {
                    AppLogger.w("SshActivity", "connect failed auto=$auto: ${e.message}")
                    (e.message ?: "SSH 连接失败") to null
                }
            }
            connecting = false
            if (!alive) { result.second?.disconnect(); return@launch }
            if (result.first != null) {
                sshConnected = false
                statusTv.text = "连接失败：${result.first}"
                Toast.makeText(this@SshActivity, result.first, Toast.LENGTH_LONG).show()
                if (auto && !wasInBackground) scheduleAutoReconnect("connect failed")
            } else {
                AppLogger.i("SshActivity", "connected ${cfg.username.ifBlank { "root" }}@${cfg.host}:${cfg.port}")
                client = result.second
                sshConnected = true
                autoReconnectCount = 0
                statusTv.text = "已连接 ${cfg.username.ifBlank { "root" }}@${cfg.host}:${cfg.port}"
                showKeyboard()
                ensurePtySize()
                if (ptyCols != startCols || ptyRows != startRows || ptyWidthPx != startW || ptyHeightPx != startH) {
                    client?.resize(ptyCols, ptyRows, ptyWidthPx, ptyHeightPx)
                }
            }
        }
    }

    /** Throttled reconnect after returning from another app or an unexpected drop. */
    private fun scheduleAutoReconnect(reason: String) {
        if (!alive || wasInBackground) return
        val now = System.currentTimeMillis()
        val gap = now - lastReconnectAt
        if (gap < 5000L) {
            AppLogger.i("SshActivity", "auto reconnect throttled ($reason) gap=${gap}ms")
            return
        }
        if (autoReconnectCount >= 3) {
            AppLogger.i("SshActivity", "auto reconnect cap reached ($reason)")
            return
        }
        lastReconnectAt = now
        autoReconnectCount++
        AppLogger.i("SshActivity", "auto reconnect ($reason) #$autoReconnectCount")
        resumeReconnectTask?.let { resumeHandler.removeCallbacks(it) }
        // Defer the connecting check so an onExit arriving during connect() is not lost.
        val task = Runnable {
            if (alive && !sshConnected && !wasInBackground && !connecting) connect(auto = true)
        }
        resumeReconnectTask = task
        resumeHandler.postDelayed(task, 1200)
    }

    override fun onStop() {
        super.onStop()
        wasInBackground = true
    }

    override fun onResume() {
        super.onResume()
        val was = wasInBackground
        wasInBackground = false
        if (!alive) return
        applyStatusBar()
        showKeyboard()
        ensurePtySize(force = true)
        if (was && !sshConnected) scheduleAutoReconnect("resume")
    }

    private fun sendText(s: String) {
        // Return to the live bottom (latest output / prompt) after a command is sent,
        // so viewing scrollback history never leaves the prompt off-screen.
        terminal.buffer.scrollToBottom()
        terminal.postInvalidate()
        // Writes are dispatched to SshClient's background I/O thread; never block or
        // perform socket I/O on the UI thread.
        client?.send(s.toByteArray(Charsets.UTF_8))
    }

    private fun onVirtualKey(label: String) {
        when (label) {
            "Ctrl" -> ctrlHeld = !ctrlHeld
            "Alt" -> altHeld = !altHeld
            "Esc" -> sendText("\u001B")
            "Tab" -> sendText("\t")
            "Enter" -> sendText("\r")
            "⌫" -> sendText("\u007F")
            "←" -> sendText("\u001B[D")
            "↑" -> sendText("\u001B[A")
            "↓" -> sendText("\u001B[B")
            "→" -> sendText("\u001B[C")
            "F1" -> sendText("\u001BOP")
            "F2" -> sendText("\u001BOQ")
            "F3" -> sendText("\u001BOR")
            "F4" -> sendText("\u001BOS")
            "SFTP" -> startActivity(Intent(this, SftpActivity::class.java).putExtra("session", cfg))
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && !inputEt.hasFocus()) return super.onKeyDown(keyCode, event)
        val code = event.unicodeChar
        if (code > 0 && ctrlHeld) {
            val ch = code.toChar()
            val ctrl = when {
                ch in 'a'..'z' -> (ch.code - 'a'.code + 1).toChar()
                ch in 'A'..'Z' -> (ch.code - 'A'.code + 1).toChar()
                ch == '[' -> '\u001B'
                ch == '\\' -> '\u001C'
                ch == ']' -> '\u001D'
                else -> ch
            }
            sendText(ctrl.toString())
            ctrlHeld = false
            return true
        }
        if (code > 0 && altHeld) { sendText("\u001B" + code.toChar()); altHeld = false; return true }
        return super.onKeyDown(keyCode, event)
    }

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "SFTP 文件管理")
        pm.menu.add(0, 2, 0, "清屏")
        pm.menu.add(0, 3, 0, "断开连接")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> startActivity(Intent(this, SftpActivity::class.java).putExtra("session", cfg))
                2 -> terminal.buffer.reset()
                3 -> ImmersiveUi.confirmExit(this)
            }
            true
        }
        pm.show()
    }

    override fun onDestroy() {
        alive = false
        resumeReconnectTask?.let { resumeHandler.removeCallbacks(it) }
        client?.disconnect()
        super.onDestroy()
    }
}
