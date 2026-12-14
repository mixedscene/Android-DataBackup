package com.xayah.databackup.move

import android.annotation.SuppressLint
import android.content.*
import android.net.wifi.p2p.*
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/** Created and controlled on the main thread. Only openSocket runs on IO. */
@SuppressLint("MissingPermission")
internal class DirectLink(
    private val context: Context,
    private val sending: Boolean,
    private val peers: (List<WifiP2pDevice>) -> Unit,
    private val ready: (InetAddress) -> Unit,
    private val fail: (String) -> Unit
) : Closeable {
    @Volatile private var closed = false
    private val manager = checkNotNull(context.getSystemService(WifiP2pManager::class.java)) { "不支持 Wi-Fi Direct" }
    private val channel = checkNotNull(manager.initialize(context, Looper.getMainLooper()) {
        if (!closed) fail("Wi-Fi Direct 已关闭")
    })
    private var joining = false
    private var started = false
    private var registered = false
    private var ownsGroup = false
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var socket: Socket? = null

    private val events = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (closed || started) return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> if (sending && !joining) {
                    manager.requestPeers(channel) { if (!closed && !joining) peers(it.deviceList.toList()) }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> inspect()
            }
        }
    }

    private fun inspect() {
        if (!joining || started || closed) return
        manager.requestConnectionInfo(channel) { info ->
            if (!closed && !started && info.groupFormed && info.groupOwnerAddress != null) {
                started = true
                ownsGroup = true
                if (info.isGroupOwner == sending) fail("请断开已有直连，并先在新机创建连接")
                else ready(checkNotNull(info.groupOwnerAddress))
            }
        }
    }

    private fun action(success: () -> Unit = {}) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { if (!closed) success() }
        override fun onFailure(reason: Int) {
            if (!closed && !started) fail("直连失败 ($reason)，请开启 Wi-Fi 和定位，断开其他直连后重试")
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context, events, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
        manager.requestGroupInfo(channel) { group ->
            if (closed) return@requestGroupInfo
            if (group != null) fail("请先从系统设置断开已有的 Wi-Fi Direct 连接")
            else if (sending) discover()
            else {
                joining = true
                manager.createGroup(channel, action { ownsGroup = true; inspect() })
            }
        }
    }

    fun discover() {
        if (!closed && !joining) manager.discoverPeers(channel, action {
            manager.requestPeers(channel) { if (!closed && !joining) peers(it.deviceList.toList()) }
        })
    }

    fun join(device: WifiP2pDevice) {
        if (closed || joining) return
        joining = true
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = 0
            wps.setup = android.net.wifi.WpsInfo.PBC
        }
        manager.connect(channel, config, action { inspect() })
    }

    fun openSocket(owner: InetAddress): Socket {
        val address = InetSocketAddress(owner, 42761)
        if (sending) {
            val client = Socket()
            socket = client
            if (closed) { client.close(); throw SocketException("已取消") }
            client.connect(address, 15000)
            return client
        }
        return ServerSocket().use { server ->
            listener = server
            check(!closed)
            server.reuseAddress = true
            server.bind(address, 1)
            server.soTimeout = 180000
            val client = server.accept()
            socket = client
            if (closed) { client.close(); throw SocketException("已取消") }
            client
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { listener?.close() }
        runCatching { socket?.close() }
        if (registered) context.unregisterReceiver(events)
        runCatching {
            if (sending) manager.stopPeerDiscovery(channel, null)
            if (ownsGroup) manager.removeGroup(channel, null)
            else if (joining) manager.cancelConnect(channel, null)
        }
        if (Build.VERSION.SDK_INT >= 27) channel.close()
    }
}
