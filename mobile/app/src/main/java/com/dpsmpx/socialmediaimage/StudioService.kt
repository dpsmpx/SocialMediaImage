package com.dpsmpx.socialmediaimage

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Ручные операции и локальный просмотр живут при уходе в браузер; после остановки доступ сброшен. */
class StudioService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private var preview: PreviewServer? = null
    private lateinit var engine: ContentEngine
    private var access: JSONObject? = null
    private val lifetime = java.util.concurrent.atomic.AtomicBoolean(true)
    @Volatile private var hosting: Hosting? = null
    @Volatile private var termux: TermuxExchange? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        engine = ContentEngine(this)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("operations", "Работа с сайтом", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("results", "Результаты публикаций", NotificationManager.IMPORTANCE_DEFAULT))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = intent?.getStringExtra("command") ?: return START_NOT_STICKY
        val payload = intent.getStringExtra("payload") ?: "{}"
        foreground(command == "preview" || command == "review_variant" || preview != null || access != null)
        if (command == "stop") { stopSelf(); return START_NOT_STICKY }
        if (command == "cancel_termux") { termux?.close(); return START_NOT_STICKY }
        worker.execute {
            try {
                val data = JSONObject(payload)
                when (command) {
                    "analysis_bundle" -> {
                        val release = engine.call("build")
                        val result = engine.call("export", JSONObject().put("id", release.getString("id")).put("termux", true))
                        StudioModel.update { it.copy(export = File(result.getString("file")), message = "Полный пакет и сценарии анализа подготовлены") }
                    }
                    "post_detail" -> {
                        val detail = postDetail(data)
                        StudioModel.update { it.copy(post = detail) }
                    }
                    "prepare_variant", "approve_variant", "export_post", "record_manual", "reconcile_post" -> {
                        val result = engine.call(command, data)
                        if (command == "export_post") StudioModel.update { it.copy(export = File(result.getString("file"))) }
                        else if (command == "reconcile_post") StudioModel.update { it.copy(message = "Сверка: ${result.optString("status")}") }
                        else {
                            val detail = postDetail(data)
                            StudioModel.update { it.copy(post = detail, message = if (command == "record_manual") "Записан итог: ${result.optString("status")}" else "Версия проверена и сохранена") }
                        }
                    }
                    "publish_post" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте подключения")
                        val result = JSONObject(engine.connected(command, data, profile, lifetime))
                        val message = result.optString("status") + " · " + result.optJSONArray("notes")?.toString().orEmpty()
                        StudioModel.update { it.copy(message = message) }
                        resultNotification("Результат публикации", message.take(200))
                    }
                    "unlock" -> {
                        showAccess(AccessVault(this).load(), "Доступ разрешён работающей службе до её остановки")
                    }
                    "import_access" -> {
                        val uri = data.getString("uri").toUri()
                        val bytes = contentResolver.openInputStream(uri)!!.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val n = input.read(buffer); if (n < 0) break
                                require(out.size() + n <= AccessVault.LIMIT) { "Профиль больше 2 МБ" }
                                out.write(buffer, 0, n)
                            }
                            out.toByteArray()
                        }
                        try {
                            val imported = JSONObject(bytes.toString(Charsets.UTF_8))
                            require(imported.optString("schema") == "smi-access/v1") { "Нужен профиль smi-access/v1" }
                            AccessVault(this).save(imported)
                            showAccess(imported, "Профиль импортирован в защищённое хранилище")
                        } finally { bytes.fill(0) }
                    }
                    "forget_access" -> {
                        access = null; AccessVault(this).delete()
                        StudioModel.update { resetAccess(it).copy(message = "Сохранённые доступы удалены") }
                    }
                    "live_site" -> {
                        val result = engine.call(command, data)
                        StudioModel.update { it.copy(liveSite = result) }
                    }
                    "connect_beget" -> {
                        val input = StudioModel.takeBegetLogin() ?: throw IllegalStateException("Введите доступ к API Beget снова")
                        val profile = editableAccess()
                        val candidate = JSONObject().put("beget", JSONObject()
                            .put("login", input.login).put("password", input.password))
                        val report = JSONObject(engine.connected("beget_report", data, candidate, lifetime))
                        profile.put("beget", candidate.getJSONObject("beget"))
                        persistAccess(profile, "API Beget подключён")
                        StudioModel.update { it.copy(begetReport = report) }
                    }
                    "beget_report" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте подключения")
                        StudioModel.update { it.copy(begetReport = null) }
                        val report = JSONObject(engine.connected(command, data, profile, lifetime))
                        if (lifetime.get()) StudioModel.update { it.copy(begetReport = report) }
                    }
                    "forget_beget" -> {
                        val profile = editableAccess()
                        profile.remove("beget")
                        persistAccess(profile, "Пароль API Beget удалён из приложения")
                    }
                    "prepare_ssh", "enroll_termux" -> {
                        val profile = editableAccess()
                        val setup = sshSetup(profile)
                        if (command == "enroll_termux") {
                            val verified = TermuxExchange().use { exchange ->
                                termux = exchange
                                try {
                                    try { startService(TermuxIntegration.command(this, exchange, setup.getString("public_key"))) }
                                    catch (_: RuntimeException) { throw IllegalStateException("Не удалось открыть Termux. Проверьте разрешение на запуск команд") }
                                    JSONObject(exchange.receive())
                                } finally { termux = null }
                            }
                            verified.text("error").takeIf { it.isNotBlank() }?.let { throw IllegalStateException(it) }
                            activateSsh(profile, verified, verified.text("mark_key"))
                        }
                    }
                    "confirm_ssh" -> activateSsh(editableAccess(), data, manual = true)
                    "register_site_key", "verify_site_key", "revoke_site_key" -> siteKey(command)
                    "site_inbox", "site_report" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте подключения")
                        val result = JSONObject(engine.connected(command, data, profile, lifetime))
                        if (lifetime.get()) StudioModel.update {
                            if (command == "site_inbox") {
                                if (data.has("before")) {
                                    val previous = it.inbox?.optJSONArray("messages")?.objects().orEmpty()
                                    val next = result.getJSONArray("messages").objects()
                                    result.put("messages", org.json.JSONArray((previous + next).distinctBy { message -> message.text("id") }))
                                }
                                it.copy(inbox = result)
                            } else it.copy(siteReport = result)
                        }
                    }
                    "sync_preview", "sync_pull", "sync_push", "collect_sources" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте доступы через PIN телефона")
                        val raw = engine.connected(command, data, profile, lifetime)
                        when (command) {
                            "sync_preview" -> StudioModel.update { it.copy(sync = JSONObject(raw), message = "Сравнение готово; выберите получение или отправку") }
                            "sync_push" -> StudioModel.update { it.copy(sync = JSONObject(), draftUrl = JSONObject(raw).getString("url"), message = "Создан черновой PR; основная ветка не изменена") }
                            "sync_pull" -> StudioModel.update { it.copy(sync = JSONObject(), message = "Изменения получены; конфликтующие копии сохранены в data/sync-conflicts") }
                            else -> StudioModel.update { it.copy(message = "Источники проверены. Наблюдения не меняют утверждённые факты автоматически") }
                        }
                    }
                    "release_plan" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте подключения")
                        require(!File(engine.root, "private/sftp-journal.properties").exists()) { "Сначала восстановите незавершённую выкладку" }
                        val config = profile.getJSONObject("ssh")
                        val candidate = JSONObject(engine.connected("publish_candidate", data, profile, lifetime))
                        val client = Hosting(settings(config)); hosting = client
                        val remote = try { client.use { it.remoteFiles() } } finally { hosting = null }
                        val local = candidate.getJSONObject("files").toMap()
                        val paths = org.json.JSONArray()
                        for (name in (local.keys + remote.keys).sorted()) if (local[name] != remote[name]) paths.put(JSONObject().put("path", name)
                            .put("kind", if (name !in local) "убрать" else if (name !in remote) "добавить" else "изменить"))
                        val changes = JSONObject().put("paths", paths).put("added", local.keys.count { it !in remote })
                            .put("changed", local.keys.count { it in remote && local[it] != remote[it] })
                            .put("removed", remote.keys.count { it !in local })
                        val plan = JSONObject().put("candidate", candidate).put("remote", JSONObject(remote))
                            .put("connection", connectionId(config)).put("changes", changes)
                            .put("target", config.getString("host") + ":" + config.getString("root"))
                        File(engine.root, "private/publish-plan.json").writeText(plan.toString())
                        StudioModel.update { it.copy(releasePlan = plan) }
                    }
                    "publish_site" -> {
                        val profile = access ?: throw IllegalStateException("Разблокируйте подключения")
                        val config = profile.getJSONObject("ssh")
                        val planFile = File(engine.root, "private/publish-plan.json")
                        val plan = JSONObject(planFile.readText())
                        require(plan.getString("connection") == connectionId(config)) { "Подключение изменилось; повторите сравнение" }
                        val candidate = plan.getJSONObject("candidate")
                        require(data.getString("approval") == candidate.getString("approval")) { "Согласие относится к другой сборке" }
                        engine.connected("publish_candidate", candidate, profile, lifetime)
                        val journal = File(engine.root, "private/sftp-journal.properties")
                        val client = Hosting(settings(config)); hosting = client
                        try { client.use {
                            val proof = it.upload(File(candidate.getString("site")), plan.getJSONObject("remote").toMap(), journal, candidate.getString("id"))
                            check(lifetime.get()) { "Служба остановлена; требуется сверка выпуска" }
                            engine.call("confirm_release", JSONObject().put("id", candidate.getString("id")).put("proof", JSONObject().put("files", JSONObject(proof))))
                            val cleaned = runCatching { it.finish(journal) }.isSuccess
                            planFile.delete()
                            StudioModel.update { state -> state.copy(releasePlan = null, message = if (cleaned) "Сайт выложен и полностью сверен. Последний выпуск сохранён локально" else "Сайт выложен и сверен; очистку резервной копии нужно завершить") }
                            resultNotification("Сайт опубликован", "Выпуск сверен с хостингом и доступен без сети")
                        } } finally { hosting = null }
                    }
                    "recover_site" -> {
                        val config = access?.getJSONObject("ssh") ?: throw IllegalStateException("Разблокируйте прежний профиль SSH")
                        val client = Hosting(settings(config)); hosting = client
                        val journal = File(engine.root, "private/sftp-journal.properties")
                        try { client.use {
                            val last = engine.call("status").optString("last_release")
                            it.recover(journal, keepPublished = it.releaseInJournal(journal) == last)
                        } } finally { hosting = null }
                        StudioModel.update { it.copy(message = "Незавершённая операция восстановлена и сверена") }
                    }
                    "download_site" -> {
                        require(!File(engine.root, "private/sftp-journal.properties").exists()) { "Сначала восстановите незавершённую выгрузку" }
                        val config = access?.optJSONObject("ssh") ?: throw IllegalStateException("Импортируйте профиль SSH и разблокируйте доступы")
                        val dest = File(engine.root, "private/download-" + java.util.UUID.randomUUID().toString().replace("-", ""))
                        try {
                            val client = Hosting(settings(config)); hosting = client
                            val proof = client.use { it.download(dest) }
                            check(lifetime.get()) { "Служба остановлена; прежний выпуск сохранён" }
                            val release = engine.call("adopt_download", JSONObject().put("folder", dest.path).put("proof", JSONObject(proof)))
                            val dateStatus = if (release.isNull("published_at")) "Дата выпуска неизвестна" else "Дата подтверждённого выпуска сохранена"
                            StudioModel.update { it.copy(message = "Офлайн-копия сайта дважды сверена с хостингом. $dateStatus") }
                            resultNotification("Сайт сохранён", "Полная последняя версия доступна без сети")
                        } catch (_: com.jcraft.jsch.JSchException) {
                            throw IllegalStateException("SSH: проверьте ключ, known_hosts, сеть и права. При Ed25519 проверьте поддержку формата ключа")
                        } finally { hosting = null; dest.deleteRecursively() }
                    }
                    "initialize" -> engine.initialize()
                    "refresh" -> engine.prepare()
                    "build" -> {
                        val result = engine.call("build", data)
                        StudioModel.update { it.copy(message = "Собрано страниц: ${result.optInt("pages")}") }
                    }
                    "check" -> {
                        val result = engine.call("check", data)
                        StudioModel.update { it.copy(findings = result, message = "Ошибок: ${result.optInt("errors")}, предупреждений: ${result.optInt("warnings")}") }
                    }
                    "export" -> {
                        val result = engine.call("export", data)
                        StudioModel.update { it.copy(export = File(result.getString("file")), message = "Полный пакет готов") }
                    }
                    "save_export" -> {
                        val name = data.getString("name")
                        require(Regex("(?:site|post|termux)-[0-9a-f]{32}\\.zip").matches(name))
                        val file = File(engine.root, "exports/$name")
                        val uri = data.getString("uri").toUri()
                        file.inputStream().use { src -> contentResolver.openOutputStream(uri, "wt")!!.use { src.copyTo(it) } }
                        StudioModel.update { it.copy(message = "Полный пакет сохранён") }
                    }
                    "import", "import_marked" -> {
                        val uri = data.getString("uri").toUri()
                        val file = File(engine.root, "private/incoming.zip")
                        file.parentFile!!.mkdirs()
                        try {
                            contentResolver.openInputStream(uri)!!.use { src -> file.outputStream().use { dst ->
                                val buffer = ByteArray(65536); var total = 0L
                                while (true) {
                                    val count = src.read(buffer); if (count < 0) break
                                    total += count; require(total <= 512L * 1024 * 1024) { "Пакет больше 512 МБ" }
                                    dst.write(buffer, 0, count)
                                }
                            } }
                            if (command == "import_marked") {
                                val profile = access ?: throw IllegalStateException("Разблокируйте профиль с ключом метки")
                                engine.connected(command, JSONObject().put("archive", file.path), profile, lifetime)
                            } else engine.call("import", JSONObject().put("archive", file.path))
                            StudioModel.update { it.copy(message = if (command == "import_marked") "Помеченный выпуск проверен и сохранён" else "Пакет импортирован; прежняя копия сохранена") }
                        } finally { file.delete() }
                    }
                    "preview", "review_variant" -> {
                        val review = if (command == "review_variant") engine.call(command, data) else null
                        val id = review?.getString("id") ?: data.getString("id")
                        require(Regex("[0-9a-f]{32}").matches(id))
                        val info = engine.call("preview_info", JSONObject().put("id", id))
                        val aliases = info.getJSONArray("aliases").let { a -> (0 until a.length()).map { a.getString(it) } }
                        val server = PreviewServer(File(info.getString("site")), aliases)
                        preview?.close()
                        preview = server
                        val path = review?.getString("review_path")?.removePrefix("/").orEmpty()
                        val url = server.url + Uri.encode(path, "/")
                        val message = if (review != null) "Страница открыта. После просмотра вернитесь к карточке материала"
                            else "Полный локальный сайт открыт; служба поддерживает просмотр в браузере"
                        StudioModel.update { it.copy(preview = url, message = message) }
                    }
                    else -> throw IllegalArgumentException("Неизвестная операция")
                }
                engine.refresh()
            } catch (e: Exception) {
                val text = if (e is android.security.keystore.UserNotAuthenticatedException) "Подтвердите PIN телефона и повторите операцию"
                    else if (e is com.jcraft.jsch.JSchHostKeyException) "Отпечаток сервера не совпал. Сверьте актуальный SHA256 для этого сервера у Beget"
                    else if (e is com.jcraft.jsch.JSchException && e.message?.startsWith("Auth fail") == true) "Сервер отклонил ключ. Проверьте логин и строку ключа в .ssh/authorized_keys"
                    else if (e is com.jcraft.jsch.JSchException) "Не удалось открыть SSH. Проверьте сервер, порт и включённый SSH-доступ в панели"
                    else if (command in setOf("unlock", "import_access")) "Не удалось открыть доступы. Проверьте профиль и подтвердите PIN телефона снова."
                    else e.message?.substringAfterLast("ValueError: ")?.take(500) ?: "Операция не завершена"
                StudioModel.update { it.copy(error = text) }
                if (command in setOf("publish_site", "publish_post", "download_site", "recover_site")) resultNotification("Операция не завершена", text.take(200))
            } finally {
                StudioModel.update { it.copy(busy = false, action = "") }
                if (preview == null && access == null) stopSelf(startId) else foreground(true)
            }
        }
        return START_NOT_STICKY
    }

    private fun editableAccess(): JSONObject {
        val vault = AccessVault(this)
        return if (vault.exists()) vault.load() else JSONObject().put("schema", "smi-access/v1")
    }

    private fun resetAccess(ui: StudioUi) = ui.copy(connected = false, inbox = null, siteReport = null,
        sshConfigured = false, siteConfigured = false, sitePending = false, siteRevocable = false,
        enrollmentPublicKey = null, begetConfigured = false, begetReport = null)

    private fun showAccess(profile: JSONObject, message: String?) {
        access = profile
        val binding = profile.optJSONObject("ssh")?.let(::siteBinding)
        val site = profile.optJSONObject("site")
        val pending = profile.optJSONObject("site_enrollment")
        StudioModel.update { it.copy(connected = true, sshConfigured = binding != null,
            siteConfigured = !site?.text("token").isNullOrEmpty(), sitePending = pending != null,
            siteRevocable = binding != null && (site?.text("binding") == binding || pending?.text("binding") == binding),
            enrollmentPublicKey = profile.optJSONObject("ssh_setup")?.getString("public_key"),
            inbox = null, siteReport = null, begetConfigured = profile.optJSONObject("beget") != null,
            begetReport = null, message = message) }
    }

    private fun persistAccess(profile: JSONObject, message: String? = null) {
        check(lifetime.get()) { "Служба остановлена" }
        AccessVault(this).save(profile)
        showAccess(profile, message)
    }

    private fun sshSetup(profile: JSONObject): JSONObject = profile.optJSONObject("ssh_setup")?.also {
        showAccess(profile, null)
    } ?: run {
        val key = newEnrollmentKey()
        val setup = JSONObject().put("private_key", key.privateKey).put("public_key", key.publicKey)
        profile.put("ssh_setup", setup)
        persistAccess(profile)
        setup
    }

    private fun activateSsh(profile: JSONObject, input: JSONObject, markKey: String = "", manual: Boolean = false) {
        check(!File(engine.root, "private/sftp-journal.properties").exists()) { "Сначала восстановите незавершённую выкладку с прежним профилем" }
        val setup = profile.optJSONObject("ssh_setup") ?: throw IllegalStateException("Сначала создайте открытый ключ приложения")
        val host = input.text("host").trim()
        val user = input.text("user").trim()
        val port = input.optInt("port", -1)
        require(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,252}").matches(host) &&
            Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}").matches(user) && port in 1..65535) { "Проверьте сервер, логин и порт SSH" }
        val known = input.text("known_hosts")
        val fingerprint = input.text("fingerprint").trim()
        val root = input.text("root").trim().trimEnd('/')
        if (markKey.isNotEmpty()) require(Regex("[a-f0-9]{64}").matches(markKey)) { "Ключ метки сайта имеет неверный формат" }
        val config = SshSettings(host, port, user, root, setup.getString("private_key"), "", known, fingerprint)
        val client = if (manual) Hosting.forBegetEnrollment(config) else Hosting(config)
        val (verifiedRoot, hostKey) = withHosting(client) { it.verifyEnrollment() }
        val ssh = JSONObject().put("host", host).put("port", port).put("user", user)
            .put("root", verifiedRoot).put("known_hosts", hostKey).put("private_key", config.privateKey)
        profile.put("ssh", ssh).remove("ssh_setup")
        if (markKey.isNotEmpty()) profile.put("mark_key", markKey)
        persistAccess(profile, "SSH проверен. Хостинг подключён. Папка сайта $verifiedRoot")
        StudioModel.update { it.copy(releasePlan = null) }
    }

    private fun siteKey(command: String) {
        val profile = editableAccess()
        val ssh = profile.optJSONObject("ssh") ?: throw IllegalStateException("Сначала подключите хостинг по SSH")
        val binding = siteBinding(ssh)
        val active = profile.optJSONObject("site")
        val pending = profile.optJSONObject("site_enrollment")?.takeIf { it.text("binding") == binding }
        if (command == "revoke_site_key") {
            val own = active?.takeIf { it.text("binding") == binding }
            require(own != null || pending != null) { "Для этого хостинга нет ключа, созданного приложением" }
            withHosting(settings(ssh)) { host ->
                setOfNotNull(own?.text("token"), pending?.text("token")).forEach(host::revokeSiteKey)
            }
            if (own != null) profile.remove("site")
            if (pending != null) profile.remove("site_enrollment")
            persistAccess(profile, "Ключ приложения отозван на сайте")
            return
        }
        val key = if (command == "register_site_key") {
            val selected = pending ?: active?.takeIf { it.text("binding") == binding }
                ?: JSONObject().put("token", randomSiteKey()).put("binding", binding)
            profile.put("site_enrollment", selected)
            persistAccess(profile)
            withHosting(settings(ssh)) { it.registerSiteKey(selected.getString("token")) }
            selected
        } else pending ?: active ?: throw IllegalStateException("Сначала создайте доступ к сайту")
        val candidate = JSONObject().put("site", key)
        try {
            engine.connected("site_probe", JSONObject(), candidate, lifetime)
        } catch (e: Exception) {
            if (command == "register_site_key") {
                StudioModel.update { it.copy(message = "Ключ зарегистрирован на хостинге. После выкладки нажмите «Проверить доступ к сайту»") }
            }
            throw e
        }
        profile.put("site", key)
        if (pending != null || command == "register_site_key") profile.remove("site_enrollment")
        persistAccess(profile, "Сайт подтвердил ключ HTTPS")
    }

    private fun <T> withHosting(config: SshSettings, action: (Hosting) -> T): T = withHosting(Hosting(config), action)

    private fun <T> withHosting(client: Hosting, action: (Hosting) -> T): T {
        hosting = client
        return try { client.use(action) } finally { hosting = null }
    }

    private fun postDetail(data: JSONObject): JSONObject {
        val profile = access
        return if (profile == null) engine.call("post_detail", data) else JSONObject(engine.connected("post_detail", data, profile, lifetime))
    }
    private fun settings(config: JSONObject) = SshSettings(config.getString("host"), config.optInt("port", 22),
        config.getString("user"), config.getString("root"), config.getString("private_key"), config.optString("passphrase"), config.getString("known_hosts"))
    private fun connectionId(config: JSONObject): String {
        val raw = listOf(config.optString("host"), config.optInt("port", 22).toString(), config.optString("user"), config.optString("root"), config.optString("known_hosts")).joinToString("\n")
        return java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun siteBinding(config: JSONObject): String = digestHex(listOf(config.text("host"),
        config.optInt("port", 22).toString(), config.text("user"), config.text("root")).joinToString("\n"))
    private fun JSONObject.toMap(): Map<String, String> = keys().asSequence().associateWith { getString(it) }
    private fun foreground(keep: Boolean) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, StudioService::class.java).putExtra("command", "stop"), flags)
        val notification = Notification.Builder(this, "operations").setSmallIcon(R.drawable.ic_studio)
            .setContentTitle("SocialMediaImage").setContentText(if (keep) "Предпросмотр и разрешённые подключения" else "Выполняется операция")
            .setContentIntent(open).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
        val type = if (keep && Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, notification, type)
    }
    private fun resultNotification(title: String, text: String) {
        getSystemService(NotificationManager::class.java).notify(2, Notification.Builder(this, "results")
            .setSmallIcon(R.drawable.ic_studio).setContentTitle(title).setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build())
    }
    override fun onDestroy() {
        lifetime.set(false); access = null; hosting?.close(); hosting = null
        StudioModel.takeBegetLogin()
        termux?.close(); termux = null
        preview?.close(); preview = null
        worker.shutdownNow()
        StudioModel.update { resetAccess(it).copy(busy = false, preview = null) }
        super.onDestroy()
    }
}
