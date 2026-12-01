package io.github.ninetailsflip.settings

import android.app.job.JobInfo
import android.content.Context
import io.github.ninetailsflip.update.AppCheck
import io.github.ninetailsflip.update.CheckResult
import io.github.ninetailsflip.update.NineUpdates
import io.github.ninetailsflip.update.UpdatableApp
import io.github.ninetailsflip.update.UpdateInfo
import io.github.ninetailsflip.update.isCheckDue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

/** What Settings does about the Nine apps' updates in the background (the daily check). */
enum class AutoUpdate(val label: String) {
    OFF("Off"),
    NOTIFY("Notify me"),
    INSTALL("Install automatically"),
}

/** What the last check found for one app, kept between checks: its latest release (null: none
 *  yet, or never answered), and why the last check failed, if it did. */
data class Known(val latest: UpdateInfo?, val failure: String?)

/** One updatable app as installed now, and what's known of its releases. */
data class AppState(val app: UpdatableApp, val known: Known?) {
    /** The release to install, if it's newer than what's installed. */
    val available: UpdateInfo? get() = known?.latest?.takeIf { it.isNewerThan(app.versionCode) }
}

/** An install under way, for the app's row. */
sealed interface Work {
    data object Queued : Work
    data class Downloading(val done: Long, val total: Long) : Work
    data object Installing : Work
    /** Android shows its own confirmation (Settings doesn't hold INSTALL_PACKAGES). */
    data object Confirming : Work
}

/** What the daily check does with what it found. */
enum class Decision { NOTHING, NOTIFY, INSTALL }

/** The daily job as JobScheduler should hold it. */
data class JobSpec(val networkType: Int, val periodMs: Long)

/** The Updates screen's and the daily check's decisions, apart from Android. */
object UpdateLogic {
    /** A check done by hand this long before the daily one makes it unneeded. */
    const val BACKGROUND_SLACK_MS = 4 * 60 * 60 * 1000L

    /** [previous] updated with a check's [checks]: a failed check keeps the release known before.
     *  Apps no longer installed are dropped. */
    fun merge(previous: Map<String, Known>, checks: List<AppCheck>): Map<String, Known> =
        checks.associate { (app, result) ->
            app.packageName to when (result) {
                is CheckResult.UpToDate -> Known(result.latest, null)
                is CheckResult.Available -> Known(result.info, null)
                is CheckResult.Failed -> Known(previous[app.packageName]?.latest, result.message)
            }
        }

    fun states(apps: List<UpdatableApp>, known: Map<String, Known>): List<AppState> =
        apps.map { AppState(it, known[it.packageName]) }

    fun available(states: List<AppState>): List<AppState> = states.filter { it.available != null }

    /** The main page's line under "Updates", and the Updates screen's subtitle. */
    fun summary(states: List<AppState>, lastCheckMs: Long, checking: Boolean, nowMs: Long, zone: ZoneId, is24Hour: Boolean): String {
        if (checking) return "checking…"
        val count = available(states).size
        if (count > 0) return if (count == 1) "1 update available" else "$count updates available"
        if (lastCheckMs <= 0L) return if (states.isEmpty()) "no Nine apps to update" else "not checked yet"
        val checked = whenText(lastCheckMs, nowMs, zone, is24Hour)
        val failed = states.isNotEmpty() && states.all { it.known?.failure != null }
        return if (failed) "couldn't check · $checked" else "up to date · checked $checked"
    }

