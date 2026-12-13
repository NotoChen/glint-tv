package com.glint.tv.core.net

import android.util.Log
import com.github.catvod.CatVodHost
import com.glint.tv.core.prefs.DohProvider
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight zero-dependency DNS-over-HTTPS (DoH) resolver inspired by FongMi/TV.
 * - Uses bootstrap IP addresses for DoH endpoints so lookups never recurse.
 * - Caches resolved A records respecting TTL (clamped 60s..1800s) with bounded size (256 entries).
 * - Automatically falls back to System DNS on LAN/IP literals, timeout (>2.5s), or network error.
 * - Keeps IPv4 addresses ahead of IPv6 to eliminate broken-IPv6 6-10s stalls on Android TVs.
 */
class DohResolver(
    @Volatile var provider: DohProvider = DohProvider.OFF
) : Dns {

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    // Dedicated bootstrap client using direct IP lookup for DoH hosts (avoids infinite recursion with OkHttp.dns())
    private val dohClient: OkHttpClient by lazy {
        val bootstrapDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val bootstrapIps = BOOTSTRAP_IPS[hostname.lowercase()]
                return if (bootstrapIps != null) {
                    bootstrapIps.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
                        .ifEmpty { Dns.SYSTEM.lookup(hostname) }
                } else {
                    Dns.SYSTEM.lookup(hostname)
                }
            }
        }
        OkHttpClient.Builder()
            .dns(bootstrapDns)
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .build()
    }

    fun clearCache() {
        cache.clear()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().lowercase()
        if (host.isEmpty()) throw UnknownHostException("Empty hostname")

        val active = provider
        if (active == DohProvider.OFF || isBypassHost(host)) {
            return preferIpv4(Dns.SYSTEM.lookup(hostname))
        }

        val now = System.currentTimeMillis()
        cache[host]?.let { entry ->
            if (entry.expiresAtMs > now && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        val resolved = queryDohA(active, host)
        if (resolved != null && resolved.first.isNotEmpty()) {
            if (cache.size > 256) {
                cache.entries.filter { it.value.expiresAtMs <= now }.forEach { cache.remove(it.key) }
                if (cache.size > 256) cache.clear()
            }
            val ttlMs = resolved.second.coerceIn(60L, 1800L) * 1000L
            cache[host] = CacheEntry(resolved.first, now + ttlMs)
            return resolved.first
        }

        // Graceful fallback to System DNS so DoH outage never breaks playback
        return preferIpv4(Dns.SYSTEM.lookup(hostname))
    }

    private fun queryDohA(active: DohProvider, host: String): Pair<List<InetAddress>, Long>? {
        return try {
            val encoded = URLEncoder.encode(host, "UTF-8")
            val url = "${active.endpointUrl}?name=$encoded&type=A"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .header("User-Agent", "GlintTV-DoH/1.0")
                .build()
            dohClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseDohJsonAnswers(body)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "DoH lookup failed for $host (${active.key}): ${t.message}")
            null
        }
    }

    companion object {
        private const val TAG = "DohResolver"
        private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        private val BOOTSTRAP_IPS = mapOf(
            "dns.alidns.com" to listOf("223.5.5.5", "223.6.6.6"),
            "doh.pub" to listOf("1.12.12.12", "120.53.53.53"),
            "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1")
        )

        val shared: DohResolver = DohResolver()

        fun applyProvider(provider: DohProvider) {
            shared.provider = provider
            shared.clearCache()
            if (provider == DohProvider.OFF) {
                CatVodHost.setCustomDns(null)
            } else {
                CatVodHost.setCustomDns(shared)
            }
            Log.i(TAG, "DoH provider applied: ${provider.label}")
        }

        fun isBypassHost(host: String): Boolean {
            if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.contains(':')) {
                return true
            }
            if (IPV4_LITERAL.matches(host)) return true
            if (BOOTSTRAP_IPS.containsKey(host)) return true
            return false
        }

        /**
         * Parses RFC 8427 / Google / AliDNS / DNSPod / Cloudflare DNS-JSON response into (InetAddresses, minTtlSec).
         */
        fun parseDohJsonAnswers(json: String): Pair<List<InetAddress>, Long>? {
            return try {
                val root = JSONObject(json)
                if (root.optInt("Status", -1) != 0) return null
                val answers = root.optJSONArray("Answer") ?: return null
                val out = ArrayList<InetAddress>(answers.length())
                var minTtl = 300L
                for (i in 0 until answers.length()) {
                    val ans = answers.optJSONObject(i) ?: continue
                    val type = ans.optInt("type", 0)
                    if (type != 1 && type != 28) continue // A or AAAA
                    val data = ans.optString("data").trim()
                    if (data.isEmpty()) continue
                    val ttl = ans.optLong("TTL", 300L).coerceAtLeast(30L)
                    if (ttl < minTtl) minTtl = ttl
                    runCatching { InetAddress.getByName(data) }.getOrNull()?.let { out.add(it) }
                }
                if (out.isEmpty()) null else preferIpv4(out) to minTtl
            } catch (_: Throwable) {
                null
            }
        }

        fun preferIpv4(list: List<InetAddress>): List<InetAddress> {
            if (list.size <= 1) return list
            val v4 = ArrayList<InetAddress>(list.size)
            val v6 = ArrayList<InetAddress>()
            for (a in list) {
                if (a is Inet4Address) v4.add(a) else v6.add(a)
            }
            v4.addAll(v6)
            return v4
        }
    }
}
