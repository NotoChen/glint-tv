package com.glint.tv.core.player

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.server.LocalWebServer
import okhttp3.Request
import java.net.URI
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in local M3U8 Ad-Segment Stripping Proxy (inspired by FongMi/TV & OK影视).
 * - Rewrites upstream .m3u8 playlists via http://127.0.0.1:9978/m3u8?id=<token>.
 * - Strips segments matching repo `ads` host/regex rules AND heuristically strips embedded
 *   `#EXT-X-DISCONTINUITY` gambling/banner ad slices whose host/path prefix diverges from the main stream.
 * - Resolves all remaining TS/key URIs to absolute URLs so ExoPlayer streams media directly from CDN at full speed.
 */
object M3u8AdFilterProxy {

    private const val TAG = "M3u8AdFilterProxy"
    private const val MAX_TOKENS = 200

    private data class ProxyEntry(
        val url: String,
        val headers: Map<String, String>
    )

    private val entries: MutableMap<String, ProxyEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProxyEntry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxyEntry>?): Boolean =
                size > MAX_TOKENS
        }
    )

    private val adRules = CopyOnWriteArraySet<String>()
    private val totalRemovedSegments = AtomicInteger(0)

    private val BUILTIN_AD_HINTS = listOf(
        "/adjump/", "/ad_ts/", "/guanggao/", "ad.m3u8", "macao", "bet365", "boya", "bc_ad"
    )

    fun updateAdRules(rules: Collection<String>) {
        adRules.clear()
        for (r in rules) {
            val clean = r.trim().lowercase()
            if (clean.length >= 4) adRules.add(clean)
        }
        Log.i(TAG, "Loaded ${adRules.size} repo ad-filter rules")
    }

    fun getTotalRemovedSegments(): Int = totalRemovedSegments.get()

    fun isProxyableM3u8(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.startsWith("http://127.0.0.1:") || lower.startsWith("http://localhost:")) return false
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }

    fun wrapUrl(rawUrl: String, headers: Map<String, String>): String {
        if (!isProxyableM3u8(rawUrl)) return rawUrl
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        entries[token] = ProxyEntry(rawUrl, HashMap(headers))
        return "http://127.0.0.1:${LocalWebServer.DEFAULT_PORT}/m3u8?id=$token"
    }

    /**
     * Fetches and filters the upstream playlist for LocalWebServer `/m3u8?id=<token>`.
     * Returns pair of (filteredM3u8Text, upstreamFinalUrl) or null on failure.
     */
    fun fetchAndFilter(token: String): Pair<String, String>? {
        val entry = entries[token] ?: return null
        return try {
            val rb = Request.Builder().url(entry.url)
            var hasUa = false
            for ((k, v) in entry.headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                rb.header(k, v)
            }
            if (!hasUa) {
                rb.header("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
            }
            OkHttp.client(9000L).newCall(rb.build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val finalUrl = res.request.url.toString()
                val body = res.body?.string() ?: return null
                if (!body.contains("#EXTM3U")) {
                    // Not an M3U8 playlist (e.g. redirect to raw video); let caller fallback
                    return null
                }
                val filtered = if (body.contains("#EXT-X-STREAM-INF")) {
                    rewriteMasterPlaylist(body, finalUrl, entry.headers)
                } else {
                    val (cleanText, removed) = filterMediaPlaylist(body, finalUrl, adRules)
                    if (removed > 0) {
                        totalRemovedSegments.addAndGet(removed)
                        Log.i(TAG, "Stripped $removed ad segments from ${finalUrl.take(70)}")
                    }
                    cleanText
                }
                filtered to finalUrl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fetchAndFilter failed for ${entry.url.take(60)}: ${t.message}")
            null
        }
    }

    fun getOriginalUrl(token: String): String? = entries[token]?.url

    private fun rewriteMasterPlaylist(
        content: String,
        baseUrl: String,
        headers: Map<String, String>
    ): String {
        val out = StringBuilder(content.length + 128)
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                out.append(resolveTagUri(line, baseUrl)).append('\n')
            } else {
                val abs = resolveUrl(baseUrl, line)
                val proxied = if (isProxyableM3u8(abs)) wrapUrl(abs, headers) else abs
                out.append(proxied).append('\n')
            }
        }
        return out.toString()
    }

    private data class SegmentItem(
        val metaLines: List<String>,
        val rawUri: String,
        val absUri: String,
        val durationSec: Double,
        val pathSignature: String,
        val explicitAd: Boolean
    )

    private data class DiscontinuityBlock(
        val items: MutableList<SegmentItem> = mutableListOf(),
        val leadingTags: MutableList<String> = mutableListOf()
    ) {
        val totalDuration: Double get() = items.sumOf { it.durationSec }
        val dominantSignature: String
            get() = items.groupingBy { it.pathSignature }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
    }

    /**
     * Pure, JVM-unit-testable M3U8 media playlist ad filter.
     * Returns (cleanedM3u8Text, removedSegmentCount).
     */
    fun filterMediaPlaylist(
        content: String,
        baseUrl: String,
        rules: Set<String> = adRules
    ): Pair<String, Int> {
        val headerLines = ArrayList<String>()
        val blocks = ArrayList<DiscontinuityBlock>()
        var currentBlock = DiscontinuityBlock()
        var inSegments = false
        val pendingMeta = ArrayList<String>()
        var pendingDuration = 0.0
        var hasEndList = false
        var activeKeyLine: String? = null

        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line == "#EXT-X-ENDLIST" -> {
                    hasEndList = true
                }
                line == "#EXT-X-DISCONTINUITY" -> {
                    if (currentBlock.items.isNotEmpty()) {
                        blocks.add(currentBlock)
                        currentBlock = DiscontinuityBlock()
                    }
                    inSegments = true
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val resolvedKey = resolveTagUri(line, baseUrl)
                    activeKeyLine = resolvedKey
                    if (!inSegments) {
                        headerLines.add(resolvedKey)
                    } else {
                        pendingMeta.add(resolvedKey)
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    inSegments = true
                    pendingDuration = line.removePrefix("#EXTINF:").substringBefore(",").trim().toDoubleOrNull() ?: 0.0
                    pendingMeta.add(line)
                }
                line.startsWith("#") -> {
                    val resolved = resolveTagUri(line, baseUrl)
                    if (!inSegments) {
                        headerLines.add(resolved)
                    } else {
                        pendingMeta.add(resolved)
                    }
                }
                else -> {
                    inSegments = true
                    val abs = resolveUrl(baseUrl, line)
                    val sig = computePathSignature(abs)
                    val explicitAd = matchesAdRule(abs, rules)
                    // Ensure block retains key context if needed
                    if (currentBlock.items.isEmpty() && activeKeyLine != null && pendingMeta.none { it.startsWith("#EXT-X-KEY:") }) {
                        currentBlock.leadingTags.add(activeKeyLine)
                    }
                    currentBlock.items.add(
                        SegmentItem(
                            metaLines = ArrayList(pendingMeta),
                            rawUri = line,
                            absUri = abs,
                            durationSec = pendingDuration,
                            pathSignature = sig,
                            explicitAd = explicitAd
                        )
                    )
                    pendingMeta.clear()
                    pendingDuration = 0.0
                }
            }
        }
        if (currentBlock.items.isNotEmpty()) blocks.add(currentBlock)

        if (blocks.isEmpty()) return content to 0

        val totalDurationAll = blocks.sumOf { it.totalDuration }
        // Dominant path signature weighted by duration across the whole playlist
        val sigDurations = HashMap<String, Double>()
        for (b in blocks) {
            for (seg in b.items) {
                sigDurations[seg.pathSignature] = (sigDurations[seg.pathSignature] ?: 0.0) + seg.durationSec
            }
        }
        val mainSignature = sigDurations.maxByOrNull { it.value }?.key.orEmpty()

        var removedCount = 0
        val out = StringBuilder(content.length + 256)
        for (h in headerLines) out.append(h).append('\n')

        var emittedAnyBlock = false
        for ((idx, block) in blocks.withIndex()) {
            // Heuristic: a short discontinuity block (<= 45s & <= 14 segments) inside a longer movie/episode (> 120s)
            // whose URL host/directory diverges from the dominant main stream is a classic injected ad slice!
            val isHeuristicAdBlock = blocks.size >= 2
                && totalDurationAll > 120.0
                && block.totalDuration in 0.1..45.0
                && block.items.size <= 14
                && mainSignature.isNotEmpty()
                && block.dominantSignature != mainSignature

            if (isHeuristicAdBlock) {
                removedCount += block.items.size
                continue
            }

            val keptItems = block.items.filter { seg ->
                if (seg.explicitAd) {
                    removedCount++
                    false
                } else {
                    true
                }
            }
            if (keptItems.isEmpty()) continue

            if (emittedAnyBlock && idx > 0) {
                out.append("#EXT-X-DISCONTINUITY\n")
            }
            for (t in block.leadingTags) {
                if (emittedAnyBlock) out.append(t).append('\n')
            }
            for (seg in keptItems) {
                for (m in seg.metaLines) out.append(m).append('\n')
                out.append(seg.absUri).append('\n')
            }
            emittedAnyBlock = true
        }

        if (hasEndList) out.append("#EXT-X-ENDLIST\n")
        return if (emittedAnyBlock) out.toString() to removedCount else content to 0
    }

    private fun matchesAdRule(url: String, rules: Set<String>): Boolean {
        val lower = url.lowercase()
        for (hint in BUILTIN_AD_HINTS) {
            if (lower.contains(hint)) return true
        }
        for (r in rules) {
            if (lower.contains(r)) return true
        }
        return false
    }

    private fun computePathSignature(absUrl: String): String {
        return try {
            val u = URI(absUrl)
            val host = u.host.orEmpty().lowercase()
            val path = u.path.orEmpty()
            val dir = path.substringBeforeLast('/', "")
            val parts = dir.split('/').filter { it.isNotEmpty() }.take(3).joinToString("/")
            "$host/$parts"
        } catch (_: Throwable) {
            absUrl.substringBeforeLast('/', absUrl)
        }
    }

    private fun resolveTagUri(tagLine: String, baseUrl: String): String {
        val regex = Regex("""URI="([^"]+)"""")
        return regex.replace(tagLine) { m ->
            val raw = m.groupValues[1]
            """URI="${resolveUrl(baseUrl, raw)}""""
        }
    }

    fun resolveUrl(baseUrl: String, relative: String): String {
        val trimmed = relative.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        return try {
            URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Throwable) {
            trimmed
        }
    }
}
