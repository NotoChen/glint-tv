package com.glint.tv

import com.glint.tv.core.NavigationPayloadStore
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
import com.glint.tv.core.model.VodDetail
import com.glint.tv.core.model.VodItem
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.spider.SpiderEngine
import com.glint.tv.ui.player.WebSnifferHelper
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun canonicalKeyNormalizesChineseAndAsciiPunctuationWithoutJavaOnlyIcuSyntax() {
        assertEquals("庆余年第一季", WorkNormalizer.buildCanonicalKey("《庆余年》：第一季！"))
        assertEquals("庆余年", WorkNormalizer.parse("《庆余年》：第一季！").canonicalKey)
        assertEquals("流浪地球2hd2023", WorkNormalizer.buildCanonicalKey("流浪地球 2 - (HD) · 2023"))
        assertEquals("spidermannowayhome", WorkNormalizer.buildCanonicalKey("Spider-Man: No Way Home!"))
        // Ensure Chinese punctuation, brackets, colons and dashes are stripped identically across Android ICU & JVM
        assertEquals(
            WorkNormalizer.buildCanonicalKey("钢铁侠3"),
            WorkNormalizer.buildCanonicalKey("《钢铁侠·3》")
        )
    }

    @Test
    fun antiPanEngineBlocksProxyHandlersFlagsAndStandaloneLoginPrompts() {
        // Cloud-drive play flags (including UC, Ali, 189/139, push, pan-repo branded flags)
        assertTrue(PanFilter.isPanPlayFlag("UC4K"))
        assertTrue(PanFilter.isPanPlayFlag("UC原画"))
        assertTrue(PanFilter.isPanPlayFlag("优汐原画"))
        assertTrue(PanFilter.isPanPlayFlag("天翼189"))
        assertTrue(PanFilter.isPanPlayFlag("推送线路"))
        assertTrue(PanFilter.isPanPlayFlag("夸克线路"))
        assertFalse(PanFilter.isPanPlayFlag("蓝光直连1"))
        assertFalse(PanFilter.isPanPlayFlag("极速线路"))

        // Cloud-drive local proxy URLs & login-tip placeholder videos
        assertTrue(PanFilter.isPanPlayUrl("http://127.0.0.1:9978/proxy?do=quark&type=video&id=abc"))
        assertTrue(PanFilter.isPanPlayUrl("http://127.0.0.1:9978/proxy?do=wexuc&flag=uc"))
        assertTrue(PanFilter.isPanPlayUrl("push://https://pan.quark.cn/s/12345"))
        assertTrue(PanFilter.isPanPlayUrl("https://cdn.example.com/tishi/login.mp4"))
        assertTrue(PanFilter.isPanPlayUrl("https://cdn.example.com/quark.mp4?v=1"))
        assertFalse(PanFilter.isPanPlayUrl("https://cdn.example.com/hls/ironman/index.m3u8"))

        // Proxy params guard stops spider QR login dialog before execution
        assertTrue(PanFilter.isPanProxyParams(mapOf("do" to "quark", "type" to "video")))
        assertTrue(PanFilter.isPanProxyParams(mapOf("do" to "wexali")))
        assertTrue(PanFilter.isPanProxyParams(mapOf("do" to "custom", "type" to "qrcode")))
        assertFalse(PanFilter.isPanProxyParams(mapOf("do" to "hls", "url" to "https://cdn.example.com/a.m3u8")))

        // Standalone auth/QR error prompts
        assertTrue(PanFilter.isPanCookieErrorMsg("请扫码登录后再观看"))
        assertTrue(PanFilter.isPanCookieErrorMsg("请配置Cookie后重试"))
        assertTrue(PanFilter.isPanCookieErrorMsg("网盘未登录，请前往配置中心"))
        assertFalse(PanFilter.isPanCookieErrorMsg("线路繁忙，请稍后再试"))
    }

    @Test
    fun m3u8ProxyPreservesAes128KeyAndInjectsExplicitIvAfterAdRemoval() {
        val sb = StringBuilder()
        sb.appendLine("#EXTM3U")
        sb.appendLine("#EXT-X-VERSION:3")
        sb.appendLine("#EXT-X-MEDIA-SEQUENCE:10")
        sb.appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"")
        // Block 1: main stream (seq 10..29, 200s)
        for (i in 0 until 20) {
            sb.appendLine("#EXTINF:10.0,")
            sb.appendLine("seg_a_$i.ts")
        }
        // Block 2: unencrypted ad block (seq 30..31, 16s) with METHOD=NONE on ad host
        sb.appendLine("#EXT-X-DISCONTINUITY")
        sb.appendLine("#EXT-X-KEY:METHOD=NONE")
        sb.appendLine("#EXTINF:8.0,")
        sb.appendLine("https://ads.macao-cdn.com/ad_ts/promo0.ts")
        sb.appendLine("#EXTINF:8.0,")
        sb.appendLine("https://ads.macao-cdn.com/ad_ts/promo1.ts")
        // Block 3: main stream resumes with AES-128 key (seq 32..51, 200s)
        sb.appendLine("#EXT-X-DISCONTINUITY")
        sb.appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"")
        for (i in 0 until 20) {
            sb.appendLine("#EXTINF:10.0,")
            sb.appendLine("seg_b_$i.ts")
        }
        sb.appendLine("#EXT-X-ENDLIST")

        val baseUrl = "https://stream.example.com/vod/ep1/index.m3u8"
        val (cleaned, removed) = M3u8AdFilterProxy.filterMediaPlaylist(sb.toString(), baseUrl, emptySet())
        assertEquals(2, removed)
        assertFalse(cleaned.contains("promo0.ts"))
        assertFalse(cleaned.contains("METHOD=NONE"))
        assertTrue(cleaned.contains("URI=\"https://stream.example.com/vod/ep1/enc.key\""))
        // After removing 2 ad segments, seg_b_0.ts had originalSeqIndex=32 (0x20) instead of new seq 30 -> explicit IV injected!
        assertTrue(cleaned.contains("IV=0x00000000000000000000000000000020"))
        assertTrue(cleaned.contains("https://stream.example.com/vod/ep1/seg_b_0.ts"))
    }

    @Test
    fun m3u8ProxyRejectsNonHlsContainersAndHonorsServerLiveness() {
        assertTrue(M3u8AdFilterProxy.isProxyableM3u8("https://cdn.example.com/hls/index.m3u8?token=abc"))
        assertTrue(M3u8AdFilterProxy.isProxyableM3u8("https://cdn.example.com/play?format=m3u8&id=1"))
        assertFalse(M3u8AdFilterProxy.isProxyableM3u8("https://cdn.example.com/m3u8/movie.mp4"))
        assertFalse(M3u8AdFilterProxy.isProxyableM3u8("https://cdn.example.com/m3u8/clip.ts"))
        assertFalse(M3u8AdFilterProxy.isProxyableM3u8("https://cdn.example.com/video/movie.mkv"))
        assertFalse(M3u8AdFilterProxy.isProxyableM3u8("http://127.0.0.1:9978/m3u8?id=already"))

        val prevAlive = M3u8AdFilterProxy.isServerAliveProvider
        val prevPort = M3u8AdFilterProxy.serverPortProvider
        try {
            M3u8AdFilterProxy.isServerAliveProvider = { false }
            val raw = "https://cdn.example.com/hls/index.m3u8"
            assertEquals(raw, M3u8AdFilterProxy.wrapUrl(raw, emptyMap()))

            M3u8AdFilterProxy.isServerAliveProvider = { true }
            M3u8AdFilterProxy.serverPortProvider = { 9981 }
            val wrapped = M3u8AdFilterProxy.wrapUrl(raw, emptyMap())
            assertTrue(wrapped.startsWith("http://127.0.0.1:9981/m3u8?id="))
        } finally {
            M3u8AdFilterProxy.isServerAliveProvider = prevAlive
            M3u8AdFilterProxy.serverPortProvider = prevPort
        }
    }

    @Test
    fun configDecoderResolvesRelativePathsIgnoringQuerySlashes() {
        val raw = """{"spider":"./jar/custom.jar","sites":[]}"""
        val resolved = ConfigDecoder.resolveRelativePaths(
            "https://repo.example.com/tv/config.json?ref=heads/main&path=a/b",
            raw
        )
        assertTrue(resolved.contains("https://repo.example.com/tv/jar/custom.jar"))
        assertFalse(resolved.contains("heads/main"))
    }

    @Test
    fun webSnifferUrlFilterRejectsParserHtmlQueryAndAcceptsRealStreams() {
        assertFalse(WebSnifferHelper.isSniffedMediaUrl("https://jx.example.com/player.php?url=https://cdn.a.com/index.m3u8"))
        assertFalse(WebSnifferHelper.isSniffedMediaUrl("https://jx.example.com/play.html?v=test.mp4"))
        assertFalse(WebSnifferHelper.isSniffedMediaUrl("https://cdn.example.com/assets/poster.jpg?m3u8=1"))
        assertFalse(WebSnifferHelper.isSniffedMediaUrl("http://127.0.0.1:9978/m3u8?id=abc"))
        assertTrue(WebSnifferHelper.isSniffedMediaUrl("https://cdn.example.com/hls/2026/index.m3u8?sign=xyz"))
        assertTrue(WebSnifferHelper.isSniffedMediaUrl("https://cdn.example.com/vod/1080p.mp4?token=1"))
        assertTrue(WebSnifferHelper.isSniffedMediaUrl("https://cdn.example.com/live/hls/index?auth=1"))
    }

    @Test
    fun navigationPayloadStoreRoundTripsAndBoundsLruMemory() {
        val firstToken = NavigationPayloadStore.putWork(CanonicalWork("k0", "Film 0", ""))
        assertNotNull(NavigationPayloadStore.getWork(firstToken))
        // Insert 40 more entries (> MAX_ENTRIES = 32) -> oldest entry evicted
        var lastToken = firstToken
        for (i in 1..40) {
            lastToken = NavigationPayloadStore.putWork(CanonicalWork("k$i", "Film $i", ""))
        }
        assertNull(NavigationPayloadStore.getWork(firstToken))
        assertEquals("Film 40", NavigationPayloadStore.getWork(lastToken)?.displayTitle)

        val detail = VodDetail(
            siteKey = "s1",
            siteName = "S1",
            repoTag = "R1",
            vodId = "v1",
            title = "Long Series",
            pic = "",
            year = "2026",
            area = "大陆",
            typeName = "剧集",
            actor = "",
            director = "",
            remarks = "全40集",
            content = "",
            flagGroups = emptyList()
        )
        val playToken = NavigationPayloadStore.putPlayPayload(detail, emptyList())
        assertEquals("Long Series", NavigationPayloadStore.getPlayPayload(playToken)?.detail?.title)
    }

    @Test
    fun siteDeduplicatorMergesCrossRepoDuplicatesKeepingFirstEnabledRepo() {
        val s1 = SiteConfig("r1::guazi", "guazi", "瓜子影视", "瓜子影视", "r1", "饭太", "饭太硬", 3, "csp_Guazi", "ext1", "https://example.com/main.jar;md5;aaa")
        val s2 = SiteConfig("r2::csp_Guazi", "csp_Guazi", "瓜子4K", "瓜子4K", "r2", "南风", "南风", 3, "csp_Guazi", "ext1", "https://example.com/main.jar;md5;bbb")
        val s3 = SiteConfig("r2::apple", "apple", "小苹果", "小苹果", "r2", "南风", "南风", 3, "csp_Xpg", "ext2", "https://example.com/other.jar")
        val s4 = SiteConfig("r1::cms", "cms", "采集1", "采集1", "r1", "饭太", "饭太硬", 1, "https://api.example.com/vod/", "", "")
        val s5 = SiteConfig("r2::cms_dup", "cms_dup", "采集1重复", "采集1重复", "r2", "南风", "南风", 1, "https://api.example.com/vod", "", "")

        val res = com.glint.tv.core.config.SiteDeduplicator.deduplicate(listOf(s1, s2, s3, s4, s5))
        assertEquals(3, res.sites.size)
        assertEquals(2, res.removedCount)
        assertEquals("r1::guazi", res.sites[0].key)
        assertEquals("r2::apple", res.sites[1].key)
        assertEquals("r1::cms", res.sites[2].key)
    }

    @Test
    fun hlsAdFilterV2StripsCueOutPpvodAndEnforcesSafetyGuards() {
        val m3u8WithCueAndPpvod = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXTINF:10.0,
            seg_001.ts
            #EXT-X-CUE-OUT:20.0
            #EXTINF:10.0,
            cue_ad_1.ts
            #EXTINF:10.0,
            cue_ad_2.ts
            #EXT-X-CUE-IN
            #EXTINF:10.0,
            seg_002.ts
            # ppvod-ad-injected
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            pp_ad_1.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            seg_003.ts
            #EXTINF:100.0,
            seg_004.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val (cleaned, removed) = M3u8AdFilterProxy.filterMediaPlaylist(m3u8WithCueAndPpvod, "https://cdn.example.com/v/index.m3u8")
        assertEquals(3, removed)
        assertFalse(cleaned.contains("cue_ad_1.ts"))
        assertFalse(cleaned.contains("pp_ad_1.ts"))
        assertTrue(cleaned.contains("seg_001.ts") && cleaned.contains("seg_003.ts"))

        // Synchronized tracks (preserveTimeline=true) must keep timeline untouched
        val (preserved, preservedRemoved) = M3u8AdFilterProxy.filterMediaPlaylist(
            m3u8WithCueAndPpvod,
            "https://cdn.example.com/v/index.m3u8",
            preserveTimeline = true
        )
        assertEquals(0, preservedRemoved)
        assertTrue(preserved.contains("cue_ad_1.ts"))

        // Master playlist synchronized external track detection
        val masterWithAudio = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Chinese",URI="audio_zh.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="aud"
            video.m3u8
        """.trimIndent()
        assertTrue(M3u8AdFilterProxy.hasSynchronizedExternalTracks(masterWithAudio))
    }

    @Test
    fun chapterReaderParsesHlsIntroOutroAndRespectsManualOverride() {
        val hls = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:60
            #EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00.000Z
            #EXT-X-DATERANGE:ID="op",X-TITLE="片头",START-DATE="2026-01-01T00:00:10.000Z",DURATION=85.0
            #EXT-X-DATERANGE:ID="ed",X-TITLE="Outro",START-DATE="2026-01-01T00:40:00.000Z",DURATION=120.0
            #EXTINF:600.0,
            part1.ts
            #EXTINF:600.0,
            part2.ts
            #EXTINF:600.0,
            part3.ts
            #EXTINF:720.0,
            part4.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val marks = com.glint.tv.core.player.ChapterReader.parseHls(hls)
        assertTrue(marks.hasIntro)
        assertTrue(marks.hasOutro)
        assertEquals(95.0, marks.effectiveIntroEndSec(manualIntroSec = 0, durationSec = 2520.0)!!, 0.5)
        assertEquals(120.0, marks.effectiveIntroEndSec(manualIntroSec = 120, durationSec = 2520.0)!!, 0.1)
        assertEquals(2400.0, marks.effectiveOutroStartSec(manualOutroSec = 0, durationSec = 2520.0)!!, 0.5)
    }

    @Test
    fun multiPlatformDanmakuOrdersPlatformsAndThinsSpam() {
        assertEquals(
            com.glint.tv.core.danmaku.DanmakuPlatform.BILIBILI,
            com.glint.tv.core.danmaku.DanmakuMatchService.platformOrder("日本动漫").first()
        )
        assertEquals(
            com.glint.tv.core.danmaku.DanmakuPlatform.MANGO,
            com.glint.tv.core.danmaku.DanmakuMatchService.platformOrder("大陆综艺").first()
        )
        assertEquals(
            com.glint.tv.core.danmaku.DanmakuPlatform.TENCENT,
            com.glint.tv.core.danmaku.DanmakuMatchService.platformOrder("国产剧集").first()
        )

        val raw = listOf(
            com.glint.tv.core.danmaku.DanmakuLine(1000L, "前方高能"),
            com.glint.tv.core.danmaku.DanmakuLine(1500L, "前方高能"), // duplicate within 3s -> drop
            com.glint.tv.core.danmaku.DanmakuLine(1200L, "加微看全集"), // spam keyword -> drop
            com.glint.tv.core.danmaku.DanmakuLine(1300L, "演技炸裂"),
            com.glint.tv.core.danmaku.DanmakuLine(1400L, "太好看了"),
            com.glint.tv.core.danmaku.DanmakuLine(1600L, "超出每秒上限") // 4th in sec 1 when cap=3 -> drop
        )
        val cleaned = com.glint.tv.core.danmaku.DanmakuMatchService.normalizeAndThin(
            raw,
            blockKeywords = com.glint.tv.core.danmaku.DanmakuMatchService.DEFAULT_SPAM_KEYWORDS,
            maxPerSecond = 3
        )
        assertEquals(3, cleaned.size)
        assertFalse(cleaned.any { it.text.contains("加微") })
    }

    @Test
    fun pinyinSearchHelperMatchesInitialsAndPolyphonesOffline() {
        val vocab = listOf("三体", "庆余年", "蜘蛛侠：崭新之日", "重庆森林", "云初令", "黑球", "奥德赛")
        assertEquals("蜘蛛侠：崭新之日", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("zzx", vocab).first())
        assertEquals("三体", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("st", vocab).first())
        assertEquals("庆余年", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("qyn", vocab).first())
        assertEquals("重庆森林", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("cqsl", vocab).first())
        assertEquals("重庆森林", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("zqsl", vocab).first())
        assertEquals("云初令", com.glint.tv.core.catalog.PinyinSearchHelper.suggestFromVocabulary("ycl", vocab).first())
    }

    @Test
    fun tvUpdateServiceComparesVersionsAndPicksMatchingAbiAsset() {
        assertTrue(com.glint.tv.core.update.TvUpdateService.compareVersions("2.2.0", "2.1.0") > 0)
        assertTrue(com.glint.tv.core.update.TvUpdateService.compareVersions("v2.1.10", "2.1.2") > 0)
        assertEquals(0, com.glint.tv.core.update.TvUpdateService.compareVersions("v2.1.0", "2.1.0"))

        val assets = listOf(
            com.glint.tv.core.update.TvUpdateAsset("GlintTV_v2.2.0_release-arm32.apk", "https://example.com/32.apk", 9_000_000L),
            com.glint.tv.core.update.TvUpdateAsset("GlintTV_v2.2.0_release-arm64.apk", "https://example.com/64.apk", 9_000_000L)
        )
        assertEquals("GlintTV_v2.2.0_release-arm32.apk", com.glint.tv.core.update.TvUpdateService.pickBestAsset(assets, is64Bit = false)?.name)
        assertEquals("GlintTV_v2.2.0_release-arm64.apk", com.glint.tv.core.update.TvUpdateService.pickBestAsset(assets, is64Bit = true)?.name)
    }

    @Test
    fun openingSeekAndChapterHistoryLearnIntroAndOutroAfterTwoEpisodes() {
        val detector = com.glint.tv.core.player.OpeningSeekDetector()
        detector.onManualSeek(5.0, 95.0)
        assertNull(detector.onPlaybackProgress(98.0)) // not yet watched 7s
        val confirmed = detector.onPlaybackProgress(103.0)
        assertNotNull(confirmed)
        assertEquals(5.0, confirmed!!.first, 0.1)
        assertEquals(95.0, confirmed.second, 0.1)

        var backingJson: String? = null
        val history = com.glint.tv.core.player.ChapterHistory({ backingJson }, { backingJson = it })
        history.recordOpening("三体", 1, 2700.0, 4.0, 96.0)
        history.recordClosing("三体", 1, 2700.0, 110.0)
        assertFalse(history.predictMarks("三体", 2, 2700.0).hasIntro) // 1 episode not enough

        history.recordOpening("三体", 2, 2710.0, 6.0, 94.0)
        history.recordClosing("三体", 2, 2710.0, 108.0)
        val ep3 = history.predictMarks("三体", 3, 2705.0)
        assertTrue(ep3.hasIntro)
        assertTrue(ep3.hasOutro)
        assertEquals(94.0, ep3.introEndSec!!, 0.1)
        assertEquals(2705.0 - 108.0, ep3.outroStartSec!!, 0.1)
    }

    @Test
    fun playbackSpeedPolicyStepsDownOnStallOrDropsAndRestoresWhenSmooth() {
        val w0 = com.glint.tv.core.player.PlaybackSpeedPolicy.BufferingWindow()
        val d1 = com.glint.tv.core.player.PlaybackSpeedPolicy.observeBuffering(2.0f, 2.0f, w0, 10_000L)
        assertFalse(d1.changed)
        val d2 = com.glint.tv.core.player.PlaybackSpeedPolicy.observeBuffering(2.0f, 2.0f, d1.nextWindow, 25_000L)
        assertTrue(d2.changed)
        assertEquals(1.5f, d2.speed, 0.01f)

        // Heavy frame drop steps down again 1.5x -> 1.25x
        val f1 = com.glint.tv.core.player.PlaybackSpeedPolicy.evaluateFrameWindow(1.5f, 2.0f, 200, 30, 0, 10_000L)
        assertTrue(f1.changed)
        assertEquals(1.25f, f1.speed, 0.01f)

        // 3 consecutive smooth 10s windows restore 1.25x -> 1.5x
        val c1 = com.glint.tv.core.player.PlaybackSpeedPolicy.evaluateFrameWindow(1.25f, 2.0f, 240, 1, 0, 10_000L)
        val c2 = com.glint.tv.core.player.PlaybackSpeedPolicy.evaluateFrameWindow(1.25f, 2.0f, 240, 1, c1.cleanWindows, 10_000L)
        val c3 = com.glint.tv.core.player.PlaybackSpeedPolicy.evaluateFrameWindow(1.25f, 2.0f, 240, 0, c2.cleanWindows, 10_000L)
        assertTrue(c3.changed)
        assertEquals(1.5f, c3.speed, 0.01f)
    }

    @Test
    fun switchBudgetAndDurationAlignmentGuardFailoverAndTimeline() {
        val tracker = com.glint.tv.core.player.SwitchBudgetTracker(maxAutoSwitchesPerEpisode = 2, minIntervalMs = 8_000L, failedCooldownMs = 60_000L)
        assertTrue(tracker.evaluateAutoSwitch(10_000L).allowed)
        tracker.recordAutoSwitch(10_000L, "bad_site")
        assertTrue(tracker.isSiteInCooldown("bad_site", 30_000L))
        assertFalse(tracker.isSiteInCooldown("bad_site", 75_000L))
        assertFalse(tracker.evaluateAutoSwitch(12_000L).allowed) // too soon (<8s)
        assertTrue(tracker.evaluateAutoSwitch(20_000L).allowed)
        tracker.recordAutoSwitch(20_000L, "bad_site_2")
        assertFalse(tracker.evaluateAutoSwitch(35_000L).allowed) // hit max 2 switches

        val aligned = com.glint.tv.core.player.DurationAlignment.evaluateSwitch(
            resumePosMs = 1_200_000L,
            prevDurationMs = 2_400_000L,
            newDurationMs = 2_410_000L
        )
        assertTrue(aligned.safe)
        assertEquals(1_200_000L, aligned.adjustedResumeMs)

        val mismatched = com.glint.tv.core.player.DurationAlignment.evaluateSwitch(
            resumePosMs = 1_200_000L,
            prevDurationMs = 2_400_000L,
            newDurationMs = 2_000_000L
        )
        assertFalse(mismatched.safe)
        assertEquals(1_000_000L, mismatched.adjustedResumeMs)
        assertNotNull(mismatched.warningMessage)
    }

    @Test
    fun sourceQualityProberDecodesAvcSpsAndRanksFluentDeliveryFirst() {
        // Real H.264 Baseline Profile 1280x720 SPS NAL unit (67 42 C0 1F D9 00 50 05 BB 01 10 00 00 03 00 10 00 00 03 03 00 F1 83 19 60)
        val sps720p = byteArrayOf(
            0x67, 0x42, 0xC0.toByte(), 0x1F, 0xD9.toByte(), 0x00, 0x50, 0x05,
            0xBB.toByte(), 0x01, 0x10, 0x00, 0x00, 0x03, 0x00, 0x10
        )
        val res = com.glint.tv.core.player.SourceQualityProber.parseAvcSps(sps720p)
        assertNotNull(res)
        assertEquals(1280, res!!.width)
        assertEquals(720, res.height)
        assertEquals("720P", res.label)

        // Fluent 720P (margin 1.8x) MUST beat buffering 4K (margin 0.7x)
        val fluent720 = com.glint.tv.core.player.SourceQualityProber.DeliveryScore(0.55, 1.8)
        val buffering4k = com.glint.tv.core.player.SourceQualityProber.DeliveryScore(1.0, 0.7)
        val fluent4k = com.glint.tv.core.player.SourceQualityProber.DeliveryScore(1.0, 1.5)
        assertTrue(com.glint.tv.core.player.SourceQualityProber.compareDelivery(fluent720, buffering4k) > 0)
        assertTrue(com.glint.tv.core.player.SourceQualityProber.compareDelivery(fluent4k, fluent720) > 0)
    }

    @Test
    fun sourceHealthRecord4DScorePrefersStableHdAndDecaysOverTime() {
        val now = 1_750_000_000_000L
        val healthyHd = SourceHealthRecord("good", avgApiMs = 300, avgPlayTtfbMs = 450, successCount = 10, playSeconds = 600.0, stallSeconds = 0.0, observedHeight = 1080, lastCheckedAt = now)
        val stallSd = SourceHealthRecord("stally", avgApiMs = 300, avgPlayTtfbMs = 450, successCount = 10, playSeconds = 120.0, stallSeconds = 60.0, observedHeight = 480, lastCheckedAt = now)
        assertTrue(healthyHd.healthScore(now) > stallSd.healthScore(now))

        val oldBad = SourceHealthRecord("old_bad", avgApiMs = 4000, failCount = 6, consecutiveFailures = 3, lastCheckedAt = now - 9L * 86_400_000L)
        val freshBad = oldBad.copy(lastCheckedAt = now)
        // After 9 days (3 half-lives), old bad score has decayed much closer to neutral 0.50 than fresh bad
        assertTrue(oldBad.healthScore(now) > freshBad.healthScore(now))
    }

    @Test
    fun atomicFileStoreRecoversFromCorruptedPrimaryViaBackup() {
        val tmpDir = java.io.File.createTempFile("glint_atomic_", "_dir").apply {
            delete()
            mkdirs()
        }
        try {
            val f = java.io.File(tmpDir, "state.json")
            com.glint.tv.core.storage.AtomicFileStore.writeAtomic(f, """{"v":1}""".toByteArray())
            com.glint.tv.core.storage.AtomicFileStore.writeAtomic(f, """{"v":2}""".toByteArray())
            assertEquals("""{"v":2}""", com.glint.tv.core.storage.AtomicFileStore.readWithBackupFallback(f))
            // Simulate power-loss truncation to 0 bytes -> backup seamlessly recovers v1!
            f.writeBytes(ByteArray(0))
            assertEquals("""{"v":1}""", com.glint.tv.core.storage.AtomicFileStore.readWithBackupFallback(f))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun tlsCompatEnforcesLoopbackAndBlocksSsrfPrivateTargets() {
        assertTrue(com.glint.tv.core.net.TlsCompat.isLoopbackAddress("127.0.0.1"))
        assertTrue(com.glint.tv.core.net.TlsCompat.isLoopbackAddress("::1"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isLoopbackAddress("192.168.0.105"))

        assertTrue(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("https://cdn.example.com/hls/index.m3u8"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("http://127.0.0.1:9978/api/status"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("http://192.168.0.1/admin.m3u8"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("http://10.0.0.1/internal.m3u8"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("http://169.254.169.254/latest/meta-data"))
        assertFalse(com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl("http://[::1]:8080/a.m3u8"))
    }

    @Test
    fun doubanHttpClientDeduplicatesConcurrentSingleflightAndCaches() {
        val networkHits = java.util.concurrent.atomic.AtomicInteger(0)
        val client = com.glint.tv.core.catalog.DoubanHttpClient(
            minIntervalMs = 0L,
            networkFetch = { url, _, _ ->
                networkHits.incrementAndGet()
                kotlinx.coroutines.delay(60L)
                com.glint.tv.core.catalog.DoubanHttpClient.HttpResult(200, """{"url":"$url"}""")
            }
        )
        kotlinx.coroutines.runBlocking {
            val d1 = async { client.getJson("https://m.douban.com/rexxar/test", "https://m.douban.com/") }
            val d2 = async { client.getJson("https://m.douban.com/rexxar/test", "https://m.douban.com/") }
            val d3 = async { client.getJson("https://m.douban.com/rexxar/test", "https://m.douban.com/") }
            val r1 = d1.await()
            val r2 = d2.await()
            val r3 = d3.await()
            assertEquals(r1, r2)
            assertEquals(r2, r3)
            // Cached hit should also NOT hit network
            assertEquals(r1, client.getJson("https://m.douban.com/rexxar/test", "https://m.douban.com/"))
        }
        assertEquals(1, networkHits.get())
    }

    @Test
    fun durationReaderParsesHlsAndMp4MvhdAtomAccurately() {
        val hls = "#EXTM3U\n#EXTINF:10.5,\na.ts\n#EXTINF:9.5,\nb.ts\n#EXT-X-ENDLIST\n"
        val hlsRead = com.glint.tv.core.player.DurationReader.parseHls(hls)
        assertTrue(hlsRead.isValid)
        assertEquals(20.0, hlsRead.seconds!!, 0.01)

        // Synthetic MP4 mvhd v0 atom: timescale=1000, duration=5400000 -> 5400.0s (90 min)
        val mp4 = ByteArray(48)
        mp4[4] = 'm'.code.toByte(); mp4[5] = 'v'.code.toByte(); mp4[6] = 'h'.code.toByte(); mp4[7] = 'd'.code.toByte()
        mp4[8] = 0 // version 0
        // timescale at base(12)+8 = 20..23 -> 1000 (0x000003E8)
        mp4[22] = 0x03; mp4[23] = 0xE8.toByte()
        // duration at base(12)+12 = 24..27 -> 5400000 (0x005265C0)
        mp4[25] = 0x52; mp4[26] = 0x65; mp4[27] = 0xC0.toByte()
        val mp4Read = com.glint.tv.core.player.DurationReader.parseMp4Mvhd(mp4)
        assertTrue(mp4Read.isValid)
        assertEquals(5400.0, mp4Read.seconds!!, 0.01)
    }

    @Test
    fun warmMediaCacheSharedSegmentFlowStreamsChunksConcurrently() {
        var cachedWhole: ByteArray? = null
        val flow = com.glint.tv.core.player.WarmMediaCache.SharedSegmentFlow(10L) { cachedWhole = it }
        val reader = flow.openReader()!!
        flow.write("hello".toByteArray(), 5)
        flow.write("world".toByteArray(), 5)
        flow.finish()

        val out = ByteArray(16)
        val n1 = reader.read(out, 0, 5)
        val n2 = reader.read(out, 5, 5)
        val eof = reader.read(out, 10, 5)
        reader.close()
        assertEquals(5, n1)
        assertEquals(5, n2)
        assertEquals(-1, eof)
        assertEquals("helloworld", String(out, 0, 10))
        assertEquals("helloworld", String(cachedWhole!!))

        val firstSeg = com.glint.tv.core.player.WarmMediaCache.extractFirstMediaSegmentUrl(
            "#EXTM3U\n#EXTINF:6.0,\nhttps://cdn.example.com/seg0.ts\nhttps://cdn.example.com/seg1.ts\n"
        )
        assertEquals("https://cdn.example.com/seg0.ts", firstSeg)
    }

    @Test
    fun webSnifferBlocksStaticAssetsAndSeekBarComputesChapterFractions() {
        assertTrue(com.glint.tv.ui.player.WebSnifferHelper.isBlockedStaticAsset("https://cdn.example.com/app.css?v=1"))
        assertTrue(com.glint.tv.ui.player.WebSnifferHelper.isBlockedStaticAsset("https://cdn.example.com/logo.png"))
        assertFalse(com.glint.tv.ui.player.WebSnifferHelper.isBlockedStaticAsset("https://cdn.example.com/video/index.m3u8"))

        val (introF, outroF) = com.glint.tv.ui.widget.GlintTvSeekBar.computeChapterFractions(
            durationSec = 2400.0,
            introEndSec = 120.0,
            outroStartSec = 2280.0
        )
        assertEquals(0.05f, introF, 0.001f)
        assertEquals(0.95f, outroF, 0.001f)
    }

    @Test
    fun mediaAdmissionGuardValidatesMp4HeadHlsByteRangeAndAudioTracks() {
        // Valid ISO-BMFF ftyp box
        val validMp4 = byteArrayOf(
            0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()
        )
        assertTrue(com.glint.tv.core.player.MediaAdmissionGuard.isMp4Head(validMp4))

        // Valid MP4 with leading 8-byte `free` box + `moov`
        val freeThenMoov = byteArrayOf(
            0x00, 0x00, 0x00, 0x08, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte(),
            0x00, 0x00, 0x00, 0x20, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte()
        )
        assertTrue(com.glint.tv.core.player.MediaAdmissionGuard.isMp4Head(freeThenMoov))

        // Reject 200-OK HTML error page disguised as .mp4
        assertFalse(com.glint.tv.core.player.MediaAdmissionGuard.isMp4Head("<!DOCTYPE html><html>403</html>".toByteArray()))

        // HLS #EXT-X-BYTERANGE
        assertEquals(100L to 1099L, com.glint.tv.core.player.MediaAdmissionGuard.parseHlsByteRange("#EXT-X-BYTERANGE:1000@100"))
        assertEquals(1100L to 1599L, com.glint.tv.core.player.MediaAdmissionGuard.parseHlsByteRange("#EXT-X-BYTERANGE:500", 1100L))

        // HLS #EXT-X-MEDIA:TYPE=AUDIO extraction
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a1",NAME="zh",URI="audio/zh.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="a1"
            video/1080p.m3u8
        """.trimIndent()
        val audios = com.glint.tv.core.player.MediaAdmissionGuard.extractAudioTrackUrls(master, "https://cdn.example.com/hls/master.m3u8")
        assertEquals(listOf("https://cdn.example.com/hls/audio/zh.m3u8"), audios)
    }

    @Test
    fun bufferSlopeMonitorTriggersPreventiveSwitchAndFrozenWatchdog() {
        val monitor = com.glint.tv.core.player.BufferSlopeMonitor()
        // Draining buffer headroom: 6s -> 3s -> 2s -> 1s over 6 seconds -> PREVENTIVE_KEEP_PLAYING
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.NONE,
            monitor.evaluate(0L, 10_000L, 16_000L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.NONE,
            monitor.evaluate(2_000L, 12_000L, 15_000L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.NONE,
            monitor.evaluate(4_500L, 14_500L, 16_500L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.PREVENTIVE_KEEP_PLAYING,
            monitor.evaluate(6_500L, 16_500L, 17_500L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )

        // Buffered-to-end near episode end must NEVER false-trigger
        monitor.reset()
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.NONE,
            monitor.evaluate(10_000L, 598_000L, 599_500L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )

        // Frozen playback position for 20s in READY state triggers FROZEN_PLAYBACK
        monitor.reset()
        monitor.evaluate(100_000L, 50_000L, 70_000L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        assertEquals(
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.FROZEN_PLAYBACK,
            monitor.evaluate(121_000L, 50_000L, 70_000L, 600_000L, isPlaying = true, playWhenReady = true, isReadyState = true)
        )
    }

    @Test
    fun subtitleTimeShifterAdjustsSrtAndVttTimestampsCleanly() {
        val srt = "1\n00:00:01,000 --> 00:00:03,500\n你好世界\n"
        val shiftedPlus = com.glint.tv.core.player.SubtitleTimeShifter.shift(srt, 500L)
        assertTrue(shiftedPlus.contains("00:00:01,500 --> 00:00:04,000"))

        val shiftedMinus = com.glint.tv.core.player.SubtitleTimeShifter.shift(srt, -2000L)
        assertTrue(shiftedMinus.contains("00:00:00,000 --> 00:00:01,500"))

        val vtt = "WEBVTT\n\n00:01:00.250 --> 00:01:02.750\nHello\n"
        val shiftedVtt = com.glint.tv.core.player.SubtitleTimeShifter.shift(vtt, 1000L)
        assertTrue(shiftedVtt.contains("00:01:01.250 --> 00:01:03.750"))
    }

    @Test
    fun danmakuStreamingXmlAndIqiyiParsersWorkWithoutJsoup() {
        val biliXml = """<i><d p="12.5,1,25,16777215,1700000000,0,abc,1">太好看了 &amp; 绝了</d><d p="13.0,1,25,16711680,1700000001,0,def,2">加微扫码领福利</d></i>"""
        val parsed = com.glint.tv.core.danmaku.DanmakuMatchService.parseBilibiliXml(
            biliXml,
            com.glint.tv.core.danmaku.DanmakuMatchService.DEFAULT_SPAM_KEYWORDS
        )
        assertEquals(1, parsed.size)
        assertEquals(12_500L, parsed[0].timeMs)
        assertEquals("太好看了 & 绝了", parsed[0].text)

        val iqiyiXml = """<danmu><data><entry><list><bulletInfo><content>名场面打卡</content><showTime>45.2</showTime><color>FFCC00</color></bulletInfo></list></entry></data></danmu>"""
        val iqParsed = com.glint.tv.core.danmaku.DanmakuMatchService.parseIqiyiBulletXml(iqiyiXml)
        assertEquals(1, iqParsed.size)
        assertEquals(45_200L, iqParsed[0].timeMs)
        assertEquals("名场面打卡", iqParsed[0].text)

        val order = com.glint.tv.core.danmaku.DanmakuMatchService.platformOrder("国产剧")
        assertTrue(order.contains(com.glint.tv.core.danmaku.DanmakuPlatform.IQIYI))
        assertTrue(order.contains(com.glint.tv.core.danmaku.DanmakuPlatform.YOUKU))
    }

    @Test
    fun localWebServerBlocksDnsRebindingAndCrossOriginCsrf() {
        assertTrue(com.glint.tv.core.server.LocalWebServer.isAllowedHostAndOrigin("192.168.0.102:9978", "http://192.168.0.102:9978"))
        assertTrue(com.glint.tv.core.server.LocalWebServer.isAllowedHostAndOrigin("127.0.0.1:9978", null))
        assertTrue(com.glint.tv.core.server.LocalWebServer.isAllowedHostAndOrigin("localhost:9978", "http://localhost:9978"))
        assertFalse(com.glint.tv.core.server.LocalWebServer.isAllowedHostAndOrigin("evil.attacker.com:9978", null))
        assertFalse(com.glint.tv.core.server.LocalWebServer.isAllowedHostAndOrigin("192.168.0.102:9978", "https://evil.attacker.com"))
    }

    @Test
    fun sourceOffsetCacheComputesForwardReverseAndTtlCorrectly() {
        val cache = com.glint.tv.core.player.SourceOffsetCache(file = null)
        val t0 = 1_700_000_000_000L
        cache.recordOffset("work1", "siteA", "siteB", 30_000L, nowMs = t0)
        assertEquals(30_000L, cache.getOffsetMs("work1", "siteA", "siteB", nowMs = t0 + 1000L))
        // Reverse lookup automatically negates offset
        assertEquals(-30_000L, cache.getOffsetMs("work1", "siteB", "siteA", nowMs = t0 + 1000L))
        // Smoothed update averages previous and new observation
        cache.recordOffset("work1", "siteA", "siteB", 20_000L, nowMs = t0 + 2000L)
        assertEquals(25_000L, cache.getOffsetMs("work1", "siteA", "siteB", nowMs = t0 + 3000L))
        // Expired after 8 days -> null
        assertNull(cache.getOffsetMs("work1", "siteA", "siteB", nowMs = t0 + 8L * 24L * 3600L * 1000L))
    }

    @Test
    fun tvFontSizeCyclesAndFormatEpisodeLabelCleansRedundantTitle() {
        assertEquals(com.glint.tv.core.prefs.TvFontSize.LARGE, com.glint.tv.core.prefs.TvFontSize.STANDARD.next())
        assertEquals(com.glint.tv.core.prefs.TvFontSize.XLARGE, com.glint.tv.core.prefs.TvFontSize.LARGE.next())
        assertEquals(com.glint.tv.core.prefs.TvFontSize.STANDARD, com.glint.tv.core.prefs.TvFontSize.XLARGE.next())
        assertEquals("正片", com.glint.tv.ui.common.UiUtils.formatEpisodeLabel("立即播放 (欢迎来龙餐馆)", 0))
        assertEquals("第12集", com.glint.tv.ui.common.UiUtils.formatEpisodeLabel("12", 11))
    }

    @Test
    fun switchBudgetTrackerAllowsImmediateFatalFailoverWhileThrottlingSoftSwitches() {
        val tracker = com.glint.tv.core.player.SwitchBudgetTracker(
            maxAutoSwitchesPerEpisode = 4,
            minIntervalMs = 8_000L,
            failedCooldownMs = 120_000L
        )
        assertTrue(tracker.evaluateAutoSwitch(1_000L, isFatalError = false).allowed)
        tracker.recordAutoSwitch(1_000L, "siteA")
        // Soft preventive switch within 8s is throttled
        assertFalse(tracker.evaluateAutoSwitch(2_500L, isFatalError = false).allowed)
        // Fatal error failover within 8s MUST proceed to next backup source
        assertTrue(tracker.evaluateAutoSwitch(2_500L, isFatalError = true).allowed)
        tracker.recordAutoSwitch(2_500L, "siteB")
        assertTrue(tracker.isSiteInCooldown("siteA", 3_000L))
        assertTrue(tracker.isSiteInCooldown("siteB", 3_000L))
    }

    @Test
    fun m3u8AdFilterMaterializesImplicitByteRangesWhenStrippingAds() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:4
            #EXT-X-TARGETDURATION:10
            #EXT-X-CUE-OUT:DURATION=10
            #EXTINF:10.0,
            #EXT-X-BYTERANGE:1000@0
            video.mp4
            #EXT-X-CUE-IN
            #EXTINF:10.0,
            #EXT-X-BYTERANGE:2000
            video.mp4
            #EXTINF:10.0,
            #EXT-X-BYTERANGE:1500
            video.mp4
            #EXT-X-ENDLIST
        """.trimIndent()
        val (filtered, removed) = com.glint.tv.core.player.M3u8AdFilterProxy.filterMediaPlaylist(
            playlist,
            "https://cdn.example.com/hls/index.m3u8"
        )
        assertEquals(1, removed)
        // Explicit byte offsets MUST be preserved at @1000 and @3000 even after stripping the first 1000-byte ad range!
        assertTrue(filtered.contains("#EXT-X-BYTERANGE:2000@1000"))
        assertTrue(filtered.contains("#EXT-X-BYTERANGE:1500@3000"))
    }

    @Test
    fun uiUtilsUnwrapsBase64AndQueryImageProxyUrlsSafely() {
        // Real short-drama 502 proxy URL pattern observed on Android TV: .../img.php?b=<base64>
        val direct = "https://p3-sign.toutiaoimg.com/tos-cn-i/poster.jpeg"
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(direct.toByteArray())
        val wrapped = "https://api.cfysoft.cc/hg/img.php?b=$b64"
        assertEquals(direct, com.glint.tv.ui.common.UiUtils.unwrapProxyImageUrl(wrapped))

        // SSRF private target inside proxy must NOT be unwrapped
        val ssrfB64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("http://127.0.0.1:9978/secret.png".toByteArray())
        val ssrfWrapped = "https://api.cfysoft.cc/hg/img.php?b=$ssrfB64"
        assertEquals(ssrfWrapped, com.glint.tv.ui.common.UiUtils.unwrapProxyImageUrl(ssrfWrapped))

        // Non-proxy normal image URL passes through untouched
        val normal = "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p12345.jpg"
        assertEquals(normal, com.glint.tv.ui.common.UiUtils.unwrapProxyImageUrl(normal))
    }

    @Test
    fun dohResolverParsesJsonAnswersPrefersIpv4AndBypassesLanHosts() {
        val json = """
            {
              "Status": 0,
              "Answer": [
                {"name": "m.douban.com", "type": 28, "TTL": 180, "data": "2409:8c00::1"},
                {"name": "m.douban.com", "type": 1, "TTL": 120, "data": "119.29.29.29"}
              ]
            }
        """.trimIndent()
        val parsed = com.glint.tv.core.net.DohResolver.parseDohJsonAnswers(json)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.first.size)
        // IPv4 MUST come before IPv6!
        assertEquals("119.29.29.29", parsed.first[0].hostAddress)
        assertEquals(120L, parsed.second)

        assertTrue(com.glint.tv.core.net.DohResolver.isBypassHost("localhost"))
        assertTrue(com.glint.tv.core.net.DohResolver.isBypassHost("192.168.0.102"))
        assertTrue(com.glint.tv.core.net.DohResolver.isBypassHost("dns.alidns.com"))
        assertFalse(com.glint.tv.core.net.DohResolver.isBypassHost("m.douban.com"))
    }

    @Test
    fun subtitleEncodingHelperDecodesUtf8BomUtf16AndGb18030Cleanly() {
        val sample = "1\n00:00:01,000 --> 00:00:03,000\n掠影影院中文字幕测试\n"
        // UTF-8 with BOM
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sample.toByteArray(Charsets.UTF_8)
        val rBom = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(utf8Bom)
        assertEquals("UTF-8-BOM", rBom.detectedCharset)
        assertEquals(sample, rBom.text)

        // UTF-16LE with BOM
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        val r16 = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(utf16Le)
        assertEquals("UTF-16LE", r16.detectedCharset)
        assertEquals(sample, r16.text)

        // GB18030 / GBK Chinese subtitle bytes (would fail strict UTF-8 & render mojibake without auto-detect!)
        val gbBytes = sample.toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val rGb = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(gbBytes)
        assertTrue(rGb.detectedCharset.contains("GB", ignoreCase = true))
        assertEquals(sample, rGb.text)
    }

    @Test
    fun frameRateMatcherSelectsBestCinemaRefreshRateAndWebDavNormalizesUrls() {
        val modes = listOf(
            com.glint.tv.core.player.FrameRateMatcher.DisplayModeCandidate(1, 3840, 2160, 60.0f),
            com.glint.tv.core.player.FrameRateMatcher.DisplayModeCandidate(2, 3840, 2160, 23.976f),
            com.glint.tv.core.player.FrameRateMatcher.DisplayModeCandidate(3, 3840, 2160, 50.0f),
            com.glint.tv.core.player.FrameRateMatcher.DisplayModeCandidate(4, 1920, 1080, 24.0f)
        )
        // 23.976fps cinema film on 60Hz 4K TV -> picks 23.976Hz 4K mode (modeId=2), NOT 1080p!
        assertEquals(2, com.glint.tv.core.player.FrameRateMatcher.chooseBestModeId(23.976f, 3840, 2160, 60.0f, modes))
        // 25fps PAL drama on 60Hz 4K TV -> picks 50Hz 4K mode (modeId=3)!
        assertEquals(3, com.glint.tv.core.player.FrameRateMatcher.chooseBestModeId(25.0f, 3840, 2160, 60.0f, modes))
        // 30fps on 60Hz TV -> already exact 2x multiple, no switch needed!
        assertNull(com.glint.tv.core.player.FrameRateMatcher.chooseBestModeId(30.0f, 3840, 2160, 60.0f, modes))

        assertEquals(
            "https://dav.jianguoyun.com/dav/GlintTV/glinttv_sync_backup.json",
            com.glint.tv.core.storage.WebDavSyncManager.normalizeBackupUrl("https://dav.jianguoyun.com/dav/GlintTV/")
        )
        assertEquals(
            "https://nas.local:5006/custom.json",
            com.glint.tv.core.storage.WebDavSyncManager.normalizeBackupUrl("https://nas.local:5006/custom.json")
        )
        assertEquals("", com.glint.tv.core.storage.WebDavSyncManager.normalizeBackupUrl("ftp://invalid"))
    }

    @Test
    fun audioDelayProcessorClampsStepsAndComputesExactPcmBytes() {
        val proc = com.glint.tv.core.player.AudioDelayProcessor()
        assertEquals(0, proc.delayMs)
        assertEquals(50, proc.stepDelayMs(50))
        assertEquals(-50, proc.stepDelayMs(-100))
        proc.setDelayMs(9999)
        assertEquals(com.glint.tv.core.player.AudioDelayProcessor.MAX_DELAY_MS, proc.delayMs)
        proc.setDelayMs(-9999)
        assertEquals(com.glint.tv.core.player.AudioDelayProcessor.MIN_DELAY_MS, proc.delayMs)
        // 48kHz stereo 16-bit PCM (4 bytes/frame) * 100ms = 4800 frames * 4 = 19,200 bytes
        assertEquals(19_200, proc.computeDelayBytes(48_000, 4, 100))
    }

    @Test
    fun externalPlayerHeadersAndWatchNextDeepLinkFormatCleanly() {
        val arr = com.glint.tv.core.player.ExternalPlayerHelper.buildHeaderKeyValueArray(
            linkedMapOf("User-Agent" to "GlintTV", "Referer" to "https://example.com/")
        )
        assertEquals(listOf("User-Agent", "GlintTV", "Referer", "https://example.com/"), arr.toList())
        val uri = com.glint.tv.core.tv.WatchNextPublisher.buildDeepLinkUri("movie:dune", "沙丘")
        assertTrue(uri.startsWith("glinttv://watch?key=movie%3Adune&title="))
    }

    @Test
    fun onlineSubtitleSearcherCleansQueriesAndExtractsBestChineseEntryFromZip() {
        assertEquals("沙丘 2024", com.glint.tv.core.player.OnlineSubtitleSearcher.cleanSearchQuery("沙丘 4K HDR 中字", "2024"))
        assertTrue(
            com.glint.tv.core.player.OnlineSubtitleSearcher.scoreSubtitleEntryName("movie.chs&eng.srt") >
                com.glint.tv.core.player.OnlineSubtitleSearcher.scoreSubtitleEntryName("movie.eng.srt")
        )
        assertTrue(com.glint.tv.core.player.OnlineSubtitleSearcher.scoreSubtitleEntryName("__MACOSX/._movie.srt") < 0)

        // Build an in-memory ZIP with macOS junk + English SRT + Simplified Chinese GB18030 SRT
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("__MACOSX/._junk.srt"))
            zos.write("junk".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(java.util.zip.ZipEntry("Dune.eng.srt"))
            zos.write("1\n00:00:01,000 --> 00:00:03,000\nHello\n".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(java.util.zip.ZipEntry("Dune.chs.srt"))
            zos.write("1\n00:00:01,000 --> 00:00:03,000\n沙丘中文字幕\n".toByteArray(java.nio.charset.Charset.forName("GB18030")))
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()
        assertTrue(com.glint.tv.core.player.OnlineSubtitleSearcher.isZipHeader(zipBytes))
        val best = com.glint.tv.core.player.OnlineSubtitleSearcher.extractBestSubtitleFromZip(zipBytes)
        assertNotNull(best)
        assertEquals("Dune.chs.srt", best!!.first)
        assertEquals("srt", best.second)
        val decoded = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(best.third)
        assertTrue(decoded.text.contains("沙丘中文字幕"))
    }

    @Test
    fun introSkipServiceAndCustomDanmuApiNormalizeAndMatchAccurately() {
        val aniSkipJson = """
            {"found":true,"results":[
              {"skipType":"op","interval":{"startTime":15.0,"endTime":105.0}},
              {"skipType":"ed","interval":{"startTime":1310.0,"endTime":1400.0}}
            ]}
        """.trimIndent()
        val segs = com.glint.tv.core.player.IntroSkipService.parseAniSkipJson(aniSkipJson)
        assertEquals(2, segs.size)
        val active = com.glint.tv.core.player.IntroSkipService.findActiveSegment(segs, 42_000L)
        assertNotNull(active)
        assertEquals(com.glint.tv.core.player.IntroSkipService.SegmentType.INTRO, active!!.type)
        assertEquals(105_000L, active.endMs)
        assertNull(com.glint.tv.core.player.IntroSkipService.findActiveSegment(segs, 200_000L))

        assertEquals(
            "https://danmu.example.com/tok123",
            com.glint.tv.core.danmaku.DanmakuMatchService.normalizeCustomDanmuBase("https://danmu.example.com/tok123/api/v2/")
        )
        val prevProvider = com.glint.tv.core.danmaku.DanmakuMatchService.customDanmuApiBaseProvider
        try {
            com.glint.tv.core.danmaku.DanmakuMatchService.customDanmuApiBaseProvider = { "https://danmu.example.com" }
            assertEquals(
                com.glint.tv.core.danmaku.DanmakuPlatform.DANDANPLAY,
                com.glint.tv.core.danmaku.DanmakuMatchService.platformOrder("国产剧").first()
            )
        } finally {
            com.glint.tv.core.danmaku.DanmakuMatchService.customDanmuApiBaseProvider = prevProvider
        }
    }

    @Test
    fun panFilterFamilySafeModeBlocksSensitiveGenresCleanly() {
        val prev = com.glint.tv.core.config.PanFilter.familySafeMode
        try {
            com.glint.tv.core.config.PanFilter.familySafeMode = false
            assertFalse(com.glint.tv.core.config.PanFilter.isTrailerOrNoiseItem("寂静岭", "", "恐怖/惊悚", "2024"))

            com.glint.tv.core.config.PanFilter.familySafeMode = true
            assertTrue(com.glint.tv.core.config.PanFilter.isTrailerOrNoiseItem("寂静岭", "", "恐怖/惊悚", "2024"))
            assertFalse(com.glint.tv.core.config.PanFilter.isTrailerOrNoiseItem("疯狂动物城", "", "动画/喜剧", "2025"))
        } finally {
            com.glint.tv.core.config.PanFilter.familySafeMode = prev
        }
    }
}
