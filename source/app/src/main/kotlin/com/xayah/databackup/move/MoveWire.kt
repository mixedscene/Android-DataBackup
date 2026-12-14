package com.xayah.databackup.move

import java.io.*
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.*
import okhttp3.tls.HeldCertificate
import okhttp3.tls.HandshakeCertificates

internal data class Part(val name: String, val size: Long) {
    init {
        require(name.matches(Regex("(apk|user|user_de|data|obb|media)\\.tar(\\.zst|\\.lz4)?")))
        require(size in 1..(1L shl 40))
    }
}

internal data class Snapshot(
    val pkg: String, val version: Long, val parts: List<Part>,
    val label: String = pkg, val versionName: String = version.toString()
) {
    init {
        require(pkg.length <= 220 && pkg.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")))
        require(version >= 0 && parts.size in 1..6 && parts.distinctBy { it.name }.size == parts.size)
        require(parts.map { it.name.substringAfter('.') }.distinct().size == 1)
        require(parts.any { it.name.startsWith("apk.") }) { "备份不含安装包" }
        require(label.length <= 256 && versionName.length <= 128)
    }
    val bytes get() = parts.sumOf { it.size }
}

internal object MoveWire {
    private const val MAGIC = 0x504d0002
    private const val ACK = 0x41
    private const val CHECK_COPY = 0x43
    private const val SEND = 0x53
    private const val REUSE = 0x52
    private const val HASHING = 0x48

    // No public CA is involved. Both people must compare the same pair of ephemeral
    // TLS identities before either side discloses a manifest or accepts any data.
    fun connect(raw: Socket, server: Boolean): SSLSocket {
        val identity = HeldCertificate.Builder().commonName("PhoneMove").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(identity).build()
        val peer = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = checkPeer(chain)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = checkPeer(chain)
            private fun checkPeer(chain: Array<X509Certificate>) {
                require(chain.size == 1)
                chain.single().verify(chain.single().publicKey)
            }
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(keys.keyManager), arrayOf(peer), null)
        val tls = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        tls.useClientMode = !server
        if (server) tls.needClientAuth = true
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        tls.soTimeout = 20000
        tls.startHandshake()
        tls.soTimeout = 180000
        return tls
    }

    fun code(tls: SSLSocket): String {
        val s = tls.session
        val pair = listOf(checkNotNull(s.localCertificates).first(), s.peerCertificates.first())
        val hash = MessageDigest.getInstance("SHA-256")
        (if (tls.useClientMode) pair else pair.reversed()).forEach { hash.update(it.encoded) }
        return hash.digest().take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
    }

    fun header(out: DataOutputStream, apps: List<Snapshot>) {
        require(apps.size in 1..500)
        out.writeInt(MAGIC)
        out.writeInt(apps.size)
        for (app in apps) {
            out.writeUTF(app.pkg)
            out.writeLong(app.version)
            out.writeUTF(app.label)
            out.writeUTF(app.versionName)
            out.writeInt(app.parts.size)
            for (part in app.parts) {
                out.writeUTF(part.name)
                out.writeLong(part.size)
            }
        }
        out.flush()
    }

    fun header(input: DataInputStream): List<Snapshot> {
        require(input.readInt() == MAGIC) { "请在两台手机使用同一版本" }
        val count = input.readInt()
        require(count in 1..500)
        return List(count) {
            val name = input.readUTF()
            val version = input.readLong()
            val label = input.readUTF()
            val versionName = input.readUTF()
            val n = input.readInt()
            require(n in 1..6)
            Snapshot(name, version, List(n) { Part(input.readUTF(), input.readLong()) }, label, versionName)
        }.also { require(it.distinctBy { app -> app.pkg }.size == count) }
    }

    fun ack(out: DataOutputStream) { out.writeByte(ACK); out.flush() }
    fun awaitAck(input: DataInputStream) = check(input.readUnsignedByte() == ACK) { "对方未确认" }

    fun copy(src: InputStream, dst: OutputStream, length: Long, tick: (Long) -> Unit): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var remaining = length
        while (remaining > 0) {
            val n = src.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n <= 0) throw EOFException("备份不完整或连接中断")
            digest.update(buffer, 0, n)
            dst.write(buffer, 0, n)
            remaining -= n
            tick(n.toLong())
        }
        return digest.digest()
    }

    private fun fingerprint(app: Snapshot, open: (Part) -> InputStream, tick: (Long) -> Unit): ByteArray {
        val fingerprint = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        for (part in app.parts) {
            fingerprint.update(part.name.toByteArray())
            open(part).use { src ->
                fingerprint.update(copy(src, sink, part.size, tick))
                check(src.read() == -1) { "备份发生变化" }
            }
        }
        return fingerprint.digest()
    }

    fun requestDigest(input: DataInputStream, out: DataOutputStream): String {
        out.writeByte(CHECK_COPY)
        out.flush()
        var state = input.readUnsignedByte()
        while (state == HASHING) state = input.readUnsignedByte()
        check(state == ACK) { "备份摘要响应异常" }
        val bytes = ByteArray(32)
        input.readFully(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun requestPartTransfer(out: DataOutputStream, reuse: Boolean) {
        out.writeByte(if (reuse) REUSE else SEND)
        out.flush()
    }

    fun send(input: DataInputStream, out: DataOutputStream, apps: List<Snapshot>,
             open: (Snapshot, Part) -> InputStream, tick: (Long) -> Unit) {
        header(out, apps)
        awaitAck(input)
        for (app in apps) {
            var command = input.readUnsignedByte()
            if (command == CHECK_COPY) {
                var last = System.nanoTime()
                val digest = fingerprint(app, { open(app, it) }) {
                    tick(0)
                    val now = System.nanoTime()
                    if (now - last >= 15000000000L) {
                        out.writeByte(HASHING)
                        out.flush()
                        last = now
                    }
                }
                out.writeByte(ACK)
                out.write(digest)
                out.flush()
                command = input.readUnsignedByte()
                if (command == REUSE) {
                    tick(app.bytes)
                    continue
                }
            }
            check(command == SEND) { "未知的备份接收状态" }
            for (part in app.parts) {
                open(app, part).use { src ->
                    val digest = copy(src, out, part.size, tick)
                    check(src.read() == -1) { "备份在传输中被更改" }
                    out.write(digest)
                }
            }
            out.flush()
            awaitAck(input)
        }
    }

    fun receivePart(input: DataInputStream, output: OutputStream, part: Part, tick: (Long) -> Unit): ByteArray {
        val actual = copy(input, output, part.size, tick)
        val expected = ByteArray(32)
        input.readFully(expected)
        check(MessageDigest.isEqual(actual, expected)) { "备份校验失败" }
        return actual
    }
}
