package com.xayah.databackup.move

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

internal const val MOVE_PORT = 42761
internal const val MOVE_VERSION = 1
internal const val MOVE_RANGE = 4L * 1024 * 1024
internal const val MOVE_BUFFER = 1024 * 1024
internal const val MOVE_CONTROL: Byte = 1
internal const val MOVE_DATA: Byte = 2

internal data class MovePart(val name: String, val size: Long) {
    init {
        require(name.matches(Regex("(apk|user|user_de|data|obb|media)\\.(tar|tar\\.zst|tar\\.lz4)"))) { "未知分片" }
        require(size in 1..(1L shl 40)) { "分片大小异常" }
    }

    val type: String get() = name.substringBefore('.')
}

internal data class MoveApp(
    val index: Int,
    val pkg: String,
    val versionCode: Long,
    val keepData: Boolean,
    val parts: List<MovePart>,
    val meta: String,
) {
    val bytes: Long get() = parts.sumOf { it.size }
    val apk: MovePart get() = parts.first { it.type == "apk" }
    val dataParts: List<MovePart> get() = parts.filter { it.type != "apk" }
    val dataBytes: Long get() = dataParts.sumOf { it.size }
}

internal fun String.isPackageName(): Boolean =
    length in 3..220 && matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"))

private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

internal fun b64(bytes: ByteArray): String {
    val out = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
        out.append(B64[b0 shr 2]).append(B64[(b0 and 0x03 shl 4) or (b1 shr 4)])
        out.append(if (i + 1 < bytes.size) B64[(b1 and 0x0F shl 2) or (b2 shr 6)] else '=')
        out.append(if (i + 2 < bytes.size) B64[b2 and 0x3F] else '=')
        i += 3
    }
    return out.toString()
}

internal fun unb64(text: String): ByteArray {
    require(text.length % 4 == 0) { "编码长度异常" }
    val out = ByteArrayOutputStream(text.length / 4 * 3)
    var i = 0
    while (i < text.length) {
        val pad2 = text[i + 2] == '='
        val pad3 = text[i + 3] == '='
        val c0 = B64.indexOf(text[i])
        val c1 = B64.indexOf(text[i + 1])
        require(c0 >= 0 && c1 >= 0) { "编码内容异常" }
        require(!pad2 || pad3) { "编码填充错误" }
        val c2 = if (pad2) 0 else B64.indexOf(text[i + 2])
        val c3 = if (pad3) 0 else B64.indexOf(text[i + 3])
        require((pad2 || c2 >= 0) && (pad3 || c3 >= 0)) { "编码内容异常" }
        out.write((c0 shl 2) or (c1 shr 4))
        if (!pad2) out.write(((c1 and 0x0F) shl 4) or (c2 shr 2))
        if (!pad3) out.write(((c2 and 0x03) shl 6) or c3)
        i += 4
    }
    return out.toByteArray()
}

internal fun packMeta(json: String): String {
    val raw = ByteArrayOutputStream()
    GZIPOutputStream(raw).use { it.write(json.toByteArray(Charsets.UTF_8)) }
    return b64(raw.toByteArray())
}

