package com.xayah.databackup.move

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.util.command.BaseUtil
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Date
import javax.inject.Inject
import kotlin.random.Random

@AndroidEntryPoint
class MoveActivity : ComponentActivity() {
    private companion object {
        const val CHANNELS = 6
        const val DEFAULT_OWNER_ADDRESS = "192.168.49.1"
        val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    }

    private enum class Phase { Role, Pairing, Select, Running, Result }

    @Inject internal lateinit var engine: MoveEngine
    @Inject internal lateinit var prefs: MovePrefs
    private val staging by lazy { MoveStaging(this) }

    private var link: MoveLink? = null
    private var manual: MoveManual? = null
    private var hotspot: MoveHotspot? = null
    private var server: MoveServerTransport? = null
    private var sender: MoveSender? = null
    private var job: Job? = null
    private var token = ""

    private var isOld by mutableStateOf(false)
    private var phase by mutableStateOf(Phase.Role)
    private var status by mutableStateOf("两台手机都需已 Root 并安装同一版本。")
    private var qr by mutableStateOf<Bitmap?>(null)
    private var invite by mutableStateOf<MoveInvite?>(null)
    private var pendingHotspot by mutableStateOf<MoveInvite?>(null)
    private var ownerAddress by mutableStateOf("")
    private var manualOpen by mutableStateOf(false)
    private var manualToken by mutableStateOf("")
    private var manualAddress by mutableStateOf(DEFAULT_OWNER_ADDRESS)
    private var apps by mutableStateOf(emptyList<PackageEntity>())
    private val selected = mutableStateListOf<String>()
    private var query by mutableStateOf("")
    private val dataSelected = mutableStateMapOf<String, Boolean>()
    private var icons by mutableStateOf(emptyMap<String, Bitmap>())
    private var results by mutableStateOf(emptyList<Triple<String, Boolean, String>>())
    private var done by mutableIntStateOf(0)
    private var total by mutableIntStateOf(0)
    private var bytes by mutableLongStateOf(0L)
    private var speed by mutableLongStateOf(0L)
    private var crash by mutableStateOf<String?>(null)
    private var logText by mutableStateOf<String?>(null)
    private var crashHandler: Thread.UncaughtExceptionHandler? = null

