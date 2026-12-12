package com.dpsmpx.socialmediaimage

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
internal fun SshEnrollmentDialog(publicKey: String, busy: Boolean, error: String?, close: () -> Unit, confirm: (JSONObject) -> Unit) {
    val context = LocalContext.current
    var enterConnection by rememberSaveable { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var login by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    val parsedPort = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    val keyboard = KeyboardOptions(autoCorrectEnabled = false)
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (enterConnection) "Данные SSH-подключения" else "Добавьте ключ приложения в Beget") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (enterConnection) {
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("В разделе FTP панели Beget указано имя сервера. Для SSH используйте логин основного аккаунта и порт 22.")
                    TextButton(onClick = { openOfficialBeget(context) }) { Text("Открыть панель Beget") }
                    OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text("SSH-сервер") },
                        singleLine = true, keyboardOptions = keyboard, enabled = !busy)
                    OutlinedTextField(port, { port = it }, Modifier.fillMaxWidth(), label = { Text("Порт SSH") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), enabled = !busy)
                    OutlinedTextField(login, { login = it }, Modifier.fillMaxWidth(), label = { Text("Логин основного аккаунта") },
                        singleLine = true, keyboardOptions = keyboard, enabled = !busy)
                    OutlinedTextField(fingerprint, { fingerprint = it }, Modifier.fillMaxWidth(), label = { Text("Отпечаток SHA256 сервера") },
                        supportingText = { Text("Запросите актуальный отпечаток для этого сервера у Beget. Вставьте значение целиком, начиная с SHA256:") },
                        singleLine = true, keyboardOptions = keyboard, enabled = !busy)
                    OutlinedTextField(path, { path = it }, Modifier.fillMaxWidth(), label = { Text("Путь к public_html") },
                        supportingText = { Text("Оставьте пустым, чтобы проверить стандартную папку dpsmpx.com/public_html. Для другой папки укажите полный путь на сервере.") },
                        singleLine = true, keyboardOptions = keyboard, enabled = !busy)
                } else {
                    Text("В панели Beget включите SSH на главной странице. Затем откройте «Файловый менеджер».")
                    Text("В домашней папке аккаунта откройте .ssh/authorized_keys и добавьте ключ отдельной строкой в конец. Сохраните имеющиеся ключи.")
                    Text("Если папки или файла нет, создайте их. Права для .ssh — 700, для authorized_keys — 600.")
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Открытый ключ SSH", publicKey))
                    }) { Text("Копировать открытый ключ") }
                    SelectionContainer { Text(publicKey, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = { openOfficialBeget(context) }) { Text("Открыть панель Beget") }
                }
            }
        },
        confirmButton = {
            if (enterConnection) TextButton(
                enabled = !busy && parsedPort != null && host.isNotBlank() && login.isNotBlank() && fingerprint.isNotBlank(),
                onClick = { confirm(JSONObject().put("host", host).put("port", parsedPort).put("user", login)
                    .put("root", path).put("fingerprint", fingerprint)) },
            ) { Text("Проверить SSH") }
            else TextButton(enabled = !busy, onClick = { enterConnection = true }) { Text("Ключ добавлен") }
        },
        dismissButton = {
            if (enterConnection) TextButton(enabled = !busy, onClick = { enterConnection = false }) { Text("Назад") }
            else TextButton(enabled = !busy, onClick = close) { Text("Закрыть") }
        },
    )
}
