package com.glint.tv.core.player

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.server.LocalWebServer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in local M3U8 Ad-Segment Stripping Proxy (inspired by FongMi/TV & OK影视).
 * - Rewrites upstream .m3u8 playlists via http://127.0.0.1:<port>/m3u8?id=<token>.
 * - Strips segments matching repo `ads` host/regex rules AND heuristically strips embedded
 *   `#EXT-X-DISCONTINUITY` gambling/banner ad slices whose host/path prefix diverges from the main stream.
 * - Preserves AES-128 `#EXT-X-KEY` & implicit media-sequence IVs and `#EXT-X-MAP` initialization segments.
 * - Caps playlist fetch at 4MB to prevent OOM on 32-bit Android TVs if a URL redirects to a raw video file.
 */
object M3u8AdFilterProxy {

    private const val TAG = "M3u8AdFilterProxy"
    private const val MAX_TOKENS = 200
    private const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024 // 4 MB safety cap

    @Volatile
    var serverPortProvider: () -> Int = { LocalWebServer.DEFAULT_PORT }

    @Volatile
    var isServerAliveProvider: () -> Boolean = { true }

    private data class ProxyEntry(
        val url: String,
        val headers: Map<String, String>,
        val preserveTimeline: Boolean = false,
        val rootUrl: String = url
    )

    private data class WarmPlaylistEntry(
        val filteredText: String,
        val finalUrl: String,
        val expiresAtMs: Long
    )

