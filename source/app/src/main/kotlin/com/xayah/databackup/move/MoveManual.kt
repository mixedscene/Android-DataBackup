package com.xayah.databackup.move

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** Opens the session sockets. Wi-Fi Direct and the manual Wi-Fi fallback both provide one. */
internal fun interface MoveTransport {
    fun open(count: Int): List<Socket>
}

/**
 * Manual fallback: the old phone joined the new phone's group through the system Wi-Fi settings,
 * so the app only has to open plain sockets to the group owner.
 */
internal class MoveManual(private val address: InetAddress, private val token: String) : MoveTransport {
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile private var closed = false

    override fun open(count: Int): List<Socket> {
        check(!closed) { "已取消" }
        return MoveWire.connectSockets(address, count, sockets, token) { !closed }
    }

    fun close() {
        closed = true
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
