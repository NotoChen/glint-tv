package com.glint.tv.core.danmaku

import android.graphics.Color
import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.merge.EpisodeMatcher
import com.glint.tv.core.merge.WorkNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder

data class DanmakuLine(
    val timeMs: Long,
    val text: String,
    val color: Int = Color.WHITE
)

data class DanmakuCandidate(
    val episodeId: Long,
    val label: String
)

/**
 * Automatic Chinese Danmaku matcher (inspired by OK影视 / Kazumi / DanDanPlay):
 * 1. If the spider provides a direct Bilibili/XML danmaku URL, parses it cleanly.
 * 2. Otherwise auto-matches by (title, season, episode) via public DanDanPlay open API
 *    so ANY direct-play source gets synchronized bullet comments with zero manual setup.
 */
object DanmakuMatchService {

    private const val TAG = "DanmakuMatchService"
    private const val UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36"

    suspend fun fetchFromXmlUrl(danmakuUrl: String): List<DanmakuLine> = withContext(Dispatchers.IO) {
        if (danmakuUrl.isBlank()) return@withContext emptyList()
        try {
            val xml = OkHttp.client(6500L).newCall(
                Request.Builder().url(danmakuUrl).header("User-Agent", UA).build()
            ).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return@withContext emptyList()

            val out = ArrayList<DanmakuLine>()
            val doc = Jsoup.parse(xml, "", Parser.xmlParser())
            for (d in doc.select("d")) {
                val p = d.attr("p").split(",")
                val sec = p.firstOrNull()?.toDoubleOrNull() ?: continue
                val colorInt = p.getOrNull(3)?.toIntOrNull()?.let { 0xFF000000.toInt() or it } ?: Color.WHITE
                val txt = d.text().trim()
                if (txt.isNotEmpty() && txt.length <= 60) {
                    out.add(DanmakuLine((sec * 1000.0).toLong(), txt, colorInt))
                }
            }
            out.take(3000)
        } catch (t: Throwable) {
            Log.w(TAG, "fetchFromXmlUrl failed: ${t.message}")
            emptyList()
        }
    }

    suspend fun autoMatch(
        displayTitle: String,
        seasonLabel: String,
        episodeName: String,
        episodeIndex: Int
    ): List<DanmakuLine> = withContext(Dispatchers.IO) {
        val baseTitle = WorkNormalizer.parse(displayTitle).baseTitle.trim()
        if (baseTitle.length < 2) return@withContext emptyList()

        val epNum = EpisodeMatcher.extractEpisodeNumber(episodeName) ?: (episodeIndex + 1)
        val searchTitle = if (seasonLabel.isNotBlank() && seasonLabel != "第1季") {
            "$baseTitle $seasonLabel"
        } else {
            baseTitle
        }

        try {
            val epId = findDanDanEpisodeId(searchTitle, epNum)
                ?: if (searchTitle != baseTitle) findDanDanEpisodeId(baseTitle, epNum) else null
            if (epId == null) return@withContext emptyList()
            val out = fetchByEpisodeId(epId)
            Log.i(TAG, "Auto-matched ${out.size} danmakus for [$searchTitle #${epNum}] (epId=$epId)")
            out
        } catch (t: Throwable) {
            Log.w(TAG, "autoMatch failed ($searchTitle): ${t.message}")
            emptyList()
        }
    }

