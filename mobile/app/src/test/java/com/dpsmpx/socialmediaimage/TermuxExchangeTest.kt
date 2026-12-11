package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Test
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class TermuxExchangeTest {
    @Test fun onlyMatchingCapabilityCanSupplyTheResult() {
        TermuxExchange().use { exchange ->
            val result = CompletableFuture.supplyAsync { exchange.receive(5000) }
            Socket("127.0.0.1", exchange.port).use {
                it.soTimeout = 1500
                it.getOutputStream().write(ByteArray(32))
                assertEquals(-1, it.getInputStream().read())
            }
            val nonce = exchange.nonce.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val payload = """{"host":"localhost"}"""
            Socket("127.0.0.1", exchange.port).use {
                it.soTimeout = 1500
                val out = DataOutputStream(it.getOutputStream())
                out.write(nonce)
                out.writeInt(payload.length)
                out.writeBytes(payload)
                assertEquals(1, it.getInputStream().read())
            }
            assertEquals(payload, result.get(2, TimeUnit.SECONDS))
        }
    }
}
