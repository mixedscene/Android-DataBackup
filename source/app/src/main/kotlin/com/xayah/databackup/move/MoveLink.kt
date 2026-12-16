package com.xayah.databackup.move

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

internal data class MoveInvite(
    val ssid: String,
    val passphrase: String,
    val mac: String,
    val token: String,
    val mode: String = "p2p",
) {
    fun encode(): String = listOf("PM2", mode, ssid, passphrase, mac, token).joinToString("|")

    companion object {
        fun decode(text: String): MoveInvite {
            val fields = text.trim().split('|')
            if (fields.size == 6 && fields[0] == "PM2") {
                require(fields[5].length in 4..12 && fields[5].all { it.isDigit() }) { "配对令牌无效" }
                require(fields[1] == "p2p" || fields[1] == "hotspot") { "未知的连接方式" }
                require(fields[2].length <= 64 && fields[3].length <= 128 && fields[4].length <= 32) { "配对信息无效" }
                return MoveInvite(fields[2], fields[3], fields[4], fields[5], fields[1])
            }
            require(fields.size == 5 && fields[0] == "PM1") { "这不是手机搬家的配对二维码" }
            require(fields[4].length in 4..12 && fields[4].all { it.isDigit() }) { "配对令牌无效" }
            require(fields[1].length <= 64 && fields[2].length <= 128 && fields[3].length <= 32) { "配对信息无效" }
            return MoveInvite(fields[1], fields[2], fields[3], fields[4])
        }
    }
}

/**
 * Created and driven on the main thread. Vendor Wi-Fi Direct implementations differ a lot:
 * joining an existing group may need credentials or a plain peer connection, and some phones
 * never broadcast the group state. Attempts are serialised by a generation counter, retried
 * inside a time budget and polled, so a transient failure never ends the pairing early.
 */
