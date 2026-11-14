package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HostingIntegrationTest {
    @Test fun realSftpPreservesCertificateFilesRecoversAndRejectsChangedServer() {
        val location = System.getenv("SMI_SFTP_FIXTURE")
        assumeTrue("Нужна локальная SSH-фикстура; личные серверы не используются", location != null)
        val fixture = File(location!!)
        val root = File(fixture, "public_html")
        root.deleteRecursively(); root.mkdirs()
        val initial = mapOf("index.html" to "<html>previous</html>", "style.css" to "old", "old.txt" to "retired")
        initial.forEach { (name, value) -> File(root, name).writeText(value) }
        val protected = File(root, ".well-known/acme-challenge/certificate").apply { requireNotNull(parentFile).mkdirs(); writeText("keep") }
        val settings = SshSettings("127.0.0.1", File(fixture, "port").readText().trim().toInt(), requireNotNull(System.getProperty("user.name")),
            root.canonicalPath, File(fixture, "client").readText(), "", File(fixture, "known_hosts").readText())
        val local = Files.createTempDirectory("smi-upload-").toFile()
        val download = Files.createTempDirectory("smi-download-").toFile()
        val journal = File(local.parentFile, local.name + ".properties")
        try {
            File(local, "index.html").writeText("<html>new</html>")
            File(local, "style.css").writeText("new css")
            File(local, "new.txt").writeText("added")
            Hosting(settings).use { hosting ->
                val before = hosting.download(download)
                assertEquals(initial.keys, before.keys)
                assertEquals("keep", protected.readText())
                val uploaded = hosting.upload(local, before, journal, "b".repeat(32))
                assertFalse(File(root, "old.txt").exists())
                assertEquals("<html>new</html>", File(root, "index.html").readText())
                assertEquals(uploaded, hosting.remoteFiles())
                assertTrue(journal.exists())
                hosting.recover(journal)
                initial.forEach { (name, value) -> assertEquals(value, File(root, name).readText()) }
                assertFalse(File(root, "new.txt").exists())
                assertFalse(journal.exists())
                hosting.upload(local, before, journal, "c".repeat(32))
            }
            Hosting(settings).use { hosting ->
                assertEquals("c".repeat(32), hosting.releaseInJournal(journal))
                hosting.recover(journal, keepPublished = true)
                assertFalse(journal.exists())
                assertEquals("<html>new</html>", File(root, "index.html").readText())
                val before = hosting.remoteFiles()
                File(root, "index.html").writeText("outside update")
                assertThrows(IllegalArgumentException::class.java) { hosting.upload(local, before, journal, "d".repeat(32)) }
                assertEquals("outside update", File(root, "index.html").readText())
                assertFalse(journal.exists())
            }
            assertEquals("keep", protected.readText())
            val wrongKey = settings.knownHosts.substringBefore(' ') + " " + File(fixture, "client.pub").readText()
            Hosting(settings.copy(knownHosts = wrongKey)).use { hosting ->
                assertThrows(com.jcraft.jsch.JSchException::class.java) { hosting.remoteFiles() }
            }
            // Отказ второй живой записи: первая должна автоматически вернуться назад.
            val blocked = File(root, "blocked").apply { mkdirs() }
            File(blocked, "x.txt").writeText("before")
            File(local, "a.txt").writeText("first change")
            File(local, "blocked").mkdirs(); File(local, "blocked/x.txt").writeText("after")
            Hosting(settings).use { hosting ->
                val before = hosting.remoteFiles()
                check(blocked.setWritable(false, false))
                try {
                    assertThrows(IllegalStateException::class.java) { hosting.upload(local, before, journal, "e".repeat(32)) }
                    assertFalse(journal.exists())
                    assertFalse(File(root, "a.txt").exists())
                    assertEquals(before, hosting.remoteFiles())
                } finally { blocked.setWritable(true, true) }
            }
        } finally { local.deleteRecursively(); download.deleteRecursively(); journal.delete() }
    }
}
