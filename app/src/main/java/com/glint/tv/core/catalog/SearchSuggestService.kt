package com.glint.tv.core.catalog

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.merge.WorkNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Real-time Pinyin / Initials -> Chinese Movie & TV title suggestion engine.
 * Combines iQIYI (full pinyin + video-first initials + Chinese) and Bilibili (short initials like qyn/nz/lldq)
 * so TV users tapping A-Z keys get exact Chinese titles for accurate multi-repo searching.
 */
object SearchSuggestService {

    private const val TAG = "SearchSuggestService"
    private const val UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val cache = ConcurrentHashMap<String, List<String>>()

    private val NON_VIDEO_SUGGEST_TOKENS = arrayOf(
        "游戏", "手游", "周边", "玩具", "模型", "手办", "运载车", "保密协议", "协议",
        "主题曲", "片尾曲", "片头曲", "插曲", "原声", "bgm", "背景音乐", "铃声",
        "壁纸", "头像", "小说", "原著", "漫画", "攻略", "cos", "直播",
        "发布会", "首映礼", "路演", "采访", "专访", "票房", "豆瓣评分", "影评"
    )

    fun isPureAsciiPinyin(query: String): Boolean {
        val q = query.trim()
        return q.length in 2..24 && q.matches(Regex("^[a-zA-Z]+$"))
    }

    fun suggestInstantOffline(rawInput: String, extraTitles: Collection<String> = emptyList()): List<String> {
        val q = rawInput.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val vocab = ArrayList<String>(128)
        vocab.addAll(extraTitles)
        vocab.addAll(DoubanHotService.getAllCachedTitles())
        vocab.addAll(PinyinSearchHelper.BUILTIN_POPULAR_TITLES)
        return PinyinSearchHelper.suggestFromVocabulary(q, vocab, limit = 6)
    }

    suspend fun suggest(rawInput: String): List<String> = withContext(Dispatchers.IO) {
        val q = rawInput.trim().lowercase()
        if (q.isEmpty()) return@withContext emptyList()
        cache[q]?.let { return@withContext it }

        val encoded = runCatching { URLEncoder.encode(q, "UTF-8") }.getOrDefault(q)
        val merged = LinkedHashSet<String>()

        // Instant 0ms offline pinyin-initials & cached-catalog suggestions first!
        val offlineHits = suggestInstantOffline(q)
        for (hit in offlineHits) merged.add(hit)

        coroutineScope {
            val iqiyiTask = async(Dispatchers.IO) { fetchIqiyi(encoded) }
            val biliTask = async(Dispatchers.IO) { fetchBilibili(encoded) }

            val iqiyiList = iqiyiTask.await()
            val biliList = biliTask.await()

            // Prefer clean Chinese video titles; also promote stripped base titles (e.g. "庆余年第一季" -> "庆余年")
            fun addClean(list: List<String>) {
                for (raw in list) {
                    val cleaned = raw.replace(Regex("<[^>]+>"), "").trim()
                    if (cleaned.length !in 1..18) continue
                    // Drop non-movie/TV Bilibili noise suggestions (toys, games, OST, press events, memes)
                    val lowerClean = cleaned.lowercase()
                    if (NON_VIDEO_SUGGEST_TOKENS.any { lowerClean.contains(it) }) continue
                    if (cleaned.contains("免费") || cleaned.contains("在线") || cleaned.contains("观看")
                        || cleaned.contains("预告") || cleaned.contains("解说") || cleaned.contains("花絮")
                        || cleaned.contains("剪辑") || cleaned.contains("混剪") || cleaned.contains("速看")
                        || cleaned.contains("影评") || cleaned.contains("说电影") || cleaned.contains("讲电影")
                        || cleaned.contains("吐槽") || cleaned.contains("全集") || cleaned.contains("普通话")
                        || cleaned.contains("完整版")
                    ) {
                        val baseOnly = WorkNormalizer.parse(
                            cleaned.replace(Regex("\\s*(免费|在线|观看|高清|预告|解说|花絮|剪辑|高燃混剪|混剪|速看|影评|说电影|讲电影|吐槽|全集|全剧|普通话|完整版|未删减|电影|电视剧).*$"), "")
                        ).baseTitle.trim()
                        if (baseOnly.length >= 2 && containsChinese(baseOnly)) merged.add(baseOnly)
                        continue
                    }
                    if (isPureAsciiPinyin(q) && !containsChinese(cleaned)) continue
                    val base = WorkNormalizer.parse(cleaned).baseTitle.trim()
                    if (base.length >= 2 && containsChinese(base) && base != cleaned) {
                        merged.add(base)
                    }
                    merged.add(cleaned)
                }
            }

            addClean(iqiyiList)
            addClean(biliList)
        }

        val result = merged.take(10)
        if (result.isNotEmpty()) {
            cache[q] = result
            Log.i(TAG, "suggest [$q] -> ${result.take(4)}")
        }
        result
    }

    private fun fetchIqiyi(encodedQuery: String): List<String> {
        return try {
            val url = "https://suggest.video.iqiyi.com/?if=mobile&key=$encodedQuery"
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            OkHttp.client(3000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                val body = res.body?.string().orEmpty()
                if (!body.trimStart().startsWith("{")) return emptyList()
                val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val name = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                    if (name.isNotEmpty()) out.add(name)
                }
                out
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchBilibili(encodedQuery: String): List<String> {
        return try {
            val url = "https://s.search.bilibili.com/main/suggest?term=$encodedQuery"
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            OkHttp.client(3000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                val body = res.body?.string().orEmpty()
                if (!body.trimStart().startsWith("{")) return emptyList()
                val tags = JSONObject(body).optJSONObject("result")?.optJSONArray("tag") ?: return emptyList()
                val out = ArrayList<String>(tags.length())
                for (i in 0 until tags.length()) {
                    val value = tags.optJSONObject(i)?.optString("value")?.trim().orEmpty()
                    if (value.isNotEmpty()) out.add(value)
                }
                out
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun containsChinese(text: String): Boolean =
        text.any { it in '\u4E00'..'\u9FFF' }
}
