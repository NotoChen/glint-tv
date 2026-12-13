package com.glint.tv.core.net

import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Network security & legacy Android TV TLS 1.2 compatibility helper inspired by PandaTv's
 * TlsCompat & PublicNetwork:
 * 1. Enables TLSv1.2+ in-place on Android 5.0-7.1 without wrapping Conscrypt sockets (preserves SNI).
 * 2. Strict loopback check for local player/spider proxy endpoints (`/m3u8`, `/proxy`).
 * 3. Public-URL SSRF guard blocking private/link-local/loopback hosts on upstream M3U8 proxy fetches.
 */
object TlsCompat {

    private const val TAG = "TlsCompat"

    private class ModernTlsSocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun upgradeProtocols(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols.orEmpty()
                val preferred = supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (preferred.isNotEmpty()) {
                    runCatching { socket.enabledProtocols = preferred.toTypedArray() }
                }
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            upgradeProtocols(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket =
            upgradeProtocols(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            upgradeProtocols(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket =
            upgradeProtocols(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            upgradeProtocols(delegate.createSocket(address, port, localAddress, localPort))
    }

    fun installLegacyTlsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 26) return
        runCatching {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, null, null)
            HttpsURLConnection.setDefaultSSLSocketFactory(ModernTlsSocketFactory(ctx.socketFactory))
            Log.i(TAG, "Enabled ModernTlsSocketFactory (TLSv1.2+) for API ${Build.VERSION.SDK_INT}")
        }.onFailure {
            Log.w(TAG, "Legacy TLS install skipped: ${it.message}")
        }
    }

    fun isLoopbackAddress(remoteIp: String?): Boolean {
        val ip = remoteIp?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip == "localhost"
    }

    /**
     * Pure JVM SSRF guard: allows only public http/https hosts (rejects localhost, private LAN IPv4,
     * link-local metadata IPs, and IPv6 ULA/loopback literals).
     */
    fun isSafePublicHttpUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]") ?: return false
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false

        // Check numeric IP literals without triggering DNS lookup
        if (isIpv4Literal(host)) {
            return !isPrivateOrReservedIpv4(host)
        }
        if (host.contains(':')) {
            if (host == "::1" || host == "::" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
                return false
            }
            // IPv4-mapped IPv6 (::ffff:127.0.0.1)
            val mapped = host.substringAfterLast(':')
            if (isIpv4Literal(mapped) && isPrivateOrReservedIpv4(mapped)) return false
        }
        return true
    }

    private fun isIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun isPrivateOrReservedIpv4(ip: String): Boolean {
        val parts = ip.split('.').map { it.toIntOrNull() ?: return true }
        val a = parts[0]
        val b = parts[1]
        return when {
            a == 0 -> true
            a == 10 -> true
            a == 127 -> true
            a == 169 && b == 254 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 100 && b in 64..127 -> true // CGNAT
            a >= 224 -> true // multicast/reserved
            else -> false
        }
    }

    fun isPublicResolvedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return false
        return when (addr) {
            is Inet4Address -> !isPrivateOrReservedIpv4(addr.hostAddress.orEmpty())
            is Inet6Address -> {
                val h = addr.hostAddress.orEmpty().lowercase(Locale.ROOT)
                !h.startsWith("fc") && !h.startsWith("fd") && !h.startsWith("fe80")
            }
            else -> true
        }
    }
}
