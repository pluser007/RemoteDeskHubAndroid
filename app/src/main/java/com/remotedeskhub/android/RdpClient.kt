package com.remotedeskhub.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.EditText
import android.widget.LinearLayout
import java.lang.ref.WeakReference
import com.freerdp.freerdpcore.application.GlobalApp
import com.freerdp.freerdpcore.application.SessionState
import com.freerdp.freerdpcore.services.LibFreeRDP
import com.freerdp.freerdpcore.utils.Mouse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * In-process FreeRDP 3 client. Drives the official android_freerdp JNI library
 * bundled in this APK; no external RDP application is involved.
 */
class RdpClient(
    context: Context,
    private val cfg: Session,
    private val ui: Ui
) : LibFreeRDP.EventListener, LibFreeRDP.UIEventListener {

    interface Ui {
        fun onPreConnect()
        fun onConnected()
        fun onFailure(message: String)
        fun onDisconnected()
        fun onGraphicsResize(width: Int, height: Int, bpp: Int)
        fun onGraphicsUpdate(x: Int, y: Int, width: Int, height: Int)
        fun onCursor(pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int)
        fun onCursorDefault()
        fun onReconnecting()
        fun onSettingsChanged(width: Int, height: Int, bpp: Int)
        fun onClipboardText(text: String)
        fun getSurface(): Bitmap?
        fun invalidate()
    }

    private val appCtx = context.applicationContext
    // Dialogs need a live Activity token; applicationContext causes BadTokenException
    // on Dialog.show(). Keep a weak ref so a finished Activity can be detected safely.
    private val activityRef = WeakReference(context as? Activity)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var instance: Long = 0L
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    @Volatile private var stopped = false
    @Volatile private var firstUpdateLogged = false
    // FreeRDP 3.27+ defaults to TLS seclevel=2 and minimum TLS 1.2, while Windows 7 /
    // Server 2008R2 use SHA1 certificates and TLS 1.0 (ERRCONNECT_TLS_CONNECT_FAILED).
    // Escalate legacy compatibility only after a real failure so modern servers keep
    // the stricter default handshake.
    @Volatile private var compatLevel = 0
    @Volatile private var fallbackInProgress = false
    private val compatLock = Any()

    val version: String get() = LibFreeRDP.getVersion()

    fun connect() = startNative()

    private fun startNative() {
        synchronized(compatLock) { fallbackInProgress = false }
        instance = LibFreeRDP.newInstance(appCtx)
        if (instance == 0L) {
            ui.onFailure("无法创建 FreeRDP 实例（原生库加载失败）")
            return
        }
        LibFreeRDP.setEventListener(this)
        GlobalApp.putSession(instance, SessionState(this))
        val args = buildArgs()
        AppLogger.i("RdpClient", "parseArguments compat=$compatLevel: " +
            args.joinToString(" ") { if (it.startsWith("/p:")) "/p:***" else it })
        if (!LibFreeRDP.parseArguments(instance, args)) {
            val err = runCatching { LibFreeRDP.getLastErrorString(instance) }.getOrNull()
            AppLogger.e("RdpClient", "parseArguments failed: $err")
            ui.onFailure("无法解析 RDP 连接参数${if (err.isNullOrBlank()) "" else "：$err"}")
            return
        }
        val inst = instance
        Thread({
            try {
                val ok = LibFreeRDP.connect(inst)
                if (!ok && !stopped) {
                    val err = runCatching { LibFreeRDP.getLastErrorString(inst) }.getOrNull()
                    handleFailure(err?.takeIf { it.isNotBlank() } ?: "RDP 连接失败，请检查地址/凭据/网络", inst)
                }
            } catch (e: Throwable) {
                if (!stopped) handleFailure("RDP 连接异常：${e.message}", inst)
            }
        }, "RDP-Connect").start()
    }

    /**
     * On TLS failure, retry once with TLS 1.0 forced (Win7 workaround), and if that
     * still fails on security/CredSSP, retry once with the RDP security layer
     * (/sec:rdp, no NLA). Older native callbacks from a released instance are ignored.
     */
    private fun handleFailure(message: String, fromInstance: Long) {
        if (stopped) return
        synchronized(compatLock) {
            if (fallbackInProgress) return
            if (fromInstance != 0L && fromInstance != instance) return
            val lower = message.lowercase()
            val next = when {
                compatLevel == 0 && lower.contains("tls") -> 1
                compatLevel == 1 && (lower.contains("tls") || lower.contains("credssp") ||
                    lower.contains("security") || lower.contains("auth") || lower.contains("认证")) -> 2
                else -> -1
            }
            if (next > 0) {
                compatLevel = next
                fallbackInProgress = true
                AppLogger.w("RdpClient", "TLS/legacy compat fallback level=$next after: $message")
                mainHandler.post {
                    if (stopped) {
                        synchronized(compatLock) { fallbackInProgress = false }
                        return@post
                    }
                    releaseInstance()
                    startNative()
                }
                return
            }
        }
        ui.onFailure(message)
    }

    private fun releaseInstance() {
        if (instance != 0L) {
            runCatching { LibFreeRDP.cancelConnection(instance) }
            runCatching { LibFreeRDP.disconnect(instance) }
            runCatching { LibFreeRDP.freeInstance(instance) }
            GlobalApp.removeSession(instance)
            instance = 0L
        }
    }

    fun disconnect() {
        stopped = true
        releaseInstance()
    }

    fun setForeground(foreground: Boolean) {
        if (instance != 0L) runCatching { LibFreeRDP.setForeground(instance, foreground) }
    }

    /** Mouse coordinates are in remote desktop pixels. */
    fun sendMove(x: Int, y: Int): Boolean {
        if (instance == 0L) return false
        return runCatching { LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getMoveEvent()) }
            .getOrDefault(false)
    }

    private var buttonLogCount = 0
    fun sendButton(x: Int, y: Int, button: MouseButton, down: Boolean) {
        if (instance == 0L) return
        val flags = when (button) {
            MouseButton.LEFT -> Mouse.getLeftButtonEvent(appCtx, down)
            MouseButton.RIGHT -> Mouse.getRightButtonEvent(appCtx, down)
            MouseButton.MIDDLE -> Mouse.getMiddleButtonEvent(down)
        }
        val ok = runCatching { LibFreeRDP.sendCursorEvent(instance, x, y, flags) }.getOrDefault(false)
        if (down) dragFlagsLogged = false
        if (buttonLogCount++ < 8) {
            AppLogger.i("RdpClient", "button $button down=$down at ($x,$y) flags=0x${flags.toString(16)} ok=$ok")
        }
    }

    /**
     * Drag move: PTRFLAGS_MOVE combined with the held button flag, WITHOUT
     * PTRFLAGS_DOWN. Per MS-RDPBCN TS_POINTER_EVENT, the DOWN bit announces a new
     * button press; repeating it on every move makes Windows re-trigger the press
     * instead of continuing a drag. Keeping just the button flag (0x1800 for left,
     * 0x2800 for right) matches the desktop RemoteDeskHub client's working sequence
     * (0x9000 down, 0x1800 drag move, 0x1000 up) and also prevents the native
     * android_coalesce_cursor_move() from collapsing pure MOVE frames.
     */
    private var dragFlagsLogged = false
    fun sendDragMove(x: Int, y: Int, button: MouseButton) {
        if (instance == 0L) return
        val buttonFlag = when (button) {
            MouseButton.LEFT -> Mouse.getLeftButtonEvent(appCtx, false)
            MouseButton.RIGHT -> Mouse.getRightButtonEvent(appCtx, false)
            MouseButton.MIDDLE -> Mouse.getMiddleButtonEvent(false)
        }
        val flags = Mouse.getMoveEvent() or buttonFlag
        val ok = runCatching { LibFreeRDP.sendCursorEvent(instance, x, y, flags) }.getOrDefault(false)
        if (!dragFlagsLogged) {
            dragFlagsLogged = true
            AppLogger.i("RdpClient", "first drag move ($x,$y) flags=0x${flags.toString(16)} ok=$ok")
        }
    }

    fun sendScroll(up: Boolean, amount: Int = 120) {
        if (instance == 0L) return
        val flags = if (up) Mouse.getScrollEvent(appCtx, amount) else Mouse.getScrollEvent(appCtx, -amount)
        LibFreeRDP.sendCursorEvent(instance, 0, 0, flags)
    }

    fun sendKey(keyCode: Int, down: Boolean) {
        if (instance != 0L) LibFreeRDP.sendKeyEvent(instance, keyCode, down)
    }

    fun sendUnicode(codePoint: Int, down: Boolean) {
        if (instance != 0L) LibFreeRDP.sendUnicodeKeyEvent(instance, codePoint, down)
    }

    /** Send a printable character through RDP Unicode input (supports CJK). */
    fun sendText(text: String) {
        if (instance == 0L) return
        for (ch in text) {
            val cp = ch.code
            LibFreeRDP.sendUnicodeKeyEvent(instance, cp, true)
            LibFreeRDP.sendUnicodeKeyEvent(instance, cp, false)
        }
    }

    fun sendKeyEvent(event: KeyEvent): Boolean {
        if (instance == 0L) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val vk = RdpKeyMapper.map(event.keyCode)
        if (vk != 0) return LibFreeRDP.sendKeyEvent(instance, vk, down)
        if (event.unicodeChar != 0) {
            LibFreeRDP.sendUnicodeKeyEvent(instance, event.unicodeChar, down)
            return true
        }
        return false
    }

    fun sendClipboard(text: String) {
        if (instance != 0L) runCatching { LibFreeRDP.sendClipboardData(instance, text) }
    }

    fun sendMonitorLayout(width: Int, height: Int): Boolean {
        if (instance == 0L) return false
        return runCatching { LibFreeRDP.sendMonitorLayout(instance, width, height) }.getOrDefault(false)
    }

    private fun buildArgs(): Array<String> {
        val list = ArrayList<String>()
        list.add("RemoteDeskHub")
        list.add("/gdi:sw")
        list.add("/v:${cfg.host}")
        list.add("/port:${cfg.port}")
        if (cfg.username.isNotBlank()) list.add("/u:${cfg.username}")
        if (cfg.domain.isNotBlank()) list.add("/d:${cfg.domain}")
        if (cfg.password.isNotBlank()) list.add("/p:${cfg.password}")
        val width = if (cfg.width > 0) cfg.width else 1280
        val height = if (cfg.height > 0) cfg.height else 800
        list.add("/size:${width}x$height")
        list.add("/bpp:32")
        val scale = cfg.rdpDesktopScale.coerceIn(100, 300)
        if (scale != 100) {
            // FreeRDP 3.x /scale-desktop accepts 100..500 and sets DesktopScaleFactor;
            // /scale-device only accepts 100/140/180 so keep 100 (device scale).
            list.add("/scale-desktop:$scale")
            list.add("/scale-device:100")
        }
        if (cfg.rdpAdaptWindow) {
            // Enables Display Control + DynamicResolutionUpdate so the server accepts
            // runtime monitor-layout changes sent via sendMonitorLayout().
            list.add("/dynamic-resolution")
        }
        list.add("/network:auto")
        list.add("/cert:ignore")
        // OpenSSL 3 security level 0 permits legacy SHA1/1024-bit RSA certificates
        // (Windows 7 / Server 2008R2) without weakening modern TLS negotiation.
        list.add("/tls:seclevel:0")
        if (compatLevel >= 1) {
            // FreeRDP 3 defaults to TLS >= 1.2; Win7 only offers TLS 1.0.
            // The bundled library help explicitly recommends "Use 1.0 for windows 7".
            list.add("/tls:enforce:1.0")
        }
        if (compatLevel >= 2) {
            // Last resort for unpatched Win7 CredSSP: standard RDP security layer
            // (TLS + password logon, no NLA).
            list.add("/sec:rdp")
        }
        list.add("/kbd:unicode:on")
        list.add("/disp")
        list.add("+clipboard")
        list.add("+wallpaper")
        list.add("+window-drag")
        list.add("+menu-anims")
        list.add("+themes")
        list.add("+fonts")
        list.add("+aero")
        list.add("/audio-mode:1")
        // FreeRDP 3.x WLog accepts named levels (OFF/FATAL/ERROR/WARN/INFO/DEBUG/TRACE),
        // not numeric values; /log-level:0 makes parse_arguments fail with -1000.
        list.add("/log-level:INFO")
        return list.toTypedArray()
    }

    // ---- LibFreeRDP.EventListener (JNI entry points) ----

    override fun OnPreConnect(instance: Long) = ui.onPreConnect()

    override fun OnConnectionSuccess(instance: Long) = ui.onConnected()

    override fun OnConnectionFailure(instance: Long) {
        val err = runCatching { LibFreeRDP.getLastErrorString(instance) }.getOrNull()
        handleFailure(err?.takeIf { it.isNotBlank() } ?: "RDP 连接失败", instance)
    }

    override fun OnDisconnecting(instance: Long) {}

    override fun OnDisconnected(instance: Long) = ui.onDisconnected()

    // ---- LibFreeRDP.UIEventListener (JNI callbacks) ----

    override fun OnSettingsChanged(width: Int, height: Int, bpp: Int) = ui.onSettingsChanged(width, height, bpp)

    override fun OnReconnecting() = ui.onReconnecting()

    /** Dialogs must be created with a live Activity context; using applicationContext
     *  throws WindowManager.BadTokenException ("token null is not valid") on show()
     *  and crashes the main thread. When no live Activity is available, release the
     *  latch and report a clear error through ui.onFailure instead of crashing. */
    private fun showSafeDialog(
        tag: String,
        fallbackMessage: String,
        latch: CountDownLatch,
        build: (Activity) -> AlertDialog.Builder
    ) {
        mainHandler.post {
            val act = activityRef.get()
            if (act == null || act.isFinishing || act.isDestroyed) {
                AppLogger.w("RdpClient", "$tag skipped: activity not alive")
                ui.onFailure(fallbackMessage)
                latch.countDown()
                return@post
            }
            runCatching {
                build(act)
                    .setOnCancelListener { latch.countDown() }
                    .setOnDismissListener { latch.countDown() }
                    .show()
            }.onFailure { e ->
                AppLogger.e("RdpClient", "$tag show failed", e)
                ui.onFailure(fallbackMessage)
                latch.countDown()
            }
        }
    }

    override fun OnAuthenticate(username: StringBuilder, domain: StringBuilder, password: StringBuilder): Boolean {
        val latch = CountDownLatch(1)
        val result = booleanArrayOf(false)
        showSafeDialog("OnAuthenticate", "RDP 需要身份认证，但连接界面已不可用，认证已取消", latch) { act ->
            val box = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(36, 20, 36, 8)
            }
            val u = EditText(act).apply { hint = "用户名"; setText(username.toString()) }
            val d = EditText(act).apply { hint = "域（可选）"; setText(domain.toString()) }
            val p = EditText(act).apply { hint = "密码"; setText(password.toString()) }
            box.addView(u); box.addView(d); box.addView(p)
            AlertDialog.Builder(act)
                .setTitle("RDP 身份验证 — ${cfg.host}")
                .setView(box)
                .setPositiveButton("连接") { _, _ ->
                    username.clear(); username.append(u.text.toString())
                    domain.clear(); domain.append(d.text.toString())
                    password.clear(); password.append(p.text.toString())
                    result[0] = true
                    latch.countDown()
                }
                .setNegativeButton("取消") { _, _ -> latch.countDown() }
        }
        return runCatching { latch.await(120, TimeUnit.SECONDS) }.getOrDefault(false) && result[0]
    }

    override fun OnGatewayAuthenticate(username: StringBuilder, domain: StringBuilder, password: StringBuilder): Boolean =
        OnAuthenticate(username, domain, password)

    private fun confirmCertificate(host: String, port: Long, subject: String, issuer: String, fingerprint: String): Int {
        val latch = CountDownLatch(1)
        val result = intArrayOf(1) // 0 = accept, 1 = reject (FreeRDP convention)
        showSafeDialog("confirmCertificate", "RDP 证书未受信任，连接界面已不可用，已取消连接", latch) { act ->
            AlertDialog.Builder(act)
                .setTitle("RDP 证书未受信任")
                .setMessage("主机：$host:$port\n主题：$subject\n颁发者：$issuer\n指纹：$fingerprint\n\n是否继续连接？")
                .setPositiveButton("继续连接") { _, _ -> result[0] = 0; latch.countDown() }
                .setNegativeButton("拒绝") { _, _ -> latch.countDown() }
        }
        return runCatching { latch.await(120, TimeUnit.SECONDS) }.getOrDefault(1).let { result[0] }
    }

    override fun OnVerifiyCertificateEx(
        host: String, port: Long, commonName: String, subject: String, issuer: String,
        fingerprint: String, flags: Long
    ): Int = confirmCertificate(host, port, subject, issuer, fingerprint)

    override fun OnVerifyChangedCertificateEx(
        host: String, port: Long, commonName: String, subject: String, issuer: String,
        fingerprint: String, oldSubject: String, oldIssuer: String, oldFingerprint: String, flags: Long
    ): Int = confirmCertificate(host, port, subject, issuer, fingerprint)

    override fun OnExperimentalFeature(feature: Int): Boolean = true

    override fun OnGraphicsUpdate(x: Int, y: Int, width: Int, height: Int) {
        val bmp = ui.getSurface() ?: return
        val sx = maxOf(0, x); val sy = maxOf(0, y)
        val ex = minOf(bmp.width, x + width); val ey = minOf(bmp.height, y + height)
        if (sx >= ex || sy >= ey) return
        val ok = runCatching { LibFreeRDP.updateGraphics(instance, bmp, sx, sy, ex - sx, ey - sy) }
            .getOrDefault(false)
        if (!firstUpdateLogged) {
            firstUpdateLogged = true
            AppLogger.i("RdpClient", "first OnGraphicsUpdate rect=($sx,$sy,${ex - sx},${ey - sy}) " +
                "bitmap=${bmp.width}x${bmp.height} ok=$ok")
        }
        ui.invalidate()
    }

    override fun OnGraphicsResize(width: Int, height: Int, bpp: Int) {
        surfaceWidth = width
        surfaceHeight = height
        ui.onGraphicsResize(width, height, bpp)
    }

    override fun OnRemoteClipboardChanged(data: String) = ui.onClipboardText(data)

    override fun OnRemoteClipboardImageChanged(data: ByteArray) {}

    override fun OnPointerSet(pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) =
        ui.onCursor(pixels, width, height, hotX, hotY)

    override fun OnPointerSetNull() = ui.onCursorDefault()

    override fun OnPointerSetDefault() = ui.onCursorDefault()

    override fun OnRailWindowUpdate(windowId: Long, width: Int, height: Int, pixels: IntArray) {}
    override fun OnRailWindowMove(windowId: Long, x: Int, y: Int, w: Int, h: Int) {}
    override fun OnRailWindowHide(windowId: Long) {}
    override fun OnRailWindowDestroy(windowId: Long) {}
    override fun OnRailSessionEnd() {}
    override fun OnRailMonitoredDesktop(windowIds: LongArray, activeWindowId: Long) {}

    enum class MouseButton { LEFT, RIGHT, MIDDLE }
}
