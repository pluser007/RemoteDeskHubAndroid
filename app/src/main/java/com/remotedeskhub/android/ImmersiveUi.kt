package com.remotedeskhub.android

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Edge-to-edge immersive mode for connection screens:
 *  - Hides the phone's own status/navigation bars so the app info bar sits at the very top
 *    and the desktop canvas can extend into the cutout / navigation strip on the left edge.
 *  - Pads ONLY the info bar with display-cutout safe insets (and grows its height by the top
 *    inset) so its buttons stay clear of the camera hole, while the canvas uses full width.
 *  - Reports soft-keyboard visibility so the session can suppress adaptive resolution changes
 *    and scroll the typing position into the visible area without touching the connection.
 */
object ImmersiveUi {
    fun apply(
        activity: Activity, root: View, infoBar: View,
        immersive: Boolean, baseBarHeightPx: Int,
        topOverlay: View? = null,
        hideStatusBar: Boolean = true,
        onImeVisibility: ((visible: Boolean, bottomPx: Int) -> Unit)? = null
    ) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, !immersive)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = activity.window.attributes
            lp.layoutInDisplayCutoutMode = if (immersive)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            activity.window.attributes = lp
        }
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (hideStatusBar) {
            // Fullscreen mode only: hide the phone status bar. Keep the navigation bar's
            // gesture area intact — hiding navigationBars + SHOW_TRANSIENT_BARS_BY_SWIPE
            // makes some OEMs (e.g. HONOR MagicOS) swallow the edge back gesture.
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_BARS_BY_TOUCH
        } else {
            // Non-fullscreen: keep the phone status bar permanently visible, tinted the
            // same blue as the info bar so they form one continuous blue header. This avoids
            // the black strip where status-bar info disappears until a pull-down.
            activity.window.statusBarColor = ContextCompat.getColor(activity, R.color.primary)
            controller.show(WindowInsetsCompat.Type.statusBars())
            controller.isAppearanceLightStatusBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.displayCutout
            val l = maxOf(bars.left, cutout?.safeInsetLeft ?: 0)
            // When the status bar is visible, pad the info bar by its full top inset so
            // the blue background extends up under the icons (one seamless blue strip).
            val t = maxOf(bars.top, cutout?.safeInsetTop ?: 0)
            val r = maxOf(bars.right, cutout?.safeInsetRight ?: 0)
            infoBar.setPadding(l, t, r, 0)
            val targetH = baseBarHeightPx + t
            if (infoBar.layoutParams.height != targetH) {
                infoBar.layoutParams.height = targetH
                infoBar.requestLayout()
            }
            topOverlay?.let { ov ->
                val lp = ov.layoutParams as? FrameLayout.LayoutParams ?: return@let
                // Buttons sit flush against the very top of the screen (only avoiding the
                // camera cutout if there is one on the top edge).
                val topMargin = t
                if (lp.topMargin != topMargin) {
                    lp.topMargin = topMargin
                    ov.requestLayout()
                }
            }
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            onImeVisibility?.invoke(ime.bottom > 0, ime.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private var confirmDialog: AlertDialog? = null

    /**
     * Intercept every system back path (hardware back key, edge-swipe gesture navigation,
     * Android 13+/14+ predictive back / OnBackInvokedDispatcher) in BOTH fullscreen and
     * non-fullscreen states, so leaving a live session always asks for confirmation.
     * No custom swipe detection is used — the phone's own system back event is authoritative.
     */
    fun installBackGuard(
        activity: ComponentActivity,
        imeVisible: (() -> Boolean)? = null
    ) {
        fun onBack() {
            // When the soft keyboard is open, the first Back press should dismiss it
            // rather than immediately asking to end the remote session.
            if (imeVisible?.invoke() == true) {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                val token = activity.currentFocus?.windowToken ?: activity.window.decorView.windowToken
                if (imm != null && token != null) {
                    imm.hideSoftInputFromWindow(token, 0)
                    return
                }
            }
            confirmExit(activity)
        }
        activity.onBackPressedDispatcher.addCallback(
            activity, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = onBack()
            })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = android.window.OnBackInvokedCallback { onBack() }
            val dispatcher = activity.onBackInvokedDispatcher
            dispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    dispatcher.unregisterOnBackInvokedCallback(cb)
                }
            })
        }
    }

    /** Confirm before ending a remote session (hardware back or system back gesture). */
    fun confirmExit(activity: Activity, finish: () -> Unit = { activity.finish() }) {
        if (confirmDialog?.isShowing == true) return
        AppLogger.i("ImmersiveUi", "confirmExit via system back (${activity.javaClass.simpleName})")
        confirmDialog = AlertDialog.Builder(activity)
            .setTitle("退出当前连接")
            .setMessage("确定要断开并退出当前远程连接吗？")
            .setPositiveButton("退出连接") { _, _ -> finish() }
            .setNegativeButton("取消", null)
            .setOnDismissListener { confirmDialog = null }
            .show()
    }
}
