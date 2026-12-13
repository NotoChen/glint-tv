package com.glint.tv.core.catalog

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.merge.WorkNormalizer
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.StandardCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class DoubanMeta(
    val rating: Float = 0f,
    val year: String = "",
    val area: String = "",
    val genre: String = "",
    val duration: String = "",
    val director: String = "",
    val cast: String = "",
    val intro: String = "",
    val aka: List<String> = emptyList(),
    val remarks: String = "",
    val subjectId: String = "",
    val subjectType: String = "movie",
    val isUnreleased: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Live trending discovery + on-demand persisted rating/metadata enrichment via Douban Rexxar APIs.
 */
object DoubanHotService {

    private const val TAG = "DoubanHotService"
    private const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val META_TTL_MS = 7 * 24 * 60 * 60 * 1000L
    private const val PREF_NAME = "glint_douban_meta_v1"
    private const val KEY_META_MAP = "meta_map_json"

    private data class CacheEntry(val timestamp: Long, val items: List<CanonicalWork>)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val metaCache = ConcurrentHashMap<String, DoubanMeta>()
    private val similarCache = ConcurrentHashMap<String, List<CanonicalWork>>()
    private val lookupSemaphore = Semaphore(3)
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        loadMetaCacheFromDisk()
    }

    fun getCachedMeta(title: String): DoubanMeta? {
        val key = WorkNormalizer.buildCanonicalKey(WorkNormalizer.parse(title).baseTitle)
        val entry = metaCache[key] ?: return null
        return if (System.currentTimeMillis() - entry.updatedAt < META_TTL_MS) entry else null
    }

    suspend fun lookupMetadata(title: String): DoubanMeta? = withContext(Dispatchers.IO) {
        val cleanTitle = WorkNormalizer.parse(title).baseTitle.trim()
        if (cleanTitle.length < 2) return@withContext null
        val key = WorkNormalizer.buildCanonicalKey(cleanTitle)

        getCachedMeta(cleanTitle)?.let { cached ->
            if ((cached.duration.isNotBlank() && cached.intro.isNotBlank()) || cached.subjectId.isBlank()) {
                return@withContext cached
            }
        }

        lookupSemaphore.withPermit {
            val existing = getCachedMeta(cleanTitle)
            if (existing != null && ((existing.duration.isNotBlank() && existing.intro.isNotBlank()) || existing.subjectId.isBlank())) {
                return@withPermit existing
            }
            val baseMeta = existing ?: run {
                val encoded = runCatching { URLEncoder.encode(cleanTitle, "UTF-8") }.getOrDefault(cleanTitle)
                val url = "https://m.douban.com/rexxar/api/v2/search/subjects?q=$encoded&count=4"
                try {
                    val body = DoubanHttpClient.shared.getJson(url, "https://m.douban.com/search/", 5000L)
                        ?: return@withPermit null
                    parseSearchSubjectMeta(body, key)
                } catch (e: Throwable) {
                    Log.w(TAG, "lookupMetadata failed ($cleanTitle): ${e.message}")
                    null
                }
            }

            // Enrich exact runtime/duration & full Chinese cast/intro via subject detail API when subjectId is known
            val enriched = if (baseMeta != null && (baseMeta.duration.isBlank() || baseMeta.intro.isBlank()) && baseMeta.subjectId.isNotBlank()) {
                val detail = fetchSubjectDetailMeta(baseMeta.subjectId, baseMeta.subjectType)
                if (detail != null) {
                    baseMeta.copy(
                        rating = if (baseMeta.rating > 0.1f) baseMeta.rating else detail.rating,
                        year = baseMeta.year.ifBlank { detail.year },
                        area = baseMeta.area.ifBlank { detail.area },
                        genre = baseMeta.genre.ifBlank { detail.genre },
                        duration = detail.duration.ifBlank { baseMeta.duration },
                        director = PanFilter.preferCleanChineseText(detail.director, baseMeta.director),
                        cast = PanFilter.preferCleanChineseText(detail.cast, baseMeta.cast),
                        intro = detail.intro.ifBlank { baseMeta.intro },
                        aka = detail.aka.ifEmpty { baseMeta.aka },
                        isUnreleased = detail.isUnreleased,
                        updatedAt = System.currentTimeMillis()
                    )
                } else {
                    baseMeta
                }
            } else {
                baseMeta
            }

            // Cache both hits and misses (with rating=0) so we don't repeatedly query unindexed titles
            val toStore = enriched ?: DoubanMeta(rating = 0f)
            metaCache[key] = toStore
            persistMetaCacheAsync()
            enriched
        }
    }

    fun applyMeta(work: CanonicalWork, meta: DoubanMeta?): CanonicalWork {
        if (meta == null) return work
        return work.copy(
            rating = if (work.rating > 0.1f) work.rating else meta.rating,
            year = work.year.ifBlank { meta.year },
            area = work.area.ifBlank { meta.area },
            genre = work.genre.ifBlank { meta.genre },
            duration = work.duration.ifBlank { meta.duration },
            director = PanFilter.preferCleanChineseText(work.director, meta.director),
            cast = PanFilter.preferCleanChineseText(work.cast, meta.cast),
            synopsis = PanFilter.preferCleanChineseText(work.synopsis, meta.intro)
        )
    }

    suspend fun fetchTrending(category: StandardCategory, count: Int = 24, start: Int = 0): List<CanonicalWork> =
        withContext(Dispatchers.IO) {
            val cacheKey = "${category.key}_$start"
            val cached = cache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.timestamp < CACHE_TTL_MS && cached.items.isNotEmpty()) {
                return@withContext cached.items
            }

            val (collectionId, referer) = when (category) {
                StandardCategory.MOVIE -> "movie_hot_gaia" to "https://m.douban.com/movie/"
                StandardCategory.SERIES -> "tv_hot" to "https://m.douban.com/tv/"
                StandardCategory.VARIETY -> "show_hot" to "https://m.douban.com/tv/"
                StandardCategory.ANIME -> "tv_animation" to "https://m.douban.com/tv/"
                else -> return@withContext emptyList()
            }

            val url = "https://m.douban.com/rexxar/api/v2/subject_collection/$collectionId/items?start=$start&count=$count"
            val parsedEntries = try {
                val body = DoubanHttpClient.shared.getJson(url, referer, 6500L).orEmpty()
                if (body.isBlank()) emptyList() else parseCollection(body, category, referer)
            } catch (e: Throwable) {
                Log.w(TAG, "fetchTrending failed ($collectionId start=$start): ${e.message}")
                emptyList()
            }

            if (parsedEntries.isEmpty()) {
                // Gracefully continue with current-year Douban recommend when collection ends (e.g. tv_animation > 28)
                val curYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR).toString()
                return@withContext fetchFilteredDiscover(
                    category = category,
                    area = "",
                    genre = "",
                    year = curYear,
                    sort = "热门最新",
                    start = start,
                    count = count
                )
            }

            // Concurrently enrich top 12 trending works with exact Douban runtime/duration & release check (cached 7 days)
            val enrichSem = Semaphore(4)
            val result = coroutineScope {
                parsedEntries.mapIndexed { idx, entry ->
                    async(Dispatchers.IO) {
                        val base = entry.work
                        val existing = getCachedMeta(base.displayTitle)
                        if (existing != null && existing.isUnreleased) return@async null
                        var enrichedWork = applyMeta(base, existing)
                        if (idx < 12 && enrichedWork.duration.isBlank() && entry.subjectId.isNotBlank()) {
                            enrichSem.withPermit {
                                val detail = fetchSubjectDetailMeta(entry.subjectId, entry.subjectType)
                                if (detail != null) {
                                    if (detail.isUnreleased) {
                                        metaCache[base.canonicalKey] = detail
                                        return@withPermit null
                                    }
                                    enrichedWork = applyMeta(enrichedWork, detail)
                                    metaCache[base.canonicalKey] = DoubanMeta(
                                        rating = enrichedWork.rating,
                                        year = enrichedWork.year,
                                        area = enrichedWork.area,
                                        genre = enrichedWork.genre,
                                        duration = enrichedWork.duration,
                                        director = enrichedWork.director,
                                        cast = enrichedWork.cast,
                                        intro = detail.intro.ifBlank { enrichedWork.synopsis },
                                        subjectId = entry.subjectId,
                                        subjectType = entry.subjectType
                                    )
                                }
                                enrichedWork
                            }
                        } else {
                            if (enrichedWork.rating > 0.1f || enrichedWork.area.isNotBlank() || entry.subjectId.isNotBlank()) {
                                metaCache[base.canonicalKey] = DoubanMeta(
                                    rating = enrichedWork.rating,
                                    year = enrichedWork.year,
                                    area = enrichedWork.area,
                                    genre = enrichedWork.genre,
                                    duration = enrichedWork.duration.ifBlank { existing?.duration.orEmpty() },
                                    director = enrichedWork.director,
                                    cast = enrichedWork.cast,
                                    intro = existing?.intro.orEmpty(),
                                    aka = existing?.aka.orEmpty(),
                                    remarks = enrichedWork.remarks.ifBlank { existing?.remarks.orEmpty() },
                                    subjectId = entry.subjectId.ifBlank { existing?.subjectId.orEmpty() },
                                    subjectType = entry.subjectType.ifBlank { existing?.subjectType ?: if (category == StandardCategory.MOVIE) "movie" else "tv" }
                                )
                            }
                            enrichedWork
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            if (result.isNotEmpty()) {
                cache[cacheKey] = CacheEntry(System.currentTimeMillis(), result)
                persistMetaCacheAsync()
                Log.i(TAG, "fetchTrending ok [$category start=$start] count=${result.size}")
            }
            result
        }

    /**
     * Fetches Douban "People who liked this also liked" similar recommendations for DetailActivity.
     */
    suspend fun fetchSimilarWorks(title: String, categoryHint: StandardCategory? = null): List<CanonicalWork> =
        withContext(Dispatchers.IO) {
            val cleanTitle = WorkNormalizer.parse(title).baseTitle.trim()
            if (cleanTitle.length < 2) return@withContext emptyList()
            val key = WorkNormalizer.buildCanonicalKey(cleanTitle)
            similarCache[key]?.let { return@withContext it }

            var meta = getCachedMeta(cleanTitle)
            if (meta == null || meta.subjectId.isBlank()) {
                // Force fresh lookup to resolve subjectId if trending cache didn't include it
                metaCache.remove(key)
                meta = lookupMetadata(cleanTitle)
            }
            val sid = meta?.subjectId.orEmpty()
            if (sid.isBlank()) return@withContext emptyList()

            val sType = if (meta?.subjectType == "tv" || categoryHint in listOf(StandardCategory.SERIES, StandardCategory.ANIME, StandardCategory.VARIETY)) {
                "tv"
            } else {
                "movie"
            }
            val referer = "https://m.douban.com/$sType/subject/$sid/"
            val url = "https://m.douban.com/rexxar/api/v2/$sType/$sid/recommendations?for_mobile=1"
            val result = try {
                val body = DoubanHttpClient.shared.getJson(url, referer, 5500L).orEmpty().trim()
                if (!body.startsWith("[")) {
                    emptyList()
                } else {
                    val arr = org.json.JSONArray(body)
                    val rawRecs = ArrayList<Triple<CanonicalWork, String, String>>(arr.length())
                    for (i in 0 until arr.length().coerceAtMost(12)) {
                        val item = arr.optJSONObject(i) ?: continue
                        val rawTitle = item.optString("title").trim()
                        if (rawTitle.isEmpty()) continue
                        val recId = item.optString("id").trim()
                        val itemType = item.optString("type").trim().ifEmpty { "movie" }
                        val picObj = item.optJSONObject("pic")
                        val coverUrl = picObj?.optString("large")?.trim().orEmpty()
                            .ifEmpty { picObj?.optString("normal")?.trim().orEmpty() }
                            .ifEmpty { item.optJSONObject("cover")?.optString("url")?.trim().orEmpty() }
                        val picWithRef = if (coverUrl.startsWith("http", true)) "$coverUrl@Referer=$referer" else ""
                        val ratingVal = item.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
                        val year = item.optString("year").trim()
                        val nullReason = item.optString("null_rating_reason").trim()
                        if (nullReason.contains("尚未上映") || nullReason.contains("尚未播出")) continue
                        if (PanFilter.isTrailerOrNoiseItem(rawTitle, "", "", year)) continue
                        val cat = if (itemType == "tv") StandardCategory.SERIES else StandardCategory.MOVIE
                        val parsed = WorkNormalizer.parse(rawTitle)
                        val baseWork = CanonicalWork(
                            canonicalKey = parsed.canonicalKey,
                            displayTitle = parsed.baseTitle,
                            pic = picWithRef,
                            year = year,
                            rating = if (ratingVal in 0.5f..10.0f) ratingVal else 0f,
                            categoryHint = cat,
                            variants = emptyList()
                        )
                        rawRecs.add(Triple(baseWork, recId, itemType))
                    }
                    // Concurrently enrich every recommended work with full year/country/language/genre/duration
                    // so Detail "相关推荐" cards share 100% unified 4-corner metadata with Home & Category!
                    val enrichSem = Semaphore(4)
                    coroutineScope {
                        rawRecs.map { (w, recId, itemType) ->
                            async(Dispatchers.IO) {
                                val cached = getCachedMeta(w.displayTitle)
                                if (cached != null && cached.isUnreleased) return@async null
                                if (cached != null && cached.year.isNotBlank() && cached.area.isNotBlank() && cached.duration.isNotBlank()) {
                                    applyMeta(w, cached)
                                } else if (recId.isNotBlank()) {
                                    enrichSem.withPermit {
                                        val detailMeta = fetchSubjectDetailMeta(recId, itemType)
                                        if (detailMeta != null) {
                                            metaCache[w.canonicalKey] = detailMeta
                                            if (detailMeta.isUnreleased) null else applyMeta(w, detailMeta)
                                        } else {
                                            w
                                        }
                                    }
                                } else {
                                    w
                                }
                            }
                        }.awaitAll().filterNotNull()
                    }.also { persistMetaCacheAsync() }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "fetchSimilarWorks failed ($cleanTitle/$sid): ${t.message}")
                emptyList()
            }

            if (result.isNotEmpty()) {
                similarCache[key] = result
                Log.i(TAG, "fetchSimilarWorks ok [$cleanTitle] count=${result.size}")
            }
            result
        }

    private suspend fun fetchSubjectDetailMeta(subjectId: String, subjectType: String): DoubanMeta? {
        val sType = if (subjectType == "tv") "tv" else "movie"
        val referer = "https://m.douban.com/$sType/subject/$subjectId/"
        val url = "https://m.douban.com/rexxar/api/v2/$sType/$subjectId?for_mobile=1"
        return try {
            val body = DoubanHttpClient.shared.getJson(url, referer, 3500L) ?: return null
            val obj = JSONObject(body)
                val isReleased = obj.optBoolean("is_released", true)
                val nullReason = obj.optString("null_rating_reason").trim()
                val unreleased = !isReleased || nullReason.contains("尚未上映") || nullReason.contains("尚未播出")
                val rating = obj.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
                val year = obj.optString("year").trim()
                val countries = jsonArrayToList(obj.optJSONArray("countries")).joinToString(" ")
                val genres = jsonArrayToList(obj.optJSONArray("genres")).joinToString(" ")
                val rawDur = jsonArrayToList(obj.optJSONArray("durations")).firstOrNull().orEmpty()
                    .ifBlank { obj.optString("episode_duration").trim() }
                val duration = normalizeDuration(rawDur)
                val directors = jsonObjArrayNames(obj.optJSONArray("directors")).take(2).joinToString(" ")
                val actors = jsonObjArrayNames(obj.optJSONArray("actors")).take(5).joinToString(" ")
                val intro = obj.optString("intro").replace(Regex("\\s+"), " ").trim().take(240)
                val akaList = mutableListOf<String>()
                obj.optString("original_title").trim().takeIf { it.length >= 2 }?.let { akaList.add(it) }
                jsonArrayToList(obj.optJSONArray("aka")).take(4).forEach { a ->
                    if (a.length >= 2 && a !in akaList) akaList.add(a)
                }
                val episodesInfo = obj.optString("episodes_info").trim()
                val episodesCount = obj.optInt("episodes_count", 0)
                val remarks = when {
                    episodesInfo.isNotBlank() -> episodesInfo
                    episodesCount > 1 -> "共${episodesCount}集"
                    else -> ""
                }
                DoubanMeta(
                    rating = if (rating in 0.5f..10.0f) rating else 0f,
                    year = year,
                    area = countries,
                    genre = genres,
                    duration = duration,
                    director = directors,
                    cast = actors,
                    intro = intro,
                    aka = akaList,
                    remarks = remarks,
                    subjectId = subjectId,
                    subjectType = sType,
                    isUnreleased = unreleased
                )
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeDuration(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val minMatch = Regex("(\\d{1,3})\\s*(?:分钟|分|min|m\\b)", RegexOption.IGNORE_CASE).find(clean)
        if (minMatch != null) {
            val m = minMatch.groupValues[1].toIntOrNull() ?: 0
            if (m in 5..600) return "${m}分钟"
        }
        val bare = clean.toIntOrNull()
        if (bare != null && bare in 5..600) return "${bare}分钟"
        return ""
    }

    private fun jsonArrayToList(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
    }

    private fun jsonObjArrayNames(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    /**
     * Full-library Douban subject search (works for BOTH person names like "沈腾"/"郭帆" AND movie/TV titles).
     * Returns official posters, ratings, years, directors/cast, and enriched durations so clicking any work
     * opens DetailActivity and auto-discovers cross-repo direct-play sources!
     */
    suspend fun searchSubjects(query: String, count: Int = 24): List<CanonicalWork> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.length < 2) return@withContext emptyList()
        val cacheKey = "search_${clean.lowercase()}_$count"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS && entry.items.isNotEmpty()) {
                return@withContext entry.items
            }
        }
        val encoded = runCatching { URLEncoder.encode(clean, "UTF-8") }.getOrDefault(clean)
        val url = "https://m.douban.com/rexxar/api/v2/search/subjects?q=$encoded&count=$count"
        val entries = try {
            val body = DoubanHttpClient.shared.getJson(url, "https://m.douban.com/search/", 6000L).orEmpty()
            if (body.isBlank()) emptyList() else parseSearchSubjectsList(body)
        } catch (t: Throwable) {
            Log.w(TAG, "searchSubjects failed ($clean): ${t.message}")
            emptyList()
        }
        if (entries.isEmpty()) return@withContext emptyList()

        val enrichSem = Semaphore(4)
        val works = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async(Dispatchers.IO) {
                    val base = entry.work
                    val existing = getCachedMeta(base.displayTitle)
                    if (existing != null && existing.isUnreleased) return@async null
                    var w = applyMeta(base, existing)
                    if (idx < 10 && w.duration.isBlank() && entry.subjectId.isNotBlank()) {
                        enrichSem.withPermit {
                            val detail = fetchSubjectDetailMeta(entry.subjectId, entry.subjectType)
                            if (detail != null) {
                                if (detail.isUnreleased) {
                                    metaCache[base.canonicalKey] = detail
                                    return@withPermit null
                                }
                                w = applyMeta(w, detail)
                                metaCache[base.canonicalKey] = detail.copy(
                                    rating = if (w.rating > 0.1f) w.rating else detail.rating
                                )
                            }
                            w
                        }
                    } else {
                        w
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (works.isNotEmpty()) {
            cache[cacheKey] = CacheEntry(System.currentTimeMillis(), works)
            persistMetaCacheAsync()
            Log.i(TAG, "searchSubjects ok [$clean] count=${works.size}")
        }
        works
    }

    /**
     * Real full-library multi-dimensional Douban filter (Area + Genre + Year + Sort) with true pagination.
     */
    suspend fun fetchFilteredDiscover(
        category: StandardCategory,
        area: String,
        genre: String,
        year: String,
        sort: String,
        start: Int = 0,
        count: Int = 24
    ): List<CanonicalWork> = withContext(Dispatchers.IO) {
        if (category == StandardCategory.SHORT_DRAMA) return@withContext emptyList()
        val isMovie = (category == StandardCategory.MOVIE)
        val endpoint = if (isMovie) "movie" else "tv"
        val referer = if (isMovie) "https://m.douban.com/movie/" else "https://m.douban.com/tv/"

        val curYearStr = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR).toString()
        val effectiveYear = when {
            year.isNotBlank() && year != "全部" -> year
            sort == "今年必看" -> curYearStr
            else -> ""
        }
        val tags = mutableListOf<String>()
        if (category == StandardCategory.ANIME) tags.add("动画")
        if (category == StandardCategory.VARIETY) tags.add("综艺")
        if (effectiveYear.isNotBlank()) tags.add(effectiveYear)
        if (area.isNotBlank() && area != "全部") {
            tags.add(if (area == "大陆") "中国大陆" else area)
        }
        if (genre.isNotBlank() && genre != "全部" && genre !in tags) tags.add(genre)

        val sortCode = when (sort) {
            "高分优先", "高分经典" -> "S"
            "最新优先" -> "R"
            "今年必看" -> "T"
            else -> "U"
        }
        val cacheKey = "disc_${category.key}_${tags.joinToString(",")}_${sortCode}_$start"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS && entry.items.isNotEmpty()) {
                return@withContext entry.items
            }
        }

        val encTags = runCatching { URLEncoder.encode(tags.joinToString(","), "UTF-8") }.getOrDefault("")
        val url = "https://m.douban.com/rexxar/api/v2/$endpoint/recommend?refresh=0&start=$start&count=$count&selected_categories=%7B%7D&uncollect=false&tags=$encTags&sort=$sortCode"
        val entries = try {
            val body = DoubanHttpClient.shared.getJson(url, referer, 6500L).orEmpty()
            if (body.isBlank()) emptyList() else parseRecommendItems(body, category, referer)
        } catch (t: Throwable) {
            Log.w(TAG, "fetchFilteredDiscover failed ($tags): ${t.message}")
            emptyList()
        }
        if (entries.isEmpty()) return@withContext emptyList()

        val enrichSem = Semaphore(4)
        val result = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async(Dispatchers.IO) {
                    val base = entry.work
                    val existing = getCachedMeta(base.displayTitle)
                    if (existing != null && existing.isUnreleased) return@async null
                    var w = applyMeta(base, existing)
                    if (idx < 10 && w.duration.isBlank() && entry.subjectId.isNotBlank()) {
                        enrichSem.withPermit {
                            val detail = fetchSubjectDetailMeta(entry.subjectId, entry.subjectType)
                            if (detail != null) {
                                if (detail.isUnreleased) return@withPermit null
                                w = applyMeta(w, detail)
                                metaCache[base.canonicalKey] = detail.copy(rating = if (w.rating > 0.1f) w.rating else detail.rating)
                            }
                            w
                        }
                    } else {
                        w
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (result.isNotEmpty()) {
            cache[cacheKey] = CacheEntry(System.currentTimeMillis(), result)
            persistMetaCacheAsync()
            Log.i(TAG, "fetchFilteredDiscover ok [$category $tags start=$start] count=${result.size}")
        }
        result
    }

    /**
     * Fetches curated Douban collections such as "movie_top250", "movie_weekly_best",
     * "tv_chinese_best_weekly", "tv_global_best_weekly" for Home & Discover swimlanes.
     */
    suspend fun fetchCuratedCollection(
        collectionId: String,
        category: StandardCategory,
        count: Int = 24,
        start: Int = 0
    ): List<CanonicalWork> = withContext(Dispatchers.IO) {
        val cacheKey = "col_${collectionId}_$start"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS && entry.items.isNotEmpty()) {
                return@withContext entry.items
            }
        }
        val referer = if (category == StandardCategory.MOVIE) "https://m.douban.com/movie/" else "https://m.douban.com/tv/"
        val url = "https://m.douban.com/rexxar/api/v2/subject_collection/$collectionId/items?start=$start&count=$count"
        val entries = try {
            val body = DoubanHttpClient.shared.getJson(url, referer, 6500L).orEmpty()
            if (body.isBlank()) emptyList() else parseCollection(body, category, referer)
        } catch (t: Throwable) {
            Log.w(TAG, "fetchCuratedCollection failed ($collectionId): ${t.message}")
            emptyList()
        }
        if (entries.isEmpty()) return@withContext emptyList()
        val enrichSem = Semaphore(4)
        val result = coroutineScope {
            entries.mapIndexed { idx, entry ->
                async(Dispatchers.IO) {
                    val base = entry.work
                    val existing = getCachedMeta(base.displayTitle)
                    if (existing != null && existing.isUnreleased) return@async null
                    var w = applyMeta(base, existing)
                    if (idx < 10 && w.duration.isBlank() && entry.subjectId.isNotBlank()) {
                        enrichSem.withPermit {
                            val detail = fetchSubjectDetailMeta(entry.subjectId, entry.subjectType)
                            if (detail != null) {
                                if (detail.isUnreleased) return@withPermit null
                                w = applyMeta(w, detail)
                                metaCache[base.canonicalKey] = detail.copy(rating = if (w.rating > 0.1f) w.rating else detail.rating)
                            }
                            w
                        }
                    } else {
                        w
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (result.isNotEmpty()) {
            cache[cacheKey] = CacheEntry(System.currentTimeMillis(), result)
            persistMetaCacheAsync()
        }
        result
    }

    private fun parseSearchSubjectsList(json: String): List<CollectionEntry> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONObject("subjects")?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<CollectionEntry>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val wrapper = arr.optJSONObject(i) ?: continue
            if (wrapper.optString("layout") != "subject") continue
            val target = wrapper.optJSONObject("target") ?: continue
            val rawTitle = target.optString("title").trim()
            if (rawTitle.isEmpty()) continue
            val nullReason = target.optString("null_rating_reason").trim()
            if (nullReason.contains("尚未上映") || nullReason.contains("尚未播出")) continue

            val typeName = wrapper.optString("type_name").trim()
            val sType = target.optString("type").trim().ifEmpty { if (typeName == "电影") "movie" else "tv" }
            if (sType != "movie" && sType != "tv") continue
            val cat = when {
                typeName.contains("动画") || typeName.contains("动漫") -> StandardCategory.ANIME
                typeName.contains("综艺") -> StandardCategory.VARIETY
                sType == "tv" || typeName.contains("剧") -> StandardCategory.SERIES
                else -> StandardCategory.MOVIE
            }
            val year = target.optString("year").trim()
            if (PanFilter.isTrailerOrNoiseItem(rawTitle, "", typeName, year)) continue

            val subtitle = target.optString("card_subtitle").trim()
            val parts = subtitle.split("/").map { it.trim() }.filter { it.isNotEmpty() }
            val hasYear = parts.firstOrNull()?.matches(Regex("^(19|20)\\d{2}$")) == true
            val off = if (hasYear) 1 else 0
            val finalYear = year.ifEmpty { if (hasYear) parts[0] else "" }
            val area = parts.getOrNull(off).orEmpty()
            val rawGenre = parts.getOrNull(off + 1).orEmpty()
            val genre = sanitizeDoubanGenre(rawGenre, cat)
            val director = if (genre.isEmpty() && rawGenre.isNotEmpty()) rawGenre else parts.getOrNull(off + 2).orEmpty()
            val cast = if (genre.isEmpty() && rawGenre.isNotEmpty()) parts.getOrNull(off + 2).orEmpty() else parts.getOrNull(off + 3).orEmpty()

            val referer = if (sType == "movie") "https://m.douban.com/movie/" else "https://m.douban.com/tv/"
            val coverUrl = target.optString("cover_url").trim()
                .ifEmpty { target.optJSONObject("pic")?.optString("large")?.trim().orEmpty() }
                .ifEmpty { target.optJSONObject("pic")?.optString("normal")?.trim().orEmpty() }
            val picWithRef = if (coverUrl.startsWith("http", true)) "$coverUrl@Referer=$referer" else ""
            val ratingVal = target.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
            val sid = target.optString("id").trim()
            val episodesInfo = target.optString("episodes_info").trim()
            val episodesCount = target.optInt("episodes_count", 0)
            val parsedRemarks = when {
                episodesInfo.isNotBlank() -> episodesInfo
                episodesCount > 1 -> "共${episodesCount}集"
                else -> ""
            }

            // Preserve sequel titles cleanly for movies (e.g. "飞驰人生2", "飞驰人生3")
            val keyTitle = if (cat == StandardCategory.MOVIE) rawTitle else WorkNormalizer.parse(rawTitle).baseTitle
            val cKey = WorkNormalizer.buildCanonicalKey(keyTitle)
            if (!seen.add(cKey)) continue

            out.add(
                CollectionEntry(
                    work = CanonicalWork(
                        canonicalKey = cKey,
                        displayTitle = keyTitle,
                        pic = picWithRef,
                        year = finalYear,
                        area = area,
                        genre = genre,
                        rating = if (ratingVal in 0.5f..10.0f) ratingVal else 0f,
                        remarks = parsedRemarks,
                        director = director,
                        cast = cast,
                        categoryHint = cat,
                        variants = emptyList()
                    ),
                    subjectId = sid,
                    subjectType = sType
                )
            )
        }
        return out
    }

    private fun parseRecommendItems(json: String, category: StandardCategory, referer: String): List<CollectionEntry> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<CollectionEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("type").let { it != "movie" && it != "tv" }) continue
            val rawTitle = item.optString("title").trim()
            if (rawTitle.isEmpty()) continue
            val nullReason = item.optString("null_rating_reason").trim()
            if (nullReason.contains("尚未上映") || nullReason.contains("尚未播出")) continue
            val year = item.optString("year").trim()
            val epInfo = item.optString("episodes_info").trim()
            if (PanFilter.isTrailerOrNoiseItem(rawTitle, epInfo, "", year)) continue

            val coverUrl = item.optJSONObject("pic")?.optString("large")?.trim().orEmpty()
                .ifEmpty { item.optJSONObject("pic")?.optString("normal")?.trim().orEmpty() }
                .ifEmpty { item.optJSONObject("cover")?.optString("url")?.trim().orEmpty() }
            val picWithRef = if (coverUrl.startsWith("http", true)) "$coverUrl@Referer=$referer" else ""
            val ratingVal = item.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
            val subtitle = item.optString("card_subtitle").trim()
            val parts = subtitle.split("/").map { it.trim() }.filter { it.isNotEmpty() }
            val hasYear = parts.firstOrNull()?.matches(Regex("^(19|20)\\d{2}$")) == true
            val off = if (hasYear) 1 else 0
            val finalYear = year.ifEmpty { if (hasYear) parts[0] else "" }
            val area = parts.getOrNull(off).orEmpty()
            val rawGenre = parts.getOrNull(off + 1).orEmpty()
            val genre = sanitizeDoubanGenre(rawGenre, category)
            val director = if (genre.isEmpty() && rawGenre.isNotEmpty()) rawGenre else parts.getOrNull(off + 2).orEmpty()
            val cast = if (genre.isEmpty() && rawGenre.isNotEmpty()) parts.getOrNull(off + 2).orEmpty() else parts.getOrNull(off + 3).orEmpty()
            val sid = item.optString("id").trim()
            val sType = item.optString("type").trim().ifEmpty { if (category == StandardCategory.MOVIE) "movie" else "tv" }

            val keyTitle = if (category == StandardCategory.MOVIE) rawTitle else WorkNormalizer.parse(rawTitle).baseTitle
            val cKey = WorkNormalizer.buildCanonicalKey(keyTitle)
            out.add(
                CollectionEntry(
                    work = CanonicalWork(
                        canonicalKey = cKey,
                        displayTitle = keyTitle,
                        pic = picWithRef,
                        year = finalYear,
                        area = area,
                        genre = genre,
                        rating = if (ratingVal in 0.5f..10.0f) ratingVal else 0f,
                        director = director,
                        cast = cast,
                        remarks = epInfo,
                        categoryHint = category,
                        variants = emptyList()
                    ),
                    subjectId = sid,
                    subjectType = sType
                )
            )
        }
        return out
    }

    private fun parseSearchSubjectMeta(json: String, targetKey: String): DoubanMeta? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val items = root.optJSONObject("subjects")?.optJSONArray("items") ?: return null
        var bestMatch: DoubanMeta? = null
        for (i in 0 until items.length()) {
            val target = items.optJSONObject(i)?.optJSONObject("target") ?: continue
            val tTitle = target.optString("title").trim()
            if (tTitle.isEmpty()) continue
            val tKey = WorkNormalizer.buildCanonicalKey(WorkNormalizer.parse(tTitle).baseTitle)
            if (tKey != targetKey && !tKey.startsWith(targetKey) && !targetKey.startsWith(tKey)) continue

            val ratingVal = target.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
            val score = if (ratingVal in 0.5f..10.0f) ratingVal else 0f
            val year = target.optString("year").trim()
            val subtitle = target.optString("card_subtitle").trim()
            val parts = subtitle.split("/").map { it.trim() }.filter { it.isNotEmpty() }
            val hasYear = parts.firstOrNull()?.matches(Regex("^(19|20)\\d{2}$")) == true
            val off = if (hasYear) 1 else 0
            val candidate = DoubanMeta(
                rating = score,
                year = year.ifEmpty { if (hasYear) parts[0] else "" },
                area = parts.getOrNull(off).orEmpty(),
                genre = parts.getOrNull(off + 1).orEmpty(),
                director = parts.getOrNull(off + 2).orEmpty(),
                cast = parts.getOrNull(off + 3).orEmpty(),
                subjectId = target.optString("id").trim(),
                subjectType = target.optString("type").trim().ifEmpty { "movie" }
            )
            if (bestMatch == null || candidate.rating > bestMatch.rating) {
                bestMatch = candidate
            }
        }
        return bestMatch
    }

    private data class CollectionEntry(
        val work: CanonicalWork,
        val subjectId: String,
        val subjectType: String
    )

    private fun parseCollection(json: String, category: StandardCategory, referer: String): List<CollectionEntry> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("subject_collection_items") ?: return emptyList()
        val list = ArrayList<CollectionEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawTitle = item.optString("title").trim()
            if (rawTitle.isEmpty()) continue

            // Filter unreleased / coming-soon / trailer entries from Douban trending lists
            val nullReason = item.optString("null_rating_reason").trim()
            if (nullReason.contains("尚未上映") || nullReason.contains("尚未播出")) continue

            val coverUrl = item.optJSONObject("cover")?.optString("url")?.trim().orEmpty()
                .ifEmpty { item.optJSONObject("pic")?.optString("large")?.trim().orEmpty() }
                .ifEmpty { item.optJSONObject("pic")?.optString("normal")?.trim().orEmpty() }
            val picWithReferer = if (coverUrl.startsWith("http", true)) {
                "$coverUrl@Referer=$referer"
            } else {
                ""
            }

            val ratingVal = item.optJSONObject("rating")?.optDouble("value", 0.0)?.toFloat() ?: 0f
            val subtitle = item.optString("card_subtitle").trim()
            val parts = subtitle.split("/").map { it.trim() }.filter { it.isNotEmpty() }
            val hasLeadingYear = parts.firstOrNull()?.matches(Regex("^(19|20)\\d{2}$")) == true
            val offset = if (hasLeadingYear) 1 else 0
            val year = item.optString("year").trim().ifEmpty {
                if (hasLeadingYear) parts[0] else ""
            }
            val epInfo = item.optString("episodes_info").trim()
            if (PanFilter.isTrailerOrNoiseItem(rawTitle, epInfo, "", year)) continue

            val area = parts.getOrNull(offset).orEmpty()
            val rawGenre = parts.getOrNull(offset + 1).orEmpty()
            val genre = sanitizeDoubanGenre(rawGenre, category)
            val director = if (genre.isEmpty() && rawGenre.isNotEmpty()) rawGenre else parts.getOrNull(offset + 2).orEmpty()
            val cast = if (genre.isEmpty() && rawGenre.isNotEmpty()) parts.getOrNull(offset + 2).orEmpty() else parts.getOrNull(offset + 3).orEmpty()

            val comment = item.optString("comment").trim().ifEmpty { item.optString("description").trim() }
            val parsed = WorkNormalizer.parse(rawTitle)
            val sid = item.optString("id").trim()
            val sType = item.optString("type").trim().ifEmpty {
                if (category == StandardCategory.MOVIE) "movie" else "tv"
            }

            list.add(
                CollectionEntry(
                    work = CanonicalWork(
                        canonicalKey = parsed.canonicalKey,
                        displayTitle = parsed.baseTitle,
                        pic = picWithReferer,
                        year = year,
                        area = area,
                        genre = genre,
                        rating = if (ratingVal in 0.5f..10.0f) ratingVal else 0f,
                        director = director,
                        cast = cast,
                        synopsis = comment,
                        remarks = epInfo,
                        categoryHint = category,
                        variants = emptyList()
                    ),
                    subjectId = sid,
                    subjectType = sType
                )
            )
        }
        return list
    }

    private val KNOWN_GENRE_TOKENS = listOf(
        "剧情", "喜剧", "爱情", "动作", "科幻", "动画", "悬疑", "惊悚", "恐怖", "犯罪",
        "奇幻", "冒险", "武侠", "古装", "历史", "战争", "家庭", "传记", "音乐", "歌舞",
        "纪录", "真人秀", "脱口秀", "运动", "灾难", "西部", "短片", "短剧", "儿童", "情色", "同性"
    )

    private fun sanitizeDoubanGenre(raw: String, category: StandardCategory?): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val tokens = clean.split(Regex("[\\s/,、]+")).filter { t ->
            KNOWN_GENRE_TOKENS.any { k -> t.contains(k) }
        }
        return if (tokens.isNotEmpty()) {
            tokens.joinToString(" ")
        } else {
            category?.label.orEmpty()
        }
    }

    private fun loadMetaCacheFromDisk() {
        val raw = prefs?.getString(KEY_META_MAP, null) ?: return
        try {
            val obj = JSONObject(raw)
            val now = System.currentTimeMillis()
            obj.keys().forEach { k ->
                val o = obj.optJSONObject(k) ?: return@forEach
                val ts = o.optLong("ts", 0L)
                if (now - ts < META_TTL_MS) {
                    metaCache[k] = DoubanMeta(
                        rating = o.optDouble("r", 0.0).toFloat(),
                        year = o.optString("y"),
                        area = o.optString("a"),
                        genre = o.optString("g"),
                        duration = o.optString("dur"),
                        director = o.optString("d"),
                        cast = o.optString("c"),
                        intro = o.optString("i"),
                        aka = o.optString("aka").split("|").filter { it.isNotBlank() },
                        subjectId = o.optString("sid"),
                        subjectType = o.optString("st", "movie"),
                        isUnreleased = o.optBoolean("unrel", false),
                        updatedAt = ts
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    @Volatile
    private var lastPersistMs = 0L

    fun getAllCachedTitles(): List<String> {
        val titles = LinkedHashSet<String>()
        for (entry in cache.values) {
            for (w in entry.items) {
                if (w.displayTitle.isNotBlank()) titles.add(w.displayTitle)
            }
        }
        return titles.toList()
    }

    /**
     * Fetches a director/actor's Douban filmography works for [com.glint.tv.ui.person.PersonActivity].
     */
    suspend fun fetchPersonWorks(personName: String, limit: Int = 24): List<CanonicalWork> = withContext(Dispatchers.IO) {
        val clean = personName.trim()
        if (clean.length < 2) return@withContext emptyList()
        val cacheKey = "person_$clean"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.timestamp < CACHE_TTL_MS && entry.items.isNotEmpty()) {
                return@withContext entry.items
            }
        }
        val fromSubjects = searchSubjects(clean, limit)
        // Also fold in any locally cached works whose director/cast mentions this person
        val combined = LinkedHashMap<String, CanonicalWork>()
        for (w in fromSubjects) {
            combined[w.canonicalKey] = w
        }
        for (entry in cache.values) {
            for (w in entry.items) {
                if (!combined.containsKey(w.canonicalKey) &&
                    (w.director.contains(clean, ignoreCase = true) || w.cast.contains(clean, ignoreCase = true))
                ) {
                    combined[w.canonicalKey] = w
                }
            }
        }
        val result = combined.values.take(limit)
        if (result.isNotEmpty()) {
            cache[cacheKey] = CacheEntry(System.currentTimeMillis(), result)
        }
        result
    }

    @Synchronized
    private fun persistMetaCacheAsync() {
        val sp = prefs ?: return
        val now = System.currentTimeMillis()
        // Debounce SharedPreferences serialization to avoid eMMC ANR churn on Android TV
        if (now - lastPersistMs < 5_000L && metaCache.size < 520) return
        lastPersistMs = now
        // Trim unbounded in-memory caches for 32-bit RAM safety
        if (metaCache.size > 600) {
            val dropKeys = metaCache.entries.sortedBy { it.value.updatedAt }.take(metaCache.size - 500).map { it.key }
            dropKeys.forEach { metaCache.remove(it) }
        }
        if (cache.size > 80) {
            val dropKeys = cache.entries.sortedBy { it.value.timestamp }.take(cache.size - 50).map { it.key }
            dropKeys.forEach { cache.remove(it) }
        }
        if (similarCache.size > 120) {
            similarCache.keys.take(40).forEach { similarCache.remove(it) }
        }
        try {
            val entries = metaCache.entries.sortedByDescending { it.value.updatedAt }.take(500)
            val obj = JSONObject()
            for ((k, v) in entries) {
                obj.put(k, JSONObject().apply {
                    put("r", v.rating.toDouble())
                    put("y", v.year)
                    put("a", v.area)
                    put("g", v.genre)
                    if (v.duration.isNotBlank()) put("dur", v.duration)
                    put("d", v.director)
                    put("c", v.cast)
                    if (v.intro.isNotBlank()) put("i", v.intro.take(240))
                    if (v.aka.isNotEmpty()) put("aka", v.aka.joinToString("|"))
                    if (v.subjectId.isNotBlank()) put("sid", v.subjectId)
                    if (v.subjectType.isNotBlank()) put("st", v.subjectType)
                    if (v.isUnreleased) put("unrel", true)
                    put("ts", v.updatedAt)
                })
            }
            sp.edit().putString(KEY_META_MAP, obj.toString()).apply()
        } catch (_: Throwable) {
        }
    }
}
