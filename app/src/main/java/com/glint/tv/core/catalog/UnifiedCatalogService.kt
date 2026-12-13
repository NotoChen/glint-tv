package com.glint.tv.core.catalog

import android.util.Log
import com.glint.tv.core.config.MultiRepoManager
import com.glint.tv.core.health.ProbeProgress
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.merge.WorkAggregator
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.RawCategory
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.model.SpeedTier
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.core.model.VodItem
import com.glint.tv.core.spider.SpiderEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class SpotlightPick(
    val work: CanonicalWork,
    val reason: String
)

data class HomeFeed(
    val spotlight: List<SpotlightPick> = emptyList(),
    val swimlanes: Map<StandardCategory, List<CanonicalWork>> = emptyMap(),
    val sourcesQueried: Int = 0
)

/**
 * Source-less unified catalog aggregation engine:
 * - Maps diverse per-site category names into 5 standard categories (电影/剧集/综艺/动漫/短剧).
 * - Aggregates Home swimlanes & Category grids across the fastest healthy sites from ALL enabled repos.
 * - Streams concurrent cross-repo search results folded into CanonicalWorks in real time.
 * - Runs bounded background source speedtests without stalling.
 */
class UnifiedCatalogService(
    private val repoManager: MultiRepoManager,
    private val spiderEngine: SpiderEngine,
    private val healthEngine: SourceHealthEngine
) {

    companion object {
        private const val TAG = "UnifiedCatalog"
    }

    private val categoryMapCache = ConcurrentHashMap<String, Map<StandardCategory, List<RawCategory>>>()

    fun clearCache() {
        categoryMapCache.clear()
        spiderEngine.clearCaches()
    }

    fun classifyCategoryName(rawName: String): StandardCategory? {
        val n = rawName.trim()
        if (n.isEmpty()) return null
        // Exclude adult / non-video / live / trailer / commentary categories
        if (n.contains("伦理") || n.contains("福利") || n.contains("午夜") || n.contains("直播") || n.contains("体育")
            || n.contains("解说") || n.contains("预告") || n.contains("花絮") || n.contains("片花")
            || n.contains("速看") || n.contains("影评") || n.contains("混剪") || n.contains("剪辑")
            || n.contains("说电影") || n.contains("讲电影") || n.contains("吐槽")
        ) {
            return null
        }
        return when {
            n.contains("短剧") || n.contains("爽剧") || n.contains("微剧") || n.contains("霸总") || n.contains("战神") -> StandardCategory.SHORT_DRAMA
            n.contains("动漫") || n.contains("动画") || n.contains("番剧") || n.contains("国漫") || n.contains("日漫") || n.contains("少儿") -> StandardCategory.ANIME
            n.contains("综艺") || n.contains("真人秀") || n.contains("脱口秀") || n.contains("晚会") -> StandardCategory.VARIETY
            n.contains("电影") || n.contains("影片") || n.endsWith("片") && !n.contains("纪录片") -> StandardCategory.MOVIE
            n.contains("剧集") || n.contains("连续剧") || n.contains("电视") || n.contains("国产剧")
                || n.contains("大陆剧") || n.contains("港剧") || n.contains("台剧") || n.contains("韩剧")
                || n.contains("美剧") || n.contains("日剧") || n.contains("泰剧") || n.contains("欧美剧")
                || n.contains("海外剧") || n.contains("陆剧") || n.contains("纪录") -> StandardCategory.SERIES
            else -> null
        }
    }

    private suspend fun ensureSiteCategoryMap(site: SiteConfig): Map<StandardCategory, List<RawCategory>> {
        categoryMapCache[site.key]?.let { return it }
        val home = spiderEngine.fetchHome(site, timeoutMs = 6500L) ?: return emptyMap()
        val mapped = HashMap<StandardCategory, MutableList<RawCategory>>()
        for (cat in home.categories) {
            val std = classifyCategoryName(cat.typeName) ?: continue
            mapped.getOrPut(std) { mutableListOf() }.add(cat)
        }
        categoryMapCache[site.key] = mapped
        return mapped
    }

    /**
     * Streams the unified Home feed progressively:
     * 1) Phase 1 (<1s): Fetches live 2025/2026 trending & high-rated Movies/Series/Anime/Variety
     *    via DoubanHotService (real ratings, years, crisp official posters) so Home is ALWAYS fresh & hot.
     * 2) Phase 2: Populates Short Drama from direct-play repos (newest-first) + falls back to direct-play
     *    repos (sorted newest-first) for any lane where Douban returned empty, while pre-warming site maps.
     */
    fun streamHomeFeed(): Flow<HomeFeed> = channelFlow {
        val allSites = healthEngine.sortSitesByHealth(repoManager.getAllUsableSites())
            .filter { healthEngine.getRecord(it.key).tier != SpeedTier.BROKEN }
        if (allSites.isEmpty()) {
            send(HomeFeed())
            return@channelFlow
        }

        val lock = Any()
        val swimlanes = LinkedHashMap<StandardCategory, List<CanonicalWork>>()
        var spotlight = emptyList<SpotlightPick>()

        fun buildSnapshot(): HomeFeed = synchronized(lock) {
            HomeFeed(
                spotlight = spotlight,
                swimlanes = LinkedHashMap(swimlanes),
                sourcesQueried = allSites.size
            )
        }

        fun rebuildSpotlight() {
            val picks = ArrayList<SpotlightPick>()
            val seen = HashSet<String>()
            fun addPick(work: CanonicalWork?, reason: String) {
                if (work == null || !work.pic.startsWith("http", true)) return
                if (seen.add(work.canonicalKey)) picks.add(SpotlightPick(work, reason))
            }

            val topMovies = swimlanes[StandardCategory.MOVIE].orEmpty()
                .sortedWith(compareByDescending<CanonicalWork> { it.rating }.thenByDescending { it.yearNumeric })
            val hotSeries = swimlanes[StandardCategory.SERIES].orEmpty()
            val ratedSeries = hotSeries.sortedWith(compareByDescending<CanonicalWork> { it.rating }.thenByDescending { it.yearNumeric })
            val topVariety = swimlanes[StandardCategory.VARIETY].orEmpty()
                .sortedWith(compareByDescending<CanonicalWork> { it.rating }.thenByDescending { it.yearNumeric })
            val topAnime = swimlanes[StandardCategory.ANIME].orEmpty()
                .sortedWith(compareByDescending<CanonicalWork> { it.rating }.thenByDescending { it.yearNumeric })

            addPick(topMovies.getOrNull(0), "高分新片")
            addPick(hotSeries.getOrNull(0), "热播新剧")
            addPick(topVariety.getOrNull(0), "口碑热综")
            addPick(topAnime.getOrNull(0), "高分新番")
            addPick(topMovies.getOrNull(1), "热映佳作")
            addPick(ratedSeries.firstOrNull { it.canonicalKey !in seen }, "高分热剧")

            if (picks.isNotEmpty()) spotlight = picks.take(6)
        }

        // Phase 1: Live Douban hot collections in parallel (~200-500ms)
        val doubanCats = listOf(
            StandardCategory.MOVIE,
            StandardCategory.SERIES,
            StandardCategory.ANIME,
            StandardCategory.VARIETY
        )
        val doubanJobs = doubanCats.map { stdCat ->
            launch(Dispatchers.IO) {
                val hotList = DoubanHotService.fetchTrending(stdCat, count = 24)
                if (hotList.isNotEmpty()) {
                    synchronized(lock) {
                        swimlanes[stdCat] = hotList
                        rebuildSpotlight()
                    }
                    trySend(buildSnapshot())
                }
            }
        }
        doubanJobs.forEach { it.join() }

        // Phase 2: Warm top direct-play sites & populate Short Drama + any missing lanes (sorted newest-first!)
        val topSites = pickBalancedTopSites(allSites, maxCount = 5)
        val warmJobs = topSites.map { site ->
            launch(Dispatchers.IO) {
                ensureSiteCategoryMap(site)
            }
        }
        warmJobs.forEach { it.join() }

        val missingOrShort = StandardCategory.CONTENT_CATEGORIES.filter { cat ->
            cat == StandardCategory.SHORT_DRAMA || synchronized(lock) { swimlanes[cat].isNullOrEmpty() }
        }
        val fallbackJobs = missingOrShort.map { stdCat ->
            launch(Dispatchers.IO) {
                val items = fetchCategoryRawItems(stdCat, page = 1, area = "", year = "", maxSites = 2)
                val works = sortFreshAndHot(
                    WorkAggregator.aggregate(
                        items = items,
                        latencyProvider = { healthEngine.getLatencyMs(it) },
                        categoryHint = stdCat
                    )
                ).take(24)
                if (works.isNotEmpty()) {
                    synchronized(lock) {
                        swimlanes[stdCat] = works
                        if (spotlight.isEmpty()) rebuildSpotlight()
                        if (spotlight.isEmpty()) {
                            spotlight = works.filter { it.pic.startsWith("http", true) }
                                .take(5)
                                .map { SpotlightPick(it, "热门直连") }
                        }
                    }
                    trySend(buildSnapshot())
                }
            }
        }
        fallbackJobs.forEach { it.join() }
        send(buildSnapshot())
    }

    /**
     * Loads the next horizontal batch for a Home swimlane when the user scrolls right past the initial 24 items.
     */
    suspend fun fetchMoreHomeLane(
        category: StandardCategory,
        currentCount: Int,
        nextPage: Int
    ): List<CanonicalWork> = withContext(Dispatchers.IO) {
        if (category != StandardCategory.SHORT_DRAMA) {
            val moreDouban = DoubanHotService.fetchTrending(category, count = 24, start = currentCount)
            if (moreDouban.isNotEmpty()) return@withContext moreDouban
        }
        val raw = fetchCategoryRawItems(category, page = nextPage, area = "", year = "", maxSites = 2)
        sortFreshAndHot(
            WorkAggregator.aggregate(
                items = raw,
                latencyProvider = { healthEngine.getLatencyMs(it) },
                categoryHint = category
            )
        ).take(24)
    }

    /**
     * Streams a unified category page progressively:
     * - On page 1 (Movies/Series/Variety/Anime), emits cached/live Douban trending works immediately (<50ms)
     *   so tabs NEVER stall on a spinner waiting for slow spiders!
     * - Then streams direct-play repo results incrementally as fast sites respond (including Short Drama).
     */
    fun streamCategoryPage(
        category: StandardCategory,
        page: Int,
        area: String = "",
        genre: String = "",
        year: String = "",
        sort: String = ""
    ): Flow<List<CanonicalWork>> = channelFlow {
        val lock = Any()
        var trendingHead: List<CanonicalWork> = emptyList()
        val accumulatedRaw = ArrayList<VodItem>()

        fun buildCurrentList(): List<CanonicalWork> {
            val directWorks = sortFreshAndHot(
                WorkAggregator.aggregate(
                    items = synchronized(lock) { accumulatedRaw.toList() },
                    latencyProvider = { healthEngine.getLatencyMs(it) },
                    categoryHint = category
                )
            )
            val directByKey = directWorks.associateBy { it.canonicalKey }
            val mergedList = ArrayList<CanonicalWork>(trendingHead.size + 8)
            val seenKeys = HashSet<String>()
            val isDirectCatalogMode = (sort == "直连片库" || sort == "多源优先" || category == StandardCategory.SHORT_DRAMA)

            for (hot in trendingHead) {
                seenKeys.add(hot.canonicalKey)
                val matchedDirect = directByKey[hot.canonicalKey]
                mergedList.add(
                    if (matchedDirect != null) {
                        hot.copy(
                            variants = matchedDirect.variants,
                            duration = hot.duration.ifBlank { matchedDirect.duration },
                            remarks = hot.remarks.ifBlank { matchedDirect.remarks }
                        )
                    } else {
                        hot
                    }
                )
            }
            if (isDirectCatalogMode || trendingHead.isEmpty()) {
                for (dw in directWorks) {
                    if (seenKeys.add(dw.canonicalKey)) mergedList.add(dw)
                }
            }
            // When Douban already delivered a curated trending/discover page, keep the grid 100% clean
            // (spider results above already attached direct-play sources without injecting uncurated/NSFW extras).

            val hasActiveFilter = (area.isNotBlank() && area != "全部")
                || (genre.isNotBlank() && genre != "全部")
                || (year.isNotBlank() && year != "全部")

            var works: List<CanonicalWork> = mergedList
            if (area.isNotBlank() && area != "全部") {
                val areaAliases = when (area) {
                    "大陆" -> listOf("大陆", "内地", "中国", "国产")
                    "香港" -> listOf("香港", "港剧", "港片")
                    "台湾" -> listOf("台湾", "台剧")
                    else -> listOf(area)
                }
                works = works.filter { w ->
                    areaAliases.any { alias ->
                        w.area.contains(alias, true) || w.variants.any { v -> v.sources.any { it.area.contains(alias, true) } }
                    }
                }
            }
            if (genre.isNotBlank() && genre != "全部") {
                works = works.filter { w ->
                    w.genre.contains(genre, true) || w.displayTitle.contains(genre, true)
                }
            }
            if (year.isNotBlank() && year != "全部") {
                works = works.filter { w ->
                    w.year.contains(year, true) || w.variants.any { v -> v.sources.any { it.year.contains(year, true) } }
                }
            }
            // If Douban already returned verified multi-filtered hits, never wipe them if card_subtitle omitted a tag
            if (hasActiveFilter && works.isEmpty() && trendingHead.isNotEmpty()) {
                works = trendingHead
            }
            return when (sort) {
                "高分优先", "高分经典" -> works.sortedWith(compareByDescending<CanonicalWork> { it.rating }.thenByDescending { it.yearNumeric })
                "最新优先" -> works.sortedWith(compareByDescending<CanonicalWork> { it.yearNumeric }.thenByDescending { it.rating })
                "多源优先", "直连片库" -> works.sortedWith(compareByDescending<CanonicalWork> { it.yearNumeric }.thenByDescending { it.totalSources })
                else -> works
            }
        }

        // Step 1: Full-library Douban multi-filter OR paginated trending list
        val useDoubanFilter = (area.isNotBlank() && area != "全部")
            || (genre.isNotBlank() && genre != "全部")
            || (year.isNotBlank() && year != "全部")
            || (sort.isNotBlank() && sort != "热门最新" && sort != "多源优先" && sort != "直连片库")
        if (category != StandardCategory.SHORT_DRAMA && sort != "直连片库") {
            val startOffset = ((page - 1).coerceAtLeast(0)) * 24
            trendingHead = if (useDoubanFilter) {
                DoubanHotService.fetchFilteredDiscover(
                    category = category,
                    area = area,
                    genre = genre,
                    year = year,
                    sort = sort,
                    start = startOffset,
                    count = 24
                )
            } else {
                DoubanHotService.fetchTrending(category, count = 24, start = startOffset)
            }
            if (trendingHead.isNotEmpty()) {
                trySend(buildCurrentList())
            }
        }

        // Step 2: Stream direct-play sites concurrently to attach live sources (or full catalog for Short Drama / Direct mode)
        val allSites = healthEngine.sortSitesByHealth(repoManager.getAllUsableSites())
            .filter { healthEngine.getRecord(it.key).tier != SpeedTier.BROKEN }
        val mappedCandidates = allSites.filter { site ->
            categoryMapCache[site.key]?.get(category)?.isNotEmpty() == true
        }
        val unmappedCandidates = allSites.filter { !categoryMapCache.containsKey(it.key) }
        val candidates = pickBalancedTopSites(mappedCandidates + unmappedCandidates, maxCount = 8)
        val filterMap = LinkedHashMap<String, String>().apply {
            if (area.isNotBlank() && area != "全部") put("area", area)
            if (year.isNotBlank() && year != "全部") put("year", year)
        }

        val hitCount = AtomicInteger(0)
        val jobs = candidates.map { site ->
            launch(Dispatchers.IO) {
                if (hitCount.get() >= 4) return@launch
                val catMap = ensureSiteCategoryMap(site)
                val matchingCats = catMap[category].orEmpty()
                if (matchingCats.isEmpty()) return@launch
                val bestCat = matchingCats.firstOrNull { it.typeName == category.label || it.typeName.length <= 3 }
                    ?: matchingCats.first()
                val items = spiderEngine.fetchCategory(site, bestCat.typeId, page, filterMap, timeoutMs = 5500L)
                if (items.isNotEmpty()) {
                    synchronized(lock) { accumulatedRaw.addAll(items) }
                    hitCount.incrementAndGet()
                    trySend(buildCurrentList())
                }
            }
        }
        jobs.forEach { it.join() }
        send(buildCurrentList())
    }

    private fun sortFreshAndHot(works: List<CanonicalWork>): List<CanonicalWork> {
        return works.sortedWith(
            compareByDescending<CanonicalWork> { it.yearNumeric }
                .thenByDescending { it.totalSources }
                .thenByDescending { it.rating }
        )
    }

    private suspend fun fetchCategoryRawItems(
        category: StandardCategory,
        page: Int,
        area: String,
        year: String,
        maxSites: Int
    ): List<VodItem> = coroutineScope {
        val allSites = healthEngine.sortSitesByHealth(repoManager.getAllUsableSites())
            .filter { healthEngine.getRecord(it.key).tier != SpeedTier.BROKEN }

        // Prefer sites that already have a cached category mapping for this standard category
        val mappedCandidates = allSites.filter { site ->
            categoryMapCache[site.key]?.get(category)?.isNotEmpty() == true
        }
        val unmappedCandidates = allSites.filter { !categoryMapCache.containsKey(it.key) }

        val candidates = pickBalancedTopSites(mappedCandidates + unmappedCandidates, maxCount = maxSites + 2)
        val semaphore = Semaphore(4)
        val filterMap = LinkedHashMap<String, String>().apply {
            if (area.isNotBlank() && area != "全部") put("area", area)
            if (year.isNotBlank() && year != "全部") put("year", year)
        }

        val collected = mutableListOf<VodItem>()
        var hitSites = 0

        val results = candidates.map { site ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val catMap = ensureSiteCategoryMap(site)
                    val matchingCats = catMap[category].orEmpty()
                    if (matchingCats.isEmpty()) return@withPermit emptyList<VodItem>()
                    // Pick the primary matching category (e.g. "电影" / "剧集" rather than overly narrow sub-genre)
                    val bestCat = matchingCats.firstOrNull { it.typeName == category.label || it.typeName.length <= 3 }
                        ?: matchingCats.first()
                    spiderEngine.fetchCategory(site, bestCat.typeId, page, filterMap, timeoutMs = 8000L)
                }
            }
        }.awaitAll()

        for (list in results) {
            if (list.isNotEmpty()) {
                collected.addAll(list)
                hitSites++
                if (hitSites >= maxSites) break
            }
        }
        collected
    }

    /**
     * Streams live folded CanonicalWork search results across all searchable sites from all enabled repos.
     */
    fun searchStream(keyword: String): Flow<List<CanonicalWork>> = channelFlow {
        val query = keyword.trim()
        if (query.isEmpty()) {
            send(emptyList())
            return@channelFlow
        }

        val sites = healthEngine.sortSitesByHealth(
            repoManager.getAllUsableSites().filter { it.searchable }
        ).filter { healthEngine.getRecord(it.key).tier != SpeedTier.BROKEN }

        val targetSites = pickBalancedTopSites(sites, maxCount = 42)
        if (targetSites.isEmpty()) {
            send(emptyList())
            return@channelFlow
        }

        val accumulated = ArrayList<VodItem>()
        val lock = Any()
        val semaphore = Semaphore(10)

        val jobs = targetSites.map { site ->
            launch(Dispatchers.IO) {
                semaphore.withPermit {
                    val hits = spiderEngine.search(site, query, timeoutMs = 6000L)
                    if (hits.isNotEmpty()) {
                        val snapshot = synchronized(lock) {
                            accumulated.addAll(hits)
                            accumulated.toList()
                        }
                        val folded = SearchRelevanceEngine.scoreAndRank(
                            rawQuery = query,
                            works = WorkAggregator.aggregate(
                                items = snapshot,
                                latencyProvider = { healthEngine.getLatencyMs(it) }
                            )
                        ).map { it.work }
                        trySend(folded)
                    }
                }
            }
        }
        jobs.forEach { it.join() }
        // Emit final snapshot even if zero hits
        val finalSnapshot = synchronized(lock) { accumulated.toList() }
        if (finalSnapshot.isEmpty()) send(emptyList())
    }

    /**
     * Runs a bounded concurrent health & latency probe across all usable sites.
     */
    suspend fun runSpeedTestAll() = withContext(Dispatchers.IO) {
        val sites = repoManager.getAllUsableSites()
        if (sites.isEmpty()) {
            healthEngine.updateProbeProgress(ProbeProgress(running = false))
            return@withContext
        }
        val completed = AtomicInteger(0)
        val total = sites.size
        healthEngine.updateProbeProgress(ProbeProgress(running = true, total = total, completed = 0))

        val semaphore = Semaphore(6)
        coroutineScope {
            sites.map { site ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        spiderEngine.fetchHome(site, timeoutMs = 5000L)
                        val done = completed.incrementAndGet()
                        val (fast, usable, broken) = healthEngine.summaryStats(sites.map { it.key })
                        healthEngine.updateProbeProgress(
                            ProbeProgress(
                                running = done < total,
                                total = total,
                                completed = done,
                                fastCount = fast,
                                usableCount = usable,
                                brokenCount = broken
                            )
                        )
                    }
                }
            }.awaitAll()
        }
        healthEngine.persist()
        val (fast, usable, broken) = healthEngine.summaryStats(sites.map { it.key })
        healthEngine.updateProbeProgress(
            ProbeProgress(
                running = false,
                total = total,
                completed = total,
                fastCount = fast,
                usableCount = usable,
                brokenCount = broken
            )
        )
        Log.i(TAG, "SpeedTest finished: total=$total fast=$fast usable=$usable broken=$broken")
    }

    private fun pickBalancedTopSites(sortedSites: List<SiteConfig>, maxCount: Int): List<SiteConfig> {
        // Deprioritize niche single-region sites (e.g. 粤迷/韩迷) behind mainstream general sites on Home/Category
        val ranked = sortedSites.sortedBy { s ->
            val n = s.displayName
            val isNiche = n.contains("粤") || n.contains("港剧") || n.contains("韩迷") || n.contains("日剧") || n.contains("泰剧") || n.contains("少儿")
            val isMainstream = n.contains("瓜子") || n.contains("咕噜") || n.contains("光影") || n.contains("厂长") || n.contains("立播") || n.contains("苹果") || n.contains("糯米") || n.contains("素白") || n.contains("贱片") || n.contains("比特")
            when {
                isMainstream -> 0
                !isNiche -> 1
                else -> 2
            }
        }
        if (ranked.size <= maxCount) return ranked
        val byRepo = LinkedHashMap<String, ArrayDeque<SiteConfig>>()
        for (s in ranked) {
            byRepo.getOrPut(s.repoId) { ArrayDeque() }.addLast(s)
        }
        val picked = ArrayList<SiteConfig>(maxCount)
        while (picked.size < maxCount) {
            var addedAny = false
            for (queue in byRepo.values) {
                if (queue.isNotEmpty() && picked.size < maxCount) {
                    picked.add(queue.removeFirst())
                    addedAny = true
                }
            }
            if (!addedAny) break
        }
        return picked
    }
}