    private val entries: MutableMap<String, ProxyEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ProxyEntry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxyEntry>?): Boolean =
                size > MAX_TOKENS
        }
    )

    private val warmPlaylists: MutableMap<String, WarmPlaylistEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, WarmPlaylistEntry>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WarmPlaylistEntry>?): Boolean =
                size > 16
        }
    )

    private val detectedChapters: MutableMap<String, ChapterMarks> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ChapterMarks>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChapterMarks>?): Boolean =
                size > 24
        }
    )

    private val SYNC_TRACK_RE = Regex("TYPE=(?:AUDIO|SUBTITLES)", RegexOption.IGNORE_CASE)
    private const val WARM_TTL_MS = 120_000L
    private const val MAX_CONTINUOUS_AD_SEC = 90.0

    private fun warmKey(url: String, preserveTimeline: Boolean): String = "$url|$preserveTimeline"

    private val detectedDurationsSec: MutableMap<String, Double> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Double>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Double>?): Boolean =
                size > 24
        }
    )

    fun getChaptersForUrl(rawUrl: String): ChapterMarks? {
        if (rawUrl.isBlank()) return null
        return detectedChapters[rawUrl]
    }

    fun getDurationSecForUrl(rawUrl: String): Double? {
        if (rawUrl.isBlank()) return null
        return detectedDurationsSec[rawUrl]
    }

    fun clearWarmCache() {
        warmPlaylists.clear()
    }

    /**
     * Silently pre-fetches & filters an M3U8 playlist into the warm cache (used during Detail preview
     * and the final 75s of an episode for instant next-episode / fullscreen handoff).
     * Follows master playlists into the best variant (plus external audio playlists) and pre-warms segment 0.
     */
    fun prewarmUrl(rawUrl: String, headers: Map<String, String>) {
        if (!isProxyableM3u8(rawUrl)) return
        val existing = warmPlaylists[warmKey(rawUrl, false)]
        val filtered = if (existing != null && existing.expiresAtMs > System.currentTimeMillis()) {
            existing.filteredText
        } else {
            fetchAndFilterDirect(rawUrl, headers, preserveTimeline = false, rootUrl = rawUrl)?.first
        }
        if (filtered.isNullOrBlank()) return
        if (filtered.contains("#EXT-X-STREAM-INF")) {
            // Pick highest-bandwidth variant token (or first) and warm its media playlist + first TS segment
            val bestVariantToken = pickBestVariantProxyToken(filtered)
            if (bestVariantToken != null) {
                val variantEntry = entries[bestVariantToken]
                if (variantEntry != null) {
                    val mediaText = fetchAndFilterDirect(
                        variantEntry.url,
                        variantEntry.headers,
                        variantEntry.preserveTimeline,
                        rootUrl = rawUrl
                    )?.first
                    if (!mediaText.isNullOrBlank()) {
                        WarmMediaCache.extractFirstMediaSegmentUrl(mediaText)?.let { firstSeg ->
                            WarmMediaCache.warmSegmentAsync(firstSeg, headers)
                        }
                    }
                }
            }
            // Also warm external audio playlist if declared via #EXT-X-MEDIA:TYPE=AUDIO
            val audioUrls = MediaAdmissionGuard.extractAudioTrackUrls(filtered, rawUrl)
            audioUrls.firstOrNull()?.let { audioUrl ->
                fetchAndFilterDirect(audioUrl, headers, preserveTimeline = true, rootUrl = rawUrl)
            }
        } else {
            WarmMediaCache.extractFirstMediaSegmentUrl(filtered)?.let { firstSeg ->
                WarmMediaCache.warmSegmentAsync(firstSeg, headers)
            }
        }
    }

    private fun pickBestVariantProxyToken(masterText: String): String? {
        var bestBw = -1L
        var bestToken: String? = null
        var pendingBw = 0L
        val bwRe = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
        for (raw in masterText.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                pendingBw = bwRe.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                val idIdx = line.indexOf("/m3u8?id=")
                if (idIdx >= 0) {
                    val tok = line.substring(idIdx + 9).substringBefore('&')
                    if (tok.isNotBlank() && pendingBw > bestBw) {
                        bestBw = pendingBw
                        bestToken = tok
                    }
                }
                pendingBw = 0L
            }
        }
        return bestToken
    }

    @Volatile
    private var adRules: Set<String> = emptySet()
    private val totalRemovedSegments = AtomicInteger(0)

    private val BUILTIN_AD_HINTS = listOf(
        "/adjump/", "/ad_ts/", "/guanggao/", "ad.m3u8", "macao", "bet365", "boya", "bc_ad"
    )

    fun updateAdRules(rules: Collection<String>) {
        val next = HashSet<String>(rules.size)
        for (r in rules) {
            val clean = r.trim().lowercase()
            if (clean.length >= 4) next.add(clean)
        }
        adRules = next
        Log.i(TAG, "Loaded ${next.size} repo ad-filter rules")
    }

    fun getTotalRemovedSegments(): Int = totalRemovedSegments.get()

    fun isProxyableM3u8(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (!com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(url)) return false
        val pathPart = lower.substringBefore('?').substringBefore('#')
        // Reject explicit non-HLS container extensions even if query/path contains "m3u8"
        if (pathPart.endsWith(".mp4") || pathPart.endsWith(".mkv") || pathPart.endsWith(".flv") || pathPart.endsWith(".ts") || pathPart.endsWith(".mpd")) {
            return false
        }
        if (pathPart.endsWith(".m3u8") || pathPart.endsWith(".m3u") || pathPart.contains(".m3u8/")) {
            return true
        }
        val queryPart = lower.substringAfter('?', "")
        return queryPart.contains("format=m3u8") || queryPart.contains("type=m3u8")
    }

    fun wrapUrl(rawUrl: String, headers: Map<String, String>): String {
        if (!isProxyableM3u8(rawUrl)) return rawUrl
        if (!isServerAliveProvider()) return rawUrl
        val port = serverPortProvider()
        if (port <= 0) return rawUrl
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        entries[token] = ProxyEntry(rawUrl, HashMap(headers))
        return "http://127.0.0.1:$port/m3u8?id=$token"
    }

    private fun wrapVariantUrl(
        rawUrl: String,
        headers: Map<String, String>,
        preserveTimeline: Boolean = false,
        rootUrl: String = rawUrl
    ): String {
        val lower = rawUrl.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return rawUrl
        if (!com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(rawUrl)) return rawUrl
        if (!isServerAliveProvider()) return rawUrl
        val port = serverPortProvider()
        if (port <= 0) return rawUrl
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        entries[token] = ProxyEntry(rawUrl, HashMap(headers), preserveTimeline, rootUrl)
        return "http://127.0.0.1:$port/m3u8?id=$token"
    }

    /**
     * Fetches and filters the upstream playlist for LocalWebServer `/m3u8?id=<token>`.
     * Reuses the warm playlist cache when fresh for near-zero fullscreen/next-episode latency.
     */
    fun fetchAndFilter(token: String): Pair<String, String>? {
        val entry = entries[token] ?: return null
        val cached = warmPlaylists[warmKey(entry.url, entry.preserveTimeline)]
        if (cached != null && cached.expiresAtMs > System.currentTimeMillis()) {
            return cached.filteredText to cached.finalUrl
        }
        return fetchAndFilterDirect(entry.url, entry.headers, entry.preserveTimeline, entry.rootUrl)
    }

    private fun fetchAndFilterDirect(
        url: String,
        headers: Map<String, String>,
        preserveTimeline: Boolean,
        rootUrl: String = url
    ): Pair<String, String>? {
        return try {
            val rb = Request.Builder().url(url)
            var hasUa = false
            for ((k, v) in headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                if (!k.equals("Host", ignoreCase = true)) rb.header(k, v)
            }
            if (!hasUa) {
                rb.header("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
            }
            OkHttp.player().newCall(rb.build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val ct = res.header("Content-Type").orEmpty().lowercase()
                if (ct.startsWith("video/") || ct.contains("octet-stream") || ct.startsWith("audio/")) {
                    return null
                }
                val contentLen = res.body?.contentLength() ?: -1L
                if (contentLen > MAX_PLAYLIST_BYTES) {
                    Log.w(TAG, "Skipping oversized non-playlist response (${contentLen}B)")
                    return null
                }
                val finalUrl = res.request.url.toString()
                val body = readBoundedUtf8(res.body?.byteStream() ?: return null, MAX_PLAYLIST_BYTES) ?: return null
                if (!body.contains("#EXTM3U")) {
                    return null
                }
                val isMaster = body.contains("#EXT-X-STREAM-INF")
                val filtered = if (isMaster) {
                    rewriteMasterPlaylist(body, finalUrl, headers, rootUrl)
                } else {
                    val chapters = ChapterReader.parseHls(body)
                    if (chapters.hasIntro || chapters.hasOutro) {
                        detectedChapters[url] = chapters
                        detectedChapters[finalUrl] = chapters
                        if (rootUrl.isNotBlank()) detectedChapters[rootUrl] = chapters
                        Log.i(TAG, "Detected HLS chapters intro=${chapters.introEndSec}s outro=${chapters.outroStartSec}s")
                    }
                    val (cleanText, removed) = filterMediaPlaylist(body, finalUrl, adRules, preserveTimeline)
                    DurationReader.parseHls(cleanText).seconds?.let { sec ->
                        detectedDurationsSec[url] = sec
                        detectedDurationsSec[finalUrl] = sec
                        if (rootUrl.isNotBlank()) detectedDurationsSec[rootUrl] = sec
                    }
                    if (removed > 0) {
                        totalRemovedSegments.addAndGet(removed)
                        Log.i(TAG, "Stripped $removed ad segments from ${finalUrl.take(70)}")
                    }
                    cleanText
                }
                // Only cache media playlists (never master playlists with ephemeral variant tokens that could be evicted).
                if (!isMaster && filtered.length <= 512 * 1024) {
                    warmPlaylists[warmKey(url, preserveTimeline)] = WarmPlaylistEntry(
                        filteredText = filtered,
                        finalUrl = finalUrl,
                        expiresAtMs = System.currentTimeMillis() + WARM_TTL_MS
                    )
                }
                filtered to finalUrl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fetchAndFilter failed for ${url.take(60)}: ${t.message}")
            null
        }
    }

    private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream(8192)
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    fun getOriginalUrl(token: String): String? = entries[token]?.url

    fun hasSynchronizedExternalTracks(masterPlaylist: String): Boolean =
        masterPlaylist.lineSequence().any { raw ->
            val t = raw.trim()
            t.startsWith("#EXT-X-MEDIA:") && SYNC_TRACK_RE.containsMatchIn(t) && t.contains("URI=\"")
        }

    private fun rewriteMasterPlaylist(
        content: String,
        baseUrl: String,
        headers: Map<String, String>,
        rootUrl: String = baseUrl
    ): String {
        val preserveTimeline = hasSynchronizedExternalTracks(content)
        val out = StringBuilder(content.length + 128)
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                out.append(resolveTagUri(line, baseUrl)).append('\n')
            } else {
                val abs = resolveUrl(baseUrl, line)
                // Always wrap master variant playlists (even when extensionless) so media ad-filter applies
                val proxied = wrapVariantUrl(abs, headers, preserveTimeline, rootUrl)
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
        val explicitAd: Boolean,
        val effectiveKeyLine: String?,
        val effectiveMapLine: String?,
        val originalSeqIndex: Long
    )

    private data class DiscontinuityBlock(
        val items: MutableList<SegmentItem> = mutableListOf(),
        var markedAdBlock: Boolean = false
    ) {
        val totalDuration: Double get() = items.sumOf { it.durationSec }
        val dominantSignature: String
            get() = items.groupingBy { it.pathSignature }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
    }

    /**
     * Pure, JVM-unit-testable M3U8 media playlist ad filter (V2).
     * Supports:
     * - Explicit SCTE-35 `#EXT-X-CUE-OUT`..`#EXT-X-CUE-IN` and `# ppvod-ad-injected` markers
     * - Synchronized external audio/subtitle track protection (`preserveTimeline`)
     * - Discontinuity-block path-signature anomaly detection + repo/builtin ad rules
     * - Continuous >90s / >40% removal safety rollback so real content is never stripped
     * Returns (cleanedM3u8Text, removedSegmentCount).
     */
    fun filterMediaPlaylist(
        content: String,
        baseUrl: String,
        rules: Set<String> = adRules,
        preserveTimeline: Boolean = false
    ): Pair<String, Int> {
        val cleanContent = if (content.isNotEmpty() && content[0] == '\uFEFF') content.substring(1) else content
        val headerLines = ArrayList<String>()
        val blocks = ArrayList<DiscontinuityBlock>()
        var currentBlock = DiscontinuityBlock()
        var inSegments = false
        val pendingMeta = ArrayList<String>()
        var pendingDuration = 0.0
        var hasEndList = false
        var mediaSequenceStart = 0L
        var currentSeqOffset = 0L
        var activeKeyLine: String? = null
        var activeMapLine: String? = null
        var inCueAd = false
        var armedPpvodAd = false
        val lastByteRangeEndByUri = HashMap<String, Long>()

        for (rawLine in cleanContent.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line == "#EXT-X-ENDLIST" -> {
                    hasEndList = true
                }
                line.startsWith("# ppvod-ad-injected", ignoreCase = true) -> {
                    armedPpvodAd = true
                }
                line == "#EXT-X-CUE-OUT" || line.startsWith("#EXT-X-CUE-OUT:") -> {
                    inCueAd = true
                }
                line.startsWith("#EXT-X-CUE-OUT-CONT") -> {
                    inCueAd = true
                }
                line.startsWith("#EXT-X-CUE-IN") -> {
                    inCueAd = false
                }
                line == "#EXT-X-DISCONTINUITY" -> {
                    if (currentBlock.items.isNotEmpty()) {
                        blocks.add(currentBlock)
                        currentBlock = DiscontinuityBlock(markedAdBlock = armedPpvodAd)
                    } else if (armedPpvodAd) {
                        currentBlock.markedAdBlock = true
                    }
                    armedPpvodAd = false
                    inSegments = true
                }
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequenceStart = line.removePrefix("#EXT-X-MEDIA-SEQUENCE:").trim().toLongOrNull() ?: 0L
                    if (!inSegments) headerLines.add(line)
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val resolvedKey = resolveTagUri(line, baseUrl)
                    activeKeyLine = resolvedKey
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val resolvedMap = resolveTagUri(line, baseUrl)
                    activeMapLine = resolvedMap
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
                    // Materialize implicit `#EXT-X-BYTERANGE:<len>` offsets (RFC 8216 §4.3.2.2) so stripping
                    // any earlier segment never shifts byte offsets of subsequent fMP4/byte-range segments.
                    val materializedMeta = ArrayList<String>(pendingMeta.size)
                    for (m in pendingMeta) {
                        if (m.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true)) {
                            val prevEnd = lastByteRangeEndByUri[abs] ?: 0L
                            val range = MediaAdmissionGuard.parseHlsByteRange(m, prevEnd)
                            if (range != null) {
                                val len = range.second - range.first + 1L
                                lastByteRangeEndByUri[abs] = range.second + 1L
                                materializedMeta.add("#EXT-X-BYTERANGE:$len@${range.first}")
                            } else {
                                materializedMeta.add(m)
                            }
                        } else {
                            materializedMeta.add(m)
                        }
                    }
                    val sig = computePathSignature(abs)
                    val explicitAd = inCueAd || matchesAdRule(abs, rules)
                    currentBlock.items.add(
                        SegmentItem(
                            metaLines = materializedMeta,
                            rawUri = line,
                            absUri = abs,
                            durationSec = pendingDuration,
                            pathSignature = sig,
                            explicitAd = explicitAd,
                            effectiveKeyLine = activeKeyLine,
                            effectiveMapLine = activeMapLine,
                            originalSeqIndex = mediaSequenceStart + currentSeqOffset
                        )
                    )
                    currentSeqOffset++
                    pendingMeta.clear()
                    pendingDuration = 0.0
                }
            }
        }
        if (currentBlock.items.isNotEmpty()) blocks.add(currentBlock)

        if (blocks.isEmpty()) return cleanContent to 0

        // When synchronized external audio/subtitle tracks exist, resolve URIs without altering timeline!
        val totalDurationAll = blocks.sumOf { it.totalDuration }
        val sigDurations = HashMap<String, Double>()
        for (b in blocks) {
            for (seg in b.items) {
                sigDurations[seg.pathSignature] = (sigDurations[seg.pathSignature] ?: 0.0) + seg.durationSec
            }
        }
        val mainSignature = sigDurations.maxByOrNull { it.value }?.key.orEmpty()

        // First pass: evaluate candidate removals & enforce >90s continuous / >40% total safety rollback
        var candidateRemovedCount = 0
        var candidateRemovedSec = 0.0
        var continuousAdSec = 0.0
        var rollbackTriggered = preserveTimeline

        if (!rollbackTriggered) {
            for (block in blocks) {
                val isHeuristicAdBlock = block.markedAdBlock || (blocks.size >= 2
                    && totalDurationAll > 120.0
                    && block.totalDuration in 0.1..45.0
                    && block.items.size <= 14
                    && mainSignature.isNotEmpty()
                    && block.dominantSignature != mainSignature)
                for (seg in block.items) {
                    val drop = isHeuristicAdBlock || seg.explicitAd
                    if (drop) {
                        candidateRemovedCount++
                        candidateRemovedSec += seg.durationSec
                        continuousAdSec += seg.durationSec
                        if (continuousAdSec > MAX_CONTINUOUS_AD_SEC) {
                            rollbackTriggered = true
                            break
                        }
                    } else {
                        continuousAdSec = 0.0
                    }
                }
                if (rollbackTriggered) break
            }
            if (!rollbackTriggered && totalDurationAll > 0.0 && candidateRemovedSec > totalDurationAll * 0.40) {
                rollbackTriggered = true
            }
        }

        var removedCount = 0
        val out = StringBuilder(cleanContent.length + 512)
        for (h in headerLines) out.append(h).append('\n')

        var emittedAnyBlock = false
        var lastEmittedKeyLine: String? = null
        var lastEmittedMapLine: String? = null
        var emittedSeqOffset = 0L

        for (block in blocks) {
            val isHeuristicAdBlock = !rollbackTriggered && (block.markedAdBlock || (blocks.size >= 2
                && totalDurationAll > 120.0
                && block.totalDuration in 0.1..45.0
                && block.items.size <= 14
                && mainSignature.isNotEmpty()
                && block.dominantSignature != mainSignature))

            if (isHeuristicAdBlock) {
                removedCount += block.items.size
                continue
            }

            val keptItems = block.items.filter { seg ->
                if (!rollbackTriggered && seg.explicitAd) {
                    removedCount++
                    false
                } else {
                    true
                }
            }
            if (keptItems.isEmpty()) continue

            if (emittedAnyBlock) {
                out.append("#EXT-X-DISCONTINUITY\n")
            }
            for (seg in keptItems) {
                if (seg.effectiveMapLine != null && seg.effectiveMapLine != lastEmittedMapLine) {
                    out.append(seg.effectiveMapLine).append('\n')
                    lastEmittedMapLine = seg.effectiveMapLine
                }
                val keyLine = seg.effectiveKeyLine
                val needsExplicitIv = keyLine != null
                    && keyLine.contains("METHOD=AES-128", ignoreCase = true)
                    && !keyLine.contains("IV=", ignoreCase = true)
                    && seg.originalSeqIndex != (mediaSequenceStart + emittedSeqOffset)

                if (needsExplicitIv && keyLine != null) {
                    val ivHex = String.format("0x%032x", seg.originalSeqIndex)
                    val withIv = "$keyLine,IV=$ivHex"
                    out.append(withIv).append('\n')
                    lastEmittedKeyLine = withIv
                } else if (keyLine != lastEmittedKeyLine) {
                    if (keyLine != null) {
                        out.append(keyLine).append('\n')
                    } else if (lastEmittedKeyLine != null) {
                        out.append("#EXT-X-KEY:METHOD=NONE\n")
                    }
                    lastEmittedKeyLine = keyLine
                }

                for (m in seg.metaLines) out.append(m).append('\n')
                out.append(seg.absUri).append('\n')
                emittedSeqOffset++
            }
            emittedAnyBlock = true
        }
        if (hasEndList) out.append("#EXT-X-ENDLIST\n")

        // Safety net: if filtering accidentally stripped > 60% of the playlist, keep original with resolved URLs
        val totalSegments = blocks.sumOf { it.items.size }
        if (totalSegments > 0 && removedCount > totalSegments * 0.6) {
            return resolveAllLinesOnly(content, baseUrl) to 0
        }
        return out.toString() to removedCount
    }

    private fun resolveAllLinesOnly(content: String, baseUrl: String): String {
        val sb = StringBuilder(content.length + 128)
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                sb.append(resolveTagUri(line, baseUrl)).append('\n')
            } else {
                sb.append(resolveUrl(baseUrl, line)).append('\n')
            }
        }
        return sb.toString()
    }

    private fun matchesAdRule(absUrl: String, rules: Set<String>): Boolean {
        val lower = absUrl.lowercase()
        if (BUILTIN_AD_HINTS.any { lower.contains(it) }) return true
        for (r in rules) {
            if (r.isNotEmpty() && lower.contains(r)) return true
        }
        return false
    }

    private fun computePathSignature(absUrl: String): String {
        return try {
            val httpUrl = absUrl.toHttpUrlOrNull()
            if (httpUrl != null) {
                val segs = httpUrl.pathSegments.filter { it.isNotEmpty() }
                val dir = if (segs.size > 1) segs.dropLast(1).take(2).joinToString("/") else ""
                "${httpUrl.host.lowercase()}/$dir"
            } else {
                val u = URI(absUrl)
                val host = u.host?.lowercase().orEmpty()
                val path = u.path.orEmpty()
                val dir = path.substringBeforeLast('/', "")
                val prefix = dir.split('/').filter { it.isNotEmpty() }.take(2).joinToString("/")
                "$host/$prefix"
            }
        } catch (_: Throwable) {
            absUrl.substringBeforeLast('/', "")
        }
    }

    private fun resolveTagUri(tagLine: String, baseUrl: String): String {
        val idx = tagLine.indexOf("URI=\"")
        if (idx < 0) return tagLine
        val start = idx + 5
        val end = tagLine.indexOf('"', start)
        if (end <= start) return tagLine
        val rawUri = tagLine.substring(start, end)
        val abs = resolveUrl(baseUrl, rawUri)
        return tagLine.substring(0, start) + abs + tagLine.substring(end)
    }

    internal fun resolveUrl(baseUrl: String, relative: String): String {
        val trimmed = relative.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        // OkHttp HttpUrl gracefully handles spaces, pipes, brackets, CJK, and empty base paths
        baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()?.let { return it }
        return try {
            URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Throwable) {
            trimmed
        }
    }
}
