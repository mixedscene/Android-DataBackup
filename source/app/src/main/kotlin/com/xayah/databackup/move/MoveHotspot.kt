package com.xayah.databackup.move

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.xayah.core.util.command.BaseUtil
import com.xayah.core.util.model.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Non Wi-Fi Direct link for the new phone: brings up an access point, preferring the widest
 * 5GHz channel the phone allows. Root drives `cmd wifi`; LocalOnlyHotspot is the fallback.
 */
internal class MoveHotspot(private val context: Context) {
    companion object {
        private val FREQ_5G_SHORT = listOf(5180, 5200, 5220, 5240)
        private val FREQ_5G_ALL = listOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805)
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val FAILURE = Regex("""\b(fail|failed|failure|error|invalid|unknown|exception|not found)\b""")
        private const val START_TIMEOUT = 90_000L

        fun credentials(): Pair<String, String> {
            val ssid = "PMove-" + (1000 + Random.nextInt(9000))
            val pass = buildString { repeat(10) { append(ALPHABET[Random.nextInt(ALPHABET.length)]) } }
            return ssid to pass
        }

        private fun shellOk(result: ShellResult?): Boolean {
            if (result == null || result.code != 0) return false
            return !FAILURE.containsMatchIn(result.outString.lowercase())
        }

        /** Serialises softap start/stop across sessions so a stale cleanup cannot stop a new hotspot. */
        private val ROOT_LOCK = Mutex()

