package com.dpsmpx.socialmediaimage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** Проводник/Total Commander получают обычную SAF-папку по выбору пользователя. */
class StudioDocumentsProvider : DocumentsProvider() {
    private val paths get() = DocumentPaths(File(context!!.filesDir, "studio"))
    override fun onCreate(): Boolean {
        for (name in listOf("workspace", "exports", "releases")) File(context!!.filesDir, "studio/$name").mkdirs()
        return true
    }
    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val values = mapOf(Root.COLUMN_ROOT_ID to "studio", Root.COLUMN_DOCUMENT_ID to "root",
            Root.COLUMN_TITLE to "SocialMediaImage", Root.COLUMN_SUMMARY to "Проект, сборки и экспорт",
            Root.COLUMN_FLAGS to (Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD), Root.COLUMN_ICON to R.drawable.ic_studio)
        cursor.addRow(cursor.columnNames.map { values[it] })
        return cursor
    }
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply { include(this, resolve(documentId)) }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            try { paths.children(parentDocumentId).forEach { include(this, it) } }
            catch (e: IllegalArgumentException) { throw FileNotFoundException(e.message) }
        }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        val entry = resolve(documentId)
        if (mode != "r" && !entry.writable) throw FileNotFoundException("Выпуск доступен только для чтения")
        val file = entry.file ?: throw FileNotFoundException("Это папка")
        if (file.isDirectory) throw FileNotFoundException("Это папка")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        try { paths.create(parentDocumentId, displayName, mimeType == Document.MIME_TYPE_DIR).id }
        catch (e: IllegalArgumentException) { throw FileNotFoundException(e.message) }
    override fun deleteDocument(documentId: String) {
        val e = resolve(documentId)
        if (!e.writable || '/' !in documentId) throw FileNotFoundException("Корень или выпуск удалить нельзя")
        val file = e.file ?: throw FileNotFoundException("Недоступно")
        if (!file.deleteRecursively()) throw FileNotFoundException("Не удалось удалить")
    }
    override fun renameDocument(documentId: String, displayName: String): String {
        val e = resolve(documentId)
        if (!e.writable || '/' !in documentId || !DocumentPaths.allowedName(displayName)) throw FileNotFoundException("Переименование недоступно")
        val target = resolve(documentId.substringBeforeLast('/') + "/" + displayName)
        if (target.file!!.exists() || !e.file!!.renameTo(target.file)) throw FileNotFoundException("Не удалось переименовать")
        return target.id
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        runCatching { resolve(parentDocumentId); resolve(documentId); parentDocumentId == "root" && documentId != "root" || documentId.startsWith(parentDocumentId + "/") }.getOrDefault(false)

    private fun resolve(id: String): DocumentPaths.Entry = try { paths.entry(id) }
        catch (e: IllegalArgumentException) { throw FileNotFoundException(e.message) }
    private fun include(cursor: MatrixCursor, e: DocumentPaths.Entry) {
        val directory = e.file == null || e.file.isDirectory
        var flags = 0
        if (e.writable) {
            flags = if (directory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
            if ('/' in e.id) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }
        val values = mapOf(Document.COLUMN_DOCUMENT_ID to e.id, Document.COLUMN_DISPLAY_NAME to e.name,
            Document.COLUMN_MIME_TYPE to if (directory) Document.MIME_TYPE_DIR else PreviewServer.mime(e.file!!.extension).substringBefore(';'),
            Document.COLUMN_FLAGS to flags, Document.COLUMN_SIZE to if (directory) 0 else e.file!!.length(),
            Document.COLUMN_LAST_MODIFIED to (e.file?.lastModified() ?: 0))
        cursor.addRow(cursor.columnNames.map { values[it] })
    }
    companion object {
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
