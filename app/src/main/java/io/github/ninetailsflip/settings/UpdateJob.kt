package io.github.ninetailsflip.settings

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import android.util.Log
import io.github.ninetailsflip.update.NineUpdates

/** The daily check of the Nine apps' updates, by JobScheduler, as Updates → Automatic updates
 *  says: none when it's off, and on Wi-Fi only unless that's turned off. */
object UpdateJob {
    private const val TAG = "Updates"
    const val ID = 9_001
    /** How early in its day Android may run it, to fit it with other work. */
    private const val FLEX_MS = 6 * 60 * 60 * 1000L

    /** Schedules the job as the settings say, or cancels it; leaves a job that's already right
     *  alone, so its day isn't started over each time Settings starts. */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val prefs = UpdatePrefs(context)
        val wanted = UpdateLogic.jobSpec(prefs.mode, prefs.wifiOnly)
        val current = scheduler.getPendingJob(ID)?.let {
            @Suppress("DEPRECATION")
            JobSpec(it.networkType, it.intervalMillis)
        }
        if (current == wanted) return
        if (wanted == null) {
            scheduler.cancel(ID)
            return
        }
        val job = JobInfo.Builder(ID, ComponentName(context, UpdateJobService::class.java))
            .setRequiredNetworkType(wanted.networkType)
            .setRequiresBatteryNotLow(true)
            .setPeriodic(wanted.periodMs, FLEX_MS)
            .setPersisted(true)
            .build()
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "couldn't schedule the daily check")
    }
}

class UpdateJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        val prefs = UpdatePrefs(this)
        val mode = prefs.mode
        if (mode == AutoUpdate.OFF || !UpdateLogic.backgroundCheckDue(prefs.lastCheckMs, System.currentTimeMillis())) return false
        UpdateCenter.check(this) { states ->
            val available = UpdateLogic.available(states)
            when (UpdateLogic.decide(mode, NineUpdates.canInstallWithoutUser(this), available)) {
                Decision.NOTHING -> {
                    if (available.isEmpty()) UpdateNotices.clearAvailable(this)
                    jobFinished(params, false)
                }
                Decision.NOTIFY -> {
                    UpdateNotices.available(this, available)
                    jobFinished(params, false)
                }
                // Not in the middle of a call: an update of the phone app would end it.
                Decision.INSTALL -> if (inCall()) {
                    UpdateNotices.available(this, available)
                    jobFinished(params, false)
                } else {
                    UpdateCenter.install(this, available.map { it.app.packageName }) { installed, _ ->
                        UpdateNotices.installed(this, installed)
                        val left = UpdateLogic.available(UpdateCenter.states(this))
                        if (left.isEmpty()) UpdateNotices.clearAvailable(this) else UpdateNotices.available(this, left)
                        jobFinished(params, false)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        UpdateCenter.stop()
        return true
    }

    private fun inCall(): Boolean = runCatching { getSystemService(TelecomManager::class.java)?.isInCall == true }.getOrDefault(false)
}

/** The notifications of the Nine apps' updates: what's available (each version told once), and
 *  what the daily check installed. Either opens Settings → Updates. */
object UpdateNotices {
    private const val CHANNEL = "updates"
    private const val AVAILABLE = 1
    private const val INSTALLED = 2

    fun available(context: Context, available: List<AppState>) {
        val prefs = UpdatePrefs(context)
        if (available.isEmpty() || !UpdateLogic.shouldNotify(available, prefs.told)) return
        val names = available.joinToString(", ") { it.app.label }
        val title = if (available.size == 1) "An update for $names" else "${available.size} updates: $names"
        val text = available.joinToString(" · ") { "${it.app.label} ${it.available?.versionName}" }
        if (post(context, AVAILABLE, title, text)) prefs.told = UpdateLogic.noticeKeys(available)
    }

    fun installed(context: Context, installed: List<AppState>) {
        if (installed.isEmpty()) return
        val title = if (installed.size == 1) "${installed[0].app.label} updated" else "${installed.size} apps updated"
        val text = installed.joinToString(" · ") { "${it.app.label} ${it.app.versionName}" }
        post(context, INSTALLED, title, text)
    }

    fun clearAvailable(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(AVAILABLE)
    }

    private fun post(context: Context, id: Int, title: String, text: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Log.w("Updates", "may not post notifications")
            return false
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, id, ScreenActivity.intentFor(context, Screens.UPDATES),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = android.app.Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_update)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(id, notification)
        return true
    }
}
