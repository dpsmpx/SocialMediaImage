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
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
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
    val offsets = zone.rules.getValidOffsets(local)
    require(offsets.isNotEmpty()) { "Этого времени нет из-за перевода часов. Выберите другое" }
    return offsets.asSequence().map { local.toInstant(it).toEpochMilli() }.firstOrNull { it > now }
        ?: throw IllegalArgumentException("Выберите дату и время в будущем")
}

internal fun nextPublicationAlarm(entries: List<PublicationReminder>, now: Long): Long? = entries
    .asSequence().filter { !it.notified && it.at > now }.minOfOrNull { it.at }

internal object PublicationSchedule {
    const val OPEN_CALENDAR = "com.dpsmpx.socialmediaimage.OPEN_CALENDAR"
    const val ALARM = "com.dpsmpx.socialmediaimage.PUBLICATION_REMINDER"
    private const val CHANNEL = "publication_reminders"
    private const val REQUEST = 120
    var entries by mutableStateOf<List<PublicationReminder>>(emptyList())
        private set
    var notificationsAllowed by mutableStateOf(false)
        private set
    var exactAllowed by mutableStateOf(false)
        private set

    fun init(context: Context) {
        val saved = try { JSONArray(file(context).readFully().toString(Charsets.UTF_8)) }
        catch (_: FileNotFoundException) { JSONArray() }
        entries = saved.objects().map { entry ->
            PublicationReminder(entry.getString("item"), entry.getString("variant"), entry.getString("title"),
                entry.getLong("at"), entry.getString("zone"), entry.optBoolean("notified"))
        }.sortedBy { it.at }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Напоминания о публикациях", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun save(context: Context, reminder: PublicationReminder) {
        require(reminder.at > System.currentTimeMillis()) { "Выберите время в будущем" }
        store(context, entries.filterNot { it.tag == reminder.tag } + reminder)
        context.getSystemService(NotificationManager::class.java).cancel(reminder.tag, REQUEST)
        refresh(context)
    }

    fun remove(context: Context, reminder: PublicationReminder) {
        store(context, entries.filterNot { it.tag == reminder.tag })
        context.getSystemService(NotificationManager::class.java).cancel(reminder.tag, REQUEST)
        refresh(context)
    }

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "publication-reminders.json"))

    private fun store(context: Context, updated: List<PublicationReminder>) {
        val ordered = updated.sortedBy { it.at }
        val saved = JSONArray()
        ordered.forEach {
            saved.put(JSONObject().put("item", it.item).put("variant", it.variant).put("title", it.title)
                .put("at", it.at).put("zone", it.zone).put("notified", it.notified))
        }
        val target = file(context)
        try {
            val output = target.startWrite()
            try {
                output.write(saved.toString().toByteArray(Charsets.UTF_8))
                target.finishWrite(output)
            } catch (error: IOException) {
                target.failWrite(output)
                throw error
            }
        } catch (error: IOException) {
            throw IllegalStateException("Не удалось сохранить календарь", error)
        }
        entries = ordered
    }

    fun refresh(context: Context) {
        val notifications = context.getSystemService(NotificationManager::class.java)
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
                runCatching { store(context, entries.map { if (it.tag in tags) it.copy(notified = true) else it }) }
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
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PublicationSchedule.ALARM,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> PublicationSchedule.refresh(context)
        }
    }
}
