package com.dpsmpx.socialmediaimage

import java.io.File

/** SAF видит только пользовательские материалы; доступы и разрешения службы вне дерева (Д56). */
class DocumentPaths(private val studio: File) {
    private val roots = mapOf("workspace" to "Рабочий проект", "releases" to "Сборки и выпуски", "exports" to "Экспорт")
    data class Entry(val id: String, val file: File?, val name: String, val writable: Boolean)

    fun entry(id: String): Entry {
        if (id == "root") return Entry(id, null, "SocialMediaImage", false)
        val parts = id.split('/', limit = 2)
        val kind = parts[0]
        require(kind in roots) { "Недоступная папка" }
        val relative = parts.getOrNull(1).orEmpty()
        if (relative.isNotEmpty()) {
            require(relative.split('/').all { allowedName(it) }) { "Недопустимый путь" }
        }
        val base = File(studio, kind).canonicalFile
        val target = if (relative.isEmpty()) base else File(base, relative)
        val canonical = target.canonicalFile
        require(canonical == target.absoluteFile && (canonical == base || canonical.path.startsWith(base.path + File.separator))) { "Путь вне хранилища" }
        return Entry(id, target, if (relative.isEmpty()) roots.getValue(kind) else target.name, kind != "releases")
    }

    fun children(id: String): List<Entry> {
        if (id == "root") return roots.keys.map(::entry)
        val folder = entry(id).file ?: return emptyList()
        return folder.listFiles().orEmpty().filter { allowedName(it.name) }
            .mapNotNull { runCatching { entry(id + "/" + it.name) }.getOrNull() }
            .sortedWith(compareBy({ it.file?.isDirectory != true }, { it.name.lowercase() }))
    }

    fun create(parent: String, name: String, directory: Boolean): Entry {
        val p = entry(parent)
        require(p.writable && p.file?.isDirectory == true && allowedName(name)) { "Запись недоступна" }
        val target = entry(parent + "/" + name)
        val file = requireNotNull(target.file) { "Запись недоступна" }
        require(!file.exists()) { "Файл уже существует" }
        check(if (directory) file.mkdir() else file.createNewFile()) { "Не удалось создать файл" }
        return target
    }

    companion object {
        fun allowedName(name: String): Boolean = name.isNotBlank() && name !in setOf(".", "..", ".git", ".ssh", ".env", ".secrets", ".aws", "credentials.json", "local.properties") &&
            !name.startsWith(".env.") && name.none { it == '/' || it == '\\' || it == ':' || it.code < 32 } &&
            listOf(".key", ".pem", ".jks", ".keystore", ".p12", ".pfx").none { name.endsWith(it, ignoreCase = true) }
    }
}
