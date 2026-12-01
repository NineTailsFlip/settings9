package io.github.ninetailsflip.settings

import android.content.Intent
import android.net.Uri
import android.text.TextPaint
import android.text.format.DateFormat
import android.util.TypedValue
import io.github.ninetailsflip.update.NineUpdates
import io.github.ninetailsflip.update.plainNotes
import java.time.ZoneId
import life.furrer.nine.core.ui.Dimens
import life.furrer.nine.core.ui.dp

/**
 * Settings → Updates: every installed Nine app that updates from GitHub, what's installed and
 * what's newer; OK installs one, "Install all" every one, "Check now" looks again whenever the
 * last check was. Below, the daily check: off, a notification, or installing by itself, and only
 * on Wi-Fi. Settings, Lock and Setup aren't here: they update with the system.
 */
class UpdatesScreen : Screen("Updates") {
    private var shown = false

    private val listener: (String?) -> Unit = { message ->
        message?.let(::say)
        refresh()
        showNextConfirm()
    }

    override fun subtitle() = UpdateCenter.summary(context)

    override fun onShow() {
        shown = true
        UpdateCenter.reload(context)
        UpdateCenter.addListener(listener)
        showNextConfirm()
    }

    override fun onHide() {
        shown = false
        UpdateCenter.removeListener(listener)
    }

    override fun rows(): List<Row> {
        val states = UpdateCenter.states(context)
        val available = UpdateLogic.available(states)
        val prefs = UpdatePrefs(context)
        return buildList {
            add(Row("Check now", checkLine(prefs.lastCheckMs)) { checkNow() })
            if (available.isNotEmpty()) {
                val title = if (available.size == 1) "Install the update" else "Install all (${available.size})"
                add(Row(title, available.joinToString(", ") { "${it.app.label} ${it.available?.versionName}" }) { installAll() })
            }
            add(header("Apps"))
            if (states.isEmpty()) add(Row("No Nine apps to update", "apps that update from GitHub show here"))
            states.forEach { state ->
                val pkg = state.app.packageName
                add(
                    Row(
                        state.app.label,
                        UpdateLogic.appLine(state, UpdateCenter.work[pkg], UpdateCenter.installErrors[pkg]),
                        adjust = { if (it > 0) notes(state) },
                        ok = { okOn(state) },
                    ),
                )
            }
            add(header("Options"))
            add(Row("Automatic updates", modeLine(prefs.mode), adjust = { cycleMode(it) }, ok = { chooseMode() }))
            add(Row("Only on Wi-Fi", "${onOff(prefs.wifiOnly)} · for the daily check") {
                prefs.wifiOnly = !prefs.wifiOnly
                UpdateJob.schedule(context)
            })
            add(Row("Settings, Lock and Setup", "update with the system, not here"))
        }
    }

    override fun hint(): String {
        val pkg = appAt(host.selected) ?: return "ok choose · ‹ back · * menu"
        val state = UpdateCenter.states(context).firstOrNull { it.app.packageName == pkg }
        return if (state?.available != null && pkg !in UpdateCenter.work) "ok install · › notes · * menu" else "ok notes · ‹ back · * menu"
    }

    /** The package of the app on [row], if it's an app's row. */
    private fun appAt(row: Int): String? {
        val states = UpdateCenter.states(context)
        val first = rows().indexOfFirst { it.header && it.title == "Apps" } + 1
        return states.getOrNull(row - first)?.app?.packageName?.takeIf { first > 0 && row >= first }
    }

    override fun menu(): List<Pair<String, () -> Unit>> = buildList {
        val selected = appAt(host.selected)?.let { pkg -> UpdateCenter.states(context).firstOrNull { it.app.packageName == pkg } }
        if (selected != null) {
            add("Release notes of ${selected.app.label}" to { notes(selected) })
            add("${selected.app.label} on GitHub" to { start(Intent(Intent.ACTION_VIEW, Uri.parse(NineUpdates.releasesUrl(selected.app.repo)))) })
        }
        if (UpdateCenter.work.isNotEmpty()) add("Stop installing" to { UpdateCenter.stop() })
        add("Check now" to { checkNow() })
    }

    private fun checkLine(lastCheckMs: Long): String = when {
        UpdateCenter.checking -> "checking…"
        lastCheckMs <= 0L -> "never checked"
        else -> "last checked " + UpdateLogic.whenText(lastCheckMs, System.currentTimeMillis(), ZoneId.systemDefault(), DateFormat.is24HourFormat(context))
    }

