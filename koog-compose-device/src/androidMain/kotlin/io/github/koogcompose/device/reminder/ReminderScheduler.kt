package io.github.koogcompose.device.reminder

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.Instant
import java.time.ZoneId

/**
 * Shows a notification at a given time, also when the app isn't running. Reminders survive a reboot.
 *
 * Android may deliver them a few minutes late to save battery, so this needs no permission for exact
 * alarms. The app has to declare:
 * ```xml
 * <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
 * <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
 *
 * <receiver android:name="io.github.koogcompose.device.reminder.ReminderReceiver" android:exported="false">
 *     <intent-filter>
 *         <action android:name="android.intent.action.BOOT_COMPLETED" />
 *     </intent-filter>
 * </receiver>
 * ```
 */
public class ReminderScheduler(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("koog_reminders", Context.MODE_PRIVATE)

    /** Replaces a reminder with the same [id]. */
    public fun schedule(id: String, atMillis: Long, title: String, text: String) {
        preferences.edit().putStringSet(id, setOf("t$atMillis", "h$title", "b$text")).apply()
        setAlarm(id, atMillis)
    }

    public fun cancel(id: String) {
        preferences.edit().remove(id).apply()
        appContext.getSystemService(AlarmManager::class.java).cancel(alarmIntent(id))
    }

    /** Alarms are lost when the device restarts. */
    internal fun restoreAll() {
        preferences.all.keys.forEach { id -> read(id)?.let { setAlarm(id, it.atMillis) } }
    }

    internal fun show(id: String) {
        val reminder = read(id) ?: return
        preferences.edit().remove(id).apply()
        val notifications = NotificationManagerCompat.from(appContext)
        if (!notifications.areNotificationsEnabled()) return
        appContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Reminders", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.let {
            PendingIntent.getActivity(appContext, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        @Suppress("MissingPermission")
        notifications.notify(
            id.hashCode(),
            NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(reminder.title)
                .setContentText(reminder.text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private class Reminder(val atMillis: Long, val title: String, val text: String)

    private fun read(id: String): Reminder? {
        val values = preferences.getStringSet(id, null)?.associate { it.first() to it.drop(1) } ?: return null
        return Reminder(values['t']?.toLongOrNull() ?: return null, values['h'].orEmpty(), values['b'].orEmpty())
    }

    private fun setAlarm(id: String, atMillis: Long) {
        appContext.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, alarmIntent(id))
    }

    // The data makes the intents of different reminders differ, so that they don't replace each other.
    private fun alarmIntent(id: String): PendingIntent = PendingIntent.getBroadcast(
        appContext,
        0,
        Intent(appContext, ReminderReceiver::class.java).setData(Uri.fromParts("koog-reminder", id, null)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val CHANNEL_ID = "koog_reminders"
    }
}

/** Receives the alarms of [ReminderScheduler], and restores them after a reboot. */
public class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val scheduler = ReminderScheduler(context)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) scheduler.restoreAll()
        else intent.data?.schemeSpecificPart?.let(scheduler::show)
    }
}

/** The next time after [nowMillis] that the clock shows [hour]:[minute] on a later day than today. */
public fun nextMorning(
    nowMillis: Long,
    hour: Int,
    minute: Int = 0,
    zone: ZoneId = ZoneId.systemDefault(),
): Long = Instant.ofEpochMilli(nowMillis).atZone(zone)
    .toLocalDate().plusDays(1).atTime(hour, minute).atZone(zone)
    .toInstant().toEpochMilli()
