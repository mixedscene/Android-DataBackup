package com.xayah.databackup.move

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.xayah.core.util.command.BaseUtil
import com.xayah.core.util.model.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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
 * Non Wi-Fi Direct link for the new phone: brings up an access point and hands out addresses.
 * `cmd wifi start-lohs` goes through the framework, so tethering runs a DHCP server; a bare
 * `start-softap` never does. Every scheme is verified by checking that the AP interface really
 * got an IPv4 address before the QR code is shown.
 */
internal class MoveHotspot(private val context: Context) {
    companion object {
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val FAILURE = Regex("""\b(fail|failed|failure|error|invalid|unknown|exception|not found)\b""")
        private const val START_TIMEOUT = 120_000L
        private const val VERIFY_MS = 8_000L
        private const val VERIFY_LEGACY_MS = 4_000L
        private val AP_IFACE = Regex("""(wlan\d+|ap\d+|softap\d*|br\d+)""")
        private val AP_NAMED = Regex("""(ap\d+|softap\d*|br\d+)""")
        private val IPV4_ONE_LINE = Regex("""^\d+:\s+(\S+)\s+inet (\d+\.\d+\.\d+\.\d+)/""")
        private val IFACE_HEADER = Regex("""^\d+:\s+(\S+):""")
        private val INET_LINE = Regex("""inet (\d+\.\d+\.\d+\.\d+)/""")
        private val DEFAULT_ROUTE = Regex("""default via \S+ dev (\S+)""")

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

    /** IPv4 address of the access point on the new phone, empty until the link is verified. */
    @Volatile var addr: String = ""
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
        val stale = ipv4List().toSet()
        if (startLocal() && !closed && reservation != null && awaitApIpv4(VERIFY_MS, stale) != null) {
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
        // start-lohs runs through the framework and therefore brings a DHCP server with it;
        // start-softap only starts hostapd, so it is kept last with a short verification window.
        val attempts = listOf(
            Triple("cmd wifi start-lohs $ssid wpa2 $pass -b 5 -w 160", "5GHz 160MHz 热点", VERIFY_MS),
            Triple("cmd wifi start-lohs $ssid wpa2 $pass -b 5 -w 80", "5GHz 80MHz 热点", VERIFY_MS),
            Triple("cmd wifi start-lohs $ssid wpa2 $pass -b 5", "5GHz 热点", VERIFY_MS),
            Triple("cmd wifi start-lohs $ssid wpa2 $pass", "热点", VERIFY_MS),
            Triple("cmd wifi start-softap $ssid wpa2 $pass -b 5", "5GHz 热点", VERIFY_LEGACY_MS),
            Triple("cmd wifi start-softap $ssid wpa2 $pass", "热点", VERIFY_LEGACY_MS),
        )
        for ((command, label, verify) in attempts) {
            if (closed) break
            var stale = emptySet<Pair<String, String>>()
            val started = ROOT_LOCK.withLock {
                if (closed) {
                    stopRootLocked()
                    return@withLock false
                }
                stopRootLocked()
                stale = ipv4List().toSet()
                val result = runCatching { BaseUtil.execute(command, log = false) }.getOrNull()
                MoveLog.i(
                    "热点尝试 ${command.replace(pass, "***")} → code=${result?.code} " +
                        result?.outString?.replace('\n', ' ')?.take(160).orEmpty(),
                )
                if (shellOk(result) && !closed) {
                    rootOwner = this
                    true
                } else {
                    if (shellOk(result)) stopRootLocked()
                    false
                }
            }
            if (!started) continue
            if (awaitApIpv4(verify, stale) != null && !closed) return label
            MoveLog.e("热点已启动但 ${verify / 1000}s 内网卡没有 IPv4，换下一个方案")
            ROOT_LOCK.withLock { stopRootLocked() }
        }
        ROOT_LOCK.withLock { stopRootLocked() }
        return null
    }

    private suspend fun stopRootLocked() {
        // A cancelled earlier session must not tear down a hotspot that now belongs to another session.
        if (!rootAttempted && rootOwner !== this) return
        if (rootOwner !== null && rootOwner !== this) return
        rootOwner = null
        runCatching { BaseUtil.execute("cmd wifi stop-lohs", log = false) }
        runCatching { BaseUtil.execute("cmd wifi stop-softap", log = false) }
        runCatching { BaseUtil.execute("cmd wifi force-softap-channel disabled", log = false) }
        runCatching { BaseUtil.execute("cmd wifi force-softap-band disabled", log = false) }
    }

    private suspend fun ipv4List(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val oneLine = runCatching { BaseUtil.execute("ip -o -4 addr show", log = false) }.getOrNull()?.out.orEmpty()
        val parsed = oneLine.mapNotNull { line ->
            IPV4_ONE_LINE.find(line.trim())?.let { it.groupValues[1].substringBefore('@') to it.groupValues[2] }
        }
        if (parsed.isNotEmpty()) return@withContext parsed
        val plain = runCatching { BaseUtil.execute("ip -4 addr show", log = false) }.getOrNull()?.out.orEmpty()
        var iface = ""
        val result = mutableListOf<Pair<String, String>>()
        for (line in plain) {
            IFACE_HEADER.find(line.trim())?.let { iface = it.groupValues[1].substringBefore('@') }
            INET_LINE.find(line)?.let { match ->
                if (iface.isNotEmpty()) result += iface to match.groupValues[1]
            }
        }
        result
    }

    private suspend fun stationInterface(): String? = withContext(Dispatchers.IO) {
        val routes = runCatching { BaseUtil.execute("ip route", log = false) }.getOrNull()?.out.orEmpty()
        routes.firstNotNullOfOrNull { DEFAULT_ROUTE.find(it)?.groupValues?.get(1) }
    }

    /** hostapd's own view of the access point interface, the most reliable source when present. */
    private suspend fun apInterface(): String? = withContext(Dispatchers.IO) {
        val out = runCatching { BaseUtil.execute("iw dev", log = false) }.getOrNull()?.out.orEmpty()
        var iface = ""
        for (line in out) {
            val text = line.trim()
            if (text.startsWith("Interface ")) {
                iface = text.removePrefix("Interface ").trim().substringBefore(' ')
            } else if (text.startsWith("type ") && text.endsWith("AP") && iface.isNotEmpty()) {
                return@withContext iface
            }
        }
        null
    }

    /** The interface and address a client can reach this phone on, or null while the AP has no IPv4. */
    private suspend fun apAddress(): Pair<String, String>? {
        val station = stationInterface()
        val candidates = ipv4List().filter { (iface, address) -> iface != station && !address.startsWith("127.") }
        val ap = apInterface()
        if (ap != null) return candidates.firstOrNull { it.first == ap }
        return candidates
            .filter { AP_IFACE.matches(it.first) }
            .minByOrNull { (iface, _) -> if (AP_NAMED.matches(iface)) 0 else if (iface == "wlan0") 2 else 1 }
    }

    private suspend fun awaitApIpv4(timeoutMs: Long, stale: Set<Pair<String, String>>): String? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: Pair<String, String>? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            if (closed) return null
            val now = apAddress()
            if (now != null && now == last && now !in stale) {
                addr = now.second
                return now.second
            }
            last = now
            delay(500)
        }
        return null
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

    /** Old phone: true once this phone holds a Wi-Fi address in the new phone's subnet. */
    suspend fun sameSubnet(server: InetAddress): Boolean = withContext(Dispatchers.IO) {
        val target = server.hostAddress?.substringBefore('%') ?: return@withContext false
        val prefix = target.substringBeforeLast('.', "")
        if (prefix.isEmpty()) return@withContext false
        ipv4List().any { (iface, address) ->
            AP_IFACE.matches(iface) && !address.startsWith("127.") && address.substringBeforeLast('.', "") == prefix
        }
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
