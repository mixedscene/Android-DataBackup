package com.xayah.databackup.move

import com.xayah.core.model.database.PackageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal interface MoveSink {
    fun status(text: String)
    fun progress(done: Int, total: Int, bytes: Long, speed: Long)
    fun result(packageName: String, ok: Boolean, text: String)
}

internal class MoveChannel(private val socket: Socket) {
    val out = DataOutputStream(socket.getOutputStream().buffered(MOVE_BUFFER))
    val input = DataInputStream(socket.getInputStream().buffered(MOVE_BUFFER))
    val line = MoveLine(input)
    private val writeLock = Mutex()

    suspend fun send(text: String) = writeLock.withLock { out.line(text) }

    suspend fun app(app: MoveApp) = writeLock.withLock { out.writeApp(app) }

    fun timeout(millis: Int) {
        socket.soTimeout = millis
    }

    fun close() {
        runCatching { socket.close() }
    }
}

private const val CONTROL_TIMEOUT = 60 * 60_000

private data class RangeTask(val part: MovePart, val offset: Long, val length: Long)

/** Old phone: opens the session, then packs and serves one app at a time. */
internal class MoveSender(
    private val engine: MoveEngine,
    private val staging: MoveStaging,
    private val prefs: MovePrefs,
    private val token: String,
    private val channels: Int,
    private val sink: MoveSink,
) {
    private data class Served(val app: MoveApp, val dir: File)

    private var sockets: List<Socket> = emptyList()
    private var control: MoveChannel? = null
    private var data: List<MoveChannel> = emptyList()

    @Volatile private var served: Served? = null
    @Volatile private var running = false

    suspend fun connect(transport: MoveTransport) = withContext(Dispatchers.IO) {
        try {
            prefs.pin()
            MoveLog.i("旧机：开始建立 ${channels + 1} 条连接")
            val opened = transport.open(channels + 1)
            sockets = opened
            val controlChannel = MoveChannel(opened[0])
            control = controlChannel
            data = opened.drop(1).map { MoveChannel(it) }
            controlChannel.timeout(CONTROL_TIMEOUT)
            controlChannel.send("HELLO $MOVE_VERSION $token $channels")
            MoveLog.i("旧机：已发送 HELLO，等待新机 READY")
            val hello = controlChannel.line.fields()
            MoveLog.i("旧机：收到 ${hello.joinToString(" ").take(80)}")
            check(hello.isNotEmpty() && hello[0] == "READY") {
                "新手机拒绝连接：${decodeText(hello.getOrElse(1) { "" })}"
            }
        } catch (e: Exception) {
            MoveLog.e("旧机：建立会话失败", e)
            close()
            prefs.restore()
            throw e
        }
    }

    suspend fun send(apps: List<Pair<PackageEntity, Boolean>>) = withContext(Dispatchers.IO) {
        coroutineScope {
            val controlChannel = checkNotNull(control) { "尚未连接" }
            val names = apps.map { it.first.packageName }
            val servedBytes = AtomicLong(0)
            val finished = AtomicInteger(0)
            val total = apps.size
            running = true
            var packer: kotlinx.coroutines.Job? = null
            val workers = data.map { channel -> async(Dispatchers.IO) { serve(channel, servedBytes) } }
            try {
                controlChannel.send("START $total")
                val start = controlChannel.line.fields()
                check(start.isNotEmpty() && start[0] == "GO") { "新手机未就绪" }

                val packed = Channel<MoveApp>(1)
                // Internal storage is faster, but fall back to shared storage when root cannot write there.
                val external = !engine.rootWritable(staging.root(false))
                val dirs = java.util.concurrent.ConcurrentHashMap<Int, File>()
                packer = launch(Dispatchers.IO) {
                    apps.forEachIndexed { index, pair ->
                        val entity = pair.first
                        val keepData = pair.second
                        val need = engine.needOnOldPhone(entity)
                        var useExternal = external
                        if (staging.free(useExternal) < need && staging.free(!useExternal) >= need &&
                            engine.rootWritable(staging.root(!useExternal))
                        ) {
                            useExternal = !useExternal
                        }
                        if (staging.free(useExternal) < need) {
                            controlChannel.send("SKIPPED $index ${entity.packageName} ${encodeText("旧手机空间不足")}")
                            sink.result(entity.packageName, false, "旧机空间不足，已跳过")
                            finished.incrementAndGet()
                        } else {
                            val packedApp = packApp(entity, index, keepData, useExternal, dirs)
                            if (packedApp.isSuccess) {
                                val app = packedApp.getOrThrow()
                                if (keepData && !app.keepData) sink.status("${entity.packageName} 的数据打包失败，只迁移安装包")
                                packed.send(app)
                            } else {
                                val reason = packedApp.exceptionOrNull()?.message ?: "打包失败"
                                controlChannel.send("SKIPPED $index ${entity.packageName} ${encodeText(reason)}")
                                sink.result(entity.packageName, false, reason)
                                finished.incrementAndGet()
                            }
                        }
                    }
                    packed.close()
                }
                val ticker = launch {
                    var last = System.currentTimeMillis()
                    var lastBytes = 0L
                    var speed = 0L
                    while (running) {
                        delay(500)
                        val now = System.currentTimeMillis()
                        val current = servedBytes.get()
                        if (now > last) speed = (current - lastBytes) * 1000 / (now - last)
                        last = now
                        lastBytes = current
                        sink.progress(finished.get(), total, current, speed)
                    }
                }

                var pending = 0
                for (app in packed) {
                    val dir = dirs.remove(app.index) ?: staging.dir(app.index, app.pkg, external)
                    served = Served(app, dir)
                    controlChannel.app(app)
                    pending++
                    sink.status("正在传输 ${app.pkg}")
                    while (true) {
                        val fields = controlChannel.line.fields()
                        require(fields.size >= 2) { "控制消息异常" }
                        when (fields[0]) {
                            "ACK" -> if (fields[1].toInt() == app.index) break
                            "SKIP" -> if (fields[1].toInt() == app.index) {
                                pending--
                                finished.incrementAndGet()
                                sink.result(app.pkg, false, decodeText(fields.getOrElse(2) { "" }))
                                break
                            }
                            "RESULT" -> {
                                pending--
                                finished.incrementAndGet()
                                sink.result(names.getOrElse(fields[1].toInt()) { app.pkg }, fields[2] == "ok", decodeText(fields.getOrElse(3) { "" }))
                            }
                            else -> error("未知控制消息：${fields[0]}")
                        }
                    }
                    served = null
                    dir.deleteRecursively()
                }

                controlChannel.timeout(120_000)
                val deadline = System.currentTimeMillis() + 20 * 60_000L
                while (pending > 0 && System.currentTimeMillis() < deadline) {
                    val fields = try {
                        controlChannel.line.fields()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    if (fields.size >= 3 && fields[0] == "RESULT") {
                        pending--
                        finished.incrementAndGet()
                        sink.result(names.getOrElse(fields[1].toInt()) { "" }, fields[2] == "ok", decodeText(fields.getOrElse(3) { "" }))
                    }
                }
                if (pending > 0) sink.status("有 $pending 个应用未收到新手机的安装结果")
                controlChannel.send("FIN")
                runCatching {
                    while (controlChannel.line.read() != "BYE") Unit
                }
                running = false
                ticker.cancel()
            } finally {
                running = false
                close()
                withContext(NonCancellable) {
                    val settled = withTimeoutOrNull(120_000) {
                        runCatching { packer?.cancelAndJoin() }
                        runCatching { workers.awaitAll() }
                        true
                    } ?: false
                    prefs.restore()
                    if (settled) staging.clear()
                }
            }
        }
    }

    private suspend fun packApp(
        entity: PackageEntity,
        index: Int,
        keepData: Boolean,
        external: Boolean,
        dirs: MutableMap<Int, File>,
    ): Result<MoveApp> {
        val first = staging.dir(index, entity.packageName, external)
        return try {
            dirs[index] = first
            Result.success(engine.pack(entity, index, keepData, first))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            first.deleteRecursively()
            val second = staging.dir(index, entity.packageName, !external)
            try {
                dirs[index] = second
                Result.success(engine.pack(entity, index, keepData, second))
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                second.deleteRecursively()
                dirs.remove(index)
                Result.failure(
                    IllegalStateException(
                        "${e.message ?: "打包失败"}；换用${if (external) "内部" else "外部"}存储后仍失败：${e2.message ?: "打包失败"}",
                    ),
                )
            }
        }
    }

    private fun serve(channel: MoveChannel, servedBytes: AtomicLong) {
        try {
            while (running) {
                val fields = channel.line.fields()
                if (fields[0].isEmpty()) break
                val current = served
                val index = fields.getOrNull(1)?.toIntOrNull()
                val part = fields.getOrNull(2).orEmpty()
                val offset = fields.getOrNull(3)?.toLongOrNull()
                val length = fields.getOrNull(4)?.toLongOrNull()
                val file = current?.let { File(it.dir, part) }
                if (fields.size != 5 || fields[0] != "GET" || current == null || index != current.app.index ||
                    offset == null || length == null || offset < 0 || length !in 1..MOVE_RANGE ||
                    file == null || !file.isFile || offset > file.length() - length ||
                    current.app.parts.none { it.name == part }
                ) {
                    channel.out.line("ERR ${encodeText("请求无效")}")
                    continue
                }
                MoveWire.sendRange(channel.out, file, offset, length)
                servedBytes.addAndGet(length)
            }
        } catch (e: Exception) {
            if (running) MoveLog.e("旧机：数据通道异常退出", e)
        } finally {
            channel.close()
        }
    }

    fun close() {
        running = false
        served = null
        sockets.forEach { runCatching { it.close() } }
        data.forEach { it.close() }
        control?.close()
        control = null
        data = emptyList()
        sockets = emptyList()
    }
}

/** New phone: pulls each app over parallel channels, installs it, then deletes the archives. */
internal class MoveReceiver(
    private val engine: MoveEngine,
    private val staging: MoveStaging,
    private val prefs: MovePrefs,
    private val token: String,
    private val channels: Int,
    private val sink: MoveSink,
    private val onStarted: () -> Unit,
) {
    suspend fun run(transport: MoveTransport) = withContext(Dispatchers.IO) {
        coroutineScope {
            var sockets: List<Socket> = emptyList()
            var installer: kotlinx.coroutines.Job? = null
            var ticker: kotlinx.coroutines.Job? = null
            var running = true
            val done = AtomicInteger(0)
            var total = 0
            try {
                prefs.pin()
                MoveLog.i("新机：等待 ${channels + 1} 条连接")
                sockets = transport.open(channels + 1)
                MoveLog.i("新机：已接入 ${sockets.size} 条连接，来自 ${sockets.firstOrNull()?.inetAddress?.hostAddress}")
                val byIndex = arrayOfNulls<Socket>(channels + 1)
                for (socket in sockets) {
                    val index = MoveWire.identify(socket, token, channels + 1)
                    require(byIndex[index] == null) { "数据通道重复，请重新配对" }
                    byIndex[index] = socket
                }
                require(byIndex.all { it != null }) { "数据通道不完整，请重新配对" }
                val control = MoveChannel(byIndex[0]!!)
                val data = (1..channels).map { MoveChannel(byIndex[it]!!) }
                control.timeout(CONTROL_TIMEOUT)

                val hello = control.line.fields()
                check(hello.size == 4 && hello[0] == "HELLO" && hello[1].toInt() == MOVE_VERSION) { "两台手机版本不一致" }
                if (hello[2] != token) {
                    control.send("DENY ${encodeText("配对码不一致，请重新扫码")}")
                    error("配对码不一致，请重新扫码")
                }
                check(hello[3].toInt() == channels) { "数据通道数量不一致" }
                control.send("READY")
                MoveLog.i("新机：握手完成，已回复 READY")

                val start = control.line.fields()
                check(start.size == 2 && start[0] == "START") { "未收到开始指令" }
                total = start[1].toInt()
                check(total in 1..2000) { "应用数量异常" }
                control.send("GO")
                onStarted()
                sink.status("等待旧手机传输，共 $total 个应用")

                val received = AtomicLong(0)
                val installQueue = Channel<MoveApp>(1)
                val dirs = java.util.concurrent.ConcurrentHashMap<Int, File>()
                installer = launch(Dispatchers.IO) {
                    for (app in installQueue) {
                        val dir = dirs.remove(app.index) ?: staging.dir(app.index, app.pkg)
                        val installed = runCatching { engine.install(app, dir) }
                        val text = installed.getOrElse { it.message ?: "安装失败" }
                        if (installed.isSuccess) dir.deleteRecursively()
                        control.send("RESULT ${app.index} ${if (installed.isSuccess) "ok" else "fail"} ${encodeText(text)}")
                        sink.result(app.pkg, installed.isSuccess, text)
                        done.incrementAndGet()
                    }
                }
                ticker = launch {
                    var last = System.currentTimeMillis()
                    var lastBytes = 0L
                    var speed = 0L
                    while (running) {
                        delay(500)
                        val now = System.currentTimeMillis()
                        val current = received.get()
                        if (now > last) speed = (current - lastBytes) * 1000 / (now - last)
                        last = now
                        lastBytes = current
                        sink.progress(done.get(), total, current, speed)
                    }
                }

                var finished = false
                while (!finished) {
                    val head = control.line.fields()
                    when (head[0]) {
                        "APP" -> {
                            val app = control.line.readApp(head)
                            val need = engine.needOnNewPhone(app)
                            val useExternal = staging.free(false) < need && staging.free(true) >= need
                            val dir = staging.dir(app.index, app.pkg, useExternal)
                            if (staging.free(useExternal) < need) {
                                control.send("SKIP ${app.index} ${encodeText("新手机空间不足")}")
                                sink.result(app.pkg, false, "新机空间不足，已跳过")
                                done.incrementAndGet()
                            } else {
                                dirs[app.index] = dir
                                dir.mkdirs()
                                val written = app.parts.associate { it.name to AtomicLong(0) }
                                val tasks = Channel<RangeTask>(Channel.UNLIMITED)
                                app.parts.forEach { part ->
                                    RandomAccessFile(File(dir, part.name), "rw").use { it.setLength(part.size) }
                                    var offset = 0L
                                    while (offset < part.size) {
                                        val length = minOf(MOVE_RANGE, part.size - offset)
                                        tasks.trySend(RangeTask(part, offset, length))
                                        offset += length
                                    }
                                }
                                tasks.close()
                                data.map { channel ->
                                    async(Dispatchers.IO) { pull(channel, tasks, app, dir, received, written) }
                                }.awaitAll()
                                check(written.all { (name, count) -> count.get() == app.parts.first { it.name == name }.size }) {
                                    "分片不完整"
                                }
                                installQueue.send(app)
                                control.send("ACK ${app.index}")
                                sink.status("已接收 ${app.pkg}，正在安装")
                            }
                        }
                        "SKIPPED" -> {
                            sink.result(head[2], false, decodeText(head.getOrElse(3) { "" }))
                            done.incrementAndGet()
                        }
                        "FIN" -> finished = true
                        else -> error("未知控制消息：${head[0]}")
                    }
                }
                installQueue.close()
                // The old phone stops waiting as soon as BYE arrives; installs may still be finishing.
                control.send("BYE")
                installer?.join()
                running = false
                ticker?.cancel()
            } finally {
                running = false
                ticker?.cancel()
                installer?.cancel()
                sockets.forEach { runCatching { it.close() } }
                withContext(NonCancellable) {
                    val settled = withTimeoutOrNull(180_000) {
                        runCatching { installer?.join() }
                        true
                    } ?: false
                    prefs.restore()
                    if (settled) staging.clear()
                }
            }
        }
    }

    private suspend fun pull(
        channel: MoveChannel,
        tasks: ReceiveChannel<RangeTask>,
        app: MoveApp,
        dir: File,
        received: AtomicLong,
        written: Map<String, AtomicLong>,
    ) {
        for (task in tasks) {
            var attempt = 0
            while (true) {
                channel.out.line("GET ${app.index} ${task.part.name} ${task.offset} ${task.length}")
                val head = channel.line.fields()
                if (head[0] == "ERR") throw IllegalStateException("对方无法提供分片：${decodeText(head.getOrElse(1) { "" })}")
                check(head.size == 2 && head[0] == "OK" && head[1].toLong() == task.length) { "范围响应异常" }
                var counted = 0L
                val verified = RandomAccessFile(File(dir, task.part.name), "rw").use { target ->
                    MoveWire.receiveRange(channel.input, target, task.offset, task.length) { counted += it }
                }
                if (verified) {
                    received.addAndGet(counted)
                    written.getValue(task.part.name).addAndGet(task.length)
                    break
                }
                if (++attempt >= 3) throw IllegalStateException("分片校验失败")
            }
        }
    }
}
