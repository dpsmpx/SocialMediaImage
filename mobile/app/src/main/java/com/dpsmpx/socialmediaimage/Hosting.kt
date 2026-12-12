package com.dpsmpx.socialmediaimage

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import java.util.Properties
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** SFTP с обязательным known_hosts; секреты принадлежат только живой службе. */
data class SshSettings(val host: String, val port: Int, val user: String, val root: String,
    val privateKey: String, val passphrase: String, val knownHosts: String, val fingerprint: String = "")

class Hosting private constructor(private val profile: SshSettings, discoverBegetRoot: Boolean) : AutoCloseable {
    constructor(profile: SshSettings) : this(profile, false)

    internal companion object {
        fun forBegetEnrollment(profile: SshSettings): Hosting = Hosting(profile, true)
    }

    @Volatile private var closed = false
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private var root = profile.root.trimEnd('/')
    init {
        require(discoverBegetRoot && root.isEmpty() || validSiteRoot(root)) { "Укажите полный путь к public_html" }
    }

    private fun validSiteRoot(path: String): Boolean = path.startsWith('/') && path.endsWith("/public_html") &&
        path.split('/').none { it == ".." } && path.none { it.code < 32 }

    private fun begetRoot(sftp: ChannelSftp): String {
        val candidate = sftp.home.trimEnd('/') + "/dpsmpx.com/public_html"
        if (validSiteRoot(candidate) && exists(sftp, candidate) &&
            sftp.realpath(candidate) == candidate && sftp.lstat(candidate).isDir) return candidate
        throw IllegalArgumentException("SSH работает. Папка dpsmpx.com/public_html не найдена по стандартному пути. Укажите полный путь из настроек сайта Beget")
    }

