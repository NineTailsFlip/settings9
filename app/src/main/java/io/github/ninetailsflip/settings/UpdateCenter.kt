package io.github.ninetailsflip.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.util.Log
import io.github.ninetailsflip.update.InstallOutcome
import io.github.ninetailsflip.update.NineUpdates
import io.github.ninetailsflip.update.UpdatableApp
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Updating the Nine apps (nine-core's [NineUpdates]), shared by the Updates screen and the daily
 * job: what's installed and what the last check found, the check, the installs one after
 * another, and what's under way. Network and installs run on one worker thread; the state is read
 * and changed on the main thread, and [listeners] hear of every change.
 */
object UpdateCenter {
    private const val TAG = "Updates"

    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService by lazy { Executors.newSingleThreadExecutor { Thread(it, "nine-updates") } }

    private var states: List<AppState>? = null
    var checking = false
        private set
    /** Installs under way or waiting, by package. */
    val work = mutableMapOf<String, Work>()
    /** Why the last install of a package failed, until the next try or check. */
    val installErrors = mutableMapOf<String, String>()
    /** Android's confirmations waiting to be shown (the Updates screen starts them). */
    val confirms = ArrayDeque<Pair<String, Intent>>()
    /** Each waiting confirmation by package, to show again (the user left it unanswered). */
    val confirmIntents = mutableMapOf<String, Intent>()
    @Volatile private var stopRequested = false

    private val listeners = mutableSetOf<(String?) -> Unit>()
    private val watched = mutableMapOf<Int, String>()
    private var sessionCallback: PackageInstaller.SessionCallback? = null

    fun addListener(listener: (String?) -> Unit) { listeners += listener }
    fun removeListener(listener: (String?) -> Unit) { listeners -= listener }

    private fun changed(message: String? = null) = listeners.toList().forEach { it(message) }

    val busy: Boolean get() = checking || work.isNotEmpty()

    /** The updatable apps as installed, with what the last check found. */
    fun states(context: Context): List<AppState> = states ?: load(context)

    /** Reads what's installed again (an app was installed or updated meanwhile). */
    fun reload(context: Context) {
        load(context)
    }

    private fun load(context: Context): List<AppState> {
        val apps = runCatching { NineUpdates.installedApps(context) }
            .onFailure { Log.w(TAG, "couldn't list the updatable apps", it) }
            .getOrDefault(emptyList())
        return UpdateLogic.states(apps, UpdatePrefs(context).known).also { states = it }
    }

    fun summary(context: Context): String = UpdateLogic.summary(
        states(context), UpdatePrefs(context).lastCheckMs, checking, System.currentTimeMillis(),
        ZoneId.systemDefault(), DateFormat.is24HourFormat(context),
    )

    // ── Checking ────────────────────────────────────────────────────────────────────────────

    /** Checks every updatable app now, whenever the last check was; [done] gets the result on the
     *  main thread. A check already running is joined rather than started again. */
    fun check(context: Context, done: (List<AppState>) -> Unit = {}) {
        val app = context.applicationContext
        if (checking) {
            pendingChecks += done
            return
        }
        checking = true
        pendingChecks += done
        installErrors.clear()
        changed()
        worker.execute {
            val apps = runCatching { NineUpdates.installedApps(app) }.getOrDefault(emptyList())
            val checks = NineUpdates.checkAll(apps)
            main.post {
                val prefs = UpdatePrefs(app)
                val known = UpdateLogic.merge(prefs.known, checks)
                prefs.known = known
                prefs.lastCheckMs = System.currentTimeMillis()
                states = UpdateLogic.states(apps, known)
                checking = false
                val result = states.orEmpty()
                val callbacks = pendingChecks.toList().also { pendingChecks.clear() }
                changed(checkMessage(result))
                callbacks.forEach { runCatching { it(result) }.onFailure { e -> Log.w(TAG, "after a check", e) } }
            }
        }
    }

    private val pendingChecks = mutableListOf<(List<AppState>) -> Unit>()

    private fun checkMessage(states: List<AppState>): String {
        val count = UpdateLogic.available(states).size
        val failed = states.count { it.known?.failure != null }
        return when {
            count > 0 -> if (count == 1) "1 update available" else "$count updates available"
            failed > 0 && failed == states.size -> "couldn't check: ${states.first().known?.failure}"
            failed > 0 -> "up to date, but $failed couldn't be checked"
            else -> "everything is up to date"
        }
    }

    // ── Installing ──────────────────────────────────────────────────────────────────────────

    /** Installs the available update of each of [packages], one after another; [done] gets the
     *  packages Android installed and those it didn't, on the main thread. */
    fun install(context: Context, packages: List<String>, done: (installed: List<AppState>, failed: List<String>) -> Unit = { _, _ -> }) {
        val app = context.applicationContext
        val todo = packages.filter { it !in work }
        if (todo.isEmpty()) return
        todo.forEach { work[it] = Work.Queued; installErrors.remove(it) }
        stopRequested = false
        changed()
        worker.execute {
            val installed = mutableListOf<AppState>()
            val failed = mutableListOf<String>()
            for (pkg in todo) {
                val outcome = installOne(app, pkg)
                if (outcome == InstallOutcome.Installed) {
                    NineUpdates.installedApp(app, pkg)?.let { installed += AppState(it, UpdatePrefs(app).known[pkg]) }
                } else if (outcome is InstallOutcome.Failed) {
                    failed += pkg
                }
            }
            main.post { runCatching { done(installed, failed) }.onFailure { Log.w(TAG, "after installing", it) } }
        }
    }

    /** Asks the installs still waiting to stop (the one downloading stops at once). */
    fun stop() {
        stopRequested = true
    }

    /** On the worker: one install, start to end. */
    private fun installOne(context: Context, pkg: String): InstallOutcome? {
        val installedApp = NineUpdates.installedApp(context, pkg)
        val info = installedApp?.let { a -> UpdatePrefs(context).known[pkg]?.latest?.takeIf { it.isNewerThan(a.versionCode) } }
        if (installedApp == null || info == null || stopRequested) {
            main.post { work.remove(pkg); changed() }
            return null
        }
        set(pkg, Work.Downloading(0, -1))
        var lastPercent = -1L
        val outcome = NineUpdates.install(
            context, installedApp, info,
            progress = { done, total ->
                val percent = if (total > 0) done * 100 / total else done / 262_144
                if (percent != lastPercent) {
                    lastPercent = percent
                    set(pkg, if (total > 0 && done >= total) Work.Installing else Work.Downloading(done, total))
                }
            },
            cancelled = { stopRequested },
        )
        main.post {
            when (outcome) {
                InstallOutcome.Installed -> {
                    work.remove(pkg)
                    reload(context)
                    changed("${installedApp.label} updated to ${info.versionName}")
                }
                is InstallOutcome.NeedsUser -> {
                    work[pkg] = Work.Confirming
                    watch(context, outcome.sessionId, pkg)
                    confirms.addLast(pkg to outcome.confirm)
                    confirmIntents[pkg] = outcome.confirm
                    changed()
                }
                InstallOutcome.Cancelled -> {
                    work.remove(pkg)
                    changed()
                }
                is InstallOutcome.Failed -> {
                    work.remove(pkg)
                    installErrors[pkg] = outcome.message
                    changed("${installedApp.label}: ${outcome.message}")
                }
            }
        }
        return outcome
    }

    private fun set(pkg: String, w: Work) = main.post {
        if (pkg in work) {
            work[pkg] = w
            changed()
        }
    }

    /** Android's own confirmation ended somehow: the install is done, or isn't. */
    private fun watch(context: Context, sessionId: Int, pkg: String) {
        val installer = context.packageManager.packageInstaller
        watched[sessionId] = pkg
        if (sessionCallback != null) return
        val callback = object : PackageInstaller.SessionCallback() {
            override fun onCreated(sessionId: Int) {}
            override fun onBadgingChanged(sessionId: Int) {}
            override fun onActiveChanged(sessionId: Int, active: Boolean) {}
            override fun onProgressChanged(sessionId: Int, progress: Float) {}
            override fun onFinished(sessionId: Int, success: Boolean) {
                val done = watched.remove(sessionId) ?: return
                work.remove(done)
                confirms.removeAll { it.first == done }
                confirmIntents.remove(done)
                reload(context)
                val label = states.orEmpty().firstOrNull { it.app.packageName == done }?.app?.label ?: done
                changed(if (success) "$label updated" else null)
                if (watched.isEmpty()) {
                    installer.unregisterSessionCallback(this)
                    sessionCallback = null
                }
            }
        }
        sessionCallback = callback
        installer.registerSessionCallback(callback, main)
    }

    /** The next confirmation to show, if any; it's shown once. */
    fun nextConfirm(): Pair<String, Intent>? = confirms.removeFirstOrNull()

    /** A confirmation that couldn't be shown: the install isn't happening. */
    fun confirmFailed(pkg: String) {
        work.remove(pkg)
        confirmIntents.remove(pkg)
        installErrors[pkg] = "Android didn't show its confirmation"
        changed()
    }
}