    private val sink = object : MoveSink {
        override fun status(text: String) {
            MoveLog.i("状态：$text")
            runOnUiThread { this@MoveActivity.status = text }
        }

        override fun progress(done: Int, total: Int, bytes: Long, speed: Long) = runOnUiThread {
            this@MoveActivity.done = done
            this@MoveActivity.total = total
            this@MoveActivity.bytes = bytes
            this@MoveActivity.speed = speed
        }

        override fun result(packageName: String, ok: Boolean, text: String) {
            if (ok) MoveLog.i("结果：$packageName 成功 · $text") else MoveLog.e("结果：$packageName 失败 · $text")
            runOnUiThread { results = results + Triple(packageName, ok, text) }
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startPairing() else status = "缺少必要权限，请点“打开系统设置”允许后重试"
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents == null) {
            status = "已取消扫码"
            return@registerForActivityResult
        }
        val parsed = runCatching { MoveInvite.decode(contents) }.getOrElse {
            status = it.message ?: "二维码无效"
            return@registerForActivityResult
        }
        join(parsed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        crashHandler = previous
        MoveLog.init(this)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                MoveLog.e("崩溃", error)
                File(getExternalFilesDir(null) ?: filesDir, "phonemove-crash.txt")
                    .writeText("${Date()}\n${Log.getStackTraceString(error)}")
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
        super.onCreate(savedInstanceState)
        MoveLog.i(
            "启动 ${packageName} ${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()} " +
                "· Android ${Build.VERSION.RELEASE}/${Build.VERSION.SDK_INT} · ${Build.MANUFACTURER} ${Build.MODEL}",
        )
        runCatching {
            val file = File(getExternalFilesDir(null) ?: filesDir, "phonemove-crash.txt")
            if (file.isFile) {
                crash = file.readText().take(6000)
                file.delete()
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleScope.launch {
            runCatching { prefs.restore() }
            runCatching { withContext(Dispatchers.IO) { staging.clear() } }
        }
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Page() } } }
    }

    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)

    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (isOld) add(Manifest.permission.CAMERA)
    }

    private fun describe(error: Throwable): String {
        val side = if (isOld) "旧手机" else "新手机"
        val reason = when (error) {
            is SocketTimeoutException -> "等待对方超时，请重新配对"
            is EOFException -> "连接已断开，请重新配对"
            is ConnectException -> "无法连接对方，请确认两台手机靠近并开启 Wi-Fi"
            is java.net.SocketException -> "连接被对方断开（${error.message}），请查看两台手机的日志"
            else -> error.message ?: "传输中断"
        }
        MoveLog.e("$side 出错：$reason", error)
        return "$side：$reason（${error.javaClass.simpleName}）"
    }

    @Composable
    private fun Page() {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("手机搬家", style = MaterialTheme.typography.headlineMedium)
            Text(status)
            when (phase) {
                Phase.Role -> {
                    Button(modifier = Modifier.fillMaxWidth(), onClick = { pickRole(true) }) { Text("我是旧手机（发送）") }
                    Button(modifier = Modifier.fillMaxWidth(), onClick = { pickRole(false) }) { Text("我是新手机（接收）") }
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                        )
                    }) { Text("打开系统设置") }
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { logText = MoveLog.read() }) {
                        Text("查看日志")
                    }
                }

                Phase.Pairing -> {
                    if (isOld) {
                        Button(modifier = Modifier.fillMaxWidth(), onClick = { scan() }) { Text("扫描新手机的二维码") }
                        pendingHotspot?.let { wired ->
                            Button(modifier = Modifier.fillMaxWidth(), onClick = { continueHotspot() }) {
                                Text("已连接热点，继续")
                            }
                            Text("若自动连接失败：在系统 Wi‑Fi 中连接 ${wired.ssid}（密码 ${wired.passphrase}），再点上面的按钮。")
                        }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { manualOpen = true }) {
                            Text("手动输入配对信息")
                        }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { openWifiSettings() }) {
                            Text("打开系统 Wi‑Fi 设置")
                        }
                    } else {
                        qr?.let {
                            Image(bitmap = it.asImageBitmap(), contentDescription = "配对二维码", modifier = Modifier.size(260.dp))
                        }
                        invite?.let {
                            if (it.mode == "hotspot") {
                                Text("热点名称：${it.ssid}\n密码：${it.passphrase}\n配对码：${it.token}" +
                                    if (it.mac.isNotEmpty()) "\n新机地址：${it.mac}" else "")
                            } else {
                                Text("网络名称：${it.ssid}\n密码：${it.passphrase}\n新机地址：$ownerAddress\n配对码：${it.token}")
                            }
                        }
                        Text("无法扫码时：让旧手机在系统 Wi‑Fi 中连接上面的网络，再点“手动输入配对信息”。")
                    }
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { reset("已取消配对") }) { Text("取消") }
                }

                Phase.Select -> {
                    val filtered = apps.filter {
                        query.isBlank() || it.packageInfo.label.contains(query, ignoreCase = true) ||
                            it.packageName.contains(query, ignoreCase = true)
                    }
                    val filteredSelected = filtered.count { it.packageName in selected }
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("搜索应用名称") },
                        singleLine = true,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TriStateCheckbox(
                            state = when {
                                filtered.isNotEmpty() && filteredSelected == filtered.size -> ToggleableState.On
                                filteredSelected > 0 -> ToggleableState.Indeterminate
                                else -> ToggleableState.Off
                            },
                            onClick = {
                                val names = filtered.map { it.packageName }.toSet()
                                if (filteredSelected == filtered.size) {
                                    selected.removeAll(names)
                                } else {
                                    selected.removeAll(names)
                                    selected.addAll(filtered.map { it.packageName })
                                }
                            },
                        )
                        Text("全选（已选 $filteredSelected / ${filtered.size}）", modifier = Modifier.weight(1f))
                        val dataOn = filtered.count { dataSelected[it.packageName] ?: true }
                        Text("数据")
                        TriStateCheckbox(
                            state = when {
                                filtered.isNotEmpty() && dataOn == filtered.size -> ToggleableState.On
                                dataOn > 0 -> ToggleableState.Indeterminate
                                else -> ToggleableState.Off
                            },
                            onClick = {
                                val target = dataOn != filtered.size
                                filtered.forEach { dataSelected[it.packageName] = target }
                            },
                        )
                    }
                    LazyColumn(Modifier.weight(1f)) {
                        items(filtered, key = { it.packageName }) { app ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = app.packageName in selected,
                                    onCheckedChange = { checked ->
                                        if (checked) selected.add(app.packageName) else selected.remove(app.packageName)
                                    },
                                )
                                icons[app.packageName]?.let {
                                    Image(
                                        bitmap = it.asImageBitmap(),
                                        contentDescription = null,
                                        modifier = Modifier.size(40.dp),
                                    )
                                } ?: Spacer(Modifier.size(40.dp))
                                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                    Text(app.packageInfo.label.ifBlank { app.packageName })
                                    Text("${app.packageName} · ${size(app.storageStatsBytes.toLong())}")
                                }
                                Text("数据")
                                Checkbox(
                                    checked = dataSelected[app.packageName] ?: true,
                                    onCheckedChange = { dataSelected[app.packageName] = it },
                                )
                            }
                        }
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = selected.isNotEmpty(),
                        onClick = { startMigration() },
                    ) { Text("开始搬家（${selected.size}）") }
                }

                Phase.Running, Phase.Result -> {
                    if (total > 0) {
                        LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                        Text("已完成 $done / $total · 已传输 ${size(bytes)} · ${size(speed)}/s")
                    }
                    LazyColumn(Modifier.weight(1f)) {
                        items(results) { item ->
                            Text("${if (item.second) "成功" else "失败"} · ${item.first} · ${item.third}")
                        }
                    }
                    if (phase == Phase.Running) {
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { reset("已取消") }) { Text("取消") }
                    } else {
                        Button(modifier = Modifier.fillMaxWidth(), onClick = { reset("可以重新开始") }) { Text("完成") }
                    }
                }
            }
        }
        if (manualOpen) {
            AlertDialog(
                onDismissRequest = { manualOpen = false },
                title = { Text("手动连接") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("先在系统 Wi‑Fi 中连接新手机显示的网络，再填写新手机屏幕上的配对码和地址。")
                        OutlinedTextField(
                            value = manualToken,
                            onValueChange = { manualToken = it },
                            label = { Text("配对码") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = manualAddress,
                            onValueChange = { manualAddress = it },
                            label = { Text("新机地址") },
                            singleLine = true,
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { joinManual(manualToken, manualAddress) }) { Text("连接") } },
                dismissButton = { TextButton(onClick = { manualOpen = false }) { Text("取消") } },
            )
        }
        crash?.let { text ->
            AlertDialog(
                onDismissRequest = { crash = null },
                title = { Text("上次崩溃信息") },
                text = { Text(text, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { crash = null }) { Text("关闭") } },
            )
        }
        logText?.let { text ->
            AlertDialog(
                onDismissRequest = { logText = null },
                title = { Text("运行日志") },
                text = {
                    Text(
                        text.ifBlank { "暂无日志" } + "\n\n文件：${MoveLog.path()}",
                        Modifier.verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                confirmButton = { TextButton(onClick = { copyLog(text) }) { Text("复制") } },
                dismissButton = {
                    Row {
                        TextButton(onClick = { MoveLog.clear(); logText = "" }) { Text("清空") }
                        TextButton(onClick = { logText = null }) { Text("关闭") }
                    }
                },
            )
        }
    }

    private fun copyLog(text: String) {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        runCatching {
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("PhoneMove 日志", text.takeLast(100_000)))
            status = "日志已复制"
        }.onFailure { status = "复制失败：${it.message}" }
    }

    private fun openWifiSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_WIFI)
        else Intent(Settings.ACTION_WIFI_SETTINGS)
        runCatching { startActivity(intent) }.onFailure { status = "无法打开系统 Wi‑Fi 设置" }
    }

    private fun pickRole(old: Boolean) {
        isOld = old
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startPairing() else permissionLauncher.launch(requiredPermissions().toTypedArray())
    }

    private fun newLink(owner: Boolean, onInvite: (MoveInvite) -> Unit, onFormed: (InetAddress) -> Unit): Boolean {
        runCatching { link?.close() }
        link = null
        val instance = runCatching {
            MoveLink(this, owner = owner, onInvite = onInvite, onFormed = onFormed, onFail = { reset(it) }, onStatus = { status = it })
        }.getOrNull()
        if (instance == null) {
            status = "此手机不支持 Wi-Fi Direct，无法使用手机搬家"
            phase = Phase.Role
            return false
        }
        link = instance
        return true
    }

    private fun startPairing() {
        crash = null
        phase = Phase.Pairing
        if (isOld) {
            status = "点击按钮扫描新手机上的二维码；无法扫码时使用手动连接"
            return
        }
        job = lifecycleScope.launch {
            ensureTools()
            status = "正在选择最快的直连方式…"
            val started = try {
                startHotspotSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!started) {
                if (!isActive || phase != Phase.Pairing) return@launch
                startP2P()
            }
        }
    }

    /** New phone: tries the root hotspot (160MHz/80MHz/5GHz) and then the public local-only hotspot. */
    private suspend fun startHotspotSession(): Boolean {
        val hs = MoveHotspot(this)
        hotspot = hs
        val (ssid, pass) = MoveHotspot.credentials()
        val label = withContext(Dispatchers.IO) { hs.start(ssid, pass) }
        MoveLog.i("新机热点结果：${label ?: "全部方案失败，改用 Wi-Fi 直连"} · 地址 ${hs.addr.ifEmpty { "-" }}")
        if (label == null || hotspot !== hs || !currentCoroutineContext().isActive) {
            runCatching { hs.close() }
            if (hotspot === hs) hotspot = null
            return false
        }
        token = (100000 + Random.nextInt(900000)).toString()
        val wired = MoveInvite(hs.ssid.ifEmpty { ssid }, hs.pass.ifEmpty { pass }, hs.addr, token, "hotspot")
        MoveLog.i("新机二维码：热点 ${wired.ssid} · 地址 ${wired.mac} · 配对码 $token")
        invite = wired
        qr = qrBitmap(wired.encode())
        status = "$label 已开启，请用旧手机扫码"
        val transport = MoveServerTransport()
        server = transport
        startNewSession(transport)
        return true
    }

    /** New phone: Wi-Fi Direct fallback. */
    private fun startP2P() {
        status = "正在创建 Wi-Fi Direct 并生成二维码…"
        if (!newLink(owner = true, onInvite = {
                token = it.token
                invite = it
                qr = qrBitmap(it.encode())
                status = "请用旧手机扫描二维码；无法扫码时用下方的手动连接"
            }, onFormed = { address ->
                ownerAddress = address.hostAddress.orEmpty()
                val active = link
                if (active != null) startNewSession(MoveTransport { active.openSockets(it, address) })
            })) return
        val active = link ?: return
        runCatching { active.start() }.onFailure { reset(it.message ?: "无法启动 Wi-Fi 直连") }
    }

    private fun scan() {
        scanLauncher.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("扫描新手机上的二维码").setBeepEnabled(false).setOrientationLocked(true),
        )
    }

    private fun stopSession(blocking: Boolean = false) {
        job?.cancel()
        job = null
        runCatching { sender?.close() }
        sender = null
        runCatching { link?.close() }
        link = null
        runCatching { manual?.close() }
        manual = null
        runCatching { server?.close() }
        server = null
        pendingHotspot = null
        val hs = hotspot
        hotspot = null
        // The owner guard in MoveHotspot keeps a late stop from tearing down the next session's hotspot.
        if (hs != null) {
            if (blocking) runCatching { runBlocking { hs.close() } }
            else lifecycleScope.launch { runCatching { hs.close() } }
        }
    }

    private fun join(parsed: MoveInvite) {
        if (parsed.mode == "hotspot") {
            joinHotspot(parsed)
            return
        }
        stopSession()
        token = parsed.token
        status = "正在连接新手机…"
        if (!newLink(owner = false, onInvite = {}, onFormed = { address ->
                val active = link
                if (active != null) startOldSession(MoveTransport { active.openSockets(it, address) })
            })) return
        runCatching {
            link?.start()
            link?.join(parsed)
        }.onFailure { reset(it.message ?: "无法连接新手机") }
    }

    private fun joinHotspot(wired: MoveInvite) {
        stopSession()
        token = wired.token
        pendingHotspot = wired
        status = "正在连接新手机热点 ${wired.ssid}…"
        job = lifecycleScope.launch {
            ensureTools()
            val hs = MoveHotspot(this@MoveActivity)
            hotspot = hs
            MoveLog.i("旧机扫码：热点 ${wired.ssid} · 新机地址 ${wired.mac.ifEmpty { "-" }} · 配对码 ${wired.token}")
            val joined = runCatching { hs.connect(wired.ssid, wired.passphrase) }.getOrDefault(false)
            MoveLog.i("旧机连接热点命令：${if (joined) "成功" else "失败"}")
            val address = awaitHotspotAddress(hs, wired)
            MoveLog.i("旧机获取新机地址：${address?.hostAddress ?: "超时未获取"}")
            if (!isActive) return@launch
            if (address != null) {
                pendingHotspot = null
                job = null
                startOldHotspotSession(address)
            } else {
                status = "已连接热点但未获取到 IP（DHCP 失败）。可在系统 Wi‑Fi 中手动连接 ${wired.ssid}（密码 ${wired.passphrase}）后点“已连接热点，继续”"
            }
        }
    }

    /** The new phone publishes its address; only fall back to the gateway for older QR codes. */
    private suspend fun awaitHotspotAddress(hs: MoveHotspot, wired: MoveInvite): InetAddress? {
        val server = wired.mac.takeIf { IPV4.matches(it) }?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
        if (server == null) return awaitGateway(hs)
        repeat(40) {
            if (!currentCoroutineContext().isActive) return null
            if (hs.sameSubnet(server)) return server
            delay(500)
        }
        return null
    }

    private suspend fun awaitGateway(hs: MoveHotspot): InetAddress? {
        repeat(30) {
            if (!currentCoroutineContext().isActive) return null
            val first = hs.gateway()
            if (first != null) {
                delay(300)
                val second = hs.gateway()
                if (second == first) return first
            } else {
                delay(500)
            }
        }
        return null
    }

    private fun continueHotspot() {
        val wired = pendingHotspot ?: return
        job?.cancel()
        job = lifecycleScope.launch {
            val hs = hotspot ?: MoveHotspot(this@MoveActivity).also { hotspot = it }
            val address = awaitHotspotAddress(hs, wired)
            if (!isActive) return@launch
            if (address != null) {
                pendingHotspot = null
                job = null
                startOldHotspotSession(address)
            } else {
                status = "还没有连上新手机热点 ${wired.ssid}，请先在系统 Wi‑Fi 中连接它"
            }
        }
    }

    private fun startOldHotspotSession(address: InetAddress) {
        val m = MoveManual(address, token)
        manual = m
        status = "正在连接新手机…"
        startOldSession(MoveTransport { m.open(it) })
    }

    private fun joinManual(tokenText: String, addressText: String) {
        val value = tokenText.trim()
        val parsed = runCatching { InetAddress.getByName(addressText.trim()) }.getOrNull()
        if (value.length !in 4..12 || !value.all { it.isDigit() } || parsed == null) {
            status = "配对码或地址格式不正确"
            return
        }
        token = value
        manualOpen = false
        stopSession()
        val m = MoveManual(parsed, token)
        manual = m
        status = "正在连接新手机…"
        startOldSession(MoveTransport { m.open(it) })
    }

    private fun qrBitmap(text: String): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 720, 720)
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
    }

    /**
     * The packing and restore commands need the bundled tar/zstd binaries; without them the shell
     * falls back to the system tar, which rejects the options the archive helpers use.
     */
    private suspend fun ensureTools() {
        val bin = File(filesDir, "bin")
        val ready = File(bin, "tar").canExecute() && File(bin, "zstd").canExecute()
        if (!ready) {
            status = "正在准备工具…"
            runCatching { BaseUtil.releaseBase(this@MoveActivity) }.onFailure {
                if (it is CancellationException) throw it
            }
        }
        runCatching { BaseUtil.initializeEnvironment(this@MoveActivity) }.onFailure {
            if (it is CancellationException) throw it
        }
    }

    private fun startOldSession(transport: MoveTransport) {
        status = "正在建立连接…"
        val session = MoveSender(engine, staging, prefs, token, CHANNELS, sink)
        sender = session
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                ensureTools()
                session.connect(transport)
                val installed = withContext(Dispatchers.IO) { engine.installedApps() }
                check(installed.isNotEmpty()) { "旧手机上没有可迁移的应用" }
                apps = installed
                selected.clear()
                selected.addAll(installed.map { it.packageName })
                dataSelected.clear()
                installed.forEach { dataSelected[it.packageName] = true }
                query = ""
                icons = emptyMap()
                phase = Phase.Select
                status = "选择要迁移的应用"
                lifecycleScope.launch {
                    val loaded = withContext(Dispatchers.IO) { engine.icons(installed) }
                    icons = loaded
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reset(describe(e))
            }
        }
    }

    private fun startNewSession(transport: MoveTransport) {
        status = "等待旧手机连接…"
        job = lifecycleScope.launch {
            try {
                ensureTools()
                MoveReceiver(engine, staging, prefs, token, CHANNELS, sink) {
                    runOnUiThread { phase = Phase.Running }
                }.run(transport)
                phase = Phase.Result
                status = "搬家完成"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reset(describe(e))
            }
        }
    }

    private fun startMigration() {
        val session = sender ?: return
        val chosen = apps.filter { it.packageName in selected }
        total = chosen.size
        done = 0
        bytes = 0L
        speed = 0L
        phase = Phase.Running
        status = "正在打包并传输…"
        job = lifecycleScope.launch {
            try {
                session.send(chosen.map { it to (dataSelected[it.packageName] ?: true) })
                phase = Phase.Result
                status = "搬家完成"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reset(describe(e))
            }
        }
    }

    private fun reset(message: String, blocking: Boolean = false) {
        if (message.isNotEmpty()) MoveLog.i("回到首页：$message")
        manualOpen = false
        stopSession(blocking)
        phase = Phase.Role
        qr = null
        invite = null
        ownerAddress = ""
        apps = emptyList()
        selected.clear()
        results = emptyList()
        done = 0
        total = 0
        bytes = 0L
        speed = 0L
        if (message.isNotEmpty()) status = message
        if (blocking) {
            runCatching {
                runBlocking { prefs.restore() }
                staging.clear()
            }
        } else {
            lifecycleScope.launch {
                runCatching { prefs.restore() }
                runCatching { withContext(Dispatchers.IO) { staging.clear() } }
            }
        }
    }

    override fun onDestroy() {
        reset("", blocking = true)
        crashHandler?.let { Thread.setDefaultUncaughtExceptionHandler(it) }
        crashHandler = null
        super.onDestroy()
    }
}
