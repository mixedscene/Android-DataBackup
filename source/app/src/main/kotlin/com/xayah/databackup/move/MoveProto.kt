package com.xayah.databackup.move

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal const val MOVE_PORT = 42761
internal const val MOVE_VERSION = 1
internal const val MOVE_RANGE = 8L * 1024 * 1024
internal const val MOVE_BUFFER = 2 * 1024 * 1024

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

/**
 * Plain TCP session: data is checked for integrity per range, never encrypted.
 * The old phone labels every socket with the pairing token and its channel number,
 * so the new phone does not depend on accept order or on vendor TLS stacks.
 */
internal object MoveWire {
    /** Old phone side: opens plain sockets to the group owner, retrying while its listener is not up yet. */
    fun connectSockets(address: InetAddress, count: Int, sockets: MutableList<Socket>, token: String, alive: () -> Boolean): List<Socket> {
        val target = InetSocketAddress(address, MOVE_PORT)
        return List(count) { index ->
            var attempt = 0
            var socket: Socket
            while (true) {
                socket = Socket()
                socket.tcpNoDelay = true
                try {
                    socket.connect(target, 5000)
                    if (!alive()) {
                        runCatching { socket.close() }
                        throw IOException("已取消")
                    }
                    break
                } catch (e: IOException) {
                    runCatching { socket.close() }
                    if (attempt == 0 || attempt % 10 == 9) MoveLog.e("通道 $index 连接 $target 第 ${attempt + 1} 次失败：$e")
                    if (++attempt >= 60 || !alive()) throw e
                    Thread.sleep(1000)
                }
            }
            sockets += socket
            try {
                DataOutputStream(socket.getOutputStream()).line("PM1 $MOVE_VERSION $token $index")
            } catch (e: Exception) {
                MoveLog.e("通道 $index 发送标识失败", e)
                runCatching { socket.close() }
                throw e
            }
            if (index == 0 || index == count - 1) MoveLog.i("通道 $index 已连接 ${socket.localAddress?.hostAddress} → $target")
            socket
        }
    }

    /** New phone side: reads the label of an accepted socket and returns its channel index. */
    fun identify(socket: Socket, token: String, channels: Int): Int {
        socket.soTimeout = 15000
        try {
            // Unbuffered on purpose: the session creates its own buffered stream on the same socket.
            val fields = MoveLine(DataInputStream(socket.getInputStream())).fields()
            try {
                require(fields.size == 4 && fields[0] == "PM1") { "不是手机搬家的连接" }
                require(fields[1].toInt() == MOVE_VERSION) { "两台手机的搬家组件版本不一致，请安装同一版 APK" }
                require(fields[2] == token) { "配对码不一致，请重新配对" }
                val index = fields[3].toInt()
                require(index in 0 until channels) { "通道编号异常" }
                return index
            } catch (e: Exception) {
                MoveLog.e("来自 ${socket.inetAddress?.hostAddress} 的连接被拒绝：${fields.joinToString(" ").take(80)}", e)
                throw e
            }
        } finally {
            socket.soTimeout = 0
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
