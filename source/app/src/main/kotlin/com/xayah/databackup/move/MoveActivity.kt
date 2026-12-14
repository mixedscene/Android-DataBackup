package com.xayah.databackup.move

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.util.localBackupSaveDir
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import javax.inject.Inject

@AndroidEntryPoint
class MoveActivity : ComponentActivity() {
    companion object { const val RESTORE_DIR = "restore_directory" }
    @Inject lateinit var repo: PackageRepository
    private var link: DirectLink? = null
    private var job: Job? = null
    private lateinit var store: MoveStore
    private var sending = false
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf("旧机先在首页备份应用（包含安装包和数据）。两机均需开启 Wi-Fi 和定位，选择内部存储中的备份目录。")
    private var exports by mutableStateOf(emptyList<Export>())
    private val chosen = mutableStateListOf<String>()
    private var devices by mutableStateOf(emptyList<WifiP2pDevice>())
    private var discovering by mutableStateOf(false)
    private var received by mutableIntStateOf(0)
    private var progress by mutableFloatStateOf(0f)
    private var prompt by mutableStateOf<String?>(null)
    private var approval: CompletableDeferred<Unit>? = null

    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && busy) load(uri) else stop("请重新选择目录")
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (allowed()) startDirect() else stop("未获得附近设备或定位权限")
    }

    private fun permissions() = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    private fun allowed() = permissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Page() } } }
    }

    @Composable private fun Page() {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("手机搬家", style = MaterialTheme.typography.headlineMedium)
            Text(status)
            if (busy) {
                if (progress > 0f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { stop("已取消，已接收的完整备份仍保留") }) { Text("取消") }
                    if (discovering) Button(onClick = { link?.discover() }) { Text("重新搜索") }
                    if (exports.isNotEmpty()) Button(enabled = chosen.isNotEmpty(), onClick = {
                        exports = emptyList()
                        connect()
                    }) { Text("发送所选 (${chosen.size})") }
                }
                LazyColumn(Modifier.weight(1f)) {
                    items(exports) { item ->
                        val app = item.snapshot
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(app.pkg in chosen, onCheckedChange = { checked ->
                                if (checked) chosen.add(app.pkg) else chosen.remove(app.pkg)
                            })
                            Text("${item.label} · ${size(app.bytes)}\n${app.pkg} · ${if (app.parts.size > 1) "安装包和数据" else "仅安装包"}")
                        }
                    }
                    items(devices) { device ->
                        Button(onClick = {
                            devices = emptyList(); discovering = false
                            status = "连接中，请在新机接受系统邀请"
                            runCatching { link?.join(device) }.onFailure { stop("无法连接，请检查直连权限") }
                        }) { Text(device.deviceName.orEmpty().ifBlank { "未命名设备" }) }
                    }
                }
            } else {
                if (received > 0) Button(onClick = {
                    setResult(RESULT_OK, Intent().putExtra(RESTORE_DIR, store.root))
                    finish()
                }) { Text("查看并确认恢复 ($received)") }
                Button(onClick = { pick(false) }) { Text("新手机 · 接收") }
                Button(onClick = { pick(true) }) { Text("旧手机 · 选择备份") }
                Text("只传本机主用户的应用备份。仅连接你自己的设备，迁移期间保持本页打开。恢复可能覆盖应用已有数据，登录状态不保证保留。")
                OutlinedButton(onClick = { finish() }) { Text("返回首页") }
            }
        }
        prompt?.let { message ->
            AlertDialog(onDismissRequest = { stop("已取消") }, title = { Text("请确认") },
                text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { approval?.complete(Unit); prompt = null }) { Text("确认") } },
                dismissButton = { TextButton(onClick = { stop("已拒绝") }) { Text("拒绝") } })
        }
    }

    private var selection = emptyList<Export>()
    private fun pick(send: Boolean) {
        received = 0
        busy = true; sending = send; status = "请选择首页配置的 DataBackup 目录"
        job = lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) { localBackupSaveDir() }
            val initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:" + path.removePrefix("/storage/emulated/0/"))
            runCatching { folder.launch(initial) }.onFailure { stop("无法打开系统目录选择器") }
        }
    }

    private fun load(uri: Uri) {
        status = "检查本地备份目录…"
        job = lifecycleScope.launch {
            try {
                store = withContext(Dispatchers.IO) { MoveStore(this@MoveActivity, repo, uri) }
                if (sending) {
                    selection = withContext(Dispatchers.IO) { store.exports() }
                    check(selection.isNotEmpty()) { "没有可发送的主备份，请先在首页备份应用和安装包" }
                    exports = selection
                    status = "只选择你要传到新机的应用，备份可能含个人信息。"
                } else connect()
            } catch (e: Exception) { if (isActive) stop(e.message ?: "读取失败") }
        }
    }

    private fun connect() {
        if (allowed()) startDirect() else permission.launch(permissions())
    }

    private fun startDirect() {
        if (!busy) return
        discovering = sending
        status = if (sending) "选择新手机，若未发现请先在新机点接收" else "正在创建直连，请保持屏幕开启"
        runCatching {
            link = DirectLink(this, sending, { devices = it }, ::transfer, ::stop)
            link!!.start()
        }.onFailure { stop(it.message ?: "直连初始化失败") }
    }

    private suspend fun confirm(message: String) = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Unit>()
        approval = answer
        prompt = message
        withTimeout(150000) { answer.await() }
        approval = null
        status = "等待对方确认…"
    }

    private fun transfer(address: InetAddress) {
        val active = link ?: return
        val send = sending
        val storage = store
        val entries = selection.filter { it.snapshot.pkg in chosen }.associateBy { it.snapshot.pkg }
        discovering = false
        status = if (send) "正在配对…" else "等待旧手机连接（3 分钟）"
        job = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    active.openSocket(address).use { raw ->
                        MoveWire.connect(raw, !send).use { tls ->
                            val input = DataInputStream(tls.inputStream.buffered())
                            val out = DataOutputStream(tls.outputStream.buffered())
                            confirm("两台手机的核对码必须完全一致：\n\n${MoveWire.code(tls)}\n\n不一致请拒绝。")
                            MoveWire.ack(out)
                            MoveWire.awaitAck(input)
                            val apps = if (send) entries.values.map { it.snapshot } else MoveWire.header(input)
                            val total = apps.sumOf { it.bytes }
                            if (!send) {
                                storage.checkTarget(apps)
                                confirm("接收 ${apps.size} 个备份（${size(total)}）？\n" + apps.joinToString("\n") {
                                    "${it.label} (${it.pkg}) · ${if (it.parts.size > 1) "安装包和数据" else "仅安装包"}"
                                })
                                MoveWire.ack(out)
                            }
                            var done = 0L
                            var last = 0L
                            val tick: (Long) -> Unit = { n ->
                                ensureActive()
                                done += n
                                val time = android.os.SystemClock.elapsedRealtime()
                                if (time - last > 250 || done == total) {
                                    last = time
                                    val current = done
                                    runOnUiThread {
                                        if (link === active) {
                                            progress = current.toFloat() / total
                                            status = "传输中 ${size(current)} / ${size(total)}"
                                        }
                                    }
                                }
                            }
                            if (send) MoveWire.send(input, out, apps, { app, part ->
                                storage.open(entries.getValue(app.pkg).files.getValue(part.name))
                            }, tick) else {
                                for (app in apps) {
                                    storage.receive(app, input, out, tick)
                                    if (app === apps.last()) active.markFinished()
                                    withContext(Dispatchers.Main) { received++ }
                                }
                            }
                            active.markFinished()
                        }
                    }
                }
                stop(if (send) "新手机已确认收到 ${entries.size} 个备份" else "备份已接收并校验，请选择应用确认恢复。")
            } catch (e: Exception) {
                if (isActive) stop("传输未完成：${e.message ?: "连接中断"}。请重新连接。")
            }
        }
    }

    private fun stop(message: String) {
        job?.cancel(); job = null
        approval?.cancel(); approval = null; prompt = null
        link?.close(); link = null
        busy = false; discovering = false; progress = 0f
        selection = emptyList(); exports = emptyList(); devices = emptyList(); chosen.clear()
        status = message
    }

    override fun onDestroy() {
        stop("")
        super.onDestroy()
    }
}
