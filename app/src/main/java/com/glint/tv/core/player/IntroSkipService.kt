package com.glint.tv.core.player

import android.util.Log
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Collections

/**
 * Crowdsourced exact Intro / Outro / Recap timestamp lookup inspired by AnimeTV (AniSkip) & TheIntroDB.
 * Silently resolves exact segment windows with strict 3.5s timeouts & LRU caching so PlayerActivity
 * can display an unobtrusive "按确认跳过片头 ⏭" cinema pill at the exact second.
 */
object IntroSkipService {

    private const val TAG = "IntroSkipService"
    private const val UA = "GlintTV/2.2.0 (Android TV VOD)"

    enum class SegmentType(val label: String) {
        INTRO("跳过片头"),
        RECAP("跳过前情"),
        OUTRO("跳过片尾")
    }

    data class IntroSegment(
        val type: SegmentType,
        val startMs: Long,
        val endMs: Long
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    private val cache: MutableMap<String, List<IntroSegment>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<IntroSegment>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<IntroSegment>>?): Boolean = size > 64
        }
    )

    fun clearCache() {
        cache.clear()
    }

    fun findActiveSegment(segments: List<IntroSegment>, positionMs: Long): IntroSegment? {
        if (segments.isEmpty() || positionMs < 0L) return null
        return segments.firstOrNull { seg ->
            seg.endMs > seg.startMs + 3_000L && positionMs in seg.startMs until (seg.endMs - 1_500L)
        }
    }

    /**
     * Resolves exact intro/outro timestamps for anime (via Jikan MAL ID -> AniSkip v2 API).
     * Non-anime or unreachable APIs return emptyList() cleanly so manual/auto skip fallback continues working.
     */
    suspend fun lookupSegments(
        title: String,
        episodeNumber: Int,
        isAnimeHint: Boolean
    ): List<IntroSegment> = withContext(Dispatchers.IO) {
        val cleanTitle = OnlineSubtitleSearcher.cleanSearchQuery(title)
        if (cleanTitle.isBlank() || episodeNumber <= 0 || !isAnimeHint) return@withContext emptyList()

        val key = "${cleanTitle.lowercase()}|$episodeNumber"
        cache[key]?.let { return@withContext it }

        val segments = runCatching {
            val malId = resolveMalId(cleanTitle) ?: return@runCatching emptyList()
            fetchAniSkipTimes(malId, episodeNumber)
        }.onFailure {
            Log.d(TAG, "IntroSkip lookup skipped: ${it.message}")
        }.getOrDefault(emptyList())

        cache[key] = segments
        segments
    }

    private fun resolveMalId(query: String): Int? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://api.jikan.moe/v4/anime?q=$encoded&limit=3"
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        val body = OkHttp.client(3200L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.string().orEmpty()
        }
        val arr = JSONObject(body).optJSONArray("data") ?: return null
        if (arr.length() == 0) return null
        return arr.optJSONObject(0)?.optInt("mal_id", 0)?.takeIf { it > 0 }
    }

    private fun fetchAniSkipTimes(malId: Int, episodeNumber: Int): List<IntroSegment> {
        val url = "https://api.aniskip.com/v2/skip-times/$malId/$episodeNumber?types[]=op&types[]=ed&types[]=recap&episodeLength=0"
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        val body = OkHttp.client(3200L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return emptyList()
            res.body?.string().orEmpty()
        }
        return parseAniSkipJson(body)
    }

    internal fun parseAniSkipJson(json: String): List<IntroSegment> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(json)
            if (!root.optBoolean("found", false)) return emptyList()
            val results = root.optJSONArray("results") ?: return emptyList()
            val out = ArrayList<IntroSegment>(results.length())
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val interval = item.optJSONObject("interval") ?: continue
                val startSec = interval.optDouble("startTime", -1.0)
                val endSec = interval.optDouble("endTime", -1.0)
                if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec + 3.0) continue
                val segType = when (item.optString("skipType").lowercase()) {
                    "op", "mixed-op" -> SegmentType.INTRO
                    "recap" -> SegmentType.RECAP
                    "ed", "mixed-ed" -> SegmentType.OUTRO
                    else -> continue
                }
                out.add(IntroSegment(segType, (startSec * 1000.0).toLong(), (endSec * 1000.0).toLong()))
            }
            out.sortedBy { it.startMs }
        }.getOrDefault(emptyList())
    }
}
