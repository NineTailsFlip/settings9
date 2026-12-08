package io.github.ninetailsflip.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.RECEIVER_EXPORTED
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import life.furrer.nine.core.ui.Palette

/** How long a toast may stay if the system's "hide" never comes. */
object ToastTiming {
    // Toast.LENGTH_SHORT and LENGTH_LONG, as NotificationManagerService times them.
    const val SHORT_MS = 2_000L
    const val LONG_MS = 3_500L
    private const val SLACK_MS = 1_500L

    fun safetyMs(duration: Int): Long = (if (duration == 1) LONG_MS else SHORT_MS) + SLACK_MS
}

/**
 * Text toasts, in place of SystemUI's ToastUI (the image leaves it out). system_server sends each
 * one here (patch 0017, ro.config.thor2_toasts): SHOW with the text, then HIDE when its time is
 * up; it keeps the queue and the timing. The receiver takes them only from a holder of
 * STATUS_BAR_SERVICE. A toast is a box at the bottom of the screen, above the key hints, in the
 * Nine look: white on black with a line over it, up to [MAX_LINES] lines.
 */
class ToastPanel(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var textView: TextView? = null
    private var shownKey: String? = null
    private val expire = Runnable { hide(shownKey) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val key = intent.getStringExtra(EXTRA_KEY) ?: return
            when (intent.action) {
                ACTION_SHOW -> show(key, intent.getCharSequenceExtra(EXTRA_TEXT)?.toString().orEmpty(),
                    intent.getIntExtra(EXTRA_DURATION, 0))
                ACTION_HIDE -> hide(key)
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(ACTION_SHOW)
            addAction(ACTION_HIDE)
        }
        context.registerReceiver(receiver, filter, SENDER_PERMISSION, main, RECEIVER_EXPORTED)
    }

    fun release() {
        runCatching { context.unregisterReceiver(receiver) }
        main.removeCallbacksAndMessages(null)
        removeWindow()
    }

    private fun show(key: String, text: String, duration: Int) {
        if (text.isBlank()) return
        ensureWindow()
        textView?.text = text
        shownKey = key
        main.removeCallbacks(expire)
        main.postDelayed(expire, ToastTiming.safetyMs(duration))
    }

    private fun hide(key: String?) {
        if (key == null || key != shownKey) return
        main.removeCallbacks(expire)
        shownKey = null
        removeWindow()
    }

    @Suppress("DEPRECATION")
    private fun ensureWindow() {
        if (view != null) return
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val text = TextView(context).apply {
            textSize = 16f
            setTextColor(Palette.WHITE)
            maxLines = MAX_LINES
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BLACK)
            addView(View(context).apply { setBackgroundColor(Palette.DIVIDER) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * density).toInt().coerceAtLeast(1)))
            addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(pad, pad / 2, pad, pad / 2)
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            StatusBarService.TYPE_STATUS_BAR_ADDITIONAL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.BOTTOM
            y = (BOTTOM_DP * density).toInt()
            title = "NineToast"
            fitInsetsTypes = 0
        }
        try {
            context.getSystemService(WindowManager::class.java).addView(box, params)
            view = box
            textView = text
        } catch (e: RuntimeException) {
            Log.w(TAG, "No toast window", e)
        }
    }

    private fun removeWindow() {
        val v = view ?: return
        runCatching { context.getSystemService(WindowManager::class.java).removeView(v) }
        view = null
        textView = null
    }

    companion object {
        private const val TAG = "Settings"
        private const val ACTION_SHOW = "org.thor2.toast.action.SHOW"
        private const val ACTION_HIDE = "org.thor2.toast.action.HIDE"
        private const val EXTRA_KEY = "org.thor2.toast.extra.KEY"
        private const val EXTRA_TEXT = "org.thor2.toast.extra.TEXT"
        private const val EXTRA_DURATION = "org.thor2.toast.extra.DURATION"
        private const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"
        private const val MAX_LINES = 3
        // Above the key hints at the bottom of Nine screens.
        private const val BOTTOM_DP = 40
    }
}