    suspend fun searchCandidates(
        displayTitle: String,
        episodeName: String,
        episodeIndex: Int
    ): List<DanmakuCandidate> = withContext(Dispatchers.IO) {
        val baseTitle = WorkNormalizer.parse(displayTitle).baseTitle.trim()
        if (baseTitle.length < 2) return@withContext emptyList()
        val targetEpNum = EpisodeMatcher.extractEpisodeNumber(episodeName) ?: (episodeIndex + 1)
        val encoded = runCatching { URLEncoder.encode(baseTitle, "UTF-8") }.getOrDefault(baseTitle)
        val url = "https://api.dandanplay.net/api/v2/search/episodes?anime=$encoded"
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .build()
            OkHttp.client(5000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use emptyList()
                val animes = JSONObject(res.body?.string().orEmpty()).optJSONArray("animes") ?: return@use emptyList()
                val out = ArrayList<DanmakuCandidate>()
                for (i in 0 until animes.length().coerceAtMost(8)) {
                    val anime = animes.optJSONObject(i) ?: continue
                    val animeTitle = anime.optString("animeTitle").trim()
                    val eps = anime.optJSONArray("episodes") ?: continue
                    var picked: Pair<Long, String>? = null
                    for (j in 0 until eps.length()) {
                        val ep = eps.optJSONObject(j) ?: continue
                        val epId = ep.optLong("episodeId", 0L)
                        val epTitle = ep.optString("episodeTitle").trim()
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
                        val suffix = if (picked.second.isNotBlank()) " · ${picked.second}" else ""
                        out.add(DanmakuCandidate(picked.first, "$animeTitle$suffix"))
                    }
                }
                out
            }
        } catch (t: Throwable) {
            Log.w(TAG, "searchCandidates failed ($baseTitle): ${t.message}")
            emptyList()
        }
    }

    suspend fun fetchByEpisodeId(epId: Long): List<DanmakuLine> = withContext(Dispatchers.IO) {
        if (epId <= 0L) return@withContext emptyList()
        try {
            val commentUrl = "https://api.dandanplay.net/api/v2/comment/$epId?withRelated=true"
            val req = Request.Builder()
                .url(commentUrl)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .build()
            OkHttp.client(5500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use emptyList()
                val body = res.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONArray("comments") ?: return@use emptyList()
                val out = ArrayList<DanmakuLine>(arr.length().coerceAtMost(2500))
                val step = (arr.length() / 2200).coerceAtLeast(1)
                var i = 0
                while (i < arr.length()) {
                    val obj = arr.optJSONObject(i)
                    i += step
                    if (obj == null) continue
                    val p = obj.optString("p").split(",")
                    val sec = p.firstOrNull()?.toDoubleOrNull() ?: continue
                    val rawColor = p.getOrNull(2)?.toIntOrNull()
                    val color = if (rawColor != null && rawColor > 0) (0xFF000000.toInt() or rawColor) else Color.WHITE
                    val msg = obj.optString("m").trim()
                    if (msg.isNotEmpty() && msg.length <= 50) {
                        out.add(DanmakuLine((sec * 1000.0).toLong(), msg, color))
                    }
                }
                out
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fetchByEpisodeId failed ($epId): ${t.message}")
            emptyList()
        }
    }

    private fun findDanDanEpisodeId(keyword: String, targetEpNum: Int): Long? {
        val encoded = runCatching { URLEncoder.encode(keyword, "UTF-8") }.getOrDefault(keyword)
        val url = "https://api.dandanplay.net/api/v2/search/episodes?anime=$encoded"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .build()
        return OkHttp.client(4500L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            val body = res.body?.string().orEmpty()
            val animes = JSONObject(body).optJSONArray("animes") ?: return null
            val targetKey = WorkNormalizer.buildCanonicalKey(WorkNormalizer.parse(keyword).baseTitle)
            var fallbackId: Long? = null
            for (i in 0 until animes.length().coerceAtMost(5)) {
                val anime = animes.optJSONObject(i) ?: continue
                val animeTitle = anime.optString("animeTitle").trim()
                val animeKey = WorkNormalizer.buildCanonicalKey(WorkNormalizer.parse(animeTitle).baseTitle)
                val isClose = animeKey == targetKey || animeKey.startsWith(targetKey) || targetKey.startsWith(animeKey)
                val eps = anime.optJSONArray("episodes") ?: continue
                for (j in 0 until eps.length()) {
                    val ep = eps.optJSONObject(j) ?: continue
                    val epId = ep.optLong("episodeId", 0L)
                    if (epId <= 0L) continue
                    val epTitle = ep.optString("episodeTitle")
                    val num = EpisodeMatcher.extractEpisodeNumber(epTitle) ?: (j + 1)
                    if (num == targetEpNum) {
                        if (isClose) return epId
                        if (fallbackId == null) fallbackId = epId
                    }
                }
                // For movies with only 1 episode
                if (targetEpNum == 1 && eps.length() == 1 && isClose) {
                    val singleId = eps.optJSONObject(0)?.optLong("episodeId", 0L) ?: 0L
                    if (singleId > 0L) return singleId
                }
            }
            fallbackId
        }
    }
}