    private fun connect(): ChannelSftp {
        check(!closed) { "Служба остановлена; войдите снова" }
        channel?.takeIf { it.isConnected }?.let { return it }
        configureSsh()
        val jsch = JSch()
        if (profile.fingerprint.isNotBlank()) jsch.hostKeyRepository = PinnedHostKey(profile.fingerprint)
        else {
            require(profile.knownHosts.isNotBlank()) { "Требуется проверенный ключ сервера из known_hosts" }
            jsch.setKnownHosts(profile.knownHosts.byteInputStream())
        }
        val identity = profile.privateKey.toByteArray()
        val pass = profile.passphrase.toByteArray()
        try { jsch.addIdentity("imported", identity, null, pass.takeIf { it.isNotEmpty() }) }
        finally { identity.fill(0); pass.fill(0) }
        val value = jsch.getSession(profile.user, profile.host, profile.port)
        session = value
        value.setConfig("StrictHostKeyChecking", "yes")
        value.setConfig("PreferredAuthentications", "publickey")
        value.timeout = 30000
        check(!closed) { "Служба остановлена; войдите снова" }
        value.connect(30000)
        if (closed) { value.disconnect(); throw IllegalStateException("Служба остановлена; войдите снова") }
        val sftp = value.openChannel("sftp") as ChannelSftp
        channel = sftp
        try {
            sftp.connect(30000)
            if (root.isEmpty()) root = begetRoot(sftp)
            else {
                require(exists(sftp, root) && sftp.lstat(root).isDir) { "SSH работает. Папка public_html недоступна по указанному пути" }
                require(sftp.realpath(root).trimEnd('/') == root) { "Корень сайта содержит перенаправление; проверьте путь" }
            }
            return sftp
        } catch (error: Exception) {
            close()
            throw error
        }
    }
    private data class Remote(val name: String, val size: Long, val mtime: Int)
    private fun inventory(sftp: ChannelSftp, allowEmpty: Boolean = false): List<Remote> {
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
        require(allowEmpty || result.any { it.name == "index.html" }) { "На хостинге нет index.html; сайт ещё не восстановлен" }
        return result.sortedBy { it.name }
    }
    fun download(destination: File): Map<String, String> {
        val sftp = connect()
        val before = inventory(sftp)
        val hashes = linkedMapOf<String, String>()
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
            hashes[remote.name] = sha.digest().joinToString("") { "%02x".format(it) }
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
            require(size == remote.size && sha.digest().joinToString("") { "%02x".format(it) } == hashes.getValue(remote.name)) { "Копия сайта не прошла повторную сверку" }
        }
        val index = File(destination, "index.html").readText()
        require(!index.contains("Домен не прилинкован", true) && !index.contains("beget.com/parking", true)) { "На хостинге заглушка; последняя версия не заменена" }
        return hashes
    }
    private fun hash(sftp: ChannelSftp, path: String, max: Long = 64L * 1024 * 1024): String {
        val sha = MessageDigest.getInstance("SHA-256")
        var size = 0L
        sftp.get(path).use { source ->
            val bytes = ByteArray(65536)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val n = source.read(bytes); if (n < 0) break
                size += n; require(size <= max) { "Удалённый файл вырос во время проверки" }
                sha.update(bytes, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }
    fun remoteFiles(): Map<String, String> {
        val sftp = connect()
        val before = inventory(sftp, true)
        val values = before.associate { it.name to hash(sftp, "$root/${it.name}", it.size) }
        require(before == inventory(sftp, true)) { "Сайт изменился; повторите сравнение" }
        return values
    }
    private fun localFiles(site: File): Map<String, String> = site.canonicalFile.walkTopDown().onEnter { dir -> require(dir.canonicalFile == dir.absoluteFile); true }.filter { it.isFile }.associate { file ->
        val rel = file.relativeTo(site.canonicalFile).invariantSeparatorsPath
        require(file.canonicalFile == file.absoluteFile && rel.split('/').all(DocumentPaths::allowedName) && rel.split('/')[0] != ".well-known")
        rel to file.inputStream().use { input ->
            val sha = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(65536)
            while (true) { val n = input.read(bytes); if (n < 0) break; sha.update(bytes, 0, n) }
            sha.digest().joinToString("") { "%02x".format(it) }
        }
    }
    private fun mkdirs(sftp: ChannelSftp, path: String) {
        var current = ""
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            current += "/$part"
            try { sftp.mkdir(current) } catch (e: com.jcraft.jsch.SftpException) {
                require(sftp.lstat(current).isDir && !sftp.lstat(current).isLink) { "Папка сервера недоступна" }
            }
        }
    }
    private fun exists(sftp: ChannelSftp, path: String): Boolean = try { sftp.lstat(path); true }
        catch (e: com.jcraft.jsch.SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) false else throw e }

    fun verifyConnection(): String {
        connect()
        val key = requireNotNull(session?.hostKey)
        val name = if (profile.port == 22) profile.host else "[${profile.host}]:${profile.port}"
        return "$name ${key.type} ${key.key}\n"
    }

    internal fun verifyEnrollment(): Pair<String, String> {
        val hostKey = verifyConnection()
        return root to hostKey
    }

    fun registerSiteKey(token: String) {
        val sftp = connect()
        val directory = root.substringBeforeLast('/') + "/.smi-state"
        val keys = "$directory/app-keys"
        for (path in listOf(directory, keys)) {
            if (!exists(sftp, path)) {
                val created = try { sftp.mkdir(path); true }
                catch (e: com.jcraft.jsch.SftpException) { if (!exists(sftp, path)) throw e else false }
                if (created) sftp.chmod(448, path)
            }
            val info = sftp.lstat(path)
            require(info.isDir && !info.isLink && sftp.realpath(path) == path) { "Папка авторизации сайта недоступна" }
            require((info.permissions and 63) == 0) { "Установите права 700 на приватные папки .smi-state и app-keys" }
        }
        val destination = siteKeyPath(keys, token)
        val value = "smi-site-access/v1\n".toByteArray(Charsets.US_ASCII)
        if (exists(sftp, destination)) {
            val info = sftp.lstat(destination)
            require(info.isReg && !info.isLink && info.size == value.size.toLong() && sftp.get(destination).use {
                val received = ByteArray(value.size)
                java.io.DataInputStream(it).readFully(received)
                received.contentEquals(value) && it.read() == -1
            }) { "Запись ключа сайта повреждена" }
            return
        }
        val temp = "$keys/.pending-${UUID.randomUUID()}"
        try {
            value.inputStream().use { sftp.put(it, temp) }
            sftp.chmod(384, temp)
            sftp.rename(temp, destination)
        } finally {
            if (exists(sftp, temp)) sftp.rm(temp)
        }
    }

    fun revokeSiteKey(token: String) {
        val sftp = connect()
        val directory = root.substringBeforeLast('/') + "/.smi-state/app-keys"
        if (!exists(sftp, directory)) return
        require(sftp.realpath(directory) == directory && sftp.lstat(directory).isDir) { "Папка авторизации сайта недоступна" }
        val path = siteKeyPath(directory, token)
        if (exists(sftp, path)) sftp.rm(path)
    }

    private fun siteKeyPath(directory: String, token: String): String {
        require(Regex("[a-f0-9]{64}").matches(token)) { "Неверный ключ сайта" }
        return "$directory/${digestHex(token)}.key"
    }
    private fun writeJournal(file: File, values: Properties) {
        file.parentFile!!.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.outputStream().use { values.store(it, "SFTP recovery"); it.fd.sync() }
        if (temp.length() > 8L * 1024 * 1024) { temp.delete(); throw IllegalArgumentException("Для этой структуры слишком большой журнал восстановления") }
        check(temp.renameTo(file)) { "Не удалось сохранить журнал восстановления" }
    }
    private fun journal(file: File): Properties {
        require(file.length() <= 8L * 1024 * 1024) { "Журнал восстановления повреждён" }
        val result = Properties().apply { file.inputStream().use { load(it) } }
        require(result.getProperty("host") == profile.host && result.getProperty("port") == profile.port.toString() &&
            result.getProperty("user") == profile.user && result.getProperty("root") == root) { "Для восстановления нужен прежний профиль SSH" }
        require(Regex("[0-9a-f]{32}").matches(result.getProperty("id", "")))
        for (name in result.stringPropertyNames().filter { it.startsWith("old:") || it.startsWith("new:") }) {
            val rel = name.substring(4)
            require(rel.split('/').all(DocumentPaths::allowedName) && rel.split('/')[0] != ".well-known")
            require(Regex("[0-9a-f]{64}").matches(result.getProperty(name)))
        }
        return result
    }
    private fun transaction(values: Properties) = root.substringBeforeLast('/') + "/.smi-" + values.getProperty("id")
    /** Файлы сначала отправляются за пределы public_html. Старые хранятся до подтверждённого итога. */
    fun upload(site: File, expectedRemote: Map<String, String>, journal: File, releaseId: String): Map<String, String> {
        require(!journal.exists()) { "Сначала восстановите незавершённую выгрузку" }
        val sftp = connect()
        val local = localFiles(site)
        require(local.containsKey("index.html") && local.isNotEmpty())
        require(Regex("[0-9a-f]{32}").matches(releaseId))
        val all = local.keys + expectedRemote.keys
        require(all.none { name -> name.split('/').dropLast(1).runningFold("") { prefix, part -> if (prefix.isEmpty()) part else "$prefix/$part" }.drop(1).any { it in all } }) { "Смена файла на папку требует подготовки структуры сайта вручную" }
        for (name in local.keys) require(!exists(sftp, "$root/$name") || !sftp.lstat("$root/$name").isDir) { "На месте файла находится папка; подготовьте структуру сайта" }
        require(remoteFiles() == expectedRemote) { "Хостинг изменился после сравнения; подтвердите новый план" }
        val values = Properties().apply {
            setProperty("release", releaseId)
            setProperty("id", UUID.randomUUID().toString().replace("-", ""))
            setProperty("host", profile.host); setProperty("port", profile.port.toString())
            setProperty("user", profile.user); setProperty("root", root)
            expectedRemote.forEach { (name, sha) -> setProperty("old:$name", sha) }
            local.forEach { (name, sha) -> setProperty("new:$name", sha) }
        }
        val txn = transaction(values)
        require(!exists(sftp, txn)) { "Временная папка сервера уже существует" }
        writeJournal(journal, values)
        try {
            mkdirs(sftp, "$txn/new"); sftp.chmod(448, txn); mkdirs(sftp, "$txn/old")
            for ((name, sha) in local) {
                mkdirs(sftp, "$txn/new/" + name.substringBeforeLast('/', ""))
                File(site, name).inputStream().use { sftp.put(it, "$txn/new/$name") }
                require(hash(sftp, "$txn/new/$name") == sha) { "Загруженный файл не прошёл сверку" }
            }
            require(localFiles(site) == local && remoteFiles() == expectedRemote) { "Файлы изменились во время загрузки" }
            val changes = (local.keys + expectedRemote.keys).filter { local[it] != expectedRemote[it] }
                .sortedWith(compareBy({ it.endsWith("index.html") }, { it }))
            for (name in changes) {
                if (expectedRemote.containsKey(name)) {
                    mkdirs(sftp, "$txn/old/" + name.substringBeforeLast('/', ""))
                    sftp.rename("$root/$name", "$txn/old/$name")
                }
                if (local.containsKey(name)) {
                    mkdirs(sftp, "$root/" + name.substringBeforeLast('/', ""))
                    sftp.rename("$txn/new/$name", "$root/$name")
                }
            }
            val actual = remoteFiles()
            require(actual == local) { "Выпуск на сервере не прошёл полную сверку" }
            // journal остаётся до записи last_release; остановка/ошибка требует восстановления.
            return actual
        } catch (error: Exception) {
            runCatching { recover(journal) }
            throw IllegalStateException(if (journal.exists()) "Выгрузка прервана. Нужно восстановление; прежний подтверждённый выпуск не изменён."
                else "Выгрузка не завершена; прежние файлы восстановлены.", error)
        }
    }
    fun releaseInJournal(file: File): String = journal(file).getProperty("release", "")
    fun recover(file: File, keepPublished: Boolean = false) {
        val values = journal(file)
        val sftp = connect()
        val txn = transaction(values)
        val old = values.stringPropertyNames().filter { it.startsWith("old:") }.associate { it.substring(4) to values.getProperty(it) }
        val new = values.stringPropertyNames().filter { it.startsWith("new:") }.associate { it.substring(4) to values.getProperty(it) }
        if (keepPublished) {
            require(remoteFiles() == new) { "После подтверждённого выпуска сайт изменился; резервная копия сохранена" }
            finish(file); return
        }
        for (name in (old.keys + new.keys).sorted()) {
            val backup = "$txn/old/$name"
            val target = "$root/$name"
            if (exists(sftp, backup)) {
                if (hash(sftp, backup) != old[name]) {
                    if (!exists(sftp, target)) { mkdirs(sftp, target.substringBeforeLast('/')); sftp.rename(backup, target) }
                    throw IllegalStateException("Сайт изменился параллельно выкладке; чужая копия сохранена, нужен ручной разбор")
                }
                if (exists(sftp, target)) {
                    require(hash(sftp, target) == new[name]) { "На сервере появились чужие изменения; обе копии сохранены" }
                    sftp.rm(target)
                }
                mkdirs(sftp, target.substringBeforeLast('/')); sftp.rename(backup, target)
            } else if (name !in old && exists(sftp, target)) {
                require(hash(sftp, target) == new[name]) { "На сервере появились чужие изменения; файл сохранён" }
                sftp.rm(target)
            }
        }
        require(remoteFiles() == old) { "Восстановление неполное; повторите с прежним профилем" }
        finish(file)
    }
    fun finish(file: File) {
        val values = journal(file)
        val sftp = connect()
        val txn = transaction(values)
        fun remove(path: String, depth: Int) {
            require(depth < 28)
            if (!exists(sftp, path)) return
            require(sftp.lstat(path).isDir && !sftp.lstat(path).isLink)
            for (entry in sftp.ls(path)) {
                if (entry.filename == "." || entry.filename == "..") continue
                require(DocumentPaths.allowedName(entry.filename) && !entry.attrs.isLink)
                val child = "$path/${entry.filename}"
                if (entry.attrs.isDir) remove(child, depth + 1) else sftp.rm(child)
            }
            sftp.rmdir(path)
        }
        remove(txn, 0)
        check(file.delete()) { "Выпуск подтверждён; не удалось удалить локальный журнал" }
    }
    override fun close() { closed = true; channel?.disconnect(); session?.disconnect(); channel = null; session = null }
}
