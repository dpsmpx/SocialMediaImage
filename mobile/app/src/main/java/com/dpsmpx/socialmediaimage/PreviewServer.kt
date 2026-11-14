package com.dpsmpx.socialmediaimage

import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Полный сайт через loopback, без file:// и без доступа к исходникам/ключам. */
class PreviewServer(root: File, private val aliases: List<String> = emptyList()) : AutoCloseable {
    private val site = root.canonicalFile.also { require(File(it, "index.html").isFile) { "Сборка не содержит главную страницу" } }
    private val capability = UUID.randomUUID().toString().replace("-", "")
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val pool = ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(12))
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    val url: String = "http://127.0.0.1:${listener.localPort}/$capability/"
    @Volatile private var closed = false

    init {
        Thread({
            while (!closed) {
                val socket = try { listener.accept() } catch (_: java.io.IOException) { break }
                sockets.add(socket)
                try { pool.execute { try { socket.use(::serve) } finally { sockets.remove(socket) } } }
                catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close() }
            }
        }, "smi-preview-accept").apply { isDaemon = true }.start()
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val input = BufferedInputStream(socket.getInputStream())
            val bytes = java.io.ByteArrayOutputStream()
            var suffix = 0
            while (bytes.size() < 16384) {
                val b = input.read()
                if (b < 0) return
                bytes.write(b)
                suffix = (suffix shl 8) or b
                if (suffix == 0x0d0a0d0a) break
            }
            if (bytes.size() >= 16384) return respond(socket.getOutputStream(), 431, "Запрос слишком велик".toByteArray())
            val lines = bytes.toByteArray().toString(Charsets.US_ASCII).split("\r\n")
            val first = lines.first().split(' ')
            if (first.size != 3 || first[0] !in listOf("GET", "HEAD") || !first[1].startsWith('/')) return respond(socket.getOutputStream(), 405, byteArrayOf())
            val head = first[0] == "HEAD"
            val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            if (headers["host"] != "127.0.0.1:${listener.localPort}") return respond(socket.getOutputStream(), 403, byteArrayOf(), head = head)
            val path = URI(first[1]).path ?: ""
            val prefix = "/$capability/"
            if (!path.startsWith(prefix)) return respond(socket.getOutputStream(), 404, byteArrayOf(), head = head)
            val relative = path.removePrefix(prefix)
            if (relative.split('/').any { it == ".." || '\\' in it || '\u0000' in it || it.startsWith('.') }) {
                return respond(socket.getOutputStream(), 404, byteArrayOf(), head = head)
            }
            var file = File(site, relative).canonicalFile
            if (file.isDirectory) file = File(file, "index.html").canonicalFile
            if (!file.path.startsWith(site.path + File.separator) || !file.isFile) {
                return respond(socket.getOutputStream(), 404, byteArrayOf(), head = head)
            }
            val mime = mime(file.extension)
            if (file.extension.lowercase() in setOf("html", "css", "js", "json", "svg", "xml")) {
                require(file.length() <= 8 * 1024 * 1024) { "Слишком большой текстовый ресурс" }
                var text = file.readText()
                // Виртуальная точка монтирования не меняет пакет выпуска. Абсолютные пути
                // сайта остаются внутри capability, внешние ссылки не переписываются.
                for (alias in aliases.filter { it.isNotBlank() }.sortedByDescending { it.length }) {
                    text = text.replace(alias.trimEnd('/') + "/", prefix)
                }
                text = text.replace(Regex("([\"'])/(?!/|$capability/)")) { it.groupValues[1] + prefix }
                    .replace(Regex("url\\(/(?!/)"), "url($prefix")
                return respond(socket.getOutputStream(), 200, text.toByteArray(Charsets.UTF_8), mime, head)
            }
            val size = file.length()
            var start = 0L
            var end = size - 1
            var partial = false
            headers["range"]?.let { range ->
                val match = Regex("bytes=(\\d+)-(\\d*)").matchEntire(range)
                if (match != null) {
                    start = match.groupValues[1].toLongOrNull() ?: size
                    end = match.groupValues[2].toLongOrNull()?.coerceAtMost(end) ?: end
                    partial = true
                }
            }
            if (start < 0 || start >= size || end < start) return respond(socket.getOutputStream(), 416, byteArrayOf(), head = head)
            val extra = if (partial) "Content-Range: bytes $start-$end/$size\r\n" else ""
            writeHeaders(socket.getOutputStream(), if (partial) 206 else 200, end - start + 1, mime, extra + "Accept-Ranges: bytes\r\n")
            if (!head) file.inputStream().use { src ->
                var skipped = 0L
                while (skipped < start) { val n = src.skip(start - skipped); if (n <= 0) return@use; skipped += n }
                var left = end - start + 1
                val buffer = ByteArray(32768)
                while (left > 0) {
                    val count = src.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (count < 0) break
                    socket.getOutputStream().write(buffer, 0, count); left -= count
                }
            }
        } catch (_: Exception) {
            // Клиент закрыл страницу или отправил неверный URI; внутренняя ошибка не раскрывается.
        }
    }

    private fun respond(out: OutputStream, code: Int, body: ByteArray, mime: String = "text/plain; charset=utf-8", head: Boolean = false) {
        writeHeaders(out, code, body.size.toLong(), mime)
        if (!head) out.write(body)
    }

    private fun writeHeaders(out: OutputStream, code: Int, length: Long, mime: String, extra: String = "") {
        out.write(("HTTP/1.1 $code Response\r\nContent-Length: $length\r\nContent-Type: $mime\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
            extra + "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
    }

    override fun close() {
        closed = true
        listener.close()
        sockets.forEach { runCatching { it.close() } }
        pool.shutdownNow()
    }

    companion object {
        fun mime(extension: String): String = when (extension.lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "mp4" -> "video/mp4"
            "zip" -> "application/zip"
            "md" -> "text/markdown; charset=utf-8"
            else -> "application/octet-stream"
        }
    }
}
