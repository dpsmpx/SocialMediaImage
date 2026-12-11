package com.dpsmpx.socialmediaimage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** На диске только шифротекст Keystore, не попадающий в SAF, backup и экспорт. */
class AccessVault(context: Context) {
    private val target = AtomicFile(File(context.filesDir, "studio/private/access.vault"))
    fun exists(): Boolean = target.baseFile.isFile
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(300, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setUnlockedDeviceRequired(true).build())
        }.generateKey()
    }
    fun save(profile: JSONObject) {
        val raw = profile.toString().toByteArray(Charsets.UTF_8)
        require(raw.size <= LIMIT) { "Профиль больше 2 МБ" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key())
            target.baseFile.parentFile!!.mkdirs()
            val stream = target.startWrite()
            try {
                stream.write(cipher.iv.size); stream.write(cipher.iv); stream.write(cipher.doFinal(raw))
                target.finishWrite(stream)
            } catch (e: Exception) { target.failWrite(stream); throw e }
        } finally { raw.fill(0) }
    }
    fun load(): JSONObject {
        require(target.baseFile.isFile) { "Сначала импортируйте профиль подключений" }
        val bytes = target.openRead().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer); if (n < 0) break
                require(out.size() + n <= LIMIT + 64) { "Хранилище доступов повреждено" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        try {
            val size = bytes.firstOrNull()?.toInt() ?: 0
            require(size == 12 && bytes.size in 29..LIMIT + 32) { "Хранилище доступов повреждено; импортируйте профиль снова" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
            return try { JSONObject(plain.toString(Charsets.UTF_8)) } finally { plain.fill(0) }
        } finally { bytes.fill(0) }
    }
    fun delete() { target.delete() }
    companion object { const val LIMIT = 2 * 1024 * 1024; private const val ALIAS = "smi-access-v1" }
}
