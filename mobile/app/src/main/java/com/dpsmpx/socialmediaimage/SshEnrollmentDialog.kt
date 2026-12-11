package com.dpsmpx.socialmediaimage

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import org.json.JSONObject

@Composable
internal fun SshEnrollmentDialog(publicKey: String, busy: Boolean, error: String?, close: () -> Unit, confirm: (JSONObject) -> Unit) {
    val context = LocalContext.current
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var login by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    val parsedPort = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("Новый доступ по SSH") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text("Добавьте открытый ключ в SSH-доступ Beget. Отпечаток сервера возьмите из доверенного источника.")
                SelectionContainer { Text(publicKey) }
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Открытый ключ SSH", publicKey))
                }) { Text("Копировать открытый ключ") }
                TextButton(onClick = {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, "https://cp.beget.com/".toUri())) }
                    catch (_: android.content.ActivityNotFoundException) {
                        StudioModel.update { it.copy(error = "Откройте cp.beget.com в браузере") }
                    }
                }) { Text("Открыть панель Beget") }
                OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text("SSH-сервер") }, singleLine = true)
                OutlinedTextField(port, { port = it }, Modifier.fillMaxWidth(), label = { Text("Порт SSH") }, singleLine = true)
                OutlinedTextField(login, { login = it }, Modifier.fillMaxWidth(), label = { Text("Логин SSH") }, singleLine = true)
                OutlinedTextField(path, { path = it }, Modifier.fillMaxWidth(), label = { Text("Абсолютный путь public_html") }, singleLine = true)
                OutlinedTextField(fingerprint, { fingerprint = it }, Modifier.fillMaxWidth(), label = { Text("Отпечаток SHA256 сервера") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(
            enabled = !busy && parsedPort != null && host.isNotBlank() && login.isNotBlank() &&
                path.isNotBlank() && fingerprint.isNotBlank(),
            onClick = { confirm(JSONObject().put("host", host).put("port", parsedPort).put("user", login)
                .put("root", path).put("fingerprint", fingerprint)) },
        ) { Text("Проверить SSH") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Закрыть") } },
    )
}