internal fun unpackMeta(meta: String): String {
    val out = ByteArrayOutputStream(4096)
    GZIPInputStream(unb64(meta).inputStream()).use { stream ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            require(out.size() + read <= 8 * 1024 * 1024) { "元数据过大" }
            out.write(buffer, 0, read)
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

internal fun encodeText(text: String): String = b64(text.toByteArray(Charsets.UTF_8))

internal fun decodeText(text: String): String = unb64(text).toString(Charsets.UTF_8)

internal class MoveLine(val stream: DataInputStream) {
    fun read(): String {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val byte = stream.readUnsignedByte()
            if (byte == '\n'.code) break
            require(out.size() < 1 shl 20) { "控制消息过长" }
            out.write(byte)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun fields(): List<String> = read().split(' ')
}

internal fun DataOutputStream.line(value: String) {
    write(value.toByteArray(Charsets.UTF_8))
    writeByte('\n'.code)
    flush()
}

internal fun DataOutputStream.writeApp(app: MoveApp) {
    line("APP ${app.index} ${app.pkg} ${app.versionCode} ${if (app.keepData) 1 else 0} ${app.parts.size}")
    app.parts.forEach { line("PART ${it.name} ${it.size}") }
    line("META ${app.meta}")
    line("END")
}

internal fun MoveLine.readApp(head: List<String> = fields()): MoveApp {
    require(head.size == 6 && head[0] == "APP") { "应用清单格式错误" }
    val index = head[1].toInt()
    val pkg = head[2]
    val version = head[3].toLong()
    val keepData = head[4] == "1"
    val count = head[5].toInt()
    require(index >= 0 && pkg.isPackageName() && version >= 0 && count in 1..6) { "应用清单内容错误" }
    val parts = List(count) {
        val part = fields()
        require(part.size == 3 && part[0] == "PART") { "分片清单格式错误" }
        MovePart(part[1], part[2].toLong())
    }
    val meta = fields()
    require(meta.size == 2 && meta[0] == "META") { "元数据格式错误" }
    require(fields()[0] == "END") { "应用清单未结束" }
    require(parts.distinctBy { it.name }.size == count && parts.any { it.type == "apk" }) { "分片清单内容错误" }
    return MoveApp(index, pkg, version, keepData, parts, meta[1])
}

internal object MoveWire {
    // No public CA is involved. Both people compare the same pair of ephemeral
    // TLS identities before any manifest or data is exchanged.
    fun identity(): HeldCertificate = HeldCertificate.Builder().commonName("PhoneMove").build()

    fun connect(raw: Socket, server: Boolean, identity: HeldCertificate): SSLSocket {
        val keys = HandshakeCertificates.Builder().heldCertificate(identity).build()
        val peer = object : X509TrustManager {
            // An empty issuer list makes some phones send no certificate at all.
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(identity.certificate())
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = checkPeer(chain)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = checkPeer(chain)
            private fun checkPeer(chain: Array<X509Certificate>) {
                require(chain.isNotEmpty() && chain.size <= 3) { "证书链异常" }
                for (index in 0 until chain.size - 1) chain[index].verify(chain[index + 1].publicKey)
                val leaf = chain.first()
                if (leaf.issuerX500Principal == leaf.subjectX500Principal) leaf.verify(leaf.publicKey)
            }
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(keys.keyManager), arrayOf(peer), null)
        val tls = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        tls.useClientMode = !server
        // Mutual TLS is not required: the pairing token and the on-screen code authenticate the peer,
        // and client certificates are the part most vendor TLS stacks reject.
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        tls.tcpNoDelay = true
        tls.soTimeout = 30000
        tls.startHandshake()
        // Callers set their own deadline on the control channel; data channels idle between apps.
        tls.soTimeout = 0
        return tls
    }

    /** Both sides derive the same code from the pairing token and the group owner's certificate. */
    fun code(tls: SSLSocket, token: String): String {
        val session = tls.session
        val owner = if (tls.useClientMode) session.peerCertificates.firstOrNull() else session.localCertificates?.firstOrNull()
        require(owner != null) { "未取得对端证书" }
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(token.toByteArray(Charsets.UTF_8))
        hash.update(owner.encoded)
        return hash.digest().take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
    }

    fun channel(tls: SSLSocket, type: Byte): Boolean {
        val out = DataOutputStream(tls.outputStream)
        val input = DataInputStream(tls.inputStream)
        tls.soTimeout = 30000
        try {
            if (tls.useClientMode) {
                out.writeByte(type.toInt())
                out.flush()
                return true
            }
            return input.readUnsignedByte() == type.toInt()
        } finally {
            tls.soTimeout = 0
        }
    }

    fun sendRange(out: DataOutputStream, file: File, offset: Long, length: Long) {
        require(offset >= 0 && length > 0 && offset <= file.length() - length) { "请求范围超出文件" }
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { source ->
            source.seek(offset)
            out.line("OK $length")
            val buffer = ByteArray(MOVE_BUFFER)
            var remaining = length
            while (remaining > 0) {
                val read = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read <= 0) throw EOFException("备份文件被截断")
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
        out.write(digest.digest())
        out.flush()
    }

    /** Connects plain sockets to the group owner, retrying while its listener is not up yet. */
    fun connectSockets(address: InetAddress, count: Int, sockets: MutableList<Socket>, alive: () -> Boolean): List<Socket> {
        val target = InetSocketAddress(address, MOVE_PORT)
        return List(count) {
            var attempt = 0
            var socket: Socket
            while (true) {
                socket = Socket()
                socket.tcpNoDelay = true
                try {
                    socket.connect(target, 5000)
                    break
                } catch (e: java.io.IOException) {
                    runCatching { socket.close() }
                    if (++attempt >= 120 || !alive()) throw e
                    Thread.sleep(1000)
                }
            }
            sockets += socket
            socket
        }
    }

    fun receiveRange(input: DataInputStream, target: RandomAccessFile, offset: Long, length: Long, tick: (Long) -> Unit): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        target.seek(offset)
        var remaining = length
        val buffer = ByteArray(MOVE_BUFFER)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) throw EOFException("连接中断")
            digest.update(buffer, 0, read)
            target.write(buffer, 0, read)
            remaining -= read
            tick(read.toLong())
        }
        val expected = ByteArray(32)
        input.readFully(expected)
        return MessageDigest.isEqual(digest.digest(), expected)
    }
}
