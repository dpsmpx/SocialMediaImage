package com.dpsmpx.socialmediaimage

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
fun PostDialog(post: JSONObject, ui: StudioUi) {
    var url by remember(post.text("sha")) { mutableStateOf("") }
    var confirmPublish by remember { mutableStateOf(false) }
    var editReminder by remember { mutableStateOf(false) }
    val data = JSONObject().put("item", post.text("item")).put("variant", post.text("variant"))
        .put("destination", post.text("destination")).put("destination_sha", post.text("destination_sha")).put("sha", post.text("sha"))
    fun close() { StudioModel.update { it.copy(post = null) } }
    AlertDialog(onDismissRequest = { if (!ui.busy) close() }, title = { Text(post.text("title", post.text("variant"))) },
        confirmButton = { TextButton(onClick = { close() }) { Text("Закрыть") } },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(post.text("platform") + " → " + post.text("destination"), style = MaterialTheme.typography.titleMedium)
                Text("Адресат: ${post.opt("target")} · аккаунт: ${post.opt("account")}", style = MaterialTheme.typography.bodySmall)
                Text("SHA256 ${post.text("sha")}", style = MaterialTheme.typography.bodySmall)
                SelectionContainer { Text(post.text("text")) }
                for (media in post.optJSONArray("media")?.objects().orEmpty()) Text("Медиа: ${media.text("name")} · ${media.optLong("bytes")} байт")
                for (i in 0 until (post.optJSONArray("errors")?.length() ?: 0)) Text(post.getJSONArray("errors").getString(i), color = MaterialTheme.colorScheme.error)
                Text("Одобрение: " + post.text("approval"))
                OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("prepare_variant", data, "Проверка и фиксация варианта") }) { Text("Проверить и подготовить") }
                if (post.text("approval") != "valid") Button(enabled = !ui.busy, onClick = { StudioModel.job("approve_variant", data, "Одобрение просмотренной версии") }) { Text("Одобряю эту версию") }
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
    if (editReminder) PublicationReminderDialog(post.text("item"), post.text("variant"), post.text("title", post.text("variant"))) { editReminder = false }
    if (confirmPublish) AlertDialog(onDismissRequest = { confirmPublish = false }, title = { Text("Опубликовать просмотренную версию?") },
        text = { Text("${post.text("item")} / ${post.text("variant")} → ${post.text("destination")}. Приложение сверит аккаунт, адресат, одобрение и журнал перед отправкой.") },
        confirmButton = { TextButton(onClick = { confirmPublish = false; StudioModel.job("publish_post", data, "Публикация одобренной версии") }) { Text("Опубликовать") } },
        dismissButton = { TextButton(onClick = { confirmPublish = false }) { Text("Отмена") } })
}
