package com.dpsmpx.socialmediaimage

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** Одноразовый ответ Termux. Секрет метки не попадает в Intent или вывод терминала. */
internal class TermuxExchange : AutoCloseable {
    private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val secret = ByteArray(32).also(SecureRandom()::nextBytes)
    val port: Int get() = listener.localPort
    val nonce: String get() = secret.joinToString("") { "%02x".format(it) }
    @Volatile private var client: Socket? = null

    fun receive(waitMillis: Long = 180_000): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        while (!listener.isClosed) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) break
            listener.soTimeout = remaining.toInt()
            val socket = try { listener.accept() } catch (_: SocketTimeoutException) { break }
            client = socket
            try {
                socket.use {
                    if (listener.isClosed) return@use
                    it.soTimeout = minOf(remaining, 3000).toInt()
                    val input = DataInputStream(it.getInputStream())
                    val received = ByteArray(32)
                    input.readFully(received)
                    if (!MessageDigest.isEqual(received, secret)) return@use
                    val size = input.readInt()
                    if (size !in 1..8192) return@use
                    val body = ByteArray(size)
                    input.readFully(body)
                    try {
                        it.getOutputStream().write(1)
                        return body.toString(Charsets.UTF_8)
                    } finally { body.fill(0) }
                }
            } catch (_: IOException) {
                // Неполное обращение не расходует одноразовый ответ.
            } finally { client = null }
        }
        throw IllegalStateException("Нет ответа Termux. Проверьте разрешение, allow-external-apps и пакеты python и openssh")
    }

    override fun close() {
        listener.close()
        client?.close()
        secret.fill(0)
    }
}
