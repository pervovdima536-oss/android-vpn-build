package com.vpnaggregator.client.util

import com.vpnaggregator.client.data.ServerNode
import java.net.InetSocketAddress
import java.net.Socket

object PingUtil {

    /**
     * Simple TCP connect ping. Returns latency in ms or null on failure.
     * This is used for quick ranking when server-side latency is missing.
     */
    fun tcpPing(host: String, port: Int, timeoutMs: Int = 2500): Int? {
        return try {
            val socket = Socket()
            val start = System.currentTimeMillis()
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            val elapsed = (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
            try { socket.close() } catch (_: Throwable) {}
            elapsed
        } catch (_: Throwable) {
            null
        }
    }

    fun pingNode(node: ServerNode, timeoutMs: Int = 2500): Int? {
        if (node.host.isBlank() || node.port <= 0) return null
        return tcpPing(node.host, node.port, timeoutMs)
    }
}
