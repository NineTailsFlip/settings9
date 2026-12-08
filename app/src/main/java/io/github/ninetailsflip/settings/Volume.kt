package io.github.ninetailsflip.settings

import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import life.furrer.nine.core.ui.Palette

// ── What the panel says ─────────────────────────────────────────────────────────────────────

/** The volume panel's two lines, apart from Android's classes. */
object VolumeText {
    const val FULL = '▮'
    const val EMPTY = '▯'

    /** The stream's name as the phone's Sound page calls it. */
    fun name(stream: Int): String = when (stream) {
        AudioManager.STREAM_VOICE_CALL, STREAM_BLUETOOTH_SCO -> "Call"
        AudioManager.STREAM_SYSTEM -> "System"
        AudioManager.STREAM_RING -> "Ring"
        AudioManager.STREAM_MUSIC -> "Media"
        AudioManager.STREAM_ALARM -> "Alarm"
        AudioManager.STREAM_NOTIFICATION -> "Notifications"
        AudioManager.STREAM_ACCESSIBILITY -> "Accessibility"
        else -> "Volume"
    }

    /** "Ring · 4 of 7", "Ring · vibrate", "Media · muted". */
    fun title(stream: Int, level: Int, max: Int, ringer: Ringer, muted: Boolean): String {
        val what = when {
            stream == AudioManager.STREAM_RING && ringer == Ringer.VIBRATE -> "vibrate"
            stream == AudioManager.STREAM_RING && ringer == Ringer.SILENT -> "silent"
            muted || level == 0 -> "off"
            else -> "$level of $max"
        }
        return "${name(stream)} · $what"
    }

    /** One block a step: "▮▮▮▮▯▯▯" for 4 of 7. */
    fun bar(level: Int, max: Int): String {
        if (max <= 0) return ""
        val l = level.coerceIn(0, max)
        return FULL.toString().repeat(l) + EMPTY.toString().repeat(max - l)
    }

    // AudioSystem.STREAM_BLUETOOTH_SCO, hidden.
    private const val STREAM_BLUETOOTH_SCO = 6
}

/**
 * Raising media past the safe level for headphones: Android stops at it and asks. Here the
 * question is "press Volume up again": a second warning within [WINDOW_MS] of the first is the
 * answer, and the volume may go on.
 */
class SafeVolumeConfirm(private val now: () -> Long) {
    private var askedAt = Long.MIN_VALUE / 2

    /** A warning arrived: true when it's the answer to the one before. */
    fun warned(): Boolean {
        val t = now()
        val answer = t - askedAt <= WINDOW_MS
        askedAt = if (answer) Long.MIN_VALUE / 2 else t
        return answer
    }

    companion object {
        const val WINDOW_MS = 4000L
    }
}

// ── The controller ──────────────────────────────────────────────────────────────────────────

/**
 * The phone's volume panel, in place of SystemUI's (which the image turns off: SystemUI's
 * enable_volume_ui and enable_safety_warning are false in Thor2SystemUIOverlay).
 *
 * Android has one volume controller, an IVolumeController the audio service tells about every
 * change; whoever holds STATUS_BAR_SERVICE may set it. The interface is hidden, so this is a plain
 * Binder answering its transactions in the interface's order (all one-way, no replies), handed to
 * IAudioService.setVolumeController by reflection. It lives as long as the status bar
 * ([StatusBarService]); if Settings dies, the audio service forgets it and the keys still change
 * the volume, only without a panel.
 */
class VolumePanel(private val context: Context, private val topOffset: () -> Int) {

    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val safe = SafeVolumeConfirm { System.currentTimeMillis() }
    private var view: LinearLayout? = null
    private var titleView: TextView? = null
    private var barView: TextView? = null
    private var audioService: Any? = null
    private var proxy: Any? = null

    private val hide = Runnable { dismiss() }
    private val reclaim = Runnable { register() }

