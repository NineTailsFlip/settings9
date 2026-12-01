package io.github.ninetailsflip.settings

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import io.github.ninetailsflip.update.AppCheck
import io.github.ninetailsflip.update.CheckResult
import io.github.ninetailsflip.update.NineUpdates
import io.github.ninetailsflip.update.UpdatableApp
import io.github.ninetailsflip.update.UpdateApk
import io.github.ninetailsflip.update.UpdateInfo
import java.time.LocalDateTime
import java.time.ZoneOffset
import life.furrer.nine.core.ui.RowListView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class UpdatesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val utc = ZoneOffset.UTC

    private fun app(pkg: String, code: Long, name: String = "0.$code.0", label: String = pkg.substringAfterLast('.').uppercase()) =
        UpdatableApp(pkg, label, code, name, "NineTailsFlip/${pkg.substringAfterLast('.')}")

    private fun info(code: Long, notes: String = "") = UpdateInfo(
        "x", code, "0.$code.0", notes,
        listOf(UpdateApk("universal", "https://github.com/x.apk", 10, "a".repeat(64))),
    )

    private fun ms(day: Int, hour: Int, minute: Int = 0) =
        LocalDateTime.of(2026, 12, day, hour, minute).toInstant(utc).toEpochMilli()

    @Before
    fun clean() {
        context.getSharedPreferences("updates", 0).edit().clear().commit()
    }

    // ── State from check results ────────────────────────────────────────────────────────────

    @Test
    fun `a check's results become what's known, a failure keeps the release known before`() {
        val w9 = app("io.github.ninetailsflip.w9", 3)
        val g9 = app("io.github.ninetailsflip.g9", 2)
        val l9 = app("io.github.ninetailsflip.l9", 5)
        val previous = mapOf(
            l9.packageName to Known(info(6), null),
            "io.github.ninetailsflip.gone" to Known(info(1), null),
        )
        val merged = UpdateLogic.merge(
            previous,
            listOf(
                AppCheck(w9, CheckResult.Available(info(4))),
                AppCheck(g9, CheckResult.UpToDate(null)),
                AppCheck(l9, CheckResult.Failed("timeout")),
            ),
        )
        assertEquals(Known(info(4), null), merged[w9.packageName])
        assertEquals(Known(null, null), merged[g9.packageName])
        assertEquals(Known(info(6), "timeout"), merged[l9.packageName])
        assertFalse("an app no longer installed is dropped", merged.containsKey("io.github.ninetailsflip.gone"))

        val states = UpdateLogic.states(listOf(w9, g9, l9), merged)
        assertEquals(listOf(w9.packageName, l9.packageName), UpdateLogic.available(states).map { it.app.packageName })
    }

    @Test
    fun `an update installed since the check isn't available any more`() {
        val known = mapOf("p" to Known(info(4), null))
        assertNull(UpdateLogic.states(listOf(app("p", 4)), known).single().available)
        assertEquals(4L, UpdateLogic.states(listOf(app("p", 3)), known).single().available?.versionCode)
    }

    @Test
    fun `the summary says how many, or that it's up to date and when it checked`() {
        val now = ms(5, 15)
        val upToDate = AppState(app("a", 2), Known(info(2), null))
        val newer = AppState(app("b", 1), Known(info(2), null))
        val failed = AppState(app("c", 1), Known(null, "no network"))
        assertEquals("checking…", UpdateLogic.summary(listOf(newer), ms(5, 9), true, now, utc, true))
        assertEquals("1 update available", UpdateLogic.summary(listOf(upToDate, newer), ms(5, 9), false, now, utc, true))
        assertEquals("2 updates available", UpdateLogic.summary(listOf(newer, newer.copy(app = app("d", 1))), 0, false, now, utc, true))
        assertEquals("up to date · checked today 09:05", UpdateLogic.summary(listOf(upToDate, failed), ms(5, 9, 5), false, now, utc, true))
        assertEquals("couldn't check · yesterday 9:05 PM", UpdateLogic.summary(listOf(failed), ms(4, 21, 5), false, now, utc, false))
        assertEquals("not checked yet", UpdateLogic.summary(listOf(upToDate.copy(known = null)), 0, false, now, utc, true))
        assertEquals("no Nine apps to update", UpdateLogic.summary(emptyList(), 0, false, now, utc, true))
        assertEquals("1 Dec", UpdateLogic.whenText(ms(1, 8), now, utc, true))
    }

    @Test
    fun `an app's line shows the versions, the progress, and what failed`() {
        val newer = AppState(app("w", 3, "0.3.0"), Known(info(4), null))
        assertEquals("0.3.0 → 0.4.0", UpdateLogic.appLine(newer, null, null))
        assertEquals("0.3.0 → 0.4.0 · waiting", UpdateLogic.appLine(newer, Work.Queued, null))
        assertEquals("downloading 40 %", UpdateLogic.appLine(newer, Work.Downloading(400, 1000), null))
        assertEquals("downloading 2.0 MB", UpdateLogic.appLine(newer, Work.Downloading(2 * 1_048_576, -1), null))
        assertEquals("installing 0.4.0…", UpdateLogic.appLine(newer, Work.Installing, null))
        assertTrue(UpdateLogic.appLine(newer, Work.Confirming, null).startsWith("waiting for your confirmation"))
        assertEquals("couldn't install: blocked", UpdateLogic.appLine(newer, null, "blocked"))
        assertEquals("0.4.0 · up to date", UpdateLogic.appLine(AppState(app("w", 4, "0.4.0"), Known(info(4), null)), null, null))
        assertEquals("0.4.0 · couldn't check: timeout", UpdateLogic.appLine(AppState(app("w", 4, "0.4.0"), Known(info(4), "timeout")), null, null))
        assertEquals("0.4.0 · no release yet", UpdateLogic.appLine(AppState(app("w", 4, "0.4.0"), Known(null, null)), null, null))
        assertEquals("0.4.0 · not checked yet", UpdateLogic.appLine(AppState(app("w", 4, "0.4.0"), null), null, null))
    }

    // ── Automatic updates ───────────────────────────────────────────────────────────────────

    @Test
    fun `the daily check notifies, installs only when Android lets it, and does nothing when off`() {
        val available = listOf(AppState(app("w", 3), Known(info(4), null)))
        assertEquals(Decision.NOTHING, UpdateLogic.decide(AutoUpdate.OFF, true, available))
        assertEquals(Decision.NOTHING, UpdateLogic.decide(AutoUpdate.INSTALL, true, emptyList()))
        assertEquals(Decision.NOTIFY, UpdateLogic.decide(AutoUpdate.NOTIFY, true, available))
        assertEquals(Decision.INSTALL, UpdateLogic.decide(AutoUpdate.INSTALL, true, available))
        assertEquals(Decision.NOTIFY, UpdateLogic.decide(AutoUpdate.INSTALL, false, available))
    }

    @Test
    fun `each version is told once`() {
        val one = listOf(AppState(app("w", 3), Known(info(4), null)))
        val told = UpdateLogic.noticeKeys(one)
        assertEquals(setOf("w:4"), told)
        assertFalse(UpdateLogic.shouldNotify(one, told))
        assertTrue(UpdateLogic.shouldNotify(listOf(AppState(app("w", 3), Known(info(5), null))), told))
        assertTrue(UpdateLogic.shouldNotify(one + AppState(app("g", 1), Known(info(2), null)), told))
    }

    // ── Scheduling ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `the job is daily, on Wi-Fi unless that's off, and none when updates are off`() {
        assertNull(UpdateLogic.jobSpec(AutoUpdate.OFF, true))
        assertEquals(JobSpec(JobInfo.NETWORK_TYPE_UNMETERED, NineUpdates.CHECK_INTERVAL_MS), UpdateLogic.jobSpec(AutoUpdate.NOTIFY, true))
        assertEquals(JobSpec(JobInfo.NETWORK_TYPE_ANY, NineUpdates.CHECK_INTERVAL_MS), UpdateLogic.jobSpec(AutoUpdate.INSTALL, false))
    }

    @Test
    fun `a check by hand a little earlier makes the daily one unneeded`() {
        val last = ms(5, 9)
        assertFalse(UpdateLogic.backgroundCheckDue(last, ms(5, 11)))
        assertTrue(UpdateLogic.backgroundCheckDue(last, ms(6, 6)))
        assertTrue("the clock went back", UpdateLogic.backgroundCheckDue(last, ms(4, 9)))
        assertTrue(UpdateLogic.backgroundCheckDue(0, ms(5, 9)))
    }

    @Test
    fun `scheduling follows the settings`() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val prefs = UpdatePrefs(context)
        assertEquals("notify by default", AutoUpdate.NOTIFY, prefs.mode)
        assertTrue("Wi-Fi only by default", prefs.wifiOnly)

        UpdateJob.schedule(context)
        val job = scheduler.getPendingJob(UpdateJob.ID)!!
        @Suppress("DEPRECATION")
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, job.networkType)
        assertTrue(job.isPeriodic && job.isPersisted)
        assertEquals(NineUpdates.CHECK_INTERVAL_MS, job.intervalMillis)

        prefs.wifiOnly = false
        UpdateJob.schedule(context)
        @Suppress("DEPRECATION")
        assertEquals(JobInfo.NETWORK_TYPE_ANY, scheduler.getPendingJob(UpdateJob.ID)!!.networkType)

        prefs.mode = AutoUpdate.OFF
        UpdateJob.schedule(context)
        assertNull(scheduler.getPendingJob(UpdateJob.ID))
    }

    // ── Kept between checks; the notes ──────────────────────────────────────────────────────

    @Test
    fun `what's known survives a restart`() {
        val known = mapOf("a" to Known(info(4, "fixes"), null), "b" to Known(null, "timeout"))
        assertEquals(known, UpdatePrefs.decode(UpdatePrefs.encode(known)))
        assertEquals(emptyMap<String, Known>(), UpdatePrefs.decode("not json"))
    }

    @Test
    fun `notes wrap at spaces, a list item's lines under its text`() {
        val lines = UpdateLogic.wrap("Fixes\n\n• one two three four five\nlongwordwithoutspaces") { 10 }
        assertEquals(listOf("Fixes", "• one two", "   three", "   four", "   five", "longwordwi", "thoutspace", "s"), lines)
    }

    // ── The screen ──────────────────────────────────────────────────────────────────────────

    private fun installUpdatable(pkg: String, label: String, versionCode: Long, versionName: String) {
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            name = label
            nonLocalizedLabel = label
            metaData = Bundle().apply { putString(NineUpdates.META_REPO, "NineTailsFlip/${label.lowercase()}") }
        }
        val info = PackageInfo().apply {
            packageName = pkg
            this.versionName = versionName
            longVersionCode = versionCode
            applicationInfo = appInfo
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    private fun texts(activity: ScreenActivity): List<String> {
        fun collect(v: View, out: MutableList<String>) {
            when (v) {
                is RowListView -> (0 until v.childCount).forEach { collect(v.getChildAt(it), out) }
                is android.widget.TextView -> out += v.text.toString()
                is ViewGroup -> (0 until v.childCount).forEach { collect(v.getChildAt(it), out) }
            }
        }
        return mutableListOf<String>().also { collect(activity.window.decorView, it) }
    }

    @Test
    fun `the screen lists each app with its versions, and the main page counts the updates`() {
        installUpdatable("io.github.ninetailsflip.w9", "W9", 3, "0.3.0")
        UpdatePrefs(context).known = mapOf("io.github.ninetailsflip.w9" to Known(info(4), null))
        UpdatePrefs(context).lastCheckMs = System.currentTimeMillis()

        val shown = texts(Robolectric.buildActivity(ScreenActivity::class.java, ScreenActivity.intentFor(context, Screens.UPDATES)).setup().get())
        assertTrue(shown.contains("W9"))
        assertTrue(shown.contains("0.3.0 → 0.4.0"))
        assertTrue(shown.contains("Install the update"))
        assertTrue(shown.contains("Check now"))
        assertTrue(shown.contains("Settings, Lock and Setup"))

        val activity = Robolectric.buildActivity(ScreenActivity::class.java, Intent(context, ScreenActivity::class.java)).setup().get()
        val updates = MainScreen().apply { host = activity }.rows().single { it.title == "Updates" }
        assertEquals("1 update available", updates.meta)

        val notes = texts(Robolectric.buildActivity(ScreenActivity::class.java, ScreenActivity.intentFor(context, Screens.UPDATE_NOTES, "io.github.ninetailsflip.w9")).setup().get())
        assertTrue(notes.contains("Install 0.4.0"))
        assertTrue(notes.contains("No notes for this version."))
    }
}
