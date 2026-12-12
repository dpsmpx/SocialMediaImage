package com.dpsmpx.socialmediaimage

import android.app.KeyguardManager
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity() {
    private var scheduleOpen by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scheduleOpen = savedInstanceState?.getBoolean("scheduleOpen") ?: (intent.action == PublicationSchedule.OPEN_CALENDAR)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { StudioScreen(scheduleOpen) { scheduleOpen = it } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == PublicationSchedule.OPEN_CALENDAR) scheduleOpen = true
    }

    override fun onResume() {
        super.onResume()
        PublicationSchedule.refresh(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("scheduleOpen", scheduleOpen)
    }
}

internal fun JSONObject.text(key: String, fallback: String = ""): String = if (isNull(key)) fallback else optString(key, fallback)
internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioScreen(scheduleOpen: Boolean, showSchedule: (Boolean) -> Unit) {
    val context = LocalContext.current
    val ui = StudioModel.ui
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var reconcile by remember { mutableStateOf<JSONObject?>(null) }
    var reconcileUrl by remember { mutableStateOf("") }
    var help by remember { mutableStateOf(false) }
    var manualConnection by rememberSaveable { mutableStateOf(false) }
    var revokeSite by remember { mutableStateOf(false) }
    var begetLogin by remember { mutableStateOf(false) }
    var begetRemove by remember { mutableStateOf(false) }
    var hostingStatus by remember { mutableStateOf(false) }
    var siteView by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.connected) { if (!ui.connected) siteView = null }
    var exportFile by remember { mutableStateOf<File?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val file = exportFile
        if (uri != null && file != null) StudioModel.job("save_export", JSONObject().put("name", file.name).put("uri", uri.toString()), "Сохранение пакета")
        exportFile = null
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) StudioModel.job("import", JSONObject().put("uri", uri.toString()), "Импорт проекта")
    }
    var pendingAccess by remember { mutableStateOf<Triple<String, JSONObject, String>?>(null) }
    var pendingBeget by remember { mutableStateOf<BegetLogin?>(null) }
    val authenticate = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pendingAccess
        val credentials = pendingBeget
        pendingAccess = null
        pendingBeget = null
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            if (request?.first == "connect_beget") credentials?.let(StudioModel::connectBeget)
            else request?.let { (command, data, title) ->
                if (command == "prepare_ssh") manualConnection = true
                StudioModel.job(command, data, title)
            }
        }
    }
    @Suppress("DEPRECATION") // Системный PIN/биометрия для временного доступа ключа Keystore, API 30+.
    fun authorize(command: String = "unlock", data: JSONObject = JSONObject(), title: String = "Разблокировка подключений"): Boolean {
        val manager = context.getSystemService(KeyguardManager::class.java)
        val intent = manager.createConfirmDeviceCredentialIntent("Подключения SocialMediaImage", "Доступ сохранится в памяти службы до её остановки")
        if (intent == null) {
            StudioModel.update { it.copy(error = "Установите PIN или пароль блокировки телефона") }
            return false
        }
        pendingAccess = Triple(command, data, title)
        authenticate.launch(intent)
        return true
    }
    val termuxAction = "Подключение через Termux"
    val termuxPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) authorize("enroll_termux", title = termuxAction)
        else StudioModel.update { it.copy(error = "Разрешите SocialMediaImage запуск команд Termux в настройках Android") }
    }
    fun launchTermuxSetup() {
        when {
            context.packageManager.getLaunchIntentForPackage(TermuxIntegration.PACKAGE) == null ->
                StudioModel.update { it.copy(error = "Установите Termux с поддержкой RUN_COMMAND") }
            ContextCompat.checkSelfPermission(context, TermuxIntegration.PERMISSION) != PackageManager.PERMISSION_GRANTED ->
                termuxPermission.launch(TermuxIntegration.PERMISSION)
            else -> authorize("enroll_termux", title = termuxAction)
        }
    }
    val accessImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) authorize("import_access", JSONObject().put("uri", uri.toString()), "Импорт подключений")
    }
    val markedImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) StudioModel.job("import_marked", JSONObject().put("uri", uri.toString()), "Проверка пакета с меткой")
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { PublicationSchedule.refresh(context) }
    LaunchedEffect(Unit) {
        if (!StudioModel.ui.busy && StudioModel.ui.status.length() == 0) StudioModel.job("initialize", title = "Открытие проекта")
        if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(ui.export) {
        ui.export?.let { file ->
            exportFile = file
            StudioModel.clearExport()
            save.launch(file.name)
        }
    }
    LaunchedEffect(ui.preview) {
        ui.preview?.let { url ->
            StudioModel.consumePreview()
            try { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
            catch (_: ActivityNotFoundException) { StudioModel.update { it.copy(error = "Установите браузер для полного предпросмотра") } }
        }
    }
    val ready = ui.status.optBoolean("ready") && !ui.busy
    Scaffold(
        topBar = { TopAppBar(title = { Text("SocialMediaImage") }) },
        bottomBar = {
            NavigationBar {
                listOf("Сайт", "Материалы", "Факты", "Настройки").forEachIndexed { index, title ->
                    NavigationBarItem(selected = index == tab, onClick = { tab = index }, icon = { Text(listOf("⌂", "☷", "✓", "⚙")[index]) }, label = { Text(title) })
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (ui.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(ui.action, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
            ui.error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            ui.message?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall) }
            when (tab) {
                0 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        TextButton(onClick = { context.startActivity(Intent(context, PublishedSiteActivity::class.java)) }) {
                            Text("Открыть опубликованный сайт")
                        }
                        TextButton(enabled = !ui.busy, onClick = {
                            hostingStatus = true
                            StudioModel.job("live_site", title = "Проверка рабочего сайта")
                        }) { Text("Состояние сайта и хостинга") }
                        Text("Локальный сайт", style = MaterialTheme.typography.headlineSmall)
                        Text("Предпросмотр всех страниц, сборки и полный пакет для внешней обработки.")
                        Button(enabled = ready, onClick = {
                            context.startActivity(Intent(context, SiteEditorActivity::class.java))
                        }) { Text("Редактировать сайт") }
                        OutlinedButton(enabled = ready && ui.connected, onClick = { StudioModel.job("download_site", title = "Скачивание и сверка полного сайта") }) { Text("Скачать сайт с хостинга") }
                        OutlinedButton(enabled = ready && ui.connected, onClick = {
                            siteView = "inbox"
                            StudioModel.job("site_inbox", title = "Чтение обращений")
                        }) { Text("Обращения с сайта") }
                        OutlinedButton(enabled = ready && ui.connected, onClick = {
                            siteView = "report"
                            StudioModel.job("site_report", title = "Чтение статистики")
                        }) { Text("Статистика сайта") }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = ready, onClick = { StudioModel.job("build", title = "Сборка предпросмотра") }) { Text("Собрать просмотр") }
                            OutlinedButton(enabled = ready, onClick = { StudioModel.job("build", JSONObject().put("mode", "production"), "Подготовка выпуска") }) { Text("Выпуск") }
                        }
                        if (ui.status.optBoolean("needs_recovery")) {
                            Text("Есть незавершённая выкладка. Подключите прежний SSH-профиль и восстановите её.", color = MaterialTheme.colorScheme.error)
                            Button(enabled = ready && ui.connected, onClick = { StudioModel.job("recover_site", title = "Восстановление незавершённой выкладки") }) { Text("Восстановить или завершить выпуск") }
                        }
                        OutlinedButton(enabled = ready && ui.connected, onClick = { markedImport.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("Импортировать выпуск с меткой") }
                        OutlinedButton(enabled = !ui.busy, onClick = { load.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("Импортировать пакет") }
                    }
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text("Последний опубликованный", style = MaterialTheme.typography.titleMedium)
                                val last = ui.status.text("last_release")
                                Text(if (last.isEmpty()) "На устройстве ещё нет подтверждённого выпуска" else ui.status.text("last_published_at", "Дата выпуска неизвестна"))
                                if (last.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(enabled = ready, onClick = { StudioModel.job("preview", JSONObject().put("id", last), "Открытие выпуска") }) { Text("В браузере") }
                                    OutlinedButton(enabled = ready, onClick = { StudioModel.job("export", title = "Экспорт опубликованного сайта") }) { Text("Скачать всё") }
                                }
                            }
                        }
                    }
                    items(ui.status.optJSONArray("releases")?.objects().orEmpty()) { release ->
                        ReleaseCard(release, ready)
                    }
                }
                1 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item {
                        Text("Материалы", style = MaterialTheme.typography.headlineSmall)
                        Text("Просматривайте и проверяйте материалы. Изменения можно импортировать пакетом или внести через файловый менеджер.")
                        Button(enabled = ready, onClick = { StudioModel.job("check", title = "Проверка материалов и фактов") }) { Text("Проверить всё") }
                        OutlinedButton(onClick = { showSchedule(true) }) { Text("Календарь публикаций") }
                    }
                    items(ui.materials.objects()) { item ->
                        Card {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.text("id"), style = MaterialTheme.typography.titleMedium)
                                for (v in item.optJSONArray("variants")?.objects().orEmpty()) {
                                    TextButton(enabled = ready, onClick = { StudioModel.job("post_detail", JSONObject().put("item", item.text("id")).put("variant", v.text("id")), "Просмотр публикации") }) { Text(v.text("id") + " · " + v.text("title")) }
                                    Text("Одобрение: " + when (v.text("approval")) { "valid" -> "версия подтверждена"; "invalid" -> "материал изменён"; else -> "ожидается" }, style = MaterialTheme.typography.bodySmall)
                                }
                                OutlinedButton(enabled = ready, onClick = { StudioModel.job("check", JSONObject().put("item", item.text("id")), "Проверка материала") }) { Text("Проверить факты") }
                            }
                        }
                    }
                    item { Text("Журнал публикаций", style = MaterialTheme.typography.titleLarge) }
                    items(ui.publications.objects()) { publication ->
                        Text(publication.text("item") + " / " + publication.text("variant") + " · " + publication.text("state"))
                        if (publication.text("state") in setOf("PUBLISHING", "UNKNOWN")) TextButton(onClick = { reconcile = publication; reconcileUrl = "" }) { Text("Сверить неопределённый результат") }
                        publication.text("remote_url").takeIf { it.startsWith("https://") }?.let { url ->
                            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }) { Text("Открыть публикацию") }
                        }
                    }
                    items(ui.findings.optJSONArray("findings")?.objects().orEmpty()) { finding ->
                        Text(finding.text("message"), color = if (finding.text("level") == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    }
                }
                2 -> FactsScreen(ui)
                else -> Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Подключения", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = { help = true }) { Text("Формат профиля и порядок выпуска") }
                    Text(if (ui.connected) "Служба авторизована. Остановка сбросит доступ." else "Для подключения нужен PIN телефона. Профили не входят в рабочую папку и экспорт.")
                    OutlinedButton(enabled = !ui.busy, onClick = { accessImport.launch(arrayOf("application/json", "application/octet-stream")) }) { Text("Импортировать подключения") }
                    if (!ui.connected) Button(enabled = !ui.busy, onClick = { authorize() }) { Text("Разблокировать подключения") }
                    OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("forget_access", title = "Удаление доступов") }) { Text("Удалить сохранённые доступы") }
                    Text("Сайт и Termux", style = MaterialTheme.typography.titleLarge)
                    if (ui.sshConfigured) Text("SSH-профиль хостинга сохранён")
                    Button(enabled = ready, onClick = { launchTermuxSetup() }) { Text("Найти подключение в Termux") }
                    if (ui.busy && ui.action == termuxAction) {
                        Text("Подтвердите добавление ключа в открывшемся Termux. Если окно не открылось, проверьте уведомления Termux.")
                        TextButton(onClick = {
                            context.startService(Intent(context, StudioService::class.java).putExtra("command", "cancel_termux"))
                        }) { Text("Отменить подключение") }
                    }
                    Text("Для запуска команд включите allow-external-apps в Termux и разрешите доступ в Android.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(enabled = ready, onClick = {
                        authorize("prepare_ssh", title = "Подготовка открытого ключа SSH")
                    }) { Text("Настроить новый SSH-доступ") }
                    if (ui.sshConfigured) {
                        val siteStatus = when {
                            ui.sitePending -> "Ключ сайта ожидает проверки по HTTPS"
                            ui.siteConfigured -> "Доступ к обращениям и статистике сохранён"
                            else -> "Для обращений и статистики можно создать отдельный ключ HTTPS"
                        }
                        Text(siteStatus)
                        OutlinedButton(enabled = ready, onClick = { authorize("register_site_key", title = "Регистрация ключа сайта") }) {
                            Text(if (ui.sitePending || ui.siteRevocable) "Повторить регистрацию ключа сайта" else "Создать доступ к сайту")
                        }
                        if (ui.sitePending || ui.siteConfigured) TextButton(enabled = ready, onClick = {
                            authorize("verify_site_key", title = "Проверка HTTPS-доступа")
                        }) { Text("Проверить доступ к сайту") }
                        if (ui.siteRevocable) TextButton(enabled = ready, onClick = { revokeSite = true }) { Text("Отозвать ключ сайта") }
                    }
                    Text("Хостинг Beget", style = MaterialTheme.typography.titleLarge)
                    Text("Для обновления сайта настройте SSH в разделе «Сайт и Termux».", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { openOfficialBeget(context) }) { Text("Открыть панель Beget") }
                    OutlinedButton(enabled = !ui.busy, onClick = { begetLogin = true }) {
                        Text(if (ui.begetConfigured) "Заменить пароль API Beget" else "Подключить API Beget")
                    }
                    if (ui.begetConfigured) TextButton(enabled = !ui.busy, onClick = { begetRemove = true }) {
                        Text("Удалить доступ к API Beget")
                    }
                    Text("GitHub", style = MaterialTheme.typography.titleLarge)
                    Text("Получение сохраняет конфликтующие копии. Отправка создаёт черновой PR; после просмотра подтвердите слияние на GitHub.")
                    OutlinedButton(enabled = ready && ui.connected, onClick = { StudioModel.job("sync_preview", title = "Сравнение локальной копии и GitHub") }) { Text("Сравнить с GitHub") }
                    val syncId = ui.sync.text("id")
                    if (syncId.isNotEmpty()) {
                        Text("Коммит ${ui.sync.text("head").take(12)} · конфликтов: ${ui.sync.optInt("conflicts")}")
                        for (change in ui.sync.optJSONArray("changes")?.objects().orEmpty().take(100)) Text(change.text("kind") + " · " + change.text("path"), style = MaterialTheme.typography.bodySmall)
                        Button(enabled = ready && ui.connected, onClick = { StudioModel.job("sync_pull", JSONObject().put("id", syncId), "Получение материалов GitHub") }) { Text("Получить, сохраняя конфликты") }
                        OutlinedButton(enabled = ready && ui.connected, onClick = { StudioModel.job("sync_push", JSONObject().put("id", syncId), "Отправка в отдельный черновой PR") }) { Text("Отправить в черновой PR") }
                    }
                    ui.draftUrl?.let { url -> TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }) { Text("Просмотреть PR на GitHub") } }
                    Text("Рабочее хранилище", style = MaterialTheme.typography.headlineSmall)
                    Text("Рабочий проект доступен для правки. Сборки и выпуски открываются только для чтения. Доступы к аккаунтам в эту папку не входят.")
                    Button(onClick = { openStorage(context) }) { Text("Открыть файловый менеджер") }
                    OutlinedButton(onClick = { openStorage(context, true) }) { Text("Выбрать папку через Android") }
                    OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("refresh", title = "Обновление рабочей копии") }) { Text("Перечитать файлы") }
                    OutlinedButton(onClick = { context.startService(Intent(context, StudioService::class.java).putExtra("command", "stop")) }) { Text("Остановить службу") }
                    Text("Версия ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (hostingStatus) HostingStatusDialog(ui) { hostingStatus = false }
    if (begetLogin) BegetLoginDialog(
        close = { begetLogin = false },
        submit = {
            begetLogin = false
            pendingBeget = it
            if (!authorize("connect_beget", title = "Подключение API Beget")) pendingBeget = null
        },
    )
    if (begetRemove) AlertDialog(
        onDismissRequest = { begetRemove = false },
        title = { Text("Удалить доступ к API Beget?") },
        text = { Text("Приложение удалит сохранённый пароль API с этого устройства.") },
        confirmButton = { TextButton(onClick = {
            begetRemove = false
            authorize("forget_beget", title = "Удаление пароля API Beget")
        }) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = { begetRemove = false }) { Text("Отмена") } },
    )
    LaunchedEffect(ui.sshConfigured, ui.enrollmentPublicKey) {
        if (ui.sshConfigured && ui.enrollmentPublicKey == null) manualConnection = false
    }
    if (manualConnection) ui.enrollmentPublicKey?.let { key ->
        SshEnrollmentDialog(key, ui.busy, ui.error, { manualConnection = false }) {
            authorize("confirm_ssh", it, "Проверка нового SSH-подключения")
        }
    }
    if (revokeSite) AlertDialog(
        onDismissRequest = { revokeSite = false },
        title = { Text("Отозвать ключ сайта?") },
        text = { Text("Доступ этого приложения к статистике и обращениям будет отозван на сервере.") },
        confirmButton = { TextButton(onClick = {
            revokeSite = false
            authorize("revoke_site_key", title = "Отзыв ключа сайта")
        }) { Text("Отозвать") } },
        dismissButton = { TextButton(onClick = { revokeSite = false }) { Text("Отмена") } },
    )
    if (help) AlertDialog(onDismissRequest = { help = false }, title = { Text("Подключение и выпуск") }, confirmButton = { TextButton(onClick = { help = false }) { Text("Понятно") } },
        text = { SelectionContainer { Text("""Импортируйте JSON smi-access/v1. Все разделы необязательны; заполните нужные:
{"schema":"smi-access/v1","github":{"repository":"dpsmpx/SocialMediaImage","token":""},"ssh":{"host":"","port":22,"user":"","root":"/home/account/site/public_html","private_key":"","passphrase":"","known_hosts":""},"mark_key":"","site":{"token":""},"credentials":{"CS_PROD_TELEGRAM_BOT_TOKEN":""},"destinations":{"tg-devlog":{"status":"active","account":{"id":""},"target":{"id":""}}}}

Можно подключиться через «Сайт и Termux». Для ручного импорта возьмите ключ и known_hosts из своих файлов Termux. mark_key — 64 hex-знака существующего ключа метки. Профиль шифруется Keystore, требует PIN и не выдаётся файловым менеджерам.

Выпуск: соберите production → экспортируйте пакет метки → распакуйте в домашней папке Termux → python run-termux.py → импортируйте marked ZIP → откройте в браузере → сравните с хостингом → подтвердите точный выпуск.

Глубокий анализ Git: «Факты → Полная история через Termux», затем python collect-termux.py. Импортируйте updated-sources.zip обратно и проверьте факты.

GitHub получает черновики в отдельном PR. Для соцсетей канон должен быть сохранён в Git; получите актуальную основную ветку после слияния. VK/YouTube/Discord/GitHub/TikTok используют существующий ручной путь с пакетом и записью ссылки.""", Modifier.verticalScroll(rememberScrollState())) } })
    ui.post?.let { PostDialog(it, ui) }
    if (scheduleOpen) PublicationCalendarDialog(ready, open = { reminder ->
        showSchedule(false)
        tab = 1
        StudioModel.job("post_detail", JSONObject().put("item", reminder.item).put("variant", reminder.variant), "Просмотр публикации")
    }, close = { showSchedule(false) })
    siteView?.let { view ->
        if (ui.connected) SiteVisitorDialog(view, ui) {
            siteView = null
            StudioModel.update { it.copy(inbox = null, siteReport = null) }
        }
    }
    reconcile?.let { record ->
        AlertDialog(onDismissRequest = { reconcile = null }, title = { Text("Проверьте публикацию на площадке") },
            text = { Column {
                Text("${record.text("item")} / ${record.text("variant")}. Повторная отправка заблокирована до сверки.")
                OutlinedTextField(value = reconcileUrl, onValueChange = { reconcileUrl = it }, label = { Text("Ссылка на найденную публикацию") })
            } }, confirmButton = { TextButton(enabled = !ui.busy && reconcileUrl.isNotBlank(), onClick = {
                StudioModel.job("reconcile_post", JSONObject().put("publication", record.text("id")).put("exists", true).put("url", reconcileUrl), "Сверка результата")
                reconcile = null
            }) { Text("Найдена по этой ссылке") } }, dismissButton = { TextButton(enabled = !ui.busy, onClick = {
                StudioModel.job("reconcile_post", JSONObject().put("publication", record.text("id")).put("exists", false), "Подтверждение отсутствия публикации")
                reconcile = null
            }) { Text("Проверено: публикации нет") } })
    }
    ui.releasePlan?.let { plan ->
        val candidate = plan.getJSONObject("candidate")
        val changes = plan.getJSONObject("changes")
        AlertDialog(onDismissRequest = { StudioModel.update { it.copy(releasePlan = null) } }, title = { Text("Подтвердить выкладку сайта?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(plan.text("target"))
                Text("Добавить: ${changes.optInt("added")}; изменить: ${changes.optInt("changed")}; убрать: ${changes.optInt("removed")}")
                Text("Страниц: ${candidate.optInt("pages")}. Версия: ${candidate.text("id")}")
                Text("Файлы сначала загружаются отдельно и сверяются. Прежняя копия хранится до подтверждения результата. .well-known сохраняется.")
                for (change in changes.optJSONArray("paths")?.objects().orEmpty().take(100)) Text(change.text("kind") + " · " + change.text("path"), style = MaterialTheme.typography.bodySmall)
                Text("Отпечаток: ${candidate.text("approval")}", style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(enabled = !ui.busy, onClick = { StudioModel.job("publish_site", JSONObject().put("approval", candidate.text("approval")), "Выкладка и полная сверка сайта") }) { Text("Выложить эту версию") } },
            dismissButton = { TextButton(onClick = { StudioModel.update { it.copy(releasePlan = null) } }) { Text("Отмена") } })
    }
    selected?.let { v ->
        AlertDialog(onDismissRequest = { selected = null }, confirmButton = { TextButton(onClick = { selected = null }) { Text("Закрыть") } },
            title = { Text(v.text("title", v.text("id"))) },
            text = { SelectionContainer { Text(v.text("text"), Modifier.verticalScroll(rememberScrollState())) } })
    }
}

@Composable
private fun SiteVisitorDialog(view: String, ui: StudioUi, close: () -> Unit) {
    val inbox = view == "inbox"
    val page = ui.siteReport?.text("page").orEmpty()
    val visitor = ui.siteReport?.text("visitor").orEmpty()
    var visitorsOpen by remember { mutableStateOf(false) }
    fun report(path: String = "", visitorId: String = "") {
        val data = JSONObject()
        if (path.isNotEmpty()) data.put("page", path)
        if (visitorId.isNotEmpty()) data.put("visitor", visitorId)
        StudioModel.job("site_report", data, "Чтение статистики")
    }
    AlertDialog(
        onDismissRequest = { if (!ui.busy) close() },
        title = { Text(if (inbox) "Обращения с сайта" else "Статистика сайта") },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ui.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                ui.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
                if (inbox) {
                    val messages = ui.inbox?.optJSONArray("messages")?.objects()
                    if (messages?.isEmpty() == true) item { Text("Обращений пока нет") }
                    items(messages.orEmpty()) { message ->
                        val date = java.time.Instant.ofEpochSecond(message.optLong("created"))
                            .atZone(java.time.ZoneId.systemDefault())
                            .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))
                        val delivery = if (message.text("delivery") == "sent") "Доставлено в Telegram" else "Ожидает Telegram"
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("$date · $delivery", style = MaterialTheme.typography.labelMedium)
                            SelectionContainer { Text(message.text("content")) }
                        }
                    }
                    ui.inbox?.text("before")?.takeIf { it.isNotEmpty() }?.let { before ->
                        item { TextButton(enabled = !ui.busy, onClick = {
                            StudioModel.job("site_inbox", JSONObject().put("before", before), "Чтение старых обращений")
                        }) { Text("Показать более ранние") } }
                    }
                } else if (page.isEmpty()) {
                    val pages = ui.siteReport?.optJSONArray("pages") ?: JSONArray()
                    items((0 until pages.length()).mapNotNull { pages.optString(it).takeIf(String::isNotEmpty) }) { path ->
                        TextButton(enabled = !ui.busy, onClick = { report(path) }) { Text(path) }
                    }
                } else {
                    val totals = ui.siteReport?.optJSONObject("totals")
                    val rows = ui.siteReport?.optJSONArray("hours")?.objects().orEmpty()
                    val sections = ui.siteReport?.optJSONArray("sections")?.objects().orEmpty()
                    val recent = ui.siteReport?.optJSONArray("recent")?.objects().orEmpty()
                    item {
                        TextButton(enabled = !ui.busy, onClick = { report() }) { Text("Все страницы") }
                        Text(page)
                        Text("Посетителей сайта " + (totals?.optLong("visitors") ?: 0))
                        Text("Просмотр этой страницы " + duration(totals?.optLong("milliseconds") ?: 0))
                        Text("Последние 7 дней, UTC", style = MaterialTheme.typography.labelMedium)
                        if (recent.isNotEmpty()) Box {
                            TextButton(enabled = !ui.busy, onClick = { visitorsOpen = true }) {
                                Text(if (visitor.isEmpty()) "Все посетители" else "Посетитель " + visitor.take(8))
                            }
                            DropdownMenu(expanded = visitorsOpen, onDismissRequest = { visitorsOpen = false }) {
                                DropdownMenuItem(text = { Text("Все посетители") }, onClick = {
                                    visitorsOpen = false
                                    report(page)
                                })
                                for (entry in recent) DropdownMenuItem(
                                    text = { Text(entry.text("visitor").take(8) + " · " + entry.text("first_hour")) },
                                    onClick = {
                                        visitorsOpen = false
                                        report(page, entry.text("visitor"))
                                    },
                                )
                            }
                        }
                    }
                    if (rows.isEmpty()) item { Text("За этот период просмотров нет") }
                    if (sections.isNotEmpty()) item { Text("Больше всего времени", style = MaterialTheme.typography.titleSmall) }
                    items(sections) { section ->
                        Text(section.text("section") + " · " + duration(section.optLong("milliseconds")))
                    }
                    if (rows.isNotEmpty()) item { Text("Просмотры по часам", style = MaterialTheme.typography.titleSmall) }
                    items(rows) { row ->
                        Column {
                            Text(row.text("section"), style = MaterialTheme.typography.titleSmall)
                            val hour = row.text("hour").replace("T", " ").removeSuffix("Z")
                            Text("$hour · " + duration(row.optLong("milliseconds")) + " · " + row.optInt("visitors") + " посет.")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !ui.busy, onClick = close) { Text("Закрыть") } },
        dismissButton = { TextButton(enabled = !ui.busy, onClick = {
            if (inbox) StudioModel.job("site_inbox", title = "Чтение обращений") else report(page, visitor)
        }) { Text("Обновить") } },
    )
}

