package com.dpsmpx.socialmediaimage

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal class EnrollmentKey(privatePart: String, publicPart: String) {
    val privateKey = privatePart
    val publicKey = publicPart
}

internal fun configureSsh() {
    // Chaquopy и Android используют классы BC, системный provider остаётся прежним.
    JSch.setConfig("signature.ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
    JSch.setConfig("signature.ed448", "com.jcraft.jsch.bc.SignatureEd448")
    JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
}

internal fun randomSiteKey(): String = ByteArray(32).also(SecureRandom()::nextBytes)
    .joinToString("") { "%02x".format(it) }

internal fun digestHex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun newEnrollmentKey(): EnrollmentKey {
    val key = Ed25519PrivateKeyParameters(SecureRandom())
    val raw = OpenSSHPrivateKeyUtil.encodePrivateKey(key)
    try {
        val armored = StringWriter()
        PemWriter(armored).use { it.writeObject(PemObject("OPENSSH PRIVATE KEY", raw)) }
        val publicPart = Base64.getEncoder().encodeToString(OpenSSHPublicKeyUtil.encodePublicKey(key.generatePublicKey()))
        return EnrollmentKey(armored.toString(), "ssh-ed25519 $publicPart SocialMediaImage-${randomSiteKey().take(12)}")
    } finally { raw.fill(0) }
}

internal class PinnedHostKey(private val expected: String) : HostKeyRepository {
    init { require(Regex("SHA256:[A-Za-z0-9+/]{43}").matches(expected)) { "Введите подтверждённый отпечаток SSH в формате SHA256:…" } }

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val actual = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        return if (MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }

    override fun add(hostkey: HostKey?, userinfo: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "Pinned SHA-256"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}
