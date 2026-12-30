package com.remotedeskhub.android

import android.content.Context

/** App-wide settings shared by all protocols (RDP / VNC / SSH). */
object AppPrefs {
    private const val FILE = "app_settings"
    private const val KEY_PINCH_ZOOM = "pinch_zoom" // legacy global fallback
    private const val KEY_RDP_PINCH_ZOOM = "rdp_pinch_zoom"
    private const val KEY_VNC_PINCH_ZOOM = "vnc_pinch_zoom"
    private const val KEY_LANDSCAPE_RDP = "landscape_rdp"
    private const val KEY_LANDSCAPE_VNC = "landscape_vnc"
    private const val KEY_LOG_ENABLED = "log_enabled"
    private const val KEY_RDP_INPUT_MODE = "rdp_input_mode"
    private const val KEY_VNC_INPUT_MODE = "vnc_input_mode"
    private const val KEY_SSH_FONT_SIZE = "ssh_font_size"

    /** Debug log file switch (default on). */
    @Volatile
    private var cachedLogEnabled: Boolean? = null

    fun logEnabled(context: Context): Boolean {
        return cachedLogEnabled ?: context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOG_ENABLED, true).also { cachedLogEnabled = it }
    }

    fun setLogEnabled(context: Context, enabled: Boolean) {
        cachedLogEnabled = enabled
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LOG_ENABLED, enabled).apply()
    }

    /** Two-finger pinch-to-zoom, configured separately for RDP and VNC.
     *  On upgraded installs with only the legacy global "pinch_zoom" key, both
     *  protocols inherit its value until explicitly changed. Default off because
     *  pinch zoom otherwise competes with two-finger scrolling / right-click. */
    private val cachedPinchZoom = HashMap<String, Boolean>()

    private fun pinchZoom(context: Context, key: String): Boolean {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val value = if (prefs.contains(key)) prefs.getBoolean(key, false)
                    else prefs.getBoolean(KEY_PINCH_ZOOM, false)
        return cachedPinchZoom[key] ?: value.also { cachedPinchZoom[key] = it }
    }

    private fun setPinchZoom(context: Context, key: String, enabled: Boolean) {
        cachedPinchZoom[key] = enabled
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(key, enabled).apply()
        AppLogger.i("AppPrefs", "$key=$enabled")
    }

    fun rdpPinchZoom(context: Context): Boolean = pinchZoom(context, KEY_RDP_PINCH_ZOOM)
    fun setRdpPinchZoom(context: Context, enabled: Boolean) = setPinchZoom(context, KEY_RDP_PINCH_ZOOM, enabled)
    fun vncPinchZoom(context: Context): Boolean = pinchZoom(context, KEY_VNC_PINCH_ZOOM)
    fun setVncPinchZoom(context: Context, enabled: Boolean) = setPinchZoom(context, KEY_VNC_PINCH_ZOOM, enabled)

    private val cachedLandscape = HashMap<String, Boolean>()

    private fun landscape(context: Context, key: String): Boolean {
        return cachedLandscape[key] ?: context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(key, false).also { cachedLandscape[key] = it }
    }

    private fun setLandscape(context: Context, key: String, enabled: Boolean) {
        cachedLandscape[key] = enabled
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(key, enabled).apply()
        AppLogger.i("AppPrefs", "$key=$enabled")
    }

    fun landscapeRdp(context: Context): Boolean = landscape(context, KEY_LANDSCAPE_RDP)
    fun setLandscapeRdp(context: Context, enabled: Boolean) = setLandscape(context, KEY_LANDSCAPE_RDP, enabled)

    fun landscapeVnc(context: Context): Boolean = landscape(context, KEY_LANDSCAPE_VNC)
    fun setLandscapeVnc(context: Context, enabled: Boolean) = setLandscape(context, KEY_LANDSCAPE_VNC, enabled)

    /** Global SSH terminal font size in sp (10..28); per-session 0 means "follow global". */
    @Volatile
    private var cachedSshFontSize: Int? = null

    fun sshFontSize(context: Context): Int {
        return cachedSshFontSize ?: context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_SSH_FONT_SIZE, 14).coerceIn(10, 28).also { cachedSshFontSize = it }
    }

    fun setSshFontSize(context: Context, sp: Int) {
        val v = sp.coerceIn(10, 28)
        cachedSshFontSize = v
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SSH_FONT_SIZE, v).apply()
        AppLogger.i("AppPrefs", "sshFontSize=$v")
    }

    /** Touch input mode (global, per protocol): 0 = direct touch, 1 = trackpad / mouse pointer.
     *  RDP defaults to the legacy rdp_prefs input_mode so existing installs keep their choice. */
    private val cachedInputMode = HashMap<String, Int>()

    private fun inputMode(context: Context, key: String): Int {
        val def = if (key == KEY_RDP_INPUT_MODE)
            context.getSharedPreferences("rdp_prefs", Context.MODE_PRIVATE).getInt("input_mode", 0)
        else 0
        return cachedInputMode[key] ?: context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(key, def).coerceIn(0, 1).also { cachedInputMode[key] = it }
    }

    private fun setInputMode(context: Context, key: String, mode: Int) {
        val v = mode.coerceIn(0, 1)
        cachedInputMode[key] = v
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(key, v).apply()
        AppLogger.i("AppPrefs", "$key=$v")
    }

    fun rdpInputMode(context: Context): Int = inputMode(context, KEY_RDP_INPUT_MODE)
    fun setRdpInputMode(context: Context, mode: Int) = setInputMode(context, KEY_RDP_INPUT_MODE, mode)
    fun vncInputMode(context: Context): Int = inputMode(context, KEY_VNC_INPUT_MODE)
    fun setVncInputMode(context: Context, mode: Int) = setInputMode(context, KEY_VNC_INPUT_MODE, mode)
}
