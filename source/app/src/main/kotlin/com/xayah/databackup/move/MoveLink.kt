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
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

internal data class MoveInvite(val ssid: String, val passphrase: String, val mac: String, val token: String) {
    fun encode(): String = listOf("PM1", ssid, passphrase, mac, token).joinToString("|")

    companion object {
        fun decode(text: String): MoveInvite {
            val fields = text.trim().split('|')
            require(fields.size == 5 && fields[0] == "PM1") { "这不是手机搬家的配对二维码" }
            require(fields[4].length in 4..12 && fields[4].all { it.isDigit() }) { "配对令牌无效" }
            require(fields[1].length <= 64 && fields[2].length <= 128 && fields[3].length <= 32) { "配对信息无效" }
            return MoveInvite(fields[1], fields[2], fields[3], fields[4])
        }
    }
}

/**
 * Created and driven on the main thread. Vendor Wi-Fi Direct implementations differ a lot,
 * so every framework call is guarded and reported through onFail instead of crashing.
 */
@SuppressLint("MissingPermission")
internal class MoveLink(
    private val context: Context,
    private val owner: Boolean,
    private val onInvite: (MoveInvite) -> Unit,
    private val onFormed: (InetAddress) -> Unit,
    private val onFail: (String) -> Unit,
) : Closeable {
    private val manager = checkNotNull(context.getSystemService(WifiP2pManager::class.java)) { "不支持 Wi-Fi Direct" }
    private val channel = checkNotNull(manager.initialize(context, Looper.getMainLooper()) {
        if (!closed) fail("Wi-Fi Direct 已关闭")
    })
    private val handler = Handler(Looper.getMainLooper())
    private val sockets = CopyOnWriteArrayList<Socket>()
    private var registered = false
    private var joining = false
    private var formed = false
    private var target = ""
    private var groupAttempts = 0
    private var addressAttempts = 0
    private var searchAttempts = 0
    private var connecting = false

    @Volatile private var closed = false
    @Volatile private var sessionStarted = false

    private val negotiationTimeout = Runnable {
        if (!closed && !formed) fail("配对超时，请重新扫码或重新生成二维码")
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            try {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> if (!owner && joining && !formed && target.isNotEmpty()) findPeer()
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> inspect()
                }
            } catch (e: Exception) {
                fail(e.message ?: "Wi-Fi 直连状态异常")
            }
        }
    }

    private fun fail(message: String) {
        if (!closed) runCatching { onFail(message) }
    }

    private fun report(e: Exception) = fail(e.message ?: "Wi-Fi 直连调用失败")

    private fun action(onSuccess: () -> Unit = {}, onFailure: (Int) -> Unit = {}) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {
            if (!closed) runCatching { onSuccess() }.onFailure { report(it as? Exception ?: RuntimeException(it)) }
        }

        override fun onFailure(reason: Int) {
            if (!closed) runCatching { onFailure(reason) }.onFailure { report(it as? Exception ?: RuntimeException(it)) }
        }
    }

    private fun inspect() {
        if (closed) return
        try {
            manager.requestConnectionInfo(channel) { info ->
                if (closed) return@requestConnectionInfo
                try {
                    // Allow another discovery round if this attempt did not form a group.
                    connecting = false
                    if (info.groupFormed && info.groupOwnerAddress != null) {
                        if (!owner && !formed) {
                            formed = true
                            handler.removeCallbacks(negotiationTimeout)
                            onFormed(checkNotNull(info.groupOwnerAddress))
                        }
                    } else if (!owner && formed && !sessionStarted) {
                        fail("Wi-Fi 直连已断开，请重新配对")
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
        if (closed) return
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
                    report(e)
                }
            }
        }
        createGroupAuto()
    }

    private fun createGroupAuto() {
        if (closed) return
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
        if (closed) return
        try {
            manager.requestGroupInfo(channel) { group ->
                if (closed) return@requestGroupInfo
                try {
                    val ssid = group?.networkName.orEmpty()
                    if (group == null || ssid.isEmpty()) {
                        if (++groupAttempts <= 5) handler.postDelayed({ publish() }, 600L)
                        else fail("无法读取直连群组信息，请重试")
                        return@requestGroupInfo
                    }
                    manager.requestConnectionInfo(channel) { info ->
                        if (closed) return@requestConnectionInfo
                        try {
                            val address = info.groupOwnerAddress
                            if (address == null) {
                                if (++addressAttempts <= 8) handler.postDelayed({ publish() }, 600L)
                                else fail("无法读取直连地址，请重试")
                                return@requestConnectionInfo
                            }
                            formed = true
                            // The session started from onFormed binds the listener, so announce the code afterwards.
                            onFormed(address)
                            onInvite(
                                MoveInvite(
                                    ssid,
                                    group.passphrase.orEmpty(),
                                    group.owner?.deviceAddress.orEmpty(),
                                    Random.nextInt(100000, 999999).toString(),
                                ),
                            )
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
        handler.postDelayed(negotiationTimeout, 90000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && invite.ssid.isNotEmpty() && invite.passphrase.isNotEmpty()) {
            val config = try {
                WifiP2pConfig.Builder()
                    .setNetworkName(invite.ssid)
                    .setPassphrase(invite.passphrase)
                    .build()
            } catch (e: Exception) {
                null
            }
            if (config != null) {
                try {
                    manager.connect(channel, config, action(onFailure = { discover() }))
                    return
                } catch (e: Exception) {
                    report(e)
                }
            }
        }
        discover()
    }

    private fun discover() {
        if (closed || formed) return
        try {
            manager.discoverPeers(channel, action(onSuccess = { findPeer() }, onFailure = {
                fail("无法搜索新手机（$it），请确认两台手机靠近且 Wi-Fi 已开启")
            }))
        } catch (e: Exception) {
            report(e)
        }
    }

    private fun findPeer() {
        if (closed || formed || connecting) return
        try {
            manager.requestPeers(channel) { peers ->
                if (closed || formed) return@requestPeers
                try {
                    val device = peers.deviceList.firstOrNull { it.deviceAddress.equals(target, ignoreCase = true) }
                    if (device == null) {
                        if (++searchAttempts > 20) fail("未找到新手机，请确认二维码来自新手机")
                        return@requestPeers
                    }
                    val config = WifiP2pConfig().apply {
                        deviceAddress = device.deviceAddress
                        wps.setup = WpsInfo.PBC
                    }
                    connecting = true
                    manager.connect(channel, config, action(onFailure = {
                        connecting = false
                        fail("连接新手机失败（$it），请重新扫码")
                    }))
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
        if (!owner) {
            sessionStarted = true
            return List(count) {
                val socket = Socket()
                sockets += socket
                socket.tcpNoDelay = true
                var attempt = 0
                while (true) {
                    try {
                        socket.connect(target, 15000)
                        break
                    } catch (e: ConnectException) {
                        // The new phone may still be binding its listener right after showing the code.
                        if (++attempt >= 12 || closed) throw e
                        Thread.sleep(1000)
                    }
                }
                socket
            }
        }
        sessionStarted = true
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(target, count)
            server.soTimeout = 180000
            return List(count) {
                val socket = server.accept()
                sockets += socket
                socket.tcpNoDelay = true
                socket
            }
        } finally {
            server.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(negotiationTimeout)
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
