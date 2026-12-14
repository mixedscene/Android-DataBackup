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
            Snapshot(pkg, 5L, payloads.map { Part(it.key, it.value.size.toLong()) })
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
                Socket(listener.inetAddress, listener.localPort).use { raw ->
                    MoveWire.connect(raw, false).use { tls ->
                        val code = MoveWire.code(tls)
                        MoveWire.send(DataInputStream(tls.inputStream), DataOutputStream(tls.outputStream), apps,
                            { _, part -> payloads.getValue(part.name).inputStream() }) {}
                        assertEquals(code, server.get(5, TimeUnit.SECONDS))
                    }
                }
            }
        } finally { worker.shutdownNow() }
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
