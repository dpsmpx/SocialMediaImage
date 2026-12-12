package com.dpsmpx.socialmediaimage

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun PublicationCalendarDialog(ready: Boolean, open: (PublicationReminder) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val entries = PublicationSchedule.entries
    var editing by remember { mutableStateOf<PublicationReminder?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val current = editing
    if (current != null) {
        PublicationReminderDialog(current.item, current.variant, current.title) { editing = null }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Календарь публикаций") },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (!PublicationSchedule.notificationsAllowed) {
                        Text("Разрешите уведомления, чтобы получить напоминания.")
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }) { Text("Настройки уведомлений") }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !PublicationSchedule.exactAllowed) {
                        Text("Android может показать напоминание позже. Для точного времени разрешите будильники.")
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                "package:${context.packageName}".toUri()))
                        }) { Text("Разрешить точные напоминания") }
                    }
                    if (entries.isEmpty()) Text("Откройте вариант материала и нажмите «Напомнить о публикации».")
                }
                items(entries, key = { it.tag }) { reminder ->
                    HorizontalDivider()
                    Text(reminder.title, style = MaterialTheme.typography.titleMedium)
                    Text("${reminder.item} · ${reminder.variant}", style = MaterialTheme.typography.bodySmall)
                    Text(Instant.ofEpochMilli(reminder.at).atZone(ZoneId.of(reminder.zone)).format(
                        DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm XXX")))
                    if (reminder.at <= System.currentTimeMillis()) Text("Назначенное время прошло")
                    TextButton(enabled = ready, onClick = { open(reminder) }) { Text("Открыть материал") }
                    Row {
                        TextButton(onClick = { editing = reminder }) { Text("Перенести") }
                        TextButton(onClick = {
                            try { PublicationSchedule.remove(context, reminder); error = null }
                            catch (e: IllegalStateException) { error = e.message }
                        }) { Text("Убрать") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}

@Composable
internal fun PublicationReminderDialog(item: String, variant: String, title: String, close: () -> Unit) {
    val context = LocalContext.current
    val reminder = PublicationSchedule.entries.firstOrNull { it.item == item && it.variant == variant }
    val zone = remember { reminder?.zone?.let(ZoneId::of) ?: ZoneId.systemDefault() }
    val initial = remember {
        val now = Instant.now()
        val next = reminder?.let { Instant.ofEpochMilli(it.at) }?.takeIf { it > now }
            ?: now.plusSeconds(3600)
        LocalDateTime.ofInstant(next, zone).withSecond(0).withNano(0)
    }
    var date by remember { mutableStateOf(initial.toLocalDate()) }
    var time by remember { mutableStateOf(initial.toLocalTime()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Напоминание о публикации") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title)
                Text(zone.id, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    DatePickerDialog(context, { _, year, month, day -> date = LocalDate.of(year, month + 1, day) },
                        date.year, date.monthValue - 1, date.dayOfMonth).show()
                }) { Text(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))) }
                OutlinedButton(onClick = {
                    TimePickerDialog(context, { _, hour, minute -> time = LocalTime.of(hour, minute) },
                        time.hour, time.minute, DateFormat.is24HourFormat(context)).show()
                }) { Text(time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = {
            try {
                val instant = publicationReminderTime(date.atTime(time), zone, System.currentTimeMillis())
                PublicationSchedule.save(context, PublicationReminder(item, variant, title, instant, zone.id))
                close()
            } catch (e: IllegalArgumentException) { error = e.message }
            catch (e: IllegalStateException) { error = e.message }
        }) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = close) { Text("Отмена") } },
    )
}