private fun duration(millis: Long): String {
    val seconds = millis / 1000
    return "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
}

@Composable
private fun ReleaseCard(release: JSONObject, enabled: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val id = release.text("id")
            Text(when (release.text("mode")) { "production" -> "Подготовленный выпуск"; "downloaded" -> "Копия хостинга"; else -> "Предпросмотр" }, style = MaterialTheme.typography.titleMedium)
            Text(release.text("created_at") + " · страниц: " + release.optInt("pages"), style = MaterialTheme.typography.bodySmall)
            if (release.has("source_matched") && !release.optBoolean("source_matched")) Text("Файлы сайта получены с сервера. Соответствие приложенных исходников этому сайту не подтверждено.", style = MaterialTheme.typography.bodySmall)
            val errors = release.optJSONArray("errors")?.length() ?: 0
            val checks = release.optJSONObject("validation")?.optInt("errors") ?: 0
            if (errors + checks > 0) Text("Замечаний, препятствующих выпуску: ${errors + checks}", color = MaterialTheme.colorScheme.error)
            if (release.text("mode") == "production") {
                if (!release.optBoolean("marked")) OutlinedButton(enabled = enabled, onClick = {
                    StudioModel.job("export", JSONObject().put("id", id).put("termux", true), "Пакет метки для Termux")
                }) { Text("Подготовить метку в Termux") }
                else Button(enabled = enabled && StudioModel.ui.connected && !StudioModel.ui.status.optBoolean("needs_recovery"), onClick = {
                    StudioModel.job("release_plan", JSONObject().put("id", id), "Сравнение выпуска с хостингом")
                }) { Text("Сравнить и выложить") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = enabled, onClick = { StudioModel.job("preview", JSONObject().put("id", id), "Открытие локального сайта") }) { Text("В браузере") }
                OutlinedButton(enabled = enabled, onClick = { StudioModel.job("export", JSONObject().put("id", id), "Подготовка полного пакета") }) { Text("Скачать всё") }
            }
        }
    }
}

