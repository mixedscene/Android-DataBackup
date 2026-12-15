package com.xayah.databackup.move

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MoveWireTest {
    private fun app(index: Int = 0) = MoveApp(
        index, "org.example.demo", 42L, true,
        listOf(MovePart("apk.tar", 300000), MovePart("user.tar.lz4", 50000)),
        packMeta("{\"packageName\":\"org.example.demo\"}"),
    )

    @Test fun codecRoundTrip() {
        val samples = listOf("", "a", "ab", "abc", "手机搬家", "x".repeat(1000))
        samples.forEach { assertEquals(it, decodeText(encodeText(it))) }
        val bytes = ByteArray(256) { it.toByte() }
        assertArrayEquals(bytes, unb64(b64(bytes)))
        assertEquals("{\"a\":1}", unpackMeta(packMeta("{\"a\":1}")))
        assertThrows(IllegalArgumentException::class.java) { unb64("abc") }
    }

    @Test fun manifestRoundTrip() {
        val expected = app(3)
        val wire = ByteArrayOutputStream()
        DataOutputStream(wire).writeApp(expected)
        val line = MoveLine(DataInputStream(ByteArrayInputStream(wire.toByteArray())))
        assertEquals(expected, line.readApp())
    }

    @Test fun rejectInvalidManifest() {
        assertThrows(IllegalArgumentException::class.java) { MovePart("../apk.tar", 1) }
        assertThrows(IllegalArgumentException::class.java) { MovePart("apk.tar", 0) }
        assertThrows(IllegalArgumentException::class.java) { MovePart("apk.zip", 10) }
        val withoutApk = "APP 0 org.example.demo 1 0 1\nPART user.tar 5\nMETA x\nEND\n"
        val line = MoveLine(DataInputStream(ByteArrayInputStream(withoutApk.toByteArray())))
        assertThrows(IllegalArgumentException::class.java) { line.readApp() }
        val badPackage = "APP 0 ../evil 1 0 1\nPART apk.tar 5\nMETA x\nEND\n"
        val other = MoveLine(DataInputStream(ByteArrayInputStream(badPackage.toByteArray())))
        assertThrows(IllegalArgumentException::class.java) { other.readApp() }
        val truncated = "APP 0 org.example.demo 1 0 1\nPART apk.tar 5\n"
        val cut = MoveLine(DataInputStream(ByteArrayInputStream(truncated.toByteArray())))
        assertThrows(Exception::class.java) { cut.readApp() }
    }

    @Test fun rangeTransferVerifiesDigest() {
        val source = File.createTempFile("move-source", ".bin")
        val target = File.createTempFile("move-target", ".bin")
        try {
            val payload = ByteArray(300000) { (it % 251).toByte() }
            source.writeBytes(payload)
            val wire = ByteArrayOutputStream()
            MoveWire.sendRange(DataOutputStream(wire), source, 1000, 200000)
            val input = DataInputStream(ByteArrayInputStream(wire.toByteArray()))
            assertEquals(listOf("OK", "200000"), MoveLine(input).fields())
            var received = 0L
            val verified = RandomAccessFile(target, "rw").use {
                MoveWire.receiveRange(input, it, 1000, 200000) { n -> received += n }
            }
            assertTrue(verified)
            assertEquals(200000L, received)
            assertArrayEquals(payload.copyOfRange(1000, 201000), target.readBytes().copyOfRange(1000, 201000))
            assertThrows(IllegalArgumentException::class.java) {
                MoveWire.sendRange(DataOutputStream(ByteArrayOutputStream()), source, 299000, 5000)
            }
        } finally {
            source.delete()
            target.delete()
        }
    }

    @Test fun rejectTamperedRange() {
        val wire = ByteArrayOutputStream()
        val out = DataOutputStream(wire)
        out.line("OK 3")
        out.write("abc".toByteArray())
        out.write(MessageDigest.getInstance("SHA-256").digest("abd".toByteArray()))
        out.flush()
        val input = DataInputStream(ByteArrayInputStream(wire.toByteArray()))
        MoveLine(input).fields()
        val target = File.createTempFile("move-tampered", ".bin")
        try {
            val verified = RandomAccessFile(target, "rw").use { MoveWire.receiveRange(input, it, 0, 3) {} }
            assertFalse(verified)
        } finally {
            target.delete()
        }
    }

    @Test(timeout = 40000) fun sessionWithParallelChannels() {
        val payload = ByteArray(400000) { it.toByte() }
        val dir = File.createTempFile("move-app", "").apply { delete(); mkdirs() }
        File(dir, "apk.tar").writeBytes(payload)
        val expected = app(0).copy(keepData = false, parts = listOf(MovePart("apk.tar", payload.size.toLong())))
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { listener ->
                val server = worker.submit<String> {
                    val sockets = List(3) { listener.accept() }
                    val identity = MoveWire.identity()
                    val controlTls = MoveWire.connect(sockets[0], true, identity)
                    assertTrue(MoveWire.channel(controlTls, MOVE_CONTROL))
                    val control = MoveChannel(controlTls)
                    val dataTls = MoveWire.connect(sockets[1], true, identity)
                    assertTrue(MoveWire.channel(dataTls, MOVE_DATA))
                    val data = MoveChannel(dataTls)
                    assertEquals(listOf("HELLO", MOVE_VERSION.toString(), "123456", "2"), control.line.fields())
                    control.out.line("READY")
                    assertEquals(listOf("START", "1"), control.line.fields())
                    control.out.line("GO")
                    assertEquals(expected, control.line.readApp())
                    repeat(2) {
                        val get = data.line.fields()
                        assertEquals("GET", get[0])
                        MoveWire.sendRange(data.out, File(dir, "apk.tar"), get[3].toLong(), get[4].toLong())
                    }
                    assertEquals(listOf("ACK", "0"), control.line.fields())
                    assertEquals("FIN", control.line.fields()[0])
                    control.out.line("BYE")
                    val code = MoveWire.code(controlTls, "123456")
                    sockets.forEach { it.close() }
                    code
                }
                val sockets = List(3) { Socket(listener.inetAddress, listener.localPort) }
                val identity = MoveWire.identity()
                val controlTls = MoveWire.connect(sockets[0], false, identity)
                assertTrue(MoveWire.channel(controlTls, MOVE_CONTROL))
                val control = MoveChannel(controlTls)
                val dataTls = MoveWire.connect(sockets[1], false, identity)
                assertTrue(MoveWire.channel(dataTls, MOVE_DATA))
                val data = MoveChannel(dataTls)
                control.out.line("HELLO $MOVE_VERSION 123456 2")
                assertEquals("READY", control.line.fields()[0])
                control.out.line("START 1")
                assertEquals("GO", control.line.fields()[0])
                control.out.writeApp(expected)
                val target = File(dir, "received")
                listOf(0L to 200000L, 200000L to 200000L).forEach { (offset, length) ->
                    data.out.line("GET 0 apk.tar $offset $length")
                    assertEquals(listOf("OK", length.toString()), data.line.fields())
                    val verified = RandomAccessFile(target, "rw").use {
                        MoveWire.receiveRange(data.input, it, offset, length) {}
                    }
                    assertTrue(verified)
                }
                assertArrayEquals(payload, target.readBytes())
                control.out.line("ACK 0")
                control.out.line("FIN")
                assertEquals("BYE", control.line.fields()[0])
                val clientCode = MoveWire.code(controlTls, "123456")
                // Close the client side before waiting, otherwise the server's TLS close can block.
                sockets.forEach { it.close() }
                assertEquals(clientCode, server.get(10, TimeUnit.SECONDS))
                assertEquals(19, clientCode.length)
            }
        } finally {
            worker.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
