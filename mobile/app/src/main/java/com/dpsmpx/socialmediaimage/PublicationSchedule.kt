package com.dpsmpx.socialmediaimage

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId

internal data class PublicationReminder(
    val item: String,
    val variant: String,
    val title: String,
    val at: Long,
    val zone: String,
    val notified: Boolean = false,
) {
    val tag get() = "$item/$variant"
}

internal fun publicationReminderTime(local: LocalDateTime, zone: ZoneId, now: Long): Long {
    val offset = zone.rules.getValidOffsets(local).firstOrNull()
        ?: throw IllegalArgumentException("Этого времени нет из-за перевода часов. Выберите другое")
    return local.toInstant(offset).toEpochMilli().also {
        require(it > now) { "Выберите дату и время в будущем" }
    }
}

internal fun nextPublicationAlarm(entries: List<PublicationReminder>, now: Long): Long? = entries
    .asSequence().filter { !it.notified && it.at > now }.minOfOrNull { it.at }

internal object PublicationSchedule {
    const val OPEN_CALENDAR = "com.dpsmpx.socialmediaimage.OPEN_CALENDAR"
    private const val ALARM = "com.dpsmpx.socialmediaimage.PUBLICATION_REMINDER"
    private const val CHANNEL = "publication_reminders"
    private const val REQUEST = 120
    private lateinit var context: Context
    private val preferences get() = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
    var entries by mutableStateOf<List<PublicationReminder>>(emptyList())
        private set
    var notificationsAllowed by mutableStateOf(false)
        private set
    var exactAllowed by mutableStateOf(false)
        private set

    fun init(app: Context) {
        context = app.applicationContext
        val saved = JSONArray(preferences.getString("entries", "[]") ?: "[]")
        entries = saved.objects().map { entry ->
            PublicationReminder(entry.getString("item"), entry.getString("variant"), entry.getString("title"),
                entry.getLong("at"), entry.getString("zone"), entry.optBoolean("notified"))
        }.sortedBy { it.at }
        manager().createNotificationChannel(NotificationChannel(CHANNEL, "Напоминания о публикациях", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun save(reminder: PublicationReminder) {
        require(reminder.at > System.currentTimeMillis()) { "Выберите время в будущем" }
        store(entries.filterNot { it.tag == reminder.tag } + reminder)
        manager().cancel(reminder.tag, REQUEST)
        refresh()
    }

    fun remove(reminder: PublicationReminder) {
        store(entries.filterNot { it.tag == reminder.tag })
        manager().cancel(reminder.tag, REQUEST)
        refresh()
    }

    private fun store(updated: List<PublicationReminder>) {
        val ordered = updated.sortedBy { it.at }
        val saved = JSONArray()
        ordered.forEach {
            saved.put(JSONObject().put("item", it.item).put("variant", it.variant).put("title", it.title)
                .put("at", it.at).put("zone", it.zone).put("notified", it.notified))
        }
        check(preferences.edit().putString("entries", saved.toString()).commit()) { "Не удалось сохранить календарь" }
        entries = ordered
    }

    private fun manager(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    fun refresh() {
        val notifications = manager()
        val alarms = context.getSystemService(AlarmManager::class.java)
        val alarm = PendingIntent.getBroadcast(context, REQUEST, Intent(context, PublicationAlarmReceiver::class.java).setAction(ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notificationsAllowed = notifications.areNotificationsEnabled() &&
            notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        alarms.cancel(alarm)
        if (!notificationsAllowed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return

        val now = System.currentTimeMillis()
        val due = entries.filter { !it.notified && it.at <= now }
        if (due.isNotEmpty()) {
            val open = PendingIntent.getActivity(context, REQUEST, Intent(context, MainActivity::class.java)
                .setAction(OPEN_CALENDAR).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val tags = mutableSetOf<String>()
            for (entry in due) {
                try {
                    notifications.notify(entry.tag, REQUEST, NotificationCompat.Builder(context, CHANNEL)
                        .setSmallIcon(R.drawable.ic_studio).setContentTitle("Пора проверить публикацию")
                        .setContentText(entry.title).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setAutoCancel(true).setOnlyAlertOnce(true).setContentIntent(open).build())
                    if (notifications.areNotificationsEnabled()) tags += entry.tag
                } catch (_: SecurityException) { break }
            }
            if (tags.isNotEmpty()) {
                runCatching { store(entries.map { if (it.tag in tags) it.copy(notified = true) else it }) }
            }
        }
        val next = nextPublicationAlarm(entries, now) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarm)
                return
            } catch (_: SecurityException) { exactAllowed = false }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarm)
    }
}

class PublicationAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PublicationSchedule.refresh()
}