    private val binder = object : Binder() {
        init {
            attachInterface(null, DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < FIRST_CALL_TRANSACTION || code > FIRST_CALL_TRANSACTION + 6) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code - FIRST_CALL_TRANSACTION) {
                0 -> { val f = data.readInt(); main.post { safeVolumeWarning(f) } }
                1 -> { val s = data.readInt(); val f = data.readInt(); main.post { volumeChanged(s, f) } }
                2 -> { val f = data.readInt(); main.post { if (f and AudioManager.FLAG_SHOW_UI != 0) volumeChanged(AudioManager.STREAM_MUSIC, f) } }
                3 -> data.readInt() // setLayoutDirection: the panel is left to right
                4 -> main.post { dismiss(); reclaimSoon() }
                5 -> data.readInt() // setA11yMode
                6 -> { val w = data.readInt(); val ms = data.readInt(); main.post { csdWarning(w, ms) } }
            }
            return true
        }
    }

    /** Becomes the phone's volume controller. */
    fun register() {
        try {
            val service = Hidden.callStatic("android.os.ServiceManager", "getService", String::class.java to Context.AUDIO_SERVICE) as IBinder
            audioService = Hidden.callStatic("android.media.IAudioService\$Stub", "asInterface", IBinder::class.java to service)
            proxy = Hidden.callStatic("android.media.IVolumeController\$Stub", "asInterface", IBinder::class.java to binder)
            val service2 = audioService ?: return
            val controller = proxy ?: return
            Hidden.call(service2, "setVolumeController", Class.forName("android.media.IVolumeController") to controller)
        } catch (e: Exception) {
            Log.w(TAG, "No volume controller", e)
        }
    }

    /**
     * The audio service also says dismiss() to the controller it is replacing, and SystemUI takes
     * the controller whenever it starts: SettingsLib's AudioRepository sets one in its constructor
     * even with SystemUI's volume UI off. So after every dismiss, register again a moment later;
     * if this panel is still the controller the audio service ignores it.
     */
    private fun reclaimSoon() {
        main.removeCallbacks(reclaim)
        main.postDelayed(reclaim, RECLAIM_MS)
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        removeWindow()
    }

    // ── Events ──

    private fun volumeChanged(stream: Int, flags: Int) {
        if (flags and AudioManager.FLAG_SHOW_UI == 0) {
            // A change without the panel (an app, a call): update it if it's up.
            if (view != null) render(stream)
            return
        }
        render(stream)
        show(SHOW_MS)
    }

    private fun safeVolumeWarning(flags: Int) {
        if (safe.warned()) {
            val service = audioService
            if (service != null) Hidden.call(service, "disableSafeMediaVolume", String::class.java to context.packageName)
            setText("Media · louder allowed", "Volume up raises it now")
        } else {
            setText("Media · safe level for headphones", "Volume up again to go louder")
        }
        show(SafeVolumeConfirm.WINDOW_MS)
    }

    private fun csdWarning(warning: Int, durationMs: Int) {
        setText("Loud for a long time", "Lower the volume to protect your hearing")
        show(if (durationMs > 0) durationMs.toLong() else SHOW_MS * 2)
    }

    private fun render(stream: Int) {
        val am = audio ?: return
        val level = runCatching { am.getStreamVolume(stream) }.getOrDefault(0)
        val max = runCatching { am.getStreamMaxVolume(stream) }.getOrDefault(0)
        val ringer = when (am.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> Ringer.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> Ringer.SILENT
            else -> Ringer.NORMAL
        }
        val muted = runCatching { am.isStreamMute(stream) }.getOrDefault(false)
        setText(VolumeText.title(stream, level, max, ringer, muted), VolumeText.bar(if (muted) 0 else level, max))
    }

    // ── The window ──

    private fun setText(first: String, second: String) {
        ensureWindow()
        titleView?.text = first
        barView?.text = second
    }

    private fun show(forMs: Long) {
        ensureWindow()
        main.removeCallbacks(hide)
        main.postDelayed(hide, forMs)
        visible(true)
    }

    private fun dismiss() {
        main.removeCallbacks(hide)
        if (view != null) visible(false)
        removeWindow()
    }

    private fun visible(on: Boolean) {
        val service = audioService ?: return
        val controller = proxy ?: return
        Hidden.call(service, "notifyVolumeControllerVisible",
            Class.forName("android.media.IVolumeController") to controller, Hidden.BOOLEAN to on)
    }

    @Suppress("DEPRECATION")
    private fun ensureWindow() {
        if (view != null) return
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val first = TextView(context).apply {
            textSize = 16f
            setTextColor(Palette.WHITE)
        }
        val second = TextView(context).apply {
            textSize = 16f
            setTextColor(Palette.GRAY_DIM)
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BLACK)
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(first)
            addView(second)
            addView(View(context).apply { setBackgroundColor(Palette.DIVIDER) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * density).toInt().coerceAtLeast(1)).apply {
                    topMargin = pad / 2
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
            gravity = Gravity.TOP
            y = topOffset()
            title = "NineVolume"
            fitInsetsTypes = 0
        }
        try {
            context.getSystemService(WindowManager::class.java).addView(panel, params)
            view = panel
            titleView = first
            barView = second
        } catch (e: RuntimeException) {
            Log.w(TAG, "No volume window", e)
        }
    }

    private fun removeWindow() {
        val v = view ?: return
        runCatching { context.getSystemService(WindowManager::class.java).removeView(v) }
        view = null
        titleView = null
        barView = null
    }

    companion object {
        private const val TAG = "Settings"
        private const val DESCRIPTOR = "android.media.IVolumeController"
        private const val SHOW_MS = 2500L
        private const val RECLAIM_MS = 500L
    }
}
