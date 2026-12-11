package com.dpsmpx.socialmediaimage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import org.json.JSONObject

@Composable
internal fun BegetLoginDialog(close: () -> Unit, submit: (BegetLogin) -> Unit) {
    val context = LocalContext.current
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Доступ к API Beget") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Разрешите доступ к API в панели Beget и задайте отдельный пароль API.")
                TextButton(onClick = { openOfficialBeget(context) }) { Text("Открыть панель Beget") }
                OutlinedTextField(login, { login = it }, Modifier.fillMaxWidth(), label = { Text("Логин Beget") }, singleLine = true)
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Пароль API") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            }
        },
        confirmButton = { TextButton(
            enabled = login.isNotBlank() && password.isNotEmpty(),
            onClick = {
                val input = BegetLogin(login.trim(), password)
                password = ""
                submit(input)
            },
        ) { Text("Проверить и сохранить") } },
        dismissButton = { TextButton(onClick = close) { Text("Отмена") } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

@Composable
internal fun HostingStatusDialog(ui: StudioUi, close: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Состояние dpsmpx.com") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                ui.liveSite?.let { live ->
                    live.text("error").takeIf(String::isNotEmpty)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    live.text("http").takeIf(String::isNotEmpty)?.let { Text("Главная страница · HTTP $it") }
                    live.text("tls_expires").takeIf(String::isNotEmpty)?.let { Text("Сертификат HTTPS действует до ${it.take(10)}") }
                    val commit = live.text("commit")
                    if (commit.isNotEmpty()) {
                        Text("Опубликованный коммит ${commit.take(12)}")
                        live.text("built_at").takeIf(String::isNotEmpty)?.let { Text("Сборка · $it") }
                    } else if (live.optInt("http") == 200) Text("Сайт пока не публикует номер сборки")
                }
                TextButton(enabled = !ui.busy, onClick = { StudioModel.job("live_site", title = "Проверка рабочего сайта") }) {
                    Text("Проверить сайт")
                }
                HorizontalDivider()
                Text("Хостинг Beget", style = MaterialTheme.typography.titleMedium)
                if (ui.begetConfigured) {
                    ui.begetReport?.let { report ->
                        val domain = report.optJSONObject("domain")
                        val site = report.optJSONObject("site")
                        if (domain == null) Text("Домен dpsmpx.com отсутствует в списке аккаунта")
                        else {
                            domain.text("expires").takeIf(String::isNotEmpty)?.let { Text("Регистрация домена до $it") }
                            Text("Автопродление · " + flag(domain, "auto_renew"))
                            val registration = domain.text("registration")
                            if (registration.isNotEmpty()) Text("Регистратор · " + when (registration) {
                                "delegated" -> "домен делегирован"
                                "undelegated" -> "делегирование снято"
                                "not_active" -> "домен неактивен"
                                else -> registration
                            })
                        }
                        if (site == null) Text("Beget не вернул привязку домена к сайту")
                        else {
                            site.text("path").takeIf(String::isNotEmpty)?.let { Text("Каталог сайта · $it") }
                            site.text("php").takeIf(String::isNotEmpty)?.let { Text("PHP · $it") }
                            Text("SSL в панели · " + flag(site, "ssl"))
                        }
                    }
                    TextButton(enabled = !ui.busy, onClick = { StudioModel.job("beget_report", title = "Проверка хостинга Beget") }) {
                        Text("Обновить данные Beget")
                    }
                } else {
                    Text("Для данных аккаунта подключите API Beget в настройках.")
                }
                TextButton(onClick = { openOfficialBeget(context) }) { Text("Открыть панель Beget") }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}

private fun flag(value: JSONObject, field: String): String = when {
    value.isNull(field) -> "нет данных"
    value.optBoolean(field) -> "включено"
    else -> "выключено"
}