    /** "today 14:05", "yesterday 9:12 PM", "3 Dec". */
    fun whenText(thenMs: Long, nowMs: Long, zone: ZoneId, is24Hour: Boolean): String {
        val then = Instant.ofEpochMilli(thenMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val time = then.format(DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a", Locale.ENGLISH))
        return when (then.toLocalDate()) {
            today -> "today $time"
            today.minusDays(1) -> "yesterday $time"
            else -> then.format(DateTimeFormatter.ofPattern(if (then.year == today.year) "d MMM" else "d MMM yyyy", Locale.ENGLISH))
        }
    }

    /** The line under an app's name: what's installed, what's newer, what's happening. */
    fun appLine(state: AppState, work: Work?, installError: String?): String {
        val installed = state.app.versionName.ifEmpty { state.app.versionCode.toString() }
        val available = state.available
        return when {
            work is Work.Queued -> "$installed → ${available?.versionName ?: "?"} · waiting"
            work is Work.Downloading -> "downloading " + if (work.total > 0) "${(work.done * 100 / work.total).coerceIn(0, 100)} %" else megabytes(work.done)
            work is Work.Installing -> "installing ${available?.versionName.orEmpty()}…"
            work is Work.Confirming -> "waiting for your confirmation · ok shows it"
            installError != null -> "couldn't install: $installError"
            available != null -> "$installed → ${available.versionName}"
            state.known?.failure != null -> "$installed · couldn't check: ${state.known.failure}"
            state.known == null -> "$installed · not checked yet"
            state.known.latest == null -> "$installed · no release yet"
            else -> "$installed · up to date"
        }
    }

    private fun megabytes(bytes: Long) = String.format(Locale.ENGLISH, "%.1f MB", bytes / 1_048_576.0)

    /** What the daily check does: nothing when it's off or there's nothing new; installs only when
     *  Android lets Settings do it without asking, else it tells. */
    fun decide(mode: AutoUpdate, canInstallSilently: Boolean, available: List<AppState>): Decision = when {
        mode == AutoUpdate.OFF || available.isEmpty() -> Decision.NOTHING
        mode == AutoUpdate.INSTALL && canInstallSilently -> Decision.INSTALL
        else -> Decision.NOTIFY
    }

    /** The versions a notification was about, to tell each one only once. */
    fun noticeKeys(available: List<AppState>): Set<String> =
        available.mapNotNull { s -> s.available?.let { "${s.app.packageName}:${it.versionCode}" } }.toSet()

    /** Whether there's a version among [available] the user hasn't been told of yet. */
    fun shouldNotify(available: List<AppState>, told: Set<String>): Boolean = !told.containsAll(noticeKeys(available))

    /** The job for [mode]: none when it's off; daily, on Wi-Fi (an unmetered network) or any. */
    fun jobSpec(mode: AutoUpdate, wifiOnly: Boolean): JobSpec? =
        if (mode == AutoUpdate.OFF) null
        else JobSpec(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY, NineUpdates.CHECK_INTERVAL_MS)

    /** Whether the daily job checks now: a check by hand a little earlier counts. */
    fun backgroundCheckDue(lastCheckMs: Long, nowMs: Long): Boolean =
        isCheckDue(lastCheckMs, nowMs, NineUpdates.CHECK_INTERVAL_MS - BACKGROUND_SLACK_MS)

    /** [text] in lines that fit: [fits] says how many characters of a string fit on one line.
     *  Breaks at spaces where it can; a list item's following lines are indented under its text. */
    fun wrap(text: String, fits: (String) -> Int): List<String> {
        val out = mutableListOf<String>()
        for (paragraph in text.lines()) {
            if (paragraph.isBlank()) continue
            val indent = if (paragraph.startsWith("• ")) "   " else ""
            var rest = paragraph.trim()
            var first = true
            while (rest.isNotEmpty()) {
                val line = if (first) rest else indent + rest
                val n = fits(line).coerceAtLeast(1)
                if (n >= line.length) {
                    out += line
                    break
                }
                val space = line.lastIndexOf(' ', n).takeIf { it > indent.length }
                val cut = space ?: n
                out += line.substring(0, cut).trimEnd()
                rest = line.substring(cut).trimStart()
                first = false
            }
        }
        return out
    }
}

/** The Updates settings and the last check's results, in Settings' own preferences. */
class UpdatePrefs(context: Context) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var mode: AutoUpdate
        get() = prefs.getString(MODE, null)?.let { name -> AutoUpdate.entries.firstOrNull { it.name == name } } ?: AutoUpdate.NOTIFY
        set(value) = prefs.edit().putString(MODE, value.name).apply()

    var wifiOnly: Boolean
        get() = prefs.getBoolean(WIFI_ONLY, true)
        set(value) = prefs.edit().putBoolean(WIFI_ONLY, value).apply()

    var lastCheckMs: Long
        get() = prefs.getLong(LAST_CHECK, 0L)
        set(value) = prefs.edit().putLong(LAST_CHECK, value).apply()

    var known: Map<String, Known>
        get() = decode(prefs.getString(KNOWN, null))
        set(value) = prefs.edit().putString(KNOWN, encode(value)).apply()

    var told: Set<String>
        get() = prefs.getStringSet(TOLD, null).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(TOLD, value).apply()

    companion object {
        private const val FILE = "updates"
        private const val MODE = "mode"
        private const val WIFI_ONLY = "wifi_only"
        private const val LAST_CHECK = "last_check"
        private const val KNOWN = "known"
        private const val TOLD = "told"

        fun encode(known: Map<String, Known>): String = JSONObject().apply {
            known.forEach { (pkg, k) ->
                put(pkg, JSONObject().apply {
                    k.latest?.let { put("latest", it.toJson()) }
                    k.failure?.let { put("failure", it) }
                })
            }
        }.toString()

        fun decode(json: String?): Map<String, Known> {
            if (json.isNullOrEmpty()) return emptyMap()
            return runCatching {
                val o = JSONObject(json)
                o.keys().asSequence().associateWith { pkg ->
                    val k = o.getJSONObject(pkg)
                    Known(
                        latest = k.optString("latest").takeIf { it.isNotEmpty() }?.let { runCatching { UpdateInfo.parse(it) }.getOrNull() },
                        failure = k.optString("failure").takeIf { it.isNotEmpty() },
                    )
                }
            }.getOrDefault(emptyMap())
        }
    }
}