@Composable
private fun FactsScreen(ui: StudioUi) {
    var query by rememberSaveable { mutableStateOf("") }
    val values = ui.facts.objects().filter { query.isBlank() || it.toString().contains(query, ignoreCase = true) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Проверяемые факты", style = MaterialTheme.typography.headlineSmall)
            OutlinedButton(enabled = !ui.busy, onClick = { StudioModel.job("analysis_bundle", title = "Пакет полного анализа для Termux") }) { Text("Полная история через Termux") }
            OutlinedButton(enabled = ui.connected && !ui.busy, onClick = { StudioModel.job("collect_sources", title = "Сбор актуальных сведений репозиториев") }) { Text("Обновить источники GitHub") }
            Text("Сведения API отделены от утверждённых фактов; полная история и измерения собираются существующим конвейером в Termux.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Поиск по фактам и источникам") }, modifier = Modifier.fillMaxWidth())
        }
        items(ui.sources.objects()) { source ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text(source.text("key"), style = MaterialTheme.typography.titleMedium)
                Text(if (source.text("access") == "available") "Срез ${source.text("head").take(12)} · ${source.text("checked_at")}" else "UNKNOWN / AUTH REQUIRED · ${source.text("checked_at")}")
                Text(source.text("evidence", source.text("source")), style = MaterialTheme.typography.bodySmall)
            } }
        }
        items(values) { fact ->
            Card(Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(fact.text("id") + " · " + fact.text("class"), style = MaterialTheme.typography.titleMedium)
                        Text(fact.text("statement", fact.text("claim", fact.text("text", fact.text("value")))))
                        Text("Источники: ${fact.opt("evidence")}", style = MaterialTheme.typography.bodySmall)
                        if (fact.optBoolean("expired")) Text("Нужна повторная проверка · ${fact.text("recheck_by")}", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun openStorage(context: android.content.Context, picker: Boolean = false) {
    val authority = context.packageName + ".documents"
    val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
    val document = DocumentsContract.buildDocumentUriUsingTree(tree, "root")
    val intent = if (picker) Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, document)
    else Intent(Intent.ACTION_VIEW).setDataAndType(document, DocumentsContract.Document.MIME_TYPE_DIR)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    try { context.startActivity(if (picker) intent else Intent.createChooser(intent, "Открыть хранилище")) }
    catch (_: ActivityNotFoundException) {
        if (!picker) openStorage(context, true)
        else StudioModel.update { it.copy(error = "Системный выбор документов недоступен") }
    }
}
