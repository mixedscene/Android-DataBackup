package com.xayah.databackup.move

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MoveWireTest {
    @Test(timeout = 30000) fun tlsAndMultipleBackups() {
        val payloads = mapOf("apk.tar.zst" to ByteArray(400000) { it.toByte() }, "user.tar.zst" to byteArrayOf(4, 5))
        val apps = listOf("org.example.first", "org.example.second").map { pkg ->
            Snapshot(pkg, 5L, payloads.map { Part(it.key, it.value.size.toLong()) }, "测试应用", "1.5")
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { listener ->
                val server = worker.submit<String> {
                    listener.accept().use { raw ->
                        MoveWire.connect(raw, true).use { tls ->
                            val code = MoveWire.code(tls)
                            val input = DataInputStream(tls.inputStream)
                            val out = DataOutputStream(tls.outputStream)
                            assertEquals(apps, MoveWire.header(input))
                            MoveWire.ack(out)
                            for (app in apps) {
                                if (app == apps.last()) {
                                    assertEquals(64, MoveWire.requestDigest(input, out).length)
                                }
                                MoveWire.requestPartTransfer(out, false)
                                for (part in app.parts) {
                                    val bytes = ByteArrayOutputStream()
                                    MoveWire.receivePart(input, bytes, part) {}
                                    assertArrayEquals(payloads.getValue(part.name), bytes.toByteArray())
                                }
                                MoveWire.ack(out)
                            }
                            code
                        }
                    }
                }
                val clientCode = Socket(listener.inetAddress, listener.localPort).use { raw ->
                    MoveWire.connect(raw, false).use { tls ->
                        val code = MoveWire.code(tls)
                        MoveWire.send(DataInputStream(tls.inputStream), DataOutputStream(tls.outputStream), apps,
                            { _, part -> payloads.getValue(part.name).inputStream() }) {}
                        code
                    }
                }
                // The server's TLS close may wait for the client to close its side.
                assertEquals(clientCode, server.get(5, TimeUnit.SECONDS))
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun retryReusesExistingSnapshot() {
        val reply = ByteArrayOutputStream()
        val receiver = DataOutputStream(reply)
        MoveWire.ack(receiver)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val payload = byteArrayOf(1, 2, 3)
        digest.update("apk.tar".toByteArray())
        digest.update(java.security.MessageDigest.getInstance("SHA-256").digest(payload))
        val expected = digest.digest()
        val response = ByteArrayOutputStream()
        MoveWire.ack(DataOutputStream(response))
        response.write(expected)
        MoveWire.requestDigest(DataInputStream(response.toByteArray().inputStream()), receiver)
        MoveWire.requestPartTransfer(receiver, true)
        val sent = ByteArrayOutputStream()
        val app = Snapshot("org.example.demo", 1L, listOf(Part("apk.tar", 3L)))
        MoveWire.send(DataInputStream(reply.toByteArray().inputStream()), DataOutputStream(sent),
            listOf(app), { _, _ -> payload.inputStream() }) {}
        val input = DataInputStream(sent.toByteArray().inputStream())
        assertEquals(listOf(app), MoveWire.header(input))
        MoveWire.awaitAck(input)
        assertArrayEquals(expected, ByteArray(32).also { input.readFully(it) })
        assertEquals(-1, input.read())
    }

    @Test fun rejectDamagedAndIncompleteData() {
        val part = Part("apk.tar", 3)
        assertThrows(EOFException::class.java) {
            MoveWire.receivePart(DataInputStream(ByteArray(2).inputStream()), ByteArrayOutputStream(), part) {}
        }
        assertThrows(IllegalStateException::class.java) {
            MoveWire.receivePart(DataInputStream(ByteArray(35).inputStream()), ByteArrayOutputStream(), part) {}
        }
    }

    @Test fun rejectInvalidManifest() {
        val apk = Part("apk.tar", 10)
        assertThrows(IllegalArgumentException::class.java) { Part("../apk.tar", 1) }
        assertThrows(IllegalArgumentException::class.java) { Part("apk.tar", Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { Snapshot("../dir", 1, listOf(apk)) }
        assertThrows(IllegalArgumentException::class.java) { Snapshot("a.b", 1, listOf(apk, apk)) }
        assertThrows(IllegalArgumentException::class.java) { Snapshot("a.b", 1, listOf(Part("user.tar", 2))) }
    }
}
