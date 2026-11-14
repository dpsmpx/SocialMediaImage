package com.dpsmpx.socialmediaimage

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** SFTP с обязательным known_hosts; секреты принадлежат только живой службе. */
class Hosting(private val profile: JSONObject) : AutoCloseable {
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private val root: String
    init {
        root = profile.getString("root").trimEnd('/')
        require(root.startsWith('/') && root.endsWith("/public_html") && root.split('/').none { it == ".." } && root.none { it.code < 32 }) { "Укажите полный путь к public_html" }
    }
    private fun connect(): ChannelSftp {
        val known = profile.optString("known_hosts")
        require(known.isNotBlank()) { "Импортируйте known_hosts из Termux; неизвестному SSH-серверу ключ не передаётся" }
        val jsch = JSch()
        jsch.setKnownHosts(known.byteInputStream())
        val identity = profile.getString("private_key").toByteArray()
        val pass = profile.optString("passphrase").toByteArray()
        try { jsch.addIdentity("imported", identity, null, pass.takeIf { it.isNotEmpty() }) }
        finally { identity.fill(0); pass.fill(0) }
        val value = jsch.getSession(profile.getString("user"), profile.getString("host"), profile.optInt("port", 22))
        session = value
        value.setConfig("StrictHostKeyChecking", "yes")
        value.setConfig("PreferredAuthentications", "publickey")
        value.timeout = 30000
        value.connect(30000)
        return (value.openChannel("sftp") as ChannelSftp).also { sftp ->
            channel = sftp; sftp.connect(30000)
            require(sftp.realpath(root).trimEnd('/') == root) { "Корень сайта содержит перенаправление; проверьте путь" }
        }
    }
    private data class Remote(val name: String, val size: Long, val mtime: Int)
    private fun inventory(sftp: ChannelSftp): List<Remote> {
        val result = mutableListOf<Remote>()
        var total = 0L
        fun walk(relative: String, depth: Int) {
            require(depth <= 24) { "Слишком глубокое дерево сайта" }
            for (entry in sftp.ls(root + if (relative.isEmpty()) "" else "/$relative")) {
                val name = entry.filename
                if (name == "." || name == ".." || name == ".well-known") continue
                require(DocumentPaths.allowedName(name)) { "На сервере есть файл доступов; скачивание остановлено" }
                val rel = if (relative.isEmpty()) name else "$relative/$name"
                require(!entry.attrs.isLink) { "Символические ссылки сайта не скачиваются" }
                if (entry.attrs.isDir) walk(rel, depth + 1)
                else {
                    require(entry.attrs.isReg && entry.attrs.size <= 64L * 1024 * 1024) { "Неподдерживаемый файл сайта" }
                    result += Remote(rel, entry.attrs.size, entry.attrs.mTime)
                    total += entry.attrs.size
                    require(total <= 768L * 1024 * 1024 && result.size <= 20000) { "Сайт слишком большой" }
                }
            }
        }
        walk("", 0)
        require(result.any { it.name == "index.html" }) { "На хостинге нет index.html; сайт ещё не восстановлен" }
        return result.sortedBy { it.name }
    }
    fun download(destination: File): JSONObject {
        val sftp = connect()
        val before = inventory(sftp)
        val hashes = JSONObject()
        destination.mkdirs()
        for (remote in before) {
            val dest = File(destination, remote.name)
            dest.parentFile!!.mkdirs()
            val sha = MessageDigest.getInstance("SHA-256")
            var size = 0L
            sftp.get("$root/${remote.name}").use { source -> dest.outputStream().use { out ->
                val bytes = ByteArray(65536)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = source.read(bytes); if (n < 0) break
                    size += n; require(size <= remote.size) { "Сайт изменился во время скачивания" }
                    sha.update(bytes, 0, n); out.write(bytes, 0, n)
                }
            } }
            require(size == remote.size) { "Скачивание неполное" }
            hashes.put(remote.name, sha.digest().joinToString("") { "%02x".format(it) })
        }
        require(before == inventory(sftp)) { "Сайт изменился во время скачивания; повторите" }
        // Повторная сверка байтов защищает и от перезаписи без изменения размера/mtime.
        for (remote in before) {
            val sha = MessageDigest.getInstance("SHA-256")
            var size = 0L
            sftp.get("$root/${remote.name}").use { source ->
                val bytes = ByteArray(65536)
                while (true) {
                    val n = source.read(bytes); if (n < 0) break
                    size += n; require(size <= remote.size); sha.update(bytes, 0, n)
                }
            }
            require(size == remote.size && sha.digest().joinToString("") { "%02x".format(it) } == hashes.getString(remote.name)) { "Копия сайта не прошла повторную сверку" }
        }
        val index = File(destination, "index.html").readText()
        require(!index.contains("Домен не прилинкован", true) && !index.contains("beget.com/parking", true)) { "На хостинге заглушка; последняя версия не заменена" }
        return hashes
    }
    override fun close() { channel?.disconnect(); session?.disconnect(); channel = null; session = null }
}
