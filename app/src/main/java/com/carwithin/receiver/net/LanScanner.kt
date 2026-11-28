package com.carwithin.receiver.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

/**
 * 局域网扫描：CarWithin 的接收页固定监听 HTTP 端口（默认 9888），
 * 扫一遍本机所在 /24 网段，能建立 TCP 连接的就是候选手机。
 */
object LanScanner {

    suspend fun scan(port: Int, onFound: (String) -> Unit) {
        val prefix = localPrefix() ?: return
        val hosts = (1..254).map { "$prefix$it" }
        withContext(Dispatchers.IO) {
            hosts.chunked(48).forEach { chunk ->
                coroutineScope {
                    chunk.forEach { host ->
                        launch { if (probe(host, port)) onFound(host) }
                    }
                }
            }
        }
    }

    fun localPrefix(): String? {
        val candidates = ArrayList<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in Collections.list(interfaces)) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in Collections.list(nif.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val ip = address.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            candidates.add(nif.name to "${parts[0]}.${parts[1]}.${parts[2]}.")
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            return null
        }
        val wireless = candidates.firstOrNull { it.first.startsWith("wlan") }
        return (wireless ?: candidates.firstOrNull())?.second
    }

    private fun probe(host: String, port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 350)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }
}