        @Volatile private var rootOwner: MoveHotspot? = null
    }

    @Volatile private var mode = ""
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var closed = false
    @Volatile private var rootAttempted = false

    @Volatile var ssid: String = ""
        private set
    @Volatile var pass: String = ""
        private set

    /** Starts the new phone's access point. Returns a short label of the chosen scheme, or null. */
    suspend fun start(ssid: String, pass: String): String? = withContext(Dispatchers.IO) {
        if (closed) return@withContext null
        val root = try {
            withTimeoutOrNull(START_TIMEOUT) { startRoot(ssid, pass) }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { ROOT_LOCK.withLock { stopRootLocked() } } }
            throw e
        } catch (e: Exception) {
            null
        }
        if (closed) {
            runCatching { withContext(NonCancellable) { ROOT_LOCK.withLock { stopRootLocked() } } }
            return@withContext null
        }
        if (root != null) {
            this@MoveHotspot.ssid = ssid
            this@MoveHotspot.pass = pass
            mode = "root"
            return@withContext root
        }
        runCatching { ROOT_LOCK.withLock { stopRootLocked() } }
        if (closed) return@withContext null
        if (startLocal() && !closed && reservation != null) {
            mode = "loh"
            return@withContext "本机热点"
        }
        runCatching { reservation?.close() }
        reservation = null
        null
    }

    private suspend fun isRoot(): Boolean =
        runCatching { BaseUtil.execute("id", log = false).outString.contains("uid=0") }.getOrDefault(false)

    private suspend fun startRoot(ssid: String, pass: String): String? {
        if (!isRoot()) return null
        rootAttempted = true
        val attempts = mutableListOf<List<String>>()
        for (freq in FREQ_5G_SHORT) {
            attempts += listOf("cmd wifi force-softap-channel enabled $freq -w 160", "cmd wifi start-softap $ssid wpa2 $pass -b 5")
        }
        for (freq in FREQ_5G_ALL) {
            attempts += listOf("cmd wifi force-softap-channel enabled $freq -w 80", "cmd wifi start-softap $ssid wpa2 $pass -b 5")
        }
        attempts += listOf("cmd wifi force-softap-band enabled 5", "cmd wifi start-softap $ssid wpa2 $pass -b 5")
        attempts += listOf("cmd wifi start-softap $ssid wpa2 $pass -b 5")
        attempts += listOf("cmd wifi start-softap $ssid wpa2 $pass")
        for (commands in attempts) {
            if (closed) break
            val label = ROOT_LOCK.withLock {
                if (closed) {
                    stopRootLocked()
                    return@withLock null
                }
                stopRootLocked()
                var forced = true
                for (cmd in commands.dropLast(1)) {
                    val result = runCatching { BaseUtil.execute(cmd, log = false) }.getOrNull()
                    if (!shellOk(result)) forced = false
                }
                if (closed) {
                    stopRootLocked()
                    return@withLock null
                }
                val result = runCatching { BaseUtil.execute(commands.last(), log = false) }.getOrNull()
                if (!shellOk(result)) {
                    null
                } else if (closed) {
                    stopRootLocked()
                    null
                } else {
                    rootOwner = this
                    val first = commands.first()
                    when {
                        first.contains("-w 160") && forced -> "5GHz 160MHz 热点"
                        first.contains("-w 80") && forced -> "5GHz 80MHz 热点"
                        first.contains("force-softap-band") && forced -> "5GHz 热点"
                        commands.last().contains("-b 5") -> "5GHz 热点（自动带宽）"
                        else -> "热点"
                    }
                }
            }
            if (label != null) return label
        }
        ROOT_LOCK.withLock { stopRootLocked() }
        return null
    }

    private suspend fun stopRootLocked() {
        // A cancelled earlier session must not tear down a hotspot that now belongs to another session.
        if (!rootAttempted && rootOwner !== this) return
        if (rootOwner !== null && rootOwner !== this) return
        rootOwner = null
        runCatching { BaseUtil.execute("cmd wifi stop-softap", log = false) }
        runCatching { BaseUtil.execute("cmd wifi force-softap-channel disabled", log = false) }
        runCatching { BaseUtil.execute("cmd wifi force-softap-band disabled", log = false) }
    }

    @Suppress("DEPRECATION")
    private fun reservationCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = runCatching { res.softApConfiguration }.getOrNull() ?: return null
            val actualSsid = runCatching { config.ssid }.getOrNull().orEmpty()
            val actualPass = runCatching { config.passphrase }.getOrNull().orEmpty()
            return if (actualSsid.isNotEmpty()) actualSsid to actualPass else null
        }
        val config = runCatching { res.wifiConfiguration }.getOrNull() ?: return null
        val actualSsid = runCatching { config.SSID }.getOrNull().orEmpty().removeSurrounding("\"")
        val actualPass = runCatching { config.preSharedKey }.getOrNull().orEmpty()
        return if (actualSsid.isNotEmpty()) actualSsid to actualPass else null
    }

    @Suppress("DEPRECATION")
    private suspend fun startLocal(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (closed) return false
        val wm = context.getSystemService(WifiManager::class.java) ?: return false
        val handler = Handler(Looper.getMainLooper())
        return withTimeoutOrNull(30_000L) {
            suspendCancellableCoroutine { cont ->
                val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        val creds = if (!closed && cont.isActive && reservation == null) reservationCredentials(res) else null
                        if (creds == null) {
                            runCatching { res.close() }
                            if (cont.isActive) cont.resume(false)
                            return
                        }
                        ssid = creds.first
                        pass = creds.second
                        reservation = res
                        if (closed) {
                            if (reservation === res) reservation = null
                            runCatching { res.close() }
                            if (cont.isActive) cont.resume(false)
                        } else {
                            cont.resume(true)
                        }
                    }

                    override fun onFailed(reason: Int) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                runCatching {
                    wm.startLocalOnlyHotspot(callback, handler)
                }.onFailure {
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    /** Old phone: joins the new phone's hotspot through the shell. */
    suspend fun connect(ssid: String, pass: String): Boolean = withContext(Dispatchers.IO) {
        if (closed) return@withContext false
        runCatching { BaseUtil.execute("svc wifi enable", log = false) }
        val result = runCatching {
            BaseUtil.execute("cmd wifi connect-network $ssid wpa2 $pass", log = false)
        }.getOrNull()
        result != null && result.code == 0
    }

    /** Old phone: the gateway of the joined hotspot is the new phone's address. */
    suspend fun gateway(): InetAddress? {
        wifiGateway()?.let { return it }
        return withContext(Dispatchers.IO) {
            val result = runCatching { BaseUtil.execute("ip route", log = false) }.getOrNull()
            val regex = Regex("""default via (\d+\.\d+\.\d+\.\d+) dev wlan\d+""")
            val match = result?.out.orEmpty().firstNotNullOfOrNull { regex.find(it) } ?: return@withContext null
            runCatching { InetAddress.getByName(match.groupValues[1]) }.getOrNull()
        }
    }

    private fun wifiGateway(): InetAddress? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        fun gatewayOf(network: Network?): InetAddress? {
            if (network == null) return null
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
            val props = cm.getLinkProperties(network) ?: return null
            return props.routes.orEmpty().firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway
        }
        gatewayOf(cm.activeNetwork)?.let { return it }
        for (network in cm.allNetworks) {
            gatewayOf(network)?.let { return it }
        }
        null
    }.getOrNull()

    suspend fun close() {
        closed = true
        val current = reservation
        reservation = null
        runCatching { current?.close() }
        val hadRoot = rootAttempted || mode == "root"
        mode = ""
        if (hadRoot) withContext(NonCancellable) { runCatching { ROOT_LOCK.withLock { stopRootLocked() } } }
    }
}

/** New phone transport for hotspot mode: accepts session sockets on a wildcard listener. */
internal class MoveServerTransport : MoveTransport {
    private val listeners = CopyOnWriteArrayList<ServerSocket>()
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile private var closed = false

    override fun open(count: Int): List<Socket> {
        if (closed) throw java.io.IOException("已取消")
        val server = ServerSocket()
        listeners += server
        try {
            if (closed) throw java.io.IOException("已取消")
            server.reuseAddress = true
            server.bind(InetSocketAddress(MOVE_PORT), count)
            server.soTimeout = 600_000
            if (closed) throw java.io.IOException("已取消")
            return List(count) {
                val socket = server.accept()
                if (closed) {
                    runCatching { socket.close() }
                    throw java.io.IOException("已取消")
                }
                sockets += socket
                if (closed) {
                    runCatching { socket.close() }
                    throw java.io.IOException("已取消")
                }
                socket.tcpNoDelay = true
                socket
            }
        } finally {
            runCatching { server.close() }
            listeners.remove(server)
        }
    }

    fun close() {
        closed = true
        listeners.forEach { runCatching { it.close() } }
        listeners.clear()
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