@SuppressLint("MissingPermission")
internal class MoveLink(
    private val context: Context,
    private val owner: Boolean,
    private val onInvite: (MoveInvite) -> Unit,
    private val onFormed: (InetAddress) -> Unit,
    private val onFail: (String) -> Unit,
    private val onStatus: (String) -> Unit = {},
) : Closeable {
    private val manager = checkNotNull(context.getSystemService(WifiP2pManager::class.java)) { "不支持 Wi-Fi Direct" }
    private val channel = checkNotNull(manager.initialize(context, Looper.getMainLooper()) {
        if (!closed && !formed) fail("Wi-Fi Direct 已关闭")
    })
    private val handler = Handler(Looper.getMainLooper())
    private val sockets = CopyOnWriteArrayList<Socket>()
    private var listener: ServerSocket? = null
    private var registered = false
    private var joining = false
    private var formed = false
    private var target = ""
    private var invite: MoveInvite? = null
    private var joinToken = ""
    private var generation = 0
    private var attempts = 0
    private var searchAttempts = 0
    private var pollAttempts = 0
    private var groupAttempts = 0
    private var addressAttempts = 0
    private var attempting = false
    private var peerConnecting = false
    private var retryPending = false
    private var deadline = 0L
    private var lastReason = ""

    @Volatile private var closed = false
    @Volatile private var sessionStarted = false

    private val retryTask = Runnable { connect() }
    private val pollTask = Runnable { checkFormed(poll = true) }
    private val negotiationTimeout = Runnable {
        if (!closed && !formed) {
            fail(if (lastReason.isEmpty()) "配对超时，请重新扫码或重新生成二维码" else "配对超时：$lastReason")
        }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            try {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> if (!owner && joining && !formed) findPeer(manual = false)
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> checkFormed(poll = false)
                }
            } catch (e: Exception) {
                report(e)
            }
        }
    }

    private fun fail(message: String) {
        if (!closed && !formed) runCatching { onFail(message) }
    }

    /** During pairing a framework error means "this attempt failed", not "give up". */
    private fun report(e: Exception) {
        val reason = e.message ?: "Wi-Fi 直连调用失败"
        if (!owner && joining && !formed) retry(reason, generation) else fail(reason)
    }

    private fun notifyFailure(error: Throwable) {
        if (!closed) runCatching { onFail(error.message ?: "配对失败") }
    }

    private fun action(onSuccess: () -> Unit = {}, onFailure: (Int) -> Unit = {}) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            if (!closed) runCatching { onSuccess() }.onFailure { report(it as? Exception ?: RuntimeException(it)) }
        }

        override fun onFailure(reason: Int) {
            if (!closed) runCatching { onFailure(reason) }.onFailure { report(it as? Exception ?: RuntimeException(it)) }
        }
    }

    private fun markFormed(address: InetAddress) {
        if (formed || closed) return
        formed = true
        attempting = false
        peerConnecting = false
        handler.removeCallbacks(negotiationTimeout)
        handler.removeCallbacks(retryTask)
        handler.removeCallbacks(pollTask)
        retryPending = false
        runCatching { onFormed(address) }.onFailure { notifyFailure(it) }
    }

    private fun checkFormed(poll: Boolean) {
        if (closed || formed) return
        val mine = generation
        try {
            manager.requestConnectionInfo(channel) { info ->
                if (closed || formed || mine != generation) return@requestConnectionInfo
                try {
                    val address = info?.groupOwnerAddress
                    if (info != null && info.groupFormed && address != null) {
                        if (!owner) markFormed(address)
                        return@requestConnectionInfo
                    }
                    // A "not formed" broadcast while negotiating is normal; only polling keeps trying.
                    if (poll) {
                        if (++pollAttempts <= 25) handler.postDelayed(pollTask, 1000L)
                        else retry("连接后未成组", mine)
                    }
                } catch (e: Exception) {
                    report(e)
                }
            }
        } catch (e: Exception) {
            report(e)
        }
    }

    fun start() {
        if (closed) return
        try {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, events, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
            // A group left over from an earlier session would make createGroup fail.
            if (owner) manager.removeGroup(channel, action(onSuccess = { createGroup() }, onFailure = { createGroup() }))
        } catch (e: Exception) {
            report(e)
        }
    }

    private fun createGroup() {
        if (closed || formed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config = try {
                WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
            } catch (e: Exception) {
                null
            }
            if (config != null) {
                try {
                    manager.createGroup(channel, config, action(onSuccess = { publish() }, onFailure = { createGroupAuto() }))
                    return
                } catch (e: Exception) {
                    // Fall through to the automatic band.
                }
            }
        }
        createGroupAuto()
    }

    private fun createGroupAuto() {
        if (closed || formed) return
        try {
            manager.createGroup(channel, action(
                onSuccess = { publish() },
                onFailure = { fail("无法创建 Wi-Fi 直连群组（$it），请确认 Wi-Fi 已开启并断开其他直连") },
            ))
        } catch (e: Exception) {
            report(e)
        }
    }

    private fun publish() {
        if (closed || formed) return
        try {
            manager.requestGroupInfo(channel) { group ->
                if (closed || formed) return@requestGroupInfo
                try {
                    val ssid = group?.networkName.orEmpty()
                    if (group == null || ssid.isEmpty()) {
                        if (++groupAttempts <= 5) handler.postDelayed({ publish() }, 600L)
                        else fail("无法读取直连群组信息，请重试")
                        return@requestGroupInfo
                    }
                    manager.requestConnectionInfo(channel) { info ->
                        if (closed || formed) return@requestConnectionInfo
                        try {
                            val address = info?.groupOwnerAddress
                            if (info == null || !info.groupFormed || address == null) {
                                if (++addressAttempts <= 8) handler.postDelayed({ publish() }, 600L)
                                else fail("无法读取直连地址，请重试")
                                return@requestConnectionInfo
                            }
                            formed = true
                            val band = runCatching { group.frequency }.getOrNull()?.let {
                                when {
                                    it >= 5000 -> "5GHz"
                                    it > 0 -> "2.4GHz"
                                    else -> null
                                }
                            }
                            if (band != null) onStatus("Wi-Fi 直连已建立（$band）")
                            // The invitation (and its token) must reach the app before the session starts.
                            runCatching {
                                onInvite(
                                    MoveInvite(
                                        ssid,
                                        group.passphrase.orEmpty(),
                                        group.owner?.deviceAddress.orEmpty(),
                                        Random.nextInt(100000, 999999).toString(),
                                    ),
                                )
                            }.onFailure { notifyFailure(it) }
                            runCatching { onFormed(address) }.onFailure { notifyFailure(it) }
                        } catch (e: Exception) {
                            report(e)
                        }
                    }
                } catch (e: Exception) {
                    report(e)
                }
            }
        } catch (e: Exception) {
            report(e)
        }
    }

    fun join(invite: MoveInvite) {
        if (closed || joining) return
        joining = true
        target = invite.mac
        joinToken = invite.token
        this.invite = invite
        deadline = SystemClock.elapsedRealtime() + 120_000L
        handler.postDelayed(negotiationTimeout, 120_000L)
        connect()
    }

    /** One attempt at a time, alternating between the group credentials and a plain peer connection. */
    private fun connect() {
        val invite = this.invite ?: return
        if (closed || formed || attempting || peerConnecting) return
        retryPending = false
        attempting = true
        peerConnecting = false
        searchAttempts = 0
        pollAttempts = 0
        val mine = ++generation
        runCatching { manager.cancelConnect(channel, null) }
        val credential = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && invite.ssid.isNotEmpty() &&
            invite.passphrase.isNotEmpty() && attempts % 2 == 0
        ) {
            try {
                WifiP2pConfig.Builder()
                    .setNetworkName(invite.ssid)
                    .setPassphrase(invite.passphrase)
                    .build()
            } catch (e: Exception) {
                null
            }
        } else null
        try {
            if (credential != null) {
                manager.connect(channel, credential, action(
                    onSuccess = { checkFormed(poll = true) },
                    onFailure = { reason -> retry("凭据连接失败（$reason）", mine) },
                ))
            } else {
                manager.discoverPeers(channel, action(
                    onSuccess = { findPeer(manual = true) },
                    onFailure = { reason -> retry("搜索失败（$reason）", mine) },
                ))
            }
        } catch (e: Exception) {
            retry(e.message ?: "直连调用异常", mine)
        }
    }

    private fun retry(reason: String, mine: Int) {
        if (closed || formed || mine != generation) return
        lastReason = reason
        attempting = false
        peerConnecting = false
        attempts++
        handler.removeCallbacks(retryTask)
        handler.removeCallbacks(pollTask)
        if (SystemClock.elapsedRealtime() > deadline) {
            fail("配对失败：$reason。请确认新手机二维码仍在显示、两台手机靠近且 Wi-Fi 已开启")
            return
        }
        onStatus("正在重试配对（第 $attempts 次）：$reason")
        retryPending = true
        handler.postDelayed(retryTask, 3000L)
    }

    private fun findPeer(manual: Boolean) {
        if (closed || formed || peerConnecting) return
        // Broadcasts must not start a second attempt while one is running or waiting to retry.
        if (!manual && (attempting || retryPending)) return
        val mine = generation
        try {
            manager.requestPeers(channel) { peers ->
                if (closed || formed || peerConnecting || mine != generation) return@requestPeers
                try {
                    val devices = peers.deviceList.toList()
                    // Some phones hide the peer MAC, so a single discovered peer is taken as the new phone.
                    val device = devices.firstOrNull { it.deviceAddress.equals(target, ignoreCase = true) }
                        ?: devices.singleOrNull()
                    if (device == null) {
                        if (++searchAttempts > 5) retry("未找到新手机", mine)
                        else handler.postDelayed({ findPeer(manual) }, 1500L)
                        return@requestPeers
                    }
                    val config = WifiP2pConfig().apply {
                        deviceAddress = device.deviceAddress
                        wps.setup = WpsInfo.PBC
                    }
                    peerConnecting = true
                    manager.connect(channel, config, action(
                        onSuccess = { checkFormed(poll = true) },
                        onFailure = { reason -> retry("点对点连接失败（$reason）", mine) },
                    ))
                } catch (e: Exception) {
                    report(e)
                }
            }
        } catch (e: Exception) {
            report(e)
        }
    }

    fun openSockets(count: Int, address: InetAddress): List<Socket> {
        check(!closed) { "已取消" }
        val target = InetSocketAddress(address, MOVE_PORT)
        sessionStarted = true
        if (!owner) return MoveWire.connectSockets(address, count, sockets, joinToken) { !closed }
        val server = ServerSocket()
        listener = server
        try {
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(address, MOVE_PORT), count)
            } catch (e: java.net.BindException) {
                // Some phones report an owner address that cannot be bound locally.
                server.bind(InetSocketAddress(MOVE_PORT), count)
            }
            // The old phone may take a while to scan and confirm the code.
            server.soTimeout = 600_000
            return List(count) {
                val socket = server.accept()
                if (closed) {
                    runCatching { socket.close() }
                    throw java.io.IOException("已取消")
                }
                sockets += socket
                socket.tcpNoDelay = true
                socket
            }
        } finally {
            runCatching { server.close() }
            listener = null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(negotiationTimeout)
        handler.removeCallbacks(retryTask)
        handler.removeCallbacks(pollTask)
        retryPending = false
        runCatching { listener?.close() }
        listener = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        if (registered) runCatching { context.unregisterReceiver(events) }
        runCatching {
            if (!owner) manager.cancelConnect(channel, null)
            manager.removeGroup(channel, null)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { channel.close() }
    }
}
