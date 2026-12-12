package com.dpsmpx.socialmediaimage

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

class StudioApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        StudioModel.init(this)
        PublicationSchedule.init(this)
    }
}

data class StudioUi(
    val busy: Boolean = false,
    val action: String = "",
    val message: String? = null,
    val error: String? = null,
    val status: JSONObject = JSONObject(),
    val materials: JSONArray = JSONArray(),
    val facts: JSONArray = JSONArray(),
    val findings: JSONObject = JSONObject(),
    val preview: String? = null,
    val export: File? = null,
    val connected: Boolean = false,
    val sources: JSONArray = JSONArray(),
    val sync: JSONObject = JSONObject(),
    val draftUrl: String? = null,
    val releasePlan: JSONObject? = null,
    val post: JSONObject? = null,
    val publications: JSONArray = JSONArray(),
    val inbox: JSONObject? = null,
    val siteReport: JSONObject? = null,
    val sshConfigured: Boolean = false,
    val siteConfigured: Boolean = false,
    val sitePending: Boolean = false,
    val siteRevocable: Boolean = false,
    val enrollmentPublicKey: String? = null,
    val begetConfigured: Boolean = false,
    val begetReport: JSONObject? = null,
    val liveSite: JSONObject? = null,
)

internal class BegetLogin(val login: String, val password: String)

/** Снимки UI не содержат доступов, временные данные передаются службе в памяти. */
object StudioModel {
    private lateinit var app: Application
    private val main = Handler(Looper.getMainLooper())
    private val pendingBeget = java.util.concurrent.atomic.AtomicReference<BegetLogin?>()
    var ui by mutableStateOf(StudioUi())
        private set
    fun init(application: Application) { app = application }
    fun update(change: (StudioUi) -> StudioUi) { main.post { ui = change(ui) } }
    fun job(command: String, data: JSONObject = JSONObject(), title: String = "Работа с проектом") {
        if (ui.busy) return
        ui = ui.copy(busy = true, action = title, error = null, message = null, export = null)
        try {
            ContextCompat.startForegroundService(app, Intent(app, StudioService::class.java)
                .putExtra("command", command).putExtra("payload", data.toString()))
        } catch (_: RuntimeException) {
            ui = ui.copy(busy = false, error = "Не удалось запустить службу. Откройте приложение и повторите.")
        }
    }
    fun clearExport() { ui = ui.copy(export = null) }
    fun consumePreview() { ui = ui.copy(preview = null) }

    internal fun connectBeget(input: BegetLogin) {
        if (ui.busy) return
        pendingBeget.set(input)
        job("connect_beget", title = "Подключение API Beget")
        if (!ui.busy) pendingBeget.set(null)
    }

    internal fun takeBegetLogin(): BegetLogin? = pendingBeget.getAndSet(null)
}

/** CPython загружается только рабочим потоком. Импортированный код не добавляется в sys.path. */
class ContentEngine(private val context: Context) {
    val root = File(context.filesDir, "studio")
    private val trusted = File(root, "private/engine-${BuildConfig.VERSION_CODE}")

    fun prepare() {
        root.mkdirs()
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        if (!File(trusted, "termux-runtime.zip").isFile) {
            trusted.mkdirs()
            context.assets.open("termux-runtime.zip").use { source -> File(trusted, "termux-runtime.zip").outputStream().use { source.copyTo(it) } }
        }
        if (!File(trusted, "schemas/site.schema.json").isFile) {
            trusted.mkdirs()
            ZipInputStream(context.assets.open("schemas.zip")).use { zip ->
                while (true) {
                    val item = zip.nextEntry ?: break
                    require(Regex("schemas/[a-z_]+\\.schema\\.json").matches(item.name))
                    val dest = File(trusted, item.name)
                    dest.parentFile!!.mkdirs()
                    dest.outputStream().use { zip.copyTo(it) }
                }
            }
        }
    }
    fun initialize(): JSONObject {
        prepare()
        val seed = File(root, "private/project.zip")
        context.assets.open("project.zip").use { source -> seed.outputStream().use { source.copyTo(it) } }
        return try { call("bootstrap", JSONObject().put("archive", seed.path)) } finally { seed.delete() }
    }
    fun raw(command: String, data: JSONObject = JSONObject()): String {
        prepare()
        return Python.getInstance().getModule("tools.cs.mobile.engine")
            .callAttr("invoke", root.path, trusted.path, command, data.toString()).toString()
    }
    fun call(command: String, data: JSONObject = JSONObject()) = JSONObject(raw(command, data))
    fun connected(command: String, data: JSONObject, access: JSONObject, lifetime: java.util.concurrent.atomic.AtomicBoolean): String {
        prepare()
        return Python.getInstance().getModule("tools.cs.mobile.engine")
            .callAttr("connected", root.path, trusted.path, command, data.toString(), access.toString(), lifetime).toString()
    }
    fun list(command: String) = JSONArray(raw(command))
    fun refresh() {
        val status = call("status")
        val ready = status.optBoolean("ready")
        val materials = if (ready) list("materials") else JSONArray()
        val facts = if (ready) list("facts") else JSONArray()
        val sources = if (ready) call("sources").optJSONArray("repositories") ?: JSONArray() else JSONArray()
        val publications = if (ready) list("publications") else JSONArray()
        StudioModel.update { it.copy(status = status, materials = materials, facts = facts, sources = sources, publications = publications) }
    }
}
