package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket
import java.net.URI
import java.nio.file.Files

class LocalStorageTest {
    @Test fun documentTreeExcludesSecretsTraversalAndSymlinksAndKeepsReleasesReadOnly() {
        val root = Files.createTempDirectory("smi-docs-").toFile()
        try {
            File(root, "workspace").mkdirs(); File(root, "releases").mkdirs(); File(root, "exports").mkdirs()
            File(root, "private").mkdirs(); File(root, "private/token").writeText("скрыто")
            File(root, "workspace/.env").writeText("скрыто")
            File(root, "workspace/пост.md").writeText("статья")
            val paths = DocumentPaths(root)
            assertEquals(listOf("workspace", "releases", "exports"), paths.children("root").map { it.id })
            assertEquals(listOf("пост.md"), paths.children("workspace").map { it.name })
            for (id in listOf("private/token", "workspace/../private/token", "workspace/.env", "workspace/key.pem", "workspace/a\\b")) {
                assertThrows(IllegalArgumentException::class.java) { paths.entry(id) }
            }
            assertFalse(paths.entry("releases").writable)
            assertThrows(IllegalArgumentException::class.java) { paths.create("releases", "new", false) }
            val link = File(root, "workspace/link")
            Files.createSymbolicLink(link.toPath(), File(root, "private").toPath())
            assertThrows(IllegalArgumentException::class.java) { paths.entry("workspace/link/token") }
            assertFalse(paths.children("workspace").any { it.name == "link" })
            assertTrue(paths.create("workspace", "новая.md", false).file!!.isFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun browserGetsCompleteSiteButCannotReadOtherDirectoriesOrUseAnotherHost() {
        val root = Files.createTempDirectory("smi-preview-").toFile()
        try {
            val site = File(root, "site").apply { mkdirs() }
            File(root, "secret.txt").writeText("скрыто")
            File(site, "index.html").writeText("<html><a href=\"/article/\">Статья</a><link href=\"/style.css\"></html>")
            File(site, "article").mkdirs(); File(site, "article/index.html").writeText("полная статья")
            File(site, "style.css").writeText("body{background:url('/a.png')}")
            File(site, "a.png").writeBytes(byteArrayOf(1, 2, 3, 4))
            PreviewServer(site).use { server ->
                val uri = URI(server.url)
                val first = get(uri, uri.path)
                assertTrue(first.startsWith("HTTP/1.1 200"))
                assertTrue(first.contains("href=\"${uri.path}article/\""))
                assertTrue(get(uri, uri.path + "article/").contains("полная статья"))
                assertTrue(get(uri, uri.path + "style.css").contains("url('${uri.path}a.png')"))
                assertTrue(get(uri, "/").startsWith("HTTP/1.1 404"))
                assertTrue(get(uri, uri.path + "%2e%2e/secret.txt").startsWith("HTTP/1.1 404"))
                assertTrue(get(uri, uri.path, "other.invalid").startsWith("HTTP/1.1 403"))
                val head = get(uri, uri.path, method = "HEAD")
                assertTrue(head.startsWith("HTTP/1.1 200")); assertTrue(head.endsWith("\r\n\r\n"))
                val range = get(uri, uri.path + "a.png", extra = "Range: bytes=1-2\r\n")
                assertTrue(range.startsWith("HTTP/1.1 206")); assertTrue(range.contains("Content-Range: bytes 1-2/4"))
            }
        } finally { root.deleteRecursively() }
    }

    private fun get(uri: URI, path: String, host: String = "127.0.0.1:${uri.port}", method: String = "GET", extra: String = ""): String =
        Socket("127.0.0.1", uri.port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write("$method $path HTTP/1.1\r\nHost: $host\r\n${extra}\r\n".toByteArray())
            socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
}
