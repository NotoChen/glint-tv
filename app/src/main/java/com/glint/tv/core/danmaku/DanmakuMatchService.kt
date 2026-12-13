package com.glint.tv.core.danmaku

import android.graphics.Color
import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.merge.EpisodeMatcher
import com.glint.tv.core.merge.WorkNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.Inflater

data class DanmakuLine(
    val timeMs: Long,
    val text: String,
    val color: Int = Color.WHITE
)

enum class DanmakuPlatform(val label: String) {
    DANDANPLAY("弹弹play"),
    BILIBILI("B站"),
    TENCENT("腾讯"),
    MANGO("芒果"),
    IQIYI("爱奇艺"),
    YOUKU("优酷"),
    DIRECT_XML("直连XML")
}

data class DanmakuCandidate(
    val episodeId: Long = 0L,
    val label: String,
    val platform: DanmakuPlatform = DanmakuPlatform.DANDANPLAY,
    val targetKey: String = ""
)

data class DanmakuMatchResult(
    val lines: List<DanmakuLine>,
    val platform: DanmakuPlatform,
    val sourceLabel: String
)

/**
 * Multi-platform Chinese Danmaku Engine inspired by PandaTv + DanDanPlay:
 * - Supports DanDanPlay, Bilibili (PGC/Archive XML), Tencent Video, Mango TV, and direct XML.
 * - Smart content-type platform priority (Anime -> Bilibili/DanDanPlay, Variety -> Mango/Tencent, Drama/Movie -> Tencent/DanDanPlay/Bilibili/Mango).
 * - Built-in density thinning, near-duplicate suppression, and keyword blocklist filtering.
 */
object DanmakuMatchService {

    private const val TAG = "DanmakuMatchService"
    private const val UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36"
    private val JSON_MT = "application/json; charset=utf-8".toMediaType()

    val DEFAULT_SPAM_KEYWORDS: Set<String> = setOf(
        "加微", "加v", "vx", "微信", "威信", "公众号", "扫码", "赌博", "澳门", "彩票", "菠菜", "剧透"
    )

    private val WBI_MIXIN_TABLE = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    @Volatile
    private var cachedWbiKey: String = "dba4a5925b345b4598b7452c75070bca"
    @Volatile
    private var cachedWbiExpiryMs: Long = 0L
    private val wbiLock = Any()

    private data class CachedDanmaku(
        val result: DanmakuMatchResult,
        val expiresAtMs: Long
    )