    private fun modeLine(mode: AutoUpdate): String =
        if (mode == AutoUpdate.INSTALL && !NineUpdates.canInstallWithoutUser(context)) "${mode.label} · Android asks first here, so it notifies"
        else mode.label

    private fun checkNow() {
        if (UpdateCenter.checking) say("checking already") else UpdateCenter.check(context)
    }

    private fun installAll() {
        val todo = UpdateLogic.available(UpdateCenter.states(context)).map { it.app.packageName }.filter { it !in UpdateCenter.work }
        if (todo.isEmpty()) say("installing already") else UpdateCenter.install(context, todo)
    }

    private fun okOn(state: AppState) {
        val pkg = state.app.packageName
        val work = UpdateCenter.work[pkg]
        when {
            work == Work.Confirming -> UpdateCenter.confirmIntents[pkg]?.let { confirm(pkg, it) } ?: say("waiting for Android")
            work != null -> say("installing already")
            state.available != null -> UpdateCenter.install(context, listOf(pkg))
            else -> notes(state)
        }
    }

    private fun notes(state: AppState) {
        if (state.known?.latest == null) say(state.known?.failure?.let { "couldn't check: $it" } ?: "no release known yet: check now")
        else open(Screens.UPDATE_NOTES, state.app.packageName)
    }

    private fun cycleMode(direction: Int) {
        val modes = AutoUpdate.entries
        setMode(modes[(UpdatePrefs(context).mode.ordinal + direction + modes.size) % modes.size])
    }

    private fun chooseMode() {
        choose("Automatic updates", AutoUpdate.entries.map { mode -> mode.label to { setMode(mode) } })
    }

    private fun setMode(mode: AutoUpdate) {
        UpdatePrefs(context).mode = mode
        UpdateJob.schedule(context)
    }

    /** Android's confirmation for an install Settings may not do by itself; when it closes, the
     *  next one waiting, and the list follows the session ([UpdateCenter]). */
    private fun showNextConfirm() {
        if (!shown) return
        val (pkg, intent) = UpdateCenter.nextConfirm() ?: return
        confirm(pkg, intent)
    }

    private fun confirm(pkg: String, intent: Intent) {
        try {
            host.startForResult(intent) { _, _ -> UpdateCenter.reload(context) }
        } catch (e: RuntimeException) {
            UpdateCenter.confirmFailed(pkg)
        }
    }
}

/** An app's release notes, a line per row to read with Up/Down; OK on the first row installs
 *  the version when it's newer than the installed one. */
class UpdateNotesScreen(private val packageName: String) : Screen("Release notes") {
    private val state: AppState? get() = UpdateCenter.states(context).firstOrNull { it.app.packageName == packageName }

    override val title: String get() = state?.app?.label ?: "Release notes"

    private val lines: List<String> by lazy {
        val notes = state?.known?.latest?.notes?.let(::plainNotes).orEmpty().ifEmpty { "No notes for this version." }
        val metrics = context.resources.displayMetrics
        val paint = TextPaint().apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, metrics) }
        // A little short of the row's width: the Nine font chosen in setup may run wider.
        val width = (metrics.widthPixels - 2 * context.dp(Dimens.SIDE_PADDING_DP)) * 0.92f
        UpdateLogic.wrap(notes) { paint.breakText(it, true, width, null) }
    }

    override fun subtitle(): String {
        val s = state ?: return ""
        val latest = s.known?.latest ?: return "installed ${s.app.versionName}"
        return "${latest.versionName} · installed ${s.app.versionName}"
    }

    override fun hint() = if (state?.available != null) "↑↓ read · ok on the first row installs · ‹ back" else "↑↓ read · ‹ back"

    override fun rows(): List<Row> {
        val s = state ?: return listOf(Row("Not an app Settings updates", "‹ goes back"))
        return buildList {
            s.available?.let { info ->
                val work = UpdateCenter.work[packageName]
                add(Row("Install ${info.versionName}", if (work != null) UpdateLogic.appLine(s, work, null) else "over ${s.app.versionName}") {
                    if (work == null) {
                        UpdateCenter.install(context, listOf(packageName))
                        host.close()
                    }
                })
            }
            lines.forEach { add(Row(it)) }
            add(Row("All releases", "on GitHub") { start(Intent(Intent.ACTION_VIEW, Uri.parse(NineUpdates.releasesUrl(s.app.repo)))) })
        }
    }

    override fun onShow() = UpdateCenter.addListener(listener)
    override fun onHide() = UpdateCenter.removeListener(listener)
    private val listener: (String?) -> Unit = { refresh() }
}
