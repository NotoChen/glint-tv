package com.glint.tv

import com.glint.tv.core.catalog.MatchTier
import com.glint.tv.core.catalog.SearchRelevanceEngine
import com.glint.tv.core.config.ConfigDecoder
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.merge.EpisodeMatcher
import com.glint.tv.core.merge.WorkAggregator
import com.glint.tv.core.merge.WorkNormalizer
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.PlayEpisode
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.model.SourceHealthRecord
import com.glint.tv.core.model.SpeedTier
import com.glint.tv.core.model.VodItem
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.spider.SpiderEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class CoreEngineTest {

    @Before
    fun setup() {
        val mem = mutableSetOf<String>()
        PanFilter.attachStore(object : PanFilter.LearnedStore {
            override fun load(): Set<String> = mem.toSet()
            override fun save(apis: Set<String>) {
                mem.clear(); mem.addAll(apis)
            }
        })
    }

    @Test
    fun panFilterBlocksAllPanAndUtilitySitesWhileKeepingDirectSites() {
        assertTrue(PanFilter.isPanOrUtilitySite("Wogg", "玩偶哥哥┃4K", "csp_WoggGuard", "", 3))
        assertTrue(PanFilter.isPanOrUtilitySite("Quark", "夸克搜片", "csp_Quark", "", 3))
        assertTrue(PanFilter.isPanOrUtilitySite("ManJu", "漫短剧", "csp_ManJuAiGuard", "", 3))
        assertTrue(PanFilter.isPanOrUtilitySite("Config", "配置┃中心", "csp_Config", "", 3))
        assertTrue(PanFilter.isPanOrUtilitySite("Live", "体育直播", "csp_DoubaoGuard", "", 3))

        // Direct non-pan sites MUST survive
        assertFalse(PanFilter.isPanOrUtilitySite("guazi", "瓜子影视", "csp_GuaziGuard", "", 3))
        assertFalse(PanFilter.isPanOrUtilitySite("libvio", "立播影视", "csp_Libvio", """{"siteUrl":"https://libvio.cc","cloud-drive":"foo"}""", 3))
        assertFalse(PanFilter.isPanOrUtilitySite("baidu_zy", "百度资源", "https://api.apibdzy.com/api.php/provide/vod/", "", 1))

        // Runtime auto-learning catches disguised pan sites
        assertTrue(PanFilter.isPanCookieErrorMsg("请先在配置中心扫码登录夸克网盘Cookie"))
        assertFalse(PanFilter.isPanCookieErrorMsg("视频加载超时，请重试"))
        assertTrue(PanFilter.markRuntimePanSite("csp_HiddenPanGuard"))
        assertTrue(PanFilter.isPanOrUtilitySite("hidden", "影院精选", "csp_HiddenPanGuard", "", 3))
        PanFilter.clearLearnedPanApis()
        assertFalse(PanFilter.isPanOrUtilitySite("hidden", "影院精选", "csp_HiddenPanGuard", "", 3))
    }

    @Test
    fun configDecoderHandlesChineseDomainAndJpegDisguiseAndComments() {
        assertEquals("http://www.xn--sss604efuw.cc/tv", ConfigDecoder.normalizeRepoUrl("http://www.饭太硬.cc/tv"))

        val rawJson = """
            // top comment
            {
              "spider": "./fan.txt;md5;1234",
              "sites": [{"key": "a", "api": "https://example.com/api"}] // inline comment
            }
        """.trimIndent()
        val disguised = "JFIF_FAKE_HEADER_AbCd1234**" + Base64.getEncoder().encodeToString(rawJson.toByteArray())
        val decoded = ConfigDecoder.decodeConfigPayload(disguised)
        val resolved = ConfigDecoder.resolveRelativePaths("http://www.xn--sss604efuw.cc/tv", decoded)
        assertTrue(resolved.contains("https://example.com/api"))
        assertTrue(resolved.contains("http://www.xn--sss604efuw.cc/fan.txt;md5;1234"))
        assertFalse(resolved.contains("// top comment"))
    }

    @Test
    fun workAggregatorMergesSameTitleMultiSeasonAndMultiLanguageAscending() {
        val items = listOf(
            VodItem("s1", "瓜子", "饭太", "id1", "庆余年 第二季 [4K]", pic = "http://img/2.jpg", remarks = "更新至36集"),
            VodItem("s2", "厂长", "二小", "id2", "庆余年2", pic = "http://img/2b.jpg", remarks = "全36集"),
            VodItem("s3", "立播", "饭太", "id3", "庆余年", pic = "http://img/1.jpg", remarks = "全46集"),
            VodItem("s4", "素白", "二小", "id4", "庆余年 第一季 粤语", pic = "http://img/1y.jpg", remarks = "全46集"),
            VodItem("s5", "瓜子", "饭太", "id5", "庆余年 Season 1 国语", pic = "http://img/1g.jpg", remarks = "全46集")
        )
        val latencies = mapOf("s1" to 420L, "s2" to 120L, "s3" to 300L, "s4" to 500L, "s5" to 250L)
        val works = WorkAggregator.aggregate(items, latencyProvider = { latencies[it] ?: -1L })

        assertEquals(1, works.size)
        val qyn = works.first()
        assertEquals("庆余年", qyn.displayTitle)
        assertEquals(2, qyn.seasonCount)
        assertEquals(5, qyn.totalSources)
        assertEquals("2季 · 5源", qyn.badgeText)

        // Variants sorted ascending: Season 1 variants first, Season 2 last
        assertEquals(1, qyn.variants.first().seasonNumber)
        assertEquals(2, qyn.variants.last().seasonNumber)

        // Season 2 sources sorted by fastest latency first (s2 120ms before s1 420ms)
        val s2Sources = qyn.variants.last().sources
        assertEquals(2, s2Sources.size)
        assertEquals("s2", s2Sources[0].siteKey)
        assertEquals("s1", s2Sources[1].siteKey)
    }

    @Test
    fun healthEngineRanksFastBeforeSlowAndBroken() {
        val engine = SourceHealthEngine(null)
        engine.recordApiSuccess("fast", 280L)
        engine.recordApiSuccess("mid", 1200L)
        engine.recordApiSuccess("slow", 3200L)
        repeat(3) { engine.recordFailure("dead") }

        assertEquals(SpeedTier.FAST, engine.getRecord("fast").tier)
        assertEquals(SpeedTier.MEDIUM, engine.getRecord("mid").tier)
        assertEquals(SpeedTier.SLOW, engine.getRecord("slow").tier)
        assertEquals(SpeedTier.BROKEN, engine.getRecord("dead").tier)

        val sites = listOf("dead", "slow", "mid", "fast").map {
            SiteConfig(it, it, it, it, "r1", "饭太", "饭太硬", 3, "csp_$it")
        }
        val sorted = engine.sortSitesByHealth(sites).map { it.key }
        assertEquals(listOf("fast", "mid", "slow", "dead"), sorted)

        // Circuit-breaker cooldown: BROKEN site checked >30 minutes ago recovers to UNKNOWN
        val staleDead = SourceHealthRecord(
            siteKey = "stale",
            consecutiveFailures = 4,
            failCount = 4,
            lastCheckedAt = System.currentTimeMillis() - 35L * 60L * 1000L
        )
        assertEquals(SpeedTier.UNKNOWN, staleDead.tier)
    }

    @Test
    fun m3u8AdFilterStripsDiscontinuityAdSliceAndRuleMatchedSegments() {
        val sb = StringBuilder()
        sb.appendLine("#EXTM3U")
        sb.appendLine("#EXT-X-VERSION:3")
        sb.appendLine("#EXT-X-TARGETDURATION:10")
        // 15 main segments (150s)
        for (i in 1..15) {
            sb.appendLine("#EXTINF:10.0,")
            sb.appendLine("seg_$i.ts")
        }
        // Injected gambling ad block after discontinuity on another host (20s)
        sb.appendLine("#EXT-X-DISCONTINUITY")
        sb.appendLine("#EXTINF:10.0,")
        sb.appendLine("https://ad-cdn.example.net/promo/ad1.ts")
        sb.appendLine("#EXTINF:10.0,")
        sb.appendLine("https://ad-cdn.example.net/promo/ad2.ts")
        sb.appendLine("#EXT-X-DISCONTINUITY")
        // Resume main movie segments + 1 explicit ad-rule segment
        sb.appendLine("#EXTINF:10.0,")
        sb.appendLine("seg_16.ts")
        sb.appendLine("#EXTINF:5.0,")
        sb.appendLine("https://bad-tracker.xyz/clip.ts")
        sb.appendLine("#EXT-X-ENDLIST")

        val (clean, removed) = M3u8AdFilterProxy.filterMediaPlaylist(
            content = sb.toString(),
            baseUrl = "https://video.maincdn.com/hls/movie1/index.m3u8",
            rules = setOf("bad-tracker.xyz")
        )
        assertEquals(3, removed)
        assertFalse(clean.contains("ad-cdn.example.net"))
        assertFalse(clean.contains("bad-tracker.xyz"))
        assertTrue(clean.contains("https://video.maincdn.com/hls/movie1/seg_1.ts"))
        assertTrue(clean.contains("https://video.maincdn.com/hls/movie1/seg_16.ts"))
    }

    @Test
    fun episodeMatcherAlignsCrossSourceEpisodesAccurately() {
        val sourceB = listOf(
            PlayEpisode(0, "第01集", "u1"),
            PlayEpisode(1, "第02集", "u2"),
            PlayEpisode(2, "第03集", "u3")
        )
        // Even if Source A had [预告, 第1集, 第2集] (index=2 is 第2集), Source B should match index 1 (第02集)!
        assertEquals(1, EpisodeMatcher.matchEpisodeIndex("第2集", 2, sourceB))
        assertEquals(2, EpisodeMatcher.matchEpisodeIndex("EP03", 0, sourceB))
        assertEquals(0, EpisodeMatcher.matchEpisodeIndex("HD1080P正片", 0, sourceB))
    }

    @Test
    fun searchRelevanceEngineRanksExactMatchFirstAndDemotesShortDramaClonesAndDropsGarbage() {
        val candidates = listOf(
            CanonicalWork("霸道总裁爱上我", "霸道总裁爱上我", "", genre = "短剧"),
            CanonicalWork("庆余年之帝王业", "庆余年之帝王业", "", genre = "古装仙侠"),
            CanonicalWork("庆余年之大赵逍遥王", "庆余年之大赵逍遥王", "", genre = "穿越年代"),
            CanonicalWork("庆余年特别", "庆余年特别版", "", genre = "国产剧"),
            CanonicalWork("庆余年", "庆余年", "", rating = 7.9f, genre = "国产剧")
        )
        val ranked = SearchRelevanceEngine.scoreAndRank("庆余年", candidates)
        // Completely unrelated spider fallback item is dropped
        assertFalse(ranked.any { it.work.displayTitle == "霸道总裁爱上我" })
        // Exact match ranks #1 with 100% EXACT
        assertEquals("庆余年", ranked.first().work.displayTitle)
        assertEquals(100, ranked.first().matchPercent)
        assertEquals(MatchTier.EXACT, ranked.first().tier)
        // Legit special ranks HIGH (>= 76%)
        val special = ranked.first { it.work.displayTitle == "庆余年特别版" }
        assertEquals(MatchTier.HIGH, special.tier)
        // Clickbait short-drama clones are flagged and demoted to PARTIAL (< 76%)
        val clone1 = ranked.first { it.work.displayTitle == "庆余年之帝王业" }
        assertTrue(clone1.isShortDramaClone)
        assertEquals(MatchTier.PARTIAL, clone1.tier)
        assertTrue(clone1.matchPercent < 60)
    }

    @Test
    fun trailerFilterBlocksTrailersTeasersAndFutureYearsWhilePreservingRealWorks() {
        // Standalone trailers, teasers, recaps, and future-year placeholders MUST be blocked
        assertTrue(PanFilter.isTrailerOrNoiseItem("流浪地球3 上", remarks = "预告", typeName = "科幻片", year = "2027"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("流浪地球3 上", remarks = "", typeName = "科幻片", year = "2027"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("庆余年 第三季 先导预告", remarks = "HD", typeName = "国产剧", year = "2026"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("哪吒之魔童闹海 终极预告片", remarks = "", typeName = "动画片", year = "2025"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("三体", remarks = "敬请期待", typeName = "科幻剧", year = "2026"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("某电影", remarks = "正片", typeName = "预告片", year = "2025"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("5分钟看完庆余年", remarks = "", typeName = "解说", year = "2025"))

        // Movie commentary / recap (电影解说) variants MUST all be blocked
        assertTrue(PanFilter.isPanOrUtilitySite("js", "电影解说┃合集", "csp_JieShuo", "", 3))
        assertTrue(PanFilter.isPanOrUtilitySite("sk", "宇哥讲电影", "csp_Sukan", "", 3))
        assertTrue(PanFilter.isPanPlayFlag("电影解说线路"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("《流浪地球》深度解说", remarks = "HD", typeName = "科幻片", year = "2023"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("十分钟带你看完庆余年全集", remarks = "", typeName = "国产剧", year = "2024"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("毒舌电影：流浪地球", remarks = "", typeName = "电影", year = "2023"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("黑球", remarks = "解说版", typeName = "电影", year = "2026"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("庆余年", remarks = "", typeName = "电影解说", year = "2024"))
        assertTrue(PanFilter.isTrailerOrNoiseItem("流浪地球高燃混剪", remarks = "", typeName = "电影", year = "2023"))
        assertTrue(PanFilter.isTrailerEpisodeName("全片解说"))
        assertTrue(PanFilter.isTrailerEpisodeName("3分钟速看"))

        // Real watchable movies, series, and legitimate titles MUST survive
        assertFalse(PanFilter.isTrailerOrNoiseItem("庆余年", remarks = "全46集", typeName = "国产剧", year = "2019"))
        assertFalse(PanFilter.isTrailerOrNoiseItem("流浪地球2", remarks = "HD国语", typeName = "科幻片", year = "2023"))
        assertFalse(PanFilter.isTrailerOrNoiseItem("金牌解说员", remarks = "HD国语", typeName = "喜剧片", year = "2024"))
        assertFalse(PanFilter.isTrailerOrNoiseItem("孤单又灿烂的神：鬼怪十周年特辑", remarks = "更新至1集", typeName = "综艺", year = "2026"))

        // Episode-level trailer stripping
        assertTrue(PanFilter.isTrailerEpisodeName("预告1"))
        assertTrue(PanFilter.isTrailerEpisodeName("先导片"))
        assertTrue(PanFilter.isTrailerEpisodeName("精彩花絮"))
        assertTrue(PanFilter.isTrailerEpisodeName("PV1"))
        assertTrue(PanFilter.isTrailerEpisodeName("第5集抢先看"))
        assertFalse(PanFilter.isTrailerEpisodeName("第1集"))
        assertFalse(PanFilter.isTrailerEpisodeName("HD正片"))
        assertFalse(PanFilter.isTrailerEpisodeName("十周年特辑"))
    }

    @Test
    fun durationSanitizerNormalizesAllCommonFormats() {
        assertEquals("146分钟", SpiderEngine.sanitizeDuration("146"))
        assertEquals("146分钟", SpiderEngine.sanitizeDuration("146分钟(戛纳电影节)"))
        assertEquals("146分钟", SpiderEngine.sanitizeDuration("02:26:10"))
        assertEquals("45分钟", SpiderEngine.sanitizeDuration("45:30"))
        assertEquals("125分钟", SpiderEngine.sanitizeDuration("125min"))
        assertEquals("120分钟", SpiderEngine.sanitizeDuration("7200"))
        assertEquals("", SpiderEngine.sanitizeDuration("0"))
        assertEquals("", SpiderEngine.sanitizeDuration(""))

        // CanonicalWork.shortDuration cleans parenthetical suffixes cleanly
        val work = CanonicalWork("k", "测试电影", "", duration = "146分钟(中国大陆)")
        assertEquals("146分钟", work.shortDuration)
    }

    @Test
    fun camQualityFilterAndChineseMetadataSanitizerWorkAccurately() {
        // CAM/TC/TS detection without false positives on normal English words
        assertTrue(PanFilter.isCamQuality("哪吒2", "TC抢先版"))
        assertTrue(PanFilter.isCamQuality("黑球", "HDTS中字"))
        assertTrue(PanFilter.isCamQuality("某电影 枪版", ""))
        assertFalse(PanFilter.isCamQuality("Watchmen", "HD1080P"))
        assertFalse(PanFilter.isCamQuality("Cats", "蓝光国语"))

        assertEquals("4K", PanFilter.extractQualityLabel("流浪地球2 [4K]", ""))
        assertEquals("蓝光", PanFilter.extractQualityLabel("流浪地球", "蓝光国语"))
        assertEquals("枪版", PanFilter.extractQualityLabel("新片", "TC清晰版"))
        assertTrue(PanFilter.qualityRank("A", "4K") < PanFilter.qualityRank("A", "TC"))

        // Garbage placeholder & ASCII pinyin replacement with Chinese Douban metadata
        assertTrue(PanFilter.isGarbageMetaText("内详"))
        assertTrue(PanFilter.isGarbageMetaText("暂无简介"))
        assertEquals("郭帆", PanFilter.preferCleanChineseText("Frant Gwo", "郭帆"))
        assertEquals("吴京 屈楚萧", PanFilter.preferCleanChineseText("ArkadySharogradsky/WuJing", "吴京 屈楚萧"))
        assertEquals("太阳即将毁灭，人类开启流浪地球计划。", PanFilter.preferCleanChineseText("内详", "太阳即将毁灭，人类开启流浪地球计划。"))

        // WorkAggregator strips CAM sources when HD exists, and hides pure-CAM works when filterCamEnabled=true
        PanFilter.filterCamEnabled = true
        val mixedItems = listOf(
            VodItem("s_cam", "枪源", "饭太", "c1", "测试新片", remarks = "TC抢先版"),
            VodItem("s_hd", "高清源", "二小", "h1", "测试新片", remarks = "1080P高清"),
            VodItem("s_only_cam", "纯枪源", "饭太", "c2", "纯偷拍片", remarks = "TS枪版")
        )
        val aggFiltered = WorkAggregator.aggregate(mixedItems, latencyProvider = { 200L })
        assertEquals(1, aggFiltered.size)
        assertEquals("测试新片", aggFiltered.first().displayTitle)
        assertEquals(1, aggFiltered.first().totalSources)
        assertEquals("s_hd", aggFiltered.first().primarySource?.siteKey)

        // When filterCamEnabled=false, pure-CAM works survive with isPureCam=true
        PanFilter.filterCamEnabled = false
        val aggUnfiltered = WorkAggregator.aggregate(mixedItems, latencyProvider = { 200L })
        assertEquals(2, aggUnfiltered.size)
        assertTrue(aggUnfiltered.first { it.displayTitle == "纯偷拍片" }.isPureCam)
        PanFilter.filterCamEnabled = true
    }

    @Test
    fun searchRelevanceEngineMatchesPersonDirectorAndCastWorksProperly() {
        val candidates = listOf(
            CanonicalWork("抓娃娃", "抓娃娃", "", rating = 7.1f, year = "2024", director = "闫非 彭大魔", cast = "沈腾 马丽"),
            CanonicalWork("夏洛特烦恼", "夏洛特烦恼", "", rating = 7.9f, year = "2015", director = "闫非 彭大魔", cast = "沈腾 马丽"),
            CanonicalWork("欢迎来龙餐馆", "欢迎来龙餐馆", "", rating = 8.7f, year = "2026", director = "文牧野", cast = "沈腾 蒋奇明"),
            CanonicalWork("人见人爱", "人见人爱", "", rating = 6.5f, year = "2014", director = "沈腾", cast = "沈腾 张子栋"),
            CanonicalWork("无关垃圾电影", "无关垃圾电影", "", rating = 5.0f, year = "2024", director = "张三", cast = "李四")
        )
        val ranked = SearchRelevanceEngine.scoreAndRank("沈腾", candidates, isPersonQuery = true)
        assertEquals(4, ranked.size)
        assertFalse(ranked.any { it.work.displayTitle == "无关垃圾电影" })
        // Ranked by rating descending for person queries: 8.7 -> 7.9 -> 7.1 -> 6.5
        assertEquals("欢迎来龙餐馆", ranked[0].work.displayTitle)
        assertEquals("参演作品", ranked[0].matchLabel)
        assertEquals("夏洛特烦恼", ranked[1].work.displayTitle)
        assertEquals("自导自演", ranked.first { it.work.displayTitle == "人见人爱" }.matchLabel)
    }
}
