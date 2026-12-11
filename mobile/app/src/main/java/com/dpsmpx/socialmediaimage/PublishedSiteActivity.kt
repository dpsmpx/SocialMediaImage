package com.dpsmpx.socialmediaimage

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.net.URI

internal const val PUBLISHED_SITE = "https://dpsmpx.com/"

internal fun publishedSiteUrl(value: String): Boolean {
    val url = runCatching { URI(value) }.getOrNull() ?: return false
    return url.scheme.equals("https", true) && url.host.equals("dpsmpx.com", true) &&
        url.userInfo == null && (url.port == -1 || url.port == 443)
}

internal fun openOfficialBeget(context: Context) {
    try {
        androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build()
            .launchUrl(context, "https://cp.beget.com/".toUri())
    } catch (_: ActivityNotFoundException) {
        StudioModel.update { it.copy(error = "Откройте cp.beget.com в браузере") }
    }
}

/** У рабочего сайта отдельный WebView, без моста редактора и доступа к файлам. */
class PublishedSiteActivity : ComponentActivity() {
    private lateinit var view: WebView
    private var title by mutableStateOf("dpsmpx.com")
    private var issue by mutableStateOf<String?>(null)
    private var loading by mutableStateOf(false)

    @SuppressLint("SetJavaScriptEnabled") // Скрипт формы и счётчиков загружается с HTTPS-сайта автора.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        view = WebView(this)
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean {
                if (publishedSiteUrl(request.url.toString())) return false
                if (request.isForMainFrame && request.hasGesture() && request.url.scheme.equals("https", true) &&
                    request.url.host != null && request.url.userInfo == null) {
                    openBrowser(request.url.toString())
                }
                return true
            }

            override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (publishedSiteUrl(request.url.toString())) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(webView: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (!publishedSiteUrl(url)) {
                    webView.stopLoading()
                    loading = false
                    issue = "Переход за пределы dpsmpx.com остановлен"
                    return
                }
                issue = null
                title = url.toUri().encodedPath?.let { "dpsmpx.com$it" } ?: "dpsmpx.com"
                loading = true
            }

            override fun onPageFinished(webView: WebView, url: String) { loading = false }

            override fun onReceivedError(webView: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    loading = false
                    issue = "Сайт недоступен. Проверьте подключение и повторите"
                }
            }

            override fun onReceivedHttpError(webView: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) issue = "Сайт ответил HTTP ${response.statusCode}"
            }
        }
        val restored = savedInstanceState?.getString("published_url")?.takeIf(::publishedSiteUrl)
        view.loadUrl(restored ?: PUBLISHED_SITE)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                PublishedSiteScreen()
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PublishedSiteScreen() {
        BackHandler {
            if (view.canGoBack()) view.goBack() else finish()
        }
        Scaffold(topBar = {
            TopAppBar(title = { Text(title, maxLines = 1) },
                navigationIcon = { TextButton(onClick = { if (view.canGoBack()) view.goBack() else finish() }) { Text("Назад") } },
                actions = { TextButton(onClick = { view.reload() }) { Text("Обновить") } })
        }) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                issue?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                AndroidView(factory = { view }, modifier = Modifier.fillMaxWidth().weight(1f))
                TextButton(onClick = {
                    openBrowser(view.url?.takeIf(::publishedSiteUrl) ?: PUBLISHED_SITE)
                }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Открыть в браузере") }
            }
        }
    }

    private fun openBrowser(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
        catch (_: ActivityNotFoundException) { issue = "Установите браузер для этой ссылки" }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        view.url?.takeIf(::publishedSiteUrl)?.let { outState.putString("published_url", it) }
    }

    override fun onDestroy() {
        view.stopLoading()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.destroy()
        super.onDestroy()
    }
}
