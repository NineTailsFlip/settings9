package io.github.ninetailsflip.settings

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager

/**
 * The low-battery warning, in place of SystemUI's (PowerUI, which the image leaves out): when
 * the charge falls to 15 % and again to 5 % on battery, the status bar says so for a few seconds
 * and a notification stays in the shade until the phone charges.
 */
object LowBattery {
    val THRESHOLDS = listOf(15, 5)
    private const val CHANNEL = "battery"
    private const val ID = 0x0ba7

    /** The threshold the charge just fell to, going from [previous] to [now] on battery; null
     *  when none (plugged in, the first reading, or no threshold between them). */
    fun crossed(previous: Int?, now: Int?, plugged: Boolean): Int? {
        if (plugged || previous == null || now == null) return null
        return THRESHOLDS.filter { now <= it && previous > it }.minOrNull()
    }

    fun line(level: Int) = "Battery low: $level % · charge soon"

    fun notify(context: Context, level: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Low battery", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, ID, ScreenActivity.intentFor(context, Screens.BATTERY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_battery)
            .setContentTitle("Battery low: $level %")
            .setContentText(if (level <= 5) "The phone will turn off soon. Charge it now." else "Charge the phone soon, or turn on Battery saver.")
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(ID, notification)
    }

    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }
}
