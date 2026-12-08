package io.github.ninetailsflip.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    /** "Volume · 9 of 15", "Volume · off", with the ringer mode when calls won't ring: "Volume · 9 of 15 · vibrate". */
    fun title(level: Int, max: Int, ringer: Ringer, muted: Boolean): String {
        val what = if (muted || level == 0) "off" else "$level of $max"
        val mode = when (ringer) {
            Ringer.VIBRATE -> " · vibrate"
            Ringer.SILENT -> " · silent"
            Ringer.NORMAL -> ""
        }
        return "Volume · $what$mode"
    }

    /** One block a step: "▮▮▮▮▯▯▯" for 4 of 7. */
    fun bar(level: Int, max: Int): String {
        if (max <= 0) return ""
        val l = level.coerceIn(0, max)
        return FULL.toString().repeat(l) + EMPTY.toString().repeat(max - l)
    }
}

/**
 * One volume for the whole phone. Media is the scale the keys move (0..15 here); calls, the
 * ringtone (and system sounds, aliased to it) and notifications follow it at the same fraction of
 * their own range. The alarm isn't part of it: it stays at full, so an alarm always wakes.
 * Quiet is the ringer mode (vibrate, silent), not a volume: a follower never goes below 1.
 */
object GlobalVolume {
    const val MASTER = AudioManager.STREAM_MUSIC
    val FOLLOWERS = listOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION)

    /**
     * Streams the ringer mode mutes. Writing one would end vibrate or silent (a ring volume above
     * 0 is ring mode to the audio service), so they follow only in ring mode.
     */
    fun ringerBound(stream: Int): Boolean =
        stream == AudioManager.STREAM_RING || stream == AudioManager.STREAM_NOTIFICATION

    /** Media at [level] of [masterMax], as a level of a follower with the range [min]..[max]. */
    fun follower(level: Int, masterMax: Int, min: Int, max: Int): Int {
        if (masterMax <= 0) return max
        return ((level * max + masterMax / 2) / masterMax).coerceIn(maxOf(min, 1), max)
    }

    /** A follower moved to [level] of [max] by someone else: the media level that means. */
    fun master(level: Int, max: Int, masterMax: Int): Int {
        if (max <= 0) return masterMax
        return ((level * masterMax + max / 2) / max).coerceIn(0, masterMax)
    }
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
 *
 * It also keeps [GlobalVolume]: the keys always move media (forceVolumeControlStream), every change of one stream is carried to the others, and the
 * alarm is put back to full whenever anything lowers it.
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
    private val forceToken = Binder()
    private var started = false

    private val ringerChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Back to ring mode: the ringtone and notifications take up the volume again.
            if (audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL) followMaster()
        }
    }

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
            if (!started) {
                started = true
                // Twice: the first sets media as the fallback stream, the second makes it the user's
                // choice, so the keys move media everywhere (a lock screen window asks for the call
                // stream, a call has its own); the other streams follow it.
                repeat(2) {
                    Hidden.call(service2, "forceVolumeControlStream", Hidden.INT to GlobalVolume.MASTER, IBinder::class.java to forceToken)
                }
                context.registerReceiver(ringerChanged, IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION))
                alarmAtFull()
                followMaster()
            }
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
        if (started) runCatching { context.unregisterReceiver(ringerChanged) }
        audioService?.let { Hidden.call(it, "forceVolumeControlStream", Hidden.INT to -1, IBinder::class.java to forceToken) }
        removeWindow()
    }

    // ── Events ──

    private fun volumeChanged(stream: Int, flags: Int) {
        keepGlobal(stream)
        if (stream == AudioManager.STREAM_ALARM) return
        if (flags and AudioManager.FLAG_SHOW_UI == 0) {
            // A change without the panel (an app, a call): update it if it's up.
            if (view != null) render()
            return
        }
        render()
        show(SHOW_MS)
    }

    // ── One volume ──

    private fun keepGlobal(stream: Int) {
        val am = audio ?: return
        when (stream) {
            AudioManager.STREAM_ALARM -> alarmAtFull()
            GlobalVolume.MASTER -> followMaster()
            in GlobalVolume.FOLLOWERS -> {
                if (!writable(am, stream) || isMuted(am, GlobalVolume.MASTER)) return
                val masterMax = am.getStreamMaxVolume(GlobalVolume.MASTER)
                val music = am.getStreamVolume(GlobalVolume.MASTER)
                val level = am.getStreamVolume(stream)
                val max = am.getStreamMaxVolume(stream)
                if (level == GlobalVolume.follower(music, masterMax, minVolume(am, stream), max)) return
                // Someone moved a follower (a key in a call, an app): media moves with it, then the rest.
                val next = GlobalVolume.master(level, max, masterMax)
                if (next != music) set(am, GlobalVolume.MASTER, next)
                followMaster(next)
            }
        }
    }

    private fun followMaster(level: Int? = null) {
        val am = audio ?: return
        if (isMuted(am, GlobalVolume.MASTER)) return
        val masterMax = am.getStreamMaxVolume(GlobalVolume.MASTER)
        val music = level ?: am.getStreamVolume(GlobalVolume.MASTER)
        GlobalVolume.FOLLOWERS.forEach { s ->
            if (!writable(am, s)) return@forEach
            val target = GlobalVolume.follower(music, masterMax, minVolume(am, s), am.getStreamMaxVolume(s))
            if (am.getStreamVolume(s) != target) set(am, s, target)
        }
    }

    private fun alarmAtFull() {
        val am = audio ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max) set(am, AudioManager.STREAM_ALARM, max)
    }

    /** Ring and notifications only in ring mode, and not while Do Not Disturb or the ringer mutes them. */
    private fun writable(am: AudioManager, stream: Int): Boolean =
        !GlobalVolume.ringerBound(stream) || (am.ringerMode == AudioManager.RINGER_MODE_NORMAL && !isMuted(am, stream))

    private fun isMuted(am: AudioManager, stream: Int) = runCatching { am.isStreamMute(stream) }.getOrDefault(false)

    private fun minVolume(am: AudioManager, stream: Int) = runCatching { am.getStreamMinVolume(stream) }.getOrDefault(0)

    private fun set(am: AudioManager, stream: Int, level: Int) {
        runCatching { am.setStreamVolume(stream, level, 0) }.onFailure { Log.w(TAG, "Volume of $stream not set", it) }
    }

    private fun safeVolumeWarning(flags: Int) {
        if (safe.warned()) {
            val service = audioService
            if (service != null) Hidden.call(service, "disableSafeMediaVolume", String::class.java to context.packageName)
            setText("Volume · louder allowed", "Volume up raises it now")
        } else {
            setText("Volume · safe level for headphones", "Volume up again to go louder")
        }
        show(SafeVolumeConfirm.WINDOW_MS)
    }

    private fun csdWarning(warning: Int, durationMs: Int) {
        setText("Loud for a long time", "Lower the volume to protect your hearing")
        show(if (durationMs > 0) durationMs.toLong() else SHOW_MS * 2)
    }

    /** The panel always shows the one volume, media's. */
    private fun render() {
        val am = audio ?: return
        val stream = GlobalVolume.MASTER
        val level = runCatching { am.getStreamVolume(stream) }.getOrDefault(0)
        val max = runCatching { am.getStreamMaxVolume(stream) }.getOrDefault(0)
        val ringer = when (am.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> Ringer.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> Ringer.SILENT
            else -> Ringer.NORMAL
        }
        val muted = runCatching { am.isStreamMute(stream) }.getOrDefault(false)
        setText(VolumeText.title(level, max, ringer, muted), VolumeText.bar(if (muted) 0 else level, max))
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
