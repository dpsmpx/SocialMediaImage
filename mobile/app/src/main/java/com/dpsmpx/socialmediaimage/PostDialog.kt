package com.dpsmpx.socialmediaimage

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

internal fun materialVariantLabel(variant: JSONObject): String {
    val platformId = variant.text("platform")
    val languageId = variant.text("lang")
    val platform = when (platformId) {
        "website" -> "Сайт"
        "telegram" -> "Telegram"
        "vk" -> "ВКонтакте"
        "github" -> "GitHub"
        "youtube" -> "YouTube"
        "discord" -> "Discord"
        "tiktok" -> "TikTok"
        else -> platformId
    }
    val language = when (languageId) { "ru" -> "русский"; "en" -> "английский"; else -> languageId }
    val id = variant.text("variant", variant.text("id"))
    val label = "$platform · $language"
    return if (id.isEmpty() || id == "$platformId.$languageId") label else "$label · $id"
}

internal fun materialApprovalLabel(variant: JSONObject): String {
    if ((variant.optJSONArray("stale")?.length() ?: 0) > 0) return "Требуется повторная проверка"
    return when (variant.text("approval")) {
        "valid" -> "Версия одобрена"
        "invalid" -> "Версия изменена после одобрения"
        else -> "Ожидает одобрения"
    }
}

@Composable
fun PostDialog(post: JSONObject, ui: StudioUi) {
    var url by remember(post.text("sha")) { mutableStateOf("") }
    var confirmPublish by remember { mutableStateOf(false) }
    var editReminder by remember { mutableStateOf(false) }
    val errors = post.optJSONArray("errors") ?: JSONArray()
    val stale = post.optJSONArray("stale") ?: JSONArray()
    val readyToApprove = !ui.busy && post.text("status") == "ready" &&
        errors.length() == 0 && stale.length() == 0
    val data = JSONObject().put("item", post.text("item")).put("variant", post.text("variant"))
        .put("destination", post.text("destination")).put("destination_sha", post.text("destination_sha")).put("sha", post.text("sha"))
    fun close() { StudioModel.update { it.copy(post = null) } }
    AlertDialog(onDismissRequest = { if (!ui.busy) close() }, title = { Text(post.text("title", post.text("item_title", post.text("variant")))) },
        confirmButton = { TextButton(onClick = { close() }) { Text("Закрыть") } },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${post.text("item")} · ${materialVariantLabel(post)}", style = MaterialTheme.typography.bodySmall)
                Text(materialApprovalLabel(post), style = MaterialTheme.typography.titleMedium)
                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                ui.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (post.text("platform") == "website") {
                    OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("review_variant", data, "Сборка страницы для проверки") }) { Text("Открыть страницу для проверки") }
                } else {
                    Text("Адресат ${post.text("destination")} · ${post.opt("target")} · аккаунт ${post.opt("account")}", style = MaterialTheme.typography.bodySmall)
                }
                SelectionContainer { Text(post.text("text")) }
                for (media in post.optJSONArray("media")?.objects().orEmpty()) Text("Медиа: ${media.text("name")} · ${media.optLong("bytes")} байт")
                Text("SHA256 ${post.text("sha")}", style = MaterialTheme.typography.bodySmall)
                for (i in 0 until errors.length()) Text(errors.getString(i), color = MaterialTheme.colorScheme.error)
                for (i in 0 until stale.length()) Text(stale.getString(i), color = MaterialTheme.colorScheme.error)
                OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("prepare_variant", data, "Проверка и фиксация варианта") }) { Text("Проверить и подготовить") }
                if (post.text("approval") != "valid") Button(enabled = readyToApprove, onClick = { StudioModel.job("approve_variant", data, "Одобрение просмотренной версии") }) { Text("Одобряю эту версию") }
                OutlinedButton(enabled = !ui.busy && post.text("approval") == "valid", onClick = { StudioModel.job("export_post", data, "Пакет публикации") }) { Text("Скачать пакет для площадки") }
                OutlinedButton(enabled = !ui.busy, onClick = { editReminder = true }) { Text("Напомнить о публикации") }
                if (post.optBoolean("automated") && post.text("platform") != "website") {
                    Button(enabled = !ui.busy && ui.connected && post.text("approval") == "valid", onClick = { confirmPublish = true }) { Text("Опубликовать") }
                } else if (post.text("platform") != "website") {
                    Text("Разместите пакет через официальное приложение площадки, затем укажите адрес результата.")
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("HTTPS-ссылка на публикацию") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Button(enabled = !ui.busy && url.isNotBlank() && post.text("approval") == "valid", onClick = {
                        StudioModel.job("record_manual", JSONObject(data.toString()).put("url", url), "Запись ручной публикации")
                    }) { Text("Подтверждаю размещение по ссылке") }
                }
            }
        })
    if (editReminder) PublicationReminderDialog(post.text("item"), post.text("variant"), post.text("title", post.text("item_title", post.text("variant")))) { editReminder = false }
    if (confirmPublish) AlertDialog(onDismissRequest = { confirmPublish = false }, title = { Text("Опубликовать просмотренную версию?") },
        text = { Text("${post.text("item")} / ${post.text("variant")} → ${post.text("destination")}. Приложение сверит аккаунт, адресат, одобрение и журнал перед отправкой.") },
        confirmButton = { TextButton(onClick = { confirmPublish = false; StudioModel.job("publish_post", data, "Публикация одобренной версии") }) { Text("Опубликовать") } },
        dismissButton = { TextButton(onClick = { confirmPublish = false }) { Text("Отмена") } })
}
