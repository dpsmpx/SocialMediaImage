package com.dpsmpx.socialmediaimage

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Ручные операции и локальный просмотр живут при уходе в браузер; после остановки доступ сброшен. */
class StudioService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private var preview: PreviewServer? = null
    private lateinit var engine: ContentEngine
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
        foreground(command == "preview" || preview != null)
        if (command == "stop") { stopSelf(); return START_NOT_STICKY }
        worker.execute {
            try {
                val data = JSONObject(payload)
                when (command) {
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
                        require(Regex("site-[0-9a-f]{32}\\.zip").matches(name))
                        val file = File(engine.root, "exports/$name")
                        val uri = android.net.Uri.parse(data.getString("uri"))
                        file.inputStream().use { src -> contentResolver.openOutputStream(uri, "wt")!!.use { src.copyTo(it) } }
                        StudioModel.update { it.copy(message = "Полный пакет сохранён") }
                    }
                    "import" -> {
                        val uri = android.net.Uri.parse(data.getString("uri"))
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
                            engine.call("import", JSONObject().put("archive", file.path))
                            StudioModel.update { it.copy(message = "Пакет импортирован; прежняя копия сохранена") }
                        } finally { file.delete() }
                    }
                    "preview" -> {
                        val id = data.getString("id")
                        require(Regex("[0-9a-f]{32}").matches(id))
                        preview?.close()
                        val info = engine.call("preview_info", JSONObject().put("id", id))
                        val aliases = info.getJSONArray("aliases").let { a -> (0 until a.length()).map { a.getString(it) } }
                        preview = PreviewServer(File(info.getString("site")), aliases)
                        StudioModel.update { it.copy(preview = preview!!.url, message = "Полный локальный сайт открыт; служба поддерживает просмотр в браузере") }
                    }
                    else -> throw IllegalArgumentException("Неизвестная операция")
                }
                engine.refresh()
            } catch (e: Exception) {
                val text = e.message?.substringAfterLast("ValueError: ")?.take(500) ?: "Операция не завершена"
                StudioModel.update { it.copy(error = text) }
            } finally {
                StudioModel.update { it.copy(busy = false, action = "") }
                if (preview == null) stopSelf(startId) else foreground(true)
            }
        }
        return START_NOT_STICKY
    }

    private fun foreground(keep: Boolean) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, StudioService::class.java).putExtra("command", "stop"), flags)
        val notification = Notification.Builder(this, "operations").setSmallIcon(R.drawable.ic_studio)
            .setContentTitle("SocialMediaImage").setContentText(if (keep) "Локальный предпросмотр сайта" else "Выполняется операция")
            .setContentIntent(open).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
        val type = if (keep && Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, notification, type)
    }
    override fun onDestroy() {
        preview?.close(); preview = null
        worker.shutdownNow()
        StudioModel.update { it.copy(busy = false, preview = null) }
        super.onDestroy()
    }
}
