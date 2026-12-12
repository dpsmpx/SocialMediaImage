package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

class HostingIntegrationTest {
    @Test fun begetEnrollmentFindsOnlyTheStandardSiteOrUsesAnExplicitPath() {
        val location = System.getenv("SMI_SFTP_FIXTURE")
        assumeTrue(location != null)
        val fixture = File(location!!)
        val root = File(fixture, "ssh-home/dpsmpx.com/public_html")
        val other = File(fixture, "ssh-home/other-site/public_html").apply { mkdirs() }
        val settings = SshSettings("127.0.0.1", File(fixture, "port").readText().trim().toInt(),
            requireNotNull(System.getProperty("user.name")), "", File(fixture, "client").readText(), "",
            File(fixture, "known_hosts").readText())

        assertThrows(IllegalArgumentException::class.java) { Hosting(settings) }
        Hosting.forBegetEnrollment(settings).use { client ->
            val missing = assertThrows(IllegalArgumentException::class.java) { client.verifyEnrollment() }
            assertTrue(missing.message.orEmpty().contains("стандартному пути"))
        }
        check(requireNotNull(root.parentFile).mkdirs())
        Files.createSymbolicLink(root.toPath(), other.toPath())
        Hosting.forBegetEnrollment(settings).use { client ->
            assertThrows(IllegalArgumentException::class.java) { client.verifyEnrollment() }
        }
        Files.delete(root.toPath())
        check(root.mkdirs())
        Hosting.forBegetEnrollment(settings).use { client ->
            val (path, key) = client.verifyEnrollment()
            assertEquals(root.canonicalPath, path)
            assertEquals(settings.knownHosts.trim().split(' ').take(3).joinToString(" "), key.trim())
        }
        Hosting.forBegetEnrollment(settings.copy(root = other.canonicalPath)).use { client ->
            assertEquals(other.canonicalPath, client.verifyEnrollment().first)
        }
    }

    @Test fun generatedKeyUsesPinnedServerAndRegistersRevocableSiteAccess() {
        val location = System.getenv("SMI_SFTP_FIXTURE")
        assumeTrue(location != null)
        val fixture = File(location!!)
        val root = File(fixture, "enrolled-site/public_html").apply { mkdirs() }
        val state = File(root.parentFile, ".smi-state").apply { mkdirs() }
        Files.setPosixFilePermissions(state.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        val config = File(state, "config.json").apply { writeText("""{"telegram_chat_id":"123"}""") }
        val key = newEnrollmentKey()
        val authorized = File(fixture, "ssh-home/.ssh/authorized_keys")
        authorized.appendText("\n${key.publicKey}\n")
        val hostBlob = Base64.getDecoder().decode(File(fixture, "host.pub").readText().split(' ')[1])
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(hostBlob))
        val settings = SshSettings("127.0.0.1", File(fixture, "port").readText().trim().toInt(),
            requireNotNull(System.getProperty("user.name")), root.canonicalPath, key.privateKey, "", "", fingerprint)
        val token = randomSiteKey()
        Hosting(settings.copy(fingerprint = "SHA256:" + "A".repeat(43))).use { client ->
            assertThrows(com.jcraft.jsch.JSchException::class.java) { client.verifyConnection() }
        }
        val known = Hosting(settings).use { it.verifyConnection() }
        assertTrue(known.contains(" ssh-ed25519 "))
        Hosting(settings.copy(knownHosts = known, fingerprint = "")).use { client ->
            client.registerSiteKey(token)
            client.registerSiteKey(token)
            val file = File(state, "app-keys/${digestHex(token)}.key")
            assertEquals("smi-site-access/v1\n", file.readText())
            assertEquals("""{"telegram_chat_id":"123"}""", config.readText())
            assertFalse(File(root, ".smi-state").exists())
            client.revokeSiteKey(token)
            client.revokeSiteKey(token)
            assertFalse(file.exists())
        }
    }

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
