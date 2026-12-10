package com.dpsmpx.socialmediaimage

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.webkit.JsPromptResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Приватный WebView. HTML сайта показывается в sandbox, команды принимает только оболочка APK. */
class SiteEditorActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var view: WebView
    private lateinit var engine: ContentEngine
    @Volatile private var preview: File? = null
    @Volatile private var routes: Set<String> = emptySet()
    private var choosing = false
    private var stopping = false
    private var pendingImage: String? = null
    private val importImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        choosing = false
        if (uri == null) {
            send(JSONObject().put("kind", "image"))
        } else {
            worker.execute { chooseImage(uri) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled") // Только оболочка origin из APK. Документы внутри iframe без скриптов.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = ContentEngine(this)
        view = WebView(this)
        view.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            domStorageEnabled = false
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (!local(url) || request.method != "GET") return true
                return if (request.isForMainFrame) url.path != SHELL else url.path !in routes
            }
            override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse =
                try { resource(request.url, request.method) } catch (_: Exception) { missing() }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onJsPrompt(webView: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
                val source = url.toUri()
                if (!local(source) || source.path != SHELL || message != "smi-editor" || defaultValue == null || defaultValue.length > 512_000) {
                    result.cancel()
                    return true
                }
                val request = runCatching { JSONObject(defaultValue) }.getOrNull()
                if (request == null) {
                    result.cancel()
                    return true
                }
                result.confirm("ok")
                dispatch(request)
                return true
            }
        }
        setContentView(view)
        ViewCompat.setOnApplyWindowInsetsListener(view) { widget, insets ->
            val padding = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            widget.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                view.evaluateJavascript("window.siteEditorBack ? window.siteEditorBack() : false") {
                    if (it != "true") finish()
                }
            }
        })
        view.loadUrl("https://$HOST$SHELL")
    }

    private fun dispatch(request: JSONObject) {
        val command = request.optString("command")
        val data = request.optJSONObject("data") ?: JSONObject()
        when (command) {
            "close" -> finish()
            "pick_image" -> if (!choosing) {
                choosing = true
                importImage.launch(arrayOf("image/png", "image/jpeg"))
            }
            in COMMANDS -> worker.execute {
                try {
                    if (command in setOf("editor_save_presentation", "editor_save_variant") && data.has("imageToken")) {
                        require(data.getString("imageToken") == pendingImage) { "Выберите изображение снова" }
                    }
                    val payload = engine.call(command, data)
                    if (payload.has("version")) activate(payload)
                    send(JSONObject().put("kind", command).put("data", payload))
                } catch (e: Exception) {
                    send(JSONObject().put("kind", "failure").put("message", message(e)))
                }
            }
        }
    }

    private fun chooseImage(uri: Uri) {
        val token = UUID.randomUUID().toString().replace("-", "")
        val folder = File(engine.root, "private/editor-import").apply { mkdirs() }
        val file = File(folder, token)
        val original = File(folder, "$token.input")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                original.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(size <= 12 * 1024 * 1024) { "Выберите изображение до 12 МБ" }
                        output.write(buffer, 0, count)
                    }
                    require(size > 0) { "Изображение пустое" }
                }
            } ?: error("Изображение недоступно")
            // Сохраняем только пиксели после учёта ориентации, убирая EXIF и текстовые метаданные.
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val width = info.size.width
                val height = info.size.height
                val longest = maxOf(width, height)
                require(longest <= 16000) { "Слишком большое изображение" }
                if (longest > 3000) decoder.setTargetSize(maxOf(1, width * 3000 / longest), maxOf(1, height * 3000 / longest))
            }
            try {
                val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                file.outputStream().use { require(bitmap.compress(format, 94, it)) { "Не удалось подготовить изображение" } }
                require(file.length() <= 12 * 1024 * 1024) { "Сохраните уменьшенную копию изображения" }
            } finally { bitmap.recycle() }
            pendingImage?.let { File(folder, it).delete() }
            pendingImage = token
            send(JSONObject().put("kind", "image").put("token", token))
        } catch (e: Exception) {
            file.delete()
            send(JSONObject().put("kind", "failure").put("message", message(e)))
        } finally { original.delete() }
    }

    private fun activate(data: JSONObject) {
        val version = data.getString("version")
        require(version.matches(Regex("[0-9a-f]{32}")))
        val folder = File(engine.root, "private/editor-previews/$version")
        require(File(folder, "index.html").isFile)
        routes = data.getJSONObject("pages").keys().asSequence().toSet()
        preview = folder.canonicalFile
    }

    private fun send(payload: JSONObject) {
        val json = JSONObject.quote(payload.toString())
        runOnUiThread {
            if (!stopping) view.evaluateJavascript("window.siteEditorReceive(JSON.parse($json))", null)
        }
    }

    private fun message(e: Exception): String = e.message?.substringAfter("ValueError: ")?.take(4000) ?: "Действие не завершилось"

    private fun resource(url: Uri, method: String): WebResourceResponse {
        if (method != "GET" || !local(url)) return missing()
        val path = url.path ?: return missing()
        if (path in ASSETS) {
            val name = path.substringAfterLast('/')
            return respond(mime(name), assets.open("site-editor/$name"), if (path == SHELL) SHELL_CSP else PREVIEW_CSP)
        }
        val root = preview ?: return missing()
        if (path.split('/').any { it.startsWith('.') || '\\' in it || '\u0000' in it }) return missing()
        val relative = if (path in routes) "${path.trimStart('/')}index.html" else path.trimStart('/')
        val file = File(root, relative).canonicalFile
        if (!file.toPath().startsWith(root.toPath()) || !file.isFile) return missing()
        val type = mime(file.name)
        if (type == "text/html" && path !in routes) return missing()
        return respond(type, file.inputStream(), PREVIEW_CSP)
    }

    private fun respond(type: String, body: java.io.InputStream, csp: String) = WebResourceResponse(type,
        if (type.startsWith("text/") || type in setOf("application/javascript", "application/json", "image/svg+xml")) "UTF-8" else null,
        200, "OK", mapOf("Content-Security-Policy" to csp, "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"), body)

    private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf()))

    override fun onDestroy() {
        stopping = true
        worker.execute { pendingImage?.let { File(engine.root, "private/editor-import/$it").delete() } }
        worker.shutdown()
        view.destroy()
        super.onDestroy()
    }

    companion object {
        private const val HOST = "editor.socialmediaimage.invalid"
        private const val SHELL = "/_studio/editor.html"
        private val ASSETS = setOf(SHELL, "/_studio/editor.css", "/_studio/editor.js", "/_studio/frame.css")
        private val COMMANDS = setOf("editor_open", "editor_variant", "editor_source", "editor_undo",
            "editor_save_variant", "editor_save_source", "editor_save_presentation", "editor_approve_presentation",
            "editor_approve_variant", "editor_create_article")
        private const val SHELL_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; frame-src 'self'; img-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
        private const val PREVIEW_CSP = "default-src 'none'; style-src 'self'; img-src 'self'; font-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'"
        private fun local(uri: Uri) = uri.scheme == "https" && uri.host == HOST && uri.port == -1 && uri.userInfo == null
        private fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
            "html" -> "text/html"
            "css" -> "text/css"
            "js" -> "application/javascript"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "woff2" -> "font/woff2"
            "xml" -> "text/xml"
            "json" -> "application/json"
            else -> "text/plain"
        }
    }
}