    private const val CACHE_MAX_ENTRIES = 8
    private const val CACHE_TTL_MS = 15 * 60_000L
    private val resultCache: MutableMap<String, CachedDanmaku> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedDanmaku>(12, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDanmaku>?): Boolean =
                size > CACHE_MAX_ENTRIES
        }
    )

    private val segmentExecutor = Executors.newFixedThreadPool(5) { r ->
        Thread(r, "glint-danmaku-seg").apply { isDaemon = true }
    }

    private val XML_D_TAG_RE = Regex("""<d\s+[^>]*p="([^"]+)"[^>]*>([^<]*)</d>""")
    private val IQIYI_BULLET_RE = Regex("""<bulletInfo>([\s\S]*?)</bulletInfo>""")
    private val IQIYI_CONTENT_RE = Regex("""<content>([^<]*)</content>""")
    private val IQIYI_SHOWTIME_RE = Regex("""<showTime>(\d+(?:\.\d+)?)</showTime>""")
    private val IQIYI_COLOR_RE = Regex("""<color>([0-9a-fA-F]{6})</color>""")

    private const val DANDANPLAY_DEFAULT_BASE = "https://api.dandanplay.net"

    @Volatile
    var customDanmuApiBaseProvider: () -> String = { "" }

    fun normalizeCustomDanmuBase(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme
            .removeSuffix("/api/v2")
            .removeSuffix("/api")
            .trimEnd('/')
    }

    private fun resolveDanmuBases(): List<String> {
        val custom = normalizeCustomDanmuBase(customDanmuApiBaseProvider())
        return if (custom.isNotEmpty() && !custom.equals(DANDANPLAY_DEFAULT_BASE, ignoreCase = true)) {
            listOf(custom, DANDANPLAY_DEFAULT_BASE)
        } else {
            listOf(DANDANPLAY_DEFAULT_BASE)
        }
    }

    fun clearCache() {
        resultCache.clear()
    }

    fun platformOrder(typeHint: String): List<DanmakuPlatform> {
        val t = typeHint.lowercase(Locale.ROOT)
        val hasCustomDanmuApi = normalizeCustomDanmuBase(customDanmuApiBaseProvider()).isNotEmpty()
        val baseOrder = when {
            t.contains("动漫") || t.contains("番剧") || t.contains("动画") || t.contains("anime") ->
                listOf(DanmakuPlatform.BILIBILI, DanmakuPlatform.DANDANPLAY, DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI, DanmakuPlatform.YOUKU, DanmakuPlatform.MANGO)
            t.contains("综艺") || t.contains("真人秀") || t.contains("variety") ->
                listOf(DanmakuPlatform.MANGO, DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI, DanmakuPlatform.YOUKU, DanmakuPlatform.BILIBILI, DanmakuPlatform.DANDANPLAY)
            else ->
                listOf(DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI, DanmakuPlatform.YOUKU, DanmakuPlatform.DANDANPLAY, DanmakuPlatform.BILIBILI, DanmakuPlatform.MANGO)
        }
        return if (hasCustomDanmuApi) {
            listOf(DanmakuPlatform.DANDANPLAY) + baseOrder.filter { it != DanmakuPlatform.DANDANPLAY }
        } else {
            baseOrder
        }
    }

    /**
     * Pure JVM-unit-testable danmaku cleaner:
     * - Drops empty / overly long / blocked-keyword lines
     * - Deduplicates identical text within a 3-second sliding window
     * - Thins crowded 1-second buckets to `maxPerSecond` and caps total to `maxTotal`
     */
    fun normalizeAndThin(
        raw: List<DanmakuLine>,
        blockKeywords: Set<String> = emptySet(),
        maxPerSecond: Int = 4,
        maxTotal: Int = 2400
    ): List<DanmakuLine> {
        if (raw.isEmpty()) return emptyList()
        val loweredBlocks = blockKeywords.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        val sorted = raw.sortedBy { it.timeMs }
        val out = ArrayList<DanmakuLine>(sorted.size.coerceAtMost(maxTotal))
        val lastSeenByText = HashMap<String, Long>(256)
        var currentSec = -1L
        var countInSec = 0

        for (item in sorted) {
            if (item.timeMs < 0L) continue
            val cleanText = item.text.trim()
            if (cleanText.isEmpty() || cleanText.length > 60) continue
            val low = cleanText.lowercase(Locale.ROOT)
            if (loweredBlocks.any { low.contains(it) }) continue

            val prevMs = lastSeenByText[low]
            if (prevMs != null && item.timeMs - prevMs < 3_000L) continue

            val sec = item.timeMs / 1000L
            if (sec != currentSec) {
                currentSec = sec
                countInSec = 0
            }
            if (countInSec >= maxPerSecond) continue

            lastSeenByText[low] = item.timeMs
            countInSec++
            out.add(item.copy(text = cleanText))
        }

        if (out.size <= maxTotal) return out
        val step = out.size.toDouble() / maxTotal.toDouble()
        val thinned = ArrayList<DanmakuLine>(maxTotal)
        var cursor = 0.0
        while (thinned.size < maxTotal && cursor.toInt() < out.size) {
            thinned.add(out[cursor.toInt()])
            cursor += step
        }
        return thinned
    }

    suspend fun fetchFromXmlUrl(
        danmakuUrl: String,
        blockKeywords: Set<String> = emptySet()
    ): List<DanmakuLine> = withContext(Dispatchers.IO) {
        if (danmakuUrl.isBlank()) return@withContext emptyList()
        try {
            val xml = OkHttp.client(6500L).newCall(
                Request.Builder().url(danmakuUrl).header("User-Agent", UA).build()
            ).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val len = res.body?.contentLength() ?: -1L
                if (len > 4 * 1024 * 1024) return@use null
                val stream = res.body?.byteStream() ?: return@use null
                val baos = java.io.ByteArrayOutputStream(16384)
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 4 * 1024 * 1024) break
                    baos.write(buf, 0, n)
                }
                baos.toString("UTF-8")
            } ?: return@withContext emptyList()
            parseBilibiliXml(xml, blockKeywords)
        } catch (t: Throwable) {
            Log.w(TAG, "fetchFromXmlUrl failed: ${t.message}")
            emptyList()
        }
    }

    /**
     * Streaming zero-DOM Bilibili XML parser (replaces Jsoup DOM which spiked 15-25MB heap on 32-bit TVs).
     */
    internal fun parseBilibiliXml(xml: String, blockKeywords: Set<String> = emptySet()): List<DanmakuLine> {
        if (xml.isBlank()) return emptyList()
        val out = ArrayList<DanmakuLine>(1024)
        var count = 0
        for (m in XML_D_TAG_RE.findAll(xml)) {
            if (count >= 4500) break
            val p = m.groupValues[1].split(",")
            val sec = p.firstOrNull()?.toDoubleOrNull() ?: continue
            if (!sec.isFinite() || sec < 0.0) continue
            val rawColor = p.getOrNull(3)?.toIntOrNull()
            val colorInt = if (rawColor != null && rawColor > 0) (0xFF000000.toInt() or rawColor) else Color.WHITE
            val txt = unescapeXmlEntities(m.groupValues[2]).trim()
            if (txt.isNotEmpty() && txt.length <= 60) {
                out.add(DanmakuLine((sec * 1000.0).toLong(), txt, colorInt))
                count++
            }
        }
        return normalizeAndThin(out, blockKeywords)
    }

    private fun unescapeXmlEntities(raw: String): String {
        if (!raw.contains('&')) return raw
        return raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
    }

    suspend fun autoMatchRich(
        displayTitle: String,
        seasonLabel: String,
        episodeName: String,
        episodeIndex: Int,
        typeHint: String = "",
        blockKeywords: Set<String> = emptySet()
    ): DanmakuMatchResult? = withContext(Dispatchers.IO) {
        val baseTitle = WorkNormalizer.parse(displayTitle).baseTitle.trim()
        if (baseTitle.length < 2) return@withContext null
        val targetEpNum = EpisodeMatcher.extractEpisodeNumber(episodeName) ?: (episodeIndex + 1)
        val seasonKey = seasonLabel.trim().lowercase()
        val cacheKey = "${WorkNormalizer.buildCanonicalKey(baseTitle)}|$seasonKey|$targetEpNum|${blockKeywords.size}"
        val now = System.currentTimeMillis()
        resultCache[cacheKey]?.let { cached ->
            if (cached.expiresAtMs > now) {
                Log.i(TAG, "autoMatch cache hit [${cached.result.platform.label}] for '$baseTitle' ep=$targetEpNum")
                return@withContext cached.result
            } else {
                resultCache.remove(cacheKey)
            }
        }

        val order = platformOrder(typeHint)

        for (platform in order) {
            val lines = runCatching {
                when (platform) {
                    DanmakuPlatform.DANDANPLAY -> {
                        val epId = findDanDanPlayEpisodeId(baseTitle, seasonLabel, targetEpNum)
                        if (epId != null) fetchByEpisodeId(epId, blockKeywords) else emptyList()
                    }
                    DanmakuPlatform.TENCENT -> fetchTencentByTitle(baseTitle, targetEpNum, blockKeywords)
                    DanmakuPlatform.IQIYI -> fetchIqiyiByTitle(baseTitle, targetEpNum, blockKeywords)
                    DanmakuPlatform.YOUKU -> fetchYoukuByTitle(baseTitle, targetEpNum, blockKeywords)
                    DanmakuPlatform.BILIBILI -> fetchBilibiliByTitle(baseTitle, targetEpNum, blockKeywords)
                    DanmakuPlatform.MANGO -> fetchMangoByTitle(baseTitle, targetEpNum, blockKeywords)
                    DanmakuPlatform.DIRECT_XML -> emptyList()
                }
            }.getOrDefault(emptyList())

            if (lines.size >= 8) {
                Log.i(TAG, "autoMatch hit [${platform.label}] for '$baseTitle' ep=$targetEpNum (${lines.size} lines)")
                val result = DanmakuMatchResult(
                    lines = lines,
                    platform = platform,
                    sourceLabel = "${platform.label}弹幕"
                )
                resultCache[cacheKey] = CachedDanmaku(result, System.currentTimeMillis() + CACHE_TTL_MS)
                return@withContext result
            }
        }
        null
    }

    suspend fun autoMatch(
        displayTitle: String,
        seasonLabel: String,
        episodeName: String,
        episodeIndex: Int,
        typeHint: String = "",
        blockKeywords: Set<String> = emptySet()
    ): List<DanmakuLine> = autoMatchRich(
        displayTitle, seasonLabel, episodeName, episodeIndex, typeHint, blockKeywords
    )?.lines.orEmpty()

    suspend fun searchCandidates(
        displayTitle: String,
        episodeName: String,
        episodeIndex: Int
    ): List<DanmakuCandidate> = withContext(Dispatchers.IO) {
        val baseTitle = WorkNormalizer.parse(displayTitle).baseTitle.trim()
        if (baseTitle.length < 2) return@withContext emptyList()
        val targetEpNum = EpisodeMatcher.extractEpisodeNumber(episodeName) ?: (episodeIndex + 1)

        coroutineScope {
            val ddp = async { searchDanDanPlayCandidates(baseTitle, targetEpNum) }
            val tx = async { searchTencentCandidates(baseTitle, targetEpNum) }
            val iq = async { searchIqiyiCandidates(baseTitle, targetEpNum) }
            val yk = async { searchYoukuCandidates(baseTitle, targetEpNum) }
            val bili = async { searchBilibiliCandidates(baseTitle, targetEpNum) }
            val mgtv = async { searchMangoCandidates(baseTitle, targetEpNum) }
            val all = awaitAll(tx, iq, yk, ddp, bili, mgtv).flatten()
            all.distinctBy { "${it.platform}:${it.episodeId}:${it.targetKey}" }.take(20)
        }
    }

    suspend fun fetchCandidate(
        candidate: DanmakuCandidate,
        blockKeywords: Set<String> = emptySet()
    ): List<DanmakuLine> = withContext(Dispatchers.IO) {
        when (candidate.platform) {
            DanmakuPlatform.DANDANPLAY -> fetchByEpisodeId(candidate.episodeId, blockKeywords)
            DanmakuPlatform.BILIBILI -> {
                val cid = candidate.targetKey.trim()
                if (cid.isNotBlank()) fetchFromXmlUrl("https://comment.bilibili.com/$cid.xml", blockKeywords) else emptyList()
            }
            DanmakuPlatform.TENCENT -> {
                val vid = candidate.targetKey.trim()
                if (vid.isNotBlank()) fetchTencentCommentsByVid(vid, blockKeywords) else emptyList()
            }
            DanmakuPlatform.IQIYI -> {
                val tvid = candidate.targetKey.trim()
                if (tvid.isNotBlank()) fetchIqiyiCommentsByTvid(tvid, blockKeywords) else emptyList()
            }
            DanmakuPlatform.YOUKU -> {
                val vid = candidate.targetKey.trim()
                if (vid.isNotBlank()) fetchYoukuCommentsByVid(vid, blockKeywords) else emptyList()
            }
            DanmakuPlatform.MANGO -> {
                val parts = candidate.targetKey.split("|")
                if (parts.size >= 2) fetchMangoComments(parts[0], parts[1], blockKeywords) else emptyList()
            }
            DanmakuPlatform.DIRECT_XML -> fetchFromXmlUrl(candidate.targetKey, blockKeywords)
        }
    }

    // ==================== 1. DanDanPlay ====================

    private fun searchDanDanPlayCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> {
        val encoded = URLEncoder.encode(baseTitle, "UTF-8")
        for (base in resolveDanmuBases()) {
            val isCustom = !base.equals(DANDANPLAY_DEFAULT_BASE, ignoreCase = true)
            val found = runCatching {
                val url = "$base/api/v2/search/episodes?anime=$encoded"
                val req = Request.Builder().url(url).header("User-Agent", UA).header("Accept", "application/json").build()
                OkHttp.client(4500L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use emptyList()
                    val obj = JSONObject(res.body?.string().orEmpty())
                    val animes = obj.optJSONArray("animes") ?: return@use emptyList()
                    val out = ArrayList<DanmakuCandidate>()
                    val tag = if (isCustom) "自建弹幕库" else "弹弹play"
                    for (i in 0 until animes.length().coerceAtMost(5)) {
                        val anime = animes.optJSONObject(i) ?: continue
                        val title = anime.optString("animeTitle").trim()
                        val eps = anime.optJSONArray("episodes") ?: continue
                        var picked: Pair<Long, String>? = null
                        for (j in 0 until eps.length()) {
                            val ep = eps.optJSONObject(j) ?: continue
                            val epTitle = ep.optString("episodeTitle").trim()
                            val epId = ep.optLong("episodeId", 0L)
                            val num = EpisodeMatcher.extractEpisodeNumber(epTitle) ?: (j + 1)
                            if (epId > 0L && num == targetEpNum) {
                                picked = epId to epTitle
                                break
                            }
                        }
                        if (picked == null && eps.length() > 0) {
                            val first = eps.optJSONObject(0)
                            val epId = first?.optLong("episodeId", 0L) ?: 0L
                            if (epId > 0L) picked = epId to first?.optString("episodeTitle").orEmpty()
                        }
                        if (picked != null) {
                            out.add(
                                DanmakuCandidate(
                                    episodeId = picked.first,
                                    label = "[$tag] $title · ${picked.second.ifBlank { "第${targetEpNum}集" }}",
                                    platform = DanmakuPlatform.DANDANPLAY
                                )
                            )
                        }
                    }
                    out
                }
            }.getOrDefault(emptyList())
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    suspend fun fetchByEpisodeId(
        epId: Long,
        blockKeywords: Set<String> = emptySet()
    ): List<DanmakuLine> = withContext(Dispatchers.IO) {
        if (epId <= 0L) return@withContext emptyList()
        for (base in resolveDanmuBases()) {
            val lines = runCatching {
                val commentUrl = "$base/api/v2/comment/$epId?withRelated=true&chConvert=1"
                val req = Request.Builder()
                    .url(commentUrl)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .build()
                val commentsJson = OkHttp.client(5500L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    res.body?.string()
                } ?: return@runCatching emptyList()

                val comments = JSONObject(commentsJson).optJSONArray("comments") ?: return@runCatching emptyList()
                val out = ArrayList<DanmakuLine>(comments.length().coerceAtMost(3500))
                val step = (comments.length() / 3200).coerceAtLeast(1)
                var idx = 0
                while (idx < comments.length()) {
                    val c = comments.optJSONObject(idx)
                    idx += step
                    if (c == null) continue
                    val p = c.optString("p").split(",")
                    val sec = p.firstOrNull()?.toDoubleOrNull() ?: continue
                    if (!sec.isFinite() || sec < 0.0) continue
                    val rawColor = p.getOrNull(2)?.toIntOrNull()
                    val colorInt = if (rawColor != null && rawColor > 0) (0xFF000000.toInt() or rawColor) else Color.WHITE
                    val text = c.optString("m").trim()
                    if (text.isNotEmpty() && text.length <= 60) {
                        out.add(DanmakuLine((sec * 1000.0).toLong(), text, colorInt))
                    }
                }
                normalizeAndThin(out, blockKeywords)
            }.onFailure { t ->
                Log.w(TAG, "fetchByEpisodeId($base) failed: ${t.message}")
            }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) return@withContext lines
        }
        emptyList()
    }

    private fun findDanDanPlayEpisodeId(baseTitle: String, seasonLabel: String, targetEpNum: Int): Long? {
        val query = if (seasonLabel.isNotBlank()) "$baseTitle $seasonLabel" else baseTitle
        val encoded = URLEncoder.encode(query, "UTF-8")
        var body: String? = null
        for (base in resolveDanmuBases()) {
            body = runCatching {
                val url = "$base/api/v2/search/episodes?anime=$encoded"
                val req = Request.Builder().url(url).header("User-Agent", UA).header("Accept", "application/json").build()
                OkHttp.client(4500L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) null else res.body?.string()
                }
            }.getOrNull()
            if (!body.isNullOrBlank()) break
        }
        if (body.isNullOrBlank()) return null

        val animes = JSONObject(body).optJSONArray("animes") ?: return null
        if (animes.length() == 0) {
            if (seasonLabel.isNotBlank()) return findDanDanPlayEpisodeId(baseTitle, "", targetEpNum)
            return null
        }

        val targetNorm = WorkNormalizer.buildCanonicalKey(baseTitle)
        var bestAnime: JSONObject? = null
        var bestScore = -1
        for (i in 0 until animes.length()) {
            val a = animes.optJSONObject(i) ?: continue
            val t = a.optString("animeTitle")
            val norm = WorkNormalizer.buildCanonicalKey(t)
            val score = when {
                norm == targetNorm -> 100
                norm.startsWith(targetNorm) -> 70
                norm.contains(targetNorm) -> 45
                else -> 10
            }
            if (score > bestScore) {
                bestScore = score
                bestAnime = a
            }
        }
        val eps = bestAnime?.optJSONArray("episodes") ?: return null
        if (eps.length() == 0) return null
        for (i in 0 until eps.length()) {
            val ep = eps.optJSONObject(i) ?: continue
            val num = EpisodeMatcher.extractEpisodeNumber(ep.optString("episodeTitle")) ?: (i + 1)
            if (num == targetEpNum) return ep.optLong("episodeId", 0L).takeIf { it > 0L }
        }
        return eps.optJSONObject((targetEpNum - 1).coerceIn(0, eps.length() - 1))
            ?.optLong("episodeId", 0L)?.takeIf { it > 0L }
    }

    // ==================== 2. Tencent Video ====================

    private fun searchTencentCids(keyword: String): List<Pair<String, String>> {
        return try {
            val payload = JSONObject().apply {
                put("version", "25042201")
                put("clientType", 1)
                put("filterValue", "")
                put("uuid", "glinttv001")
                put("retry", 0)
                put("query", keyword)
                put("pagenum", 0)
                put("isPrefetch", true)
                put("pagesize", 8)
                put("queryFrom", 0)
                put("searchDatakey", "")
                put("transInfo", "")
                put("isneedQc", true)
                put("preQid", "")
                put("adClientInfo", "")
                put("extraInfo", JSONObject().apply {
                    put("isNewMarkLabel", "1")
                    put("multi_terminal_pc", "1")
                })
            }
            val req = Request.Builder()
                .url("https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2")
                .post(payload.toString().toRequestBody(JSON_MT))
                .header("User-Agent", UA)
                .header("Origin", "https://v.qq.com")
                .header("Referer", "https://v.qq.com/x/search/?q=${URLEncoder.encode(keyword, "UTF-8")}")
                .build()
            val text = OkHttp.client(4500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val root = JSONObject(text).optJSONObject("data") ?: return emptyList()
            val areaBox = root.optJSONObject("areaBoxList")
            val lists = mutableListOf<JSONArray>()
            root.optJSONObject("normalList")?.optJSONArray("itemList")?.let { lists.add(it) }
            if (areaBox != null) {
                val keys = areaBox.keys()
                while (keys.hasNext()) {
                    areaBox.optJSONObject(keys.next())?.optJSONArray("itemList")?.let { lists.add(it) }
                }
            }
            val out = ArrayList<Pair<String, String>>()
            for (arr in lists) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val doc = item.optJSONObject("doc") ?: continue
                    val cid = doc.optString("id").trim()
                    val vInfo = item.optJSONObject("videoInfo") ?: continue
                    val title = vInfo.optString("title").replace(Regex("<[^>]+>"), "").trim()
                    if (cid.length in 10..20 && title.isNotBlank()) {
                        out.add(cid to title)
                    }
                }
            }
            out.distinctBy { it.first }.take(4)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchTencentVidForEpisode(cid: String, targetEpNum: Int): Pair<String, String>? {
        return try {
            val payload = JSONObject().apply {
                put("page_params", JSONObject().apply {
                    put("req_from", "web_vsite")
                    put("page_id", "vsite_episode_list")
                    put("page_type", "detail_operation")
                    put("id_type", "1")
                    put("page_size", "100")
                    put("cid", cid)
                    put("vid", "")
                    put("lid", "")
                    put("page_num", "")
                    put("page_context", "")
                    put("detail_page_type", "1")
                })
                put("has_cache", 1)
            }
            val req = Request.Builder()
                .url("https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2")
                .post(payload.toString().toRequestBody(JSON_MT))
                .header("User-Agent", UA)
                .header("Origin", "https://v.qq.com")
                .header("Referer", "https://v.qq.com/x/cover/$cid.html")
                .build()
            val text = OkHttp.client(4500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                res.body?.string().orEmpty()
            }
            val modules = JSONObject(text).optJSONObject("data")?.optJSONArray("module_list_datas") ?: return null
            val eps = ArrayList<Pair<String, String>>()
            for (m in 0 until modules.length()) {
                val modDatas = modules.optJSONObject(m)?.optJSONArray("module_datas") ?: continue
                for (d in 0 until modDatas.length()) {
                    val items = modDatas.optJSONObject(d)?.optJSONObject("item_data_lists")?.optJSONArray("item_datas") ?: continue
                    for (k in 0 until items.length()) {
                        val ip = items.optJSONObject(k)?.optJSONObject("item_params") ?: continue
                        val vid = ip.optString("vid").trim()
                        val isTrailer = ip.optString("is_trailer") == "1"
                        if (vid.isBlank() || isTrailer) continue
                        val epTitle = ip.optString("play_title").ifBlank { ip.optString("title") }.trim()
                        eps.add(vid to epTitle)
                    }
                }
            }
            if (eps.isEmpty()) return null
            eps.firstOrNull { (_, t) -> EpisodeMatcher.extractEpisodeNumber(t) == targetEpNum }
                ?: eps.getOrNull((targetEpNum - 1).coerceIn(0, eps.lastIndex))
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchTencentCommentsByVid(vid: String, blockKeywords: Set<String>): List<DanmakuLine> {
        return try {
            val baseReq = Request.Builder()
                .url("https://dm.video.qq.com/barrage/base/${URLEncoder.encode(vid, "UTF-8")}")
                .header("User-Agent", UA)
                .build()
            val baseJson = OkHttp.client(4500L).newCall(baseReq).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val segIndex = JSONObject(baseJson).optJSONObject("segment_index") ?: return emptyList()
            val segNames = ArrayList<String>()
            val keys = segIndex.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val name = segIndex.optJSONObject(k)?.optString("segment_name").orEmpty()
                if (name.isNotBlank()) segNames.add(name)
            }
            if (segNames.isEmpty()) return emptyList()

            // Fetch up to 18 evenly spaced segments CONCURRENTLY (5-way pool, ~4-5x faster than serial loop)
            val sampled = if (segNames.size <= 18) segNames else {
                val step = segNames.size.toDouble() / 18.0
                (0 until 18).map { segNames[(it * step).toInt().coerceAtMost(segNames.lastIndex)] }
            }
            val encodedVid = URLEncoder.encode(vid, "UTF-8")
            val futures = sampled.map { segName ->
                segmentExecutor.submit(Callable {
                    val segLines = ArrayList<DanmakuLine>(128)
                    runCatching {
                        val segReq = Request.Builder()
                            .url("https://dm.video.qq.com/barrage/segment/$encodedVid/$segName")
                            .header("User-Agent", UA)
                            .build()
                        OkHttp.client(3500L).newCall(segReq).execute().use { res ->
                            if (!res.isSuccessful) return@use
                            val list = JSONObject(res.body?.string().orEmpty()).optJSONArray("barrage_list") ?: return@use
                            for (i in 0 until list.length()) {
                                val item = list.optJSONObject(i) ?: continue
                                val txt = item.optString("content").trim()
                                val offset = item.optString("time_offset").toLongOrNull() ?: continue
                                if (txt.isNotEmpty() && txt.length <= 60 && offset >= 0L) {
                                    segLines.add(DanmakuLine(offset, txt, Color.WHITE))
                                }
                            }
                        }
                    }
                    segLines
                })
            }
            val lines = ArrayList<DanmakuLine>(1800)
            for (f in futures) {
                runCatching { lines.addAll(f.get()) }
            }
            normalizeAndThin(lines, blockKeywords)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun searchTencentCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> {
        val cids = searchTencentCids(baseTitle).take(2)
        val out = ArrayList<DanmakuCandidate>()
        for ((cid, title) in cids) {
            val ep = fetchTencentVidForEpisode(cid, targetEpNum) ?: continue
            out.add(
                DanmakuCandidate(
                    label = "[腾讯] $title · ${ep.second.ifBlank { "第${targetEpNum}集" }}",
                    platform = DanmakuPlatform.TENCENT,
                    targetKey = ep.first
                )
            )
        }
        return out
    }

    private fun fetchTencentByTitle(baseTitle: String, targetEpNum: Int, blockKeywords: Set<String>): List<DanmakuLine> {
        val normTarget = WorkNormalizer.buildCanonicalKey(baseTitle)
        val bestCid = searchTencentCids(baseTitle).firstOrNull { (_, t) ->
            val n = WorkNormalizer.buildCanonicalKey(t)
            n == normTarget || n.startsWith(normTarget) || normTarget.startsWith(n)
        }?.first ?: return emptyList()
        val (vid, _) = fetchTencentVidForEpisode(bestCid, targetEpNum) ?: return emptyList()
        return fetchTencentCommentsByVid(vid, blockKeywords)
    }

    // ==================== 3. Bilibili (PGC XML) ====================

    private fun getWbiMixinKey(): String {
        val now = System.currentTimeMillis()
        if (cachedWbiExpiryMs > now) return cachedWbiKey
        synchronized(wbiLock) {
            if (cachedWbiExpiryMs > System.currentTimeMillis()) return cachedWbiKey
            return runCatching {
                val req = Request.Builder()
                    .url("https://api.bilibili.com/x/web-interface/nav")
                    .header("User-Agent", UA)
                    .header("Referer", "https://www.bilibili.com/")
                    .build()
                val text = OkHttp.client(3500L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use ""
                    res.body?.string().orEmpty()
                }
                val wbi = JSONObject(text).optJSONObject("data")?.optJSONObject("wbi_img")
                val img = wbi?.optString("img_url").orEmpty().substringAfterLast('/').substringBefore('.')
                val sub = wbi?.optString("sub_url").orEmpty().substringAfterLast('/').substringBefore('.')
                val raw = img + sub
                if (raw.length >= 64) {
                    val sb = StringBuilder(32)
                    for (i in 0 until 32) sb.append(raw[WBI_MIXIN_TABLE[i]])
                    cachedWbiKey = sb.toString()
                    cachedWbiExpiryMs = System.currentTimeMillis() + 3600_000L
                }
                cachedWbiKey
            }.getOrDefault(cachedWbiKey)
        }
    }

    private fun md5Hex(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun searchBilibiliSeasons(keyword: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val mixin = getWbiMixinKey()
        val wts = System.currentTimeMillis() / 1000L
        for (searchType in listOf("media_bangumi", "media_ft")) {
            runCatching {
                val params = sortedMapOf(
                    "keyword" to keyword,
                    "search_type" to searchType,
                    "wts" to wts.toString()
                )
                val qs = params.entries.joinToString("&") { (k, v) ->
                    "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                }
                val wrid = md5Hex(qs + mixin)
                val req = Request.Builder()
                    .url("https://api.bilibili.com/x/web-interface/wbi/search/type?$qs&w_rid=$wrid")
                    .header("User-Agent", UA)
                    .header("Referer", "https://www.bilibili.com/")
                    .build()
                val body = OkHttp.client(4000L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use ""
                    res.body?.string().orEmpty()
                }
                val results = JSONObject(body).optJSONObject("data")?.optJSONArray("result") ?: return@runCatching
                for (i in 0 until results.length().coerceAtMost(3)) {
                    val item = results.optJSONObject(i) ?: continue
                    val sid = item.optString("season_id").trim()
                    val title = item.optString("title").replace(Regex("<[^>]+>"), "").trim()
                    if (sid.isNotBlank() && title.isNotBlank()) out.add(sid to title)
                }
            }
        }
        return out.distinctBy { it.first }.take(4)
    }

    private fun fetchBilibiliCidForEpisode(seasonId: String, targetEpNum: Int): Pair<String, String>? {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.bilibili.com/pgc/view/web/season?season_id=${URLEncoder.encode(seasonId, "UTF-8")}")
                .header("User-Agent", UA)
                .header("Referer", "https://www.bilibili.com/")
                .build()
            val body = OkHttp.client(4000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use ""
                res.body?.string().orEmpty()
            }
            val eps = JSONObject(body).optJSONObject("result")?.optJSONArray("episodes") ?: return null
            if (eps.length() == 0) return null
            for (i in 0 until eps.length()) {
                val ep = eps.optJSONObject(i) ?: continue
                val t = ep.optString("title").trim()
                val num = EpisodeMatcher.extractEpisodeNumber(t) ?: t.toIntOrNull() ?: (i + 1)
                if (num == targetEpNum) {
                    val cid = ep.optLong("cid", 0L)
                    if (cid > 0L) return cid.toString() to (ep.optString("long_title").ifBlank { "第${num}集" })
                }
            }
            val fallback = eps.optJSONObject((targetEpNum - 1).coerceIn(0, eps.length() - 1)) ?: return null
            val cid = fallback.optLong("cid", 0L)
            if (cid > 0L) cid.toString() to fallback.optString("title").ifBlank { "第${targetEpNum}集" } else null
        }.getOrNull()
    }

    private fun searchBilibiliCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> {
        val out = ArrayList<DanmakuCandidate>()
        for ((sid, title) in searchBilibiliSeasons(baseTitle).take(2)) {
            val (cid, epLabel) = fetchBilibiliCidForEpisode(sid, targetEpNum) ?: continue
            out.add(
                DanmakuCandidate(
                    label = "[B站] $title · $epLabel",
                    platform = DanmakuPlatform.BILIBILI,
                    targetKey = cid
                )
            )
        }
        return out
    }

    private suspend fun fetchBilibiliByTitle(baseTitle: String, targetEpNum: Int, blockKeywords: Set<String>): List<DanmakuLine> {
        val normTarget = WorkNormalizer.buildCanonicalKey(baseTitle)
        val bestSid = searchBilibiliSeasons(baseTitle).firstOrNull { (_, t) ->
            val n = WorkNormalizer.buildCanonicalKey(t)
            n == normTarget || n.startsWith(normTarget) || normTarget.startsWith(n)
        }?.first ?: return emptyList()
        val (cid, _) = fetchBilibiliCidForEpisode(bestSid, targetEpNum) ?: return emptyList()
        return fetchFromXmlUrl("https://comment.bilibili.com/$cid.xml", blockKeywords)
    }

    // ==================== 4. Mango TV ====================

    private fun searchMangoTargets(baseTitle: String, targetEpNum: Int): List<Triple<String, String, String>> {
        return try {
            val url = "https://mobileso.bz.mgtv.com/aphone/search/rebirth/v2?q=${URLEncoder.encode(baseTitle, "UTF-8")}&_support=10100001&osType=android&type=10&abroad=0"
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            val body = OkHttp.client(4000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val contents = JSONObject(body).optJSONObject("data")?.optJSONArray("contents") ?: return emptyList()
            val out = ArrayList<Triple<String, String, String>>()
            for (i in 0 until contents.length()) {
                val group = contents.optJSONObject(i) ?: continue
                val dataArr = group.optJSONArray("data") ?: continue
                for (j in 0 until dataArr.length()) {
                    val item = dataArr.optJSONObject(j) ?: continue
                    val title = item.optString("title").replace(Regex("<[^>]+>"), "").trim()
                    val cid = item.optString("clipId").ifBlank { item.optString("cid") }.trim()
                    val vid = item.optString("videoId").ifBlank { item.optString("vid") }.trim()
                    if (title.isNotBlank() && cid.isNotBlank() && vid.isNotBlank()) {
                        out.add(Triple(cid, vid, title))
                    }
                    val sourceList = item.optJSONArray("sourceList")
                    if (sourceList != null && sourceList.length() > 0 && cid.isNotBlank()) {
                        val picked = sourceList.optJSONObject((targetEpNum - 1).coerceIn(0, sourceList.length() - 1))
                        val svid = picked?.optString("vid").orEmpty()
                        if (svid.isNotBlank() && title.isNotBlank()) {
                            out.add(Triple(cid, svid, "$title · ${picked?.optString("name").orEmpty()}"))
                        }
                    }
                }
            }
            out.distinctBy { "${it.first}|${it.second}" }.take(3)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchMangoComments(cid: String, vid: String, blockKeywords: Set<String>): List<DanmakuLine> {
        return try {
            val ctlUrl = "https://galaxy.bz.mgtv.com/getctlbarrage?version=8.1.39&abroad=0&os=10.15.7&platform=0&vid=$vid&cid=$cid"
            val ctlText = OkHttp.client(4000L).newCall(Request.Builder().url(ctlUrl).header("User-Agent", UA).build()).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val data = JSONObject(ctlText).optJSONObject("data") ?: return emptyList()
            val cdnHost = data.optString("cdn_host").trim()
            val cdnVer = data.optString("cdn_version").trim()
            val futures = (0 until 15).map { minute ->
                segmentExecutor.submit(Callable {
                    val segLines = ArrayList<DanmakuLine>(100)
                    val segUrl = if (cdnHost.isNotBlank() && cdnVer.isNotBlank()) {
                        "https://$cdnHost/$cdnVer/$minute.json"
                    } else {
                        "https://galaxy.bz.mgtv.com/rdbarrage?vid=$vid&cid=$cid&time=${minute * 60_000}"
                    }
                    runCatching {
                        OkHttp.client(3000L).newCall(Request.Builder().url(segUrl).header("User-Agent", UA).build()).execute().use { res ->
                            if (!res.isSuccessful) return@use
                            val items = JSONObject(res.body?.string().orEmpty()).optJSONObject("data")?.optJSONArray("items") ?: return@use
                            for (i in 0 until items.length()) {
                                val it = items.optJSONObject(i) ?: continue
                                val txt = it.optString("content").trim()
                                val tMs = it.optLong("time", -1L)
                                if (txt.isNotEmpty() && txt.length <= 60 && tMs >= 0L) {
                                    segLines.add(DanmakuLine(tMs, txt, Color.WHITE))
                                }
                            }
                        }
                    }
                    segLines
                })
            }
            val lines = ArrayList<DanmakuLine>(1200)
            for (f in futures) {
                runCatching { lines.addAll(f.get()) }
            }
            normalizeAndThin(lines, blockKeywords)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun searchMangoCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> =
        searchMangoTargets(baseTitle, targetEpNum).take(2).map { (cid, vid, label) ->
            DanmakuCandidate(
                label = "[芒果] $label",
                platform = DanmakuPlatform.MANGO,
                targetKey = "$cid|$vid"
            )
        }

    private fun fetchMangoByTitle(baseTitle: String, targetEpNum: Int, blockKeywords: Set<String>): List<DanmakuLine> {
        val normTarget = WorkNormalizer.buildCanonicalKey(baseTitle)
        val picked = searchMangoTargets(baseTitle, targetEpNum).firstOrNull { (_, _, label) ->
            val n = WorkNormalizer.buildCanonicalKey(label.substringBefore(" · "))
            n == normTarget || n.startsWith(normTarget) || normTarget.startsWith(n)
        } ?: return emptyList()
        return fetchMangoComments(picked.first, picked.second, blockKeywords)
    }

    // ==================== 5. iQiyi (Zlib XML Bullet Segments) ====================

    internal fun parseIqiyiBulletXml(xml: String): List<DanmakuLine> {
        if (xml.isBlank()) return emptyList()
        val out = ArrayList<DanmakuLine>(256)
        for (m in IQIYI_BULLET_RE.findAll(xml)) {
            val block = m.groupValues[1]
            val txt = unescapeXmlEntities(IQIYI_CONTENT_RE.find(block)?.groupValues?.getOrNull(1).orEmpty()).trim()
            val sec = IQIYI_SHOWTIME_RE.find(block)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
            if (txt.isEmpty() || txt.length > 60 || !sec.isFinite() || sec < 0.0) continue
            val hex = IQIYI_COLOR_RE.find(block)?.groupValues?.getOrNull(1)
            val color = hex?.toIntOrNull(16)?.let { 0xFF000000.toInt() or it } ?: Color.WHITE
            out.add(DanmakuLine((sec * 1000.0).toLong(), txt, color))
        }
        return out
    }

    private fun inflateZlib(compressed: ByteArray): String {
        if (compressed.isEmpty()) return ""
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(compressed.size * 3)
            val buf = ByteArray(8192)
            while (!inflater.finished() && out.size() < 2 * 1024 * 1024) {
                val n = inflater.inflate(buf)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8")
        } catch (_: Throwable) {
            ""
        } finally {
            inflater.end()
        }
    }

    private fun searchIqiyiTargets(baseTitle: String, targetEpNum: Int): List<Pair<String, String>> {
        return try {
            val encoded = URLEncoder.encode(baseTitle, "UTF-8")
            val url = "https://mesh.if.iqiyi.com/portal/lw/search/homePageV3?key=$encoded&current_page=1&mode=1&source=input&pageNum=1&pageSize=12&scale=200"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Origin", "https://www.iqiyi.com")
                .header("Referer", "https://www.iqiyi.com/")
                .build()
            val body = OkHttp.client(4500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val templates = JSONObject(body).optJSONObject("data")?.optJSONArray("templates") ?: return emptyList()
            val out = ArrayList<Pair<String, String>>()
            for (i in 0 until templates.length()) {
                val tpl = templates.optJSONObject(i) ?: continue
                val albums = ArrayList<JSONObject>()
                tpl.optJSONObject("albumInfo")?.let { albums.add(it) }
                tpl.optJSONArray("intentAlbumInfos")?.let { arr ->
                    for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { albums.add(it) }
                }
                for (album in albums) {
                    val title = album.optString("title").replace(Regex("<[^>]+>"), "").trim()
                    if (title.isBlank()) continue
                    var tvid = ""
                    val videos = album.optJSONArray("videos")
                    if (videos != null && videos.length() > 0) {
                        var picked = videos.optJSONObject((targetEpNum - 1).coerceIn(0, videos.length() - 1))
                        for (k in 0 until videos.length()) {
                            val v = videos.optJSONObject(k) ?: continue
                            if (v.optInt("number", -1) == targetEpNum) {
                                picked = v
                                break
                            }
                        }
                        tvid = picked?.optString("qipuId").orEmpty().ifBlank { picked?.optString("tvId").orEmpty() }
                    }
                    if (tvid.isBlank()) {
                        tvid = album.optString("playQipuId").ifBlank { album.optString("qipuId") }
                    }
                    if (tvid.matches(Regex("^\\d+$"))) {
                        out.add(tvid to "$title · 第${targetEpNum}集")
                    }
                }
            }
            out.distinctBy { it.first }.take(3)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchIqiyiCommentsByTvid(tvid: String, blockKeywords: Set<String>): List<DanmakuLine> {
        if (!tvid.matches(Regex("^\\d+$"))) return emptyList()
        return try {
            val padded = "0000$tvid"
            val p1 = padded.substring(padded.length - 4, padded.length - 2)
            val p2 = padded.substring(padded.length - 2)
            // 300s (5-minute) zlib XML bullet segments; 12 segments cover 60 minutes concurrently
            val futures = (1..12).map { pageNo ->
                segmentExecutor.submit(Callable {
                    val segUrl = "https://cmts.iqiyi.com/bullet/$p1/$p2/${tvid}_300_${pageNo}.z"
                    runCatching {
                        OkHttp.client(3500L).newCall(Request.Builder().url(segUrl).header("User-Agent", UA).build()).execute().use { res ->
                            if (!res.isSuccessful) return@use emptyList()
                            val bytes = res.body?.bytes() ?: return@use emptyList()
                            parseIqiyiBulletXml(inflateZlib(bytes))
                        }
                    }.getOrDefault(emptyList())
                })
            }
            val lines = ArrayList<DanmakuLine>(1500)
            for (f in futures) {
                runCatching { lines.addAll(f.get()) }
            }
            normalizeAndThin(lines, blockKeywords)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun searchIqiyiCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> =
        searchIqiyiTargets(baseTitle, targetEpNum).take(2).map { (tvid, label) ->
            DanmakuCandidate(
                label = "[爱奇艺] $label",
                platform = DanmakuPlatform.IQIYI,
                targetKey = tvid
            )
        }

    private fun fetchIqiyiByTitle(baseTitle: String, targetEpNum: Int, blockKeywords: Set<String>): List<DanmakuLine> {
        val normTarget = WorkNormalizer.buildCanonicalKey(baseTitle)
        val picked = searchIqiyiTargets(baseTitle, targetEpNum).firstOrNull { (_, label) ->
            val n = WorkNormalizer.buildCanonicalKey(label.substringBefore(" · "))
            n == normTarget || n.startsWith(normTarget) || normTarget.startsWith(n)
        } ?: return emptyList()
        return fetchIqiyiCommentsByTvid(picked.first, blockKeywords)
    }

    // ==================== 6. Youku (mtop Signed 60s Segments) ====================

    private const val YOUKU_CLIENT_ID = "53e6cc67237fc59a"
    private const val YOUKU_APP_KEY = "24679788"
    private const val YOUKU_SALT = "MkmC9SoIw6xCkSKHhJ7b5D2r51kBiREr"

    private fun searchYoukuTargets(baseTitle: String, targetEpNum: Int): List<Pair<String, String>> {
        return try {
            val encoded = URLEncoder.encode(baseTitle, "UTF-8")
            val url = "https://search.youku.com/api/search?keyword=$encoded&site=1&categories=0&ftype=0&ob=0&pg=1"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://www.youku.com/")
                .build()
            val body = OkHttp.client(4500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                res.body?.string().orEmpty()
            }
            val list = JSONObject(body).optJSONArray("pageComponentList") ?: return emptyList()
            val out = ArrayList<Pair<String, String>>()
            for (i in 0 until list.length()) {
                val cd = list.optJSONObject(i)?.optJSONObject("commonData") ?: continue
                if (cd.optInt("isYouku") != 1 && cd.optInt("hasYouku") != 1) continue
                val showId = cd.optString("showId").trim()
                val title = cd.optJSONObject("titleDTO")?.optString("displayName")
                    .orEmpty().replace(Regex("<[^>]+>"), "").replace(Regex("【.+?】"), "").trim()
                if (showId.isBlank() || title.isBlank()) continue
                val vid = fetchYoukuVidForEpisode(showId, targetEpNum) ?: continue
                out.add(vid to "$title · 第${targetEpNum}集")
                if (out.size >= 2) break
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchYoukuVidForEpisode(showId: String, targetEpNum: Int): String? {
        return try {
            val page = ((targetEpNum - 1).coerceAtLeast(0) / 100) + 1
            val url = "https://openapi.youku.com/v2/shows/videos.json?client_id=$YOUKU_CLIENT_ID&package=com.huawei.hwvplayer.youku&ext=show&show_id=${URLEncoder.encode(showId, "UTF-8")}&page=$page&count=100"
            val body = OkHttp.client(4000L).newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { res ->
                if (!res.isSuccessful) return null
                res.body?.string().orEmpty()
            }
            val videos = JSONObject(body).optJSONArray("videos") ?: return null
            if (videos.length() == 0) return null
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val seq = v.optString("seq").toIntOrNull()
                if (seq == targetEpNum) return v.optString("id").takeIf { it.isNotBlank() }
            }
            val localIdx = ((targetEpNum - 1) % 100).coerceIn(0, videos.length() - 1)
            videos.optJSONObject(localIdx)?.optString("id")?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchYoukuCommentsByVid(videoId: String, blockKeywords: Set<String>): List<DanmakuLine> {
        if (videoId.isBlank()) return emptyList()
        return try {
            val tkUrl = "https://acs.youku.com/h5/mtop.com.youku.aplatform.weakget/1.0/?jsv=2.5.1&appKey=$YOUKU_APP_KEY"
            var tk = ""
            var tkEnc = ""
            OkHttp.noRedirect(4000L).newCall(Request.Builder().url(tkUrl).header("User-Agent", UA).build()).execute().use { res ->
                for (cookie in res.headers("Set-Cookie")) {
                    Regex("_m_h5_tk=([^;]+)").find(cookie)?.groupValues?.getOrNull(1)?.let { tk = it }
                    Regex("_m_h5_tk_enc=([^;]+)").find(cookie)?.groupValues?.getOrNull(1)?.let { tkEnc = it }
                }
            }
            if (tk.length < 32 || tkEnc.isBlank()) return emptyList()
            val cna = "GlintTvCna0123456789abcd"
            // Sample 15 evenly spaced 60s windows (covers 45min show at 1/3 density rapidly)
            val mats = (0 until 15).map { it * 3 }
            val futures = mats.map { mat ->
                segmentExecutor.submit(Callable {
                    val segLines = ArrayList<DanmakuLine>(100)
                    runCatching {
                        val msg = JSONObject().apply {
                            put("ctime", System.currentTimeMillis())
                            put("ctype", 10004)
                            put("cver", "v1.0")
                            put("guid", cna)
                            put("mat", mat)
                            put("mcount", 1)
                            put("pid", 0)
                            put("sver", "3.1.0")
                            put("type", 1)
                            put("vid", videoId)
                        }
                        val msgBase64 = android.util.Base64.encodeToString(
                            msg.toString().toByteArray(Charsets.UTF_8),
                            android.util.Base64.NO_WRAP
                        )
                        msg.put("msg", msgBase64)
                        msg.put("sign", md5Hex("$msgBase64$YOUKU_SALT"))
                        val payloadStr = msg.toString()
                        val t = System.currentTimeMillis()
                        val sign = md5Hex("${tk.substring(0, 32)}&$t&$YOUKU_APP_KEY&$payloadStr")
                        val postUrl = "https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/?jsv=2.5.6&appKey=$YOUKU_APP_KEY&t=$t&sign=$sign&api=mopen.youku.danmu.list&v=1.0&type=originaljson&dataType=jsonp&timeout=20000&jsonpIncPrefix=utility"
                        val bodyForm = "data=${URLEncoder.encode(payloadStr, "UTF-8")}"
                            .toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType())
                        val req = Request.Builder()
                            .url(postUrl)
                            .post(bodyForm)
                            .header("User-Agent", UA)
                            .header("Cookie", "_m_h5_tk=$tk;_m_h5_tk_enc=$tkEnc;")
                            .header("Referer", "https://v.youku.com")
                            .build()
                        OkHttp.noRedirect(4000L).newCall(req).execute().use { res ->
                            if (!res.isSuccessful) return@use
                            val resStr = JSONObject(res.body?.string().orEmpty()).optJSONObject("data")?.optString("result").orEmpty()
                            if (resStr.isBlank()) return@use
                            val inner = JSONObject(resStr)
                            val arr = inner.optJSONObject("data")?.optJSONArray("result") ?: return@use
                            for (i in 0 until arr.length()) {
                                val item = arr.optJSONObject(i) ?: continue
                                val txt = item.optString("content").trim()
                                val playAt = item.optLong("playat", -1L)
                                if (txt.isNotEmpty() && txt.length <= 60 && playAt >= 0L) {
                                    segLines.add(DanmakuLine(playAt, txt, Color.WHITE))
                                }
                            }
                        }
                    }
                    segLines
                })
            }
            val lines = ArrayList<DanmakuLine>(1200)
            for (f in futures) {
                runCatching { lines.addAll(f.get()) }
            }
            normalizeAndThin(lines, blockKeywords)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun searchYoukuCandidates(baseTitle: String, targetEpNum: Int): List<DanmakuCandidate> =
        searchYoukuTargets(baseTitle, targetEpNum).take(2).map { (vid, label) ->
            DanmakuCandidate(
                label = "[优酷] $label",
                platform = DanmakuPlatform.YOUKU,
                targetKey = vid
            )
        }

    private fun fetchYoukuByTitle(baseTitle: String, targetEpNum: Int, blockKeywords: Set<String>): List<DanmakuLine> {
        val normTarget = WorkNormalizer.buildCanonicalKey(baseTitle)
        val picked = searchYoukuTargets(baseTitle, targetEpNum).firstOrNull { (_, label) ->
            val n = WorkNormalizer.buildCanonicalKey(label.substringBefore(" · "))
            n == normTarget || n.startsWith(normTarget) || normTarget.startsWith(n)
        } ?: return emptyList()
        return fetchYoukuCommentsByVid(picked.first, blockKeywords)
    }
}
