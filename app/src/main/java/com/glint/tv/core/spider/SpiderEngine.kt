package com.glint.tv.core.spider

import android.net.Uri
import android.util.Log
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderNull
import com.github.catvod.net.OkHttp
import com.glint.tv.core.config.MultiRepoManager
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.model.ParseRule
import com.glint.tv.core.model.PlayEpisode
import com.glint.tv.core.model.PlayFlagGroup
import com.glint.tv.core.model.RawCategory
import com.glint.tv.core.model.ResolvedPlayUrl
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.model.VodDetail
import com.glint.tv.core.model.VodItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class HomePayload(
    val categories: List<RawCategory>,
    val items: List<VodItem>
)

/**
 * Unified execution engine over:
 * - type = 0: XML MacCMS
 * - type = 1: JSON MacCMS
 * - type = 3: CatVod Jar Spider & QuickJS Spider (via per-repo isolated JarLoader/JsLoader)
 * - type = 4: Remote HTTP CatVod API
 *
 * Enforces strict per-request timeouts, records health/latency metrics, and strips pan lines/cookies.
 */
class SpiderEngine(
    private val repoManager: MultiRepoManager,
    private val healthEngine: SourceHealthEngine,
    private val pluginClient: SpiderPluginClient? = null
) {

    companion object {
        private const val TAG = "SpiderEngine"
        private const val UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        fun sanitizeDuration(raw: String?): String {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty() || s == "0") return ""
            // HH:MM:SS or MM:SS
            val hms = Regex("^(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$").find(s)
            if (hms != null) {
                val a = hms.groupValues[1].toIntOrNull() ?: 0
                val b = hms.groupValues[2].toIntOrNull() ?: 0
                val hasThird = hms.groupValues[3].isNotEmpty()
                val mins = if (hasThird) a * 60 + b else a
                return if (mins in 1..600) "${mins}分钟" else ""
            }
            val minMatch = Regex("(\\d{1,3})\\s*(?:分钟|分|min|m)", RegexOption.IGNORE_CASE).find(s)
            if (minMatch != null) {
                val mins = minMatch.groupValues[1].toIntOrNull() ?: 0
                return if (mins in 1..600) "${mins}分钟" else ""
            }
            val bare = s.toIntOrNull()
            if (bare != null) {
                // If > 600, likely seconds (e.g. 7200s -> 120分钟)
                val mins = if (bare > 600) bare / 60 else bare
                return if (mins in 1..600) "${mins}分钟" else ""
            }
            return ""
        }
    }

    private val categoryCache = ConcurrentHashMap<String, List<RawCategory>>()
    private val spiderExecutor = ThreadPoolExecutor(
        6,
        20,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64)
    ) { r, _ ->
        // Explicitly cancel rejected futures so callers in runHardTimeout never block until timeout
        if (r is java.util.concurrent.Future<*>) {
            r.cancel(false)
        }
    }.apply { allowCoreThreadTimeOut(true) }

    fun clearCaches() {
        categoryCache.clear()
    }

    fun getCachedCategories(siteKey: String): List<RawCategory>? = categoryCache[siteKey]

    private fun obtainSpider(site: SiteConfig): Spider {
        val runtime = repoManager.getRuntimeForSite(site) ?: return SpiderNull()
        val api = site.api
        return try {
            if (api.startsWith("csp_", true)) {
                runtime.jarLoader.getSpider(site.rawKey, api, site.ext, site.jar)
            } else if (api.endsWith(".js", true) || api.contains("drpy", true) || api.startsWith("assets://", true)) {
                runtime.jsLoader.getSpider(site.rawKey, api, site.ext, site.jar)
            } else {
                SpiderNull()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "obtainSpider failed for ${site.name}: ${e.message}")
            SpiderNull()
        }
    }

    fun proxyInvoke(params: Map<String, String>): Array<Any>? {
        if (PanFilter.isPanProxyParams(params)) {
            Log.i(TAG, "Blocked cloud-drive spider proxy request: do=${params["do"]} type=${params["type"]}")
            return null
        }
        val client = pluginClient
        if (client != null) {
            val remote = runCatching { client.proxyInvoke(params) }.getOrNull()
            if (remote != null) return remote
        }
        for (rt in repoManager.getAllRuntimes()) {
            val res = runCatching { rt.jarLoader.proxyInvoke(params) }.getOrNull()
            if (res != null) return res
            val jsRes = runCatching { rt.jsLoader.proxyInvoke(params) }.getOrNull()
            if (jsRes != null) return jsRes
        }
        return null
    }

    private fun invokeIsolatedSpider(
        site: SiteConfig,
        op: String,
        extraParams: JSONObject? = null,
        timeoutMs: Long = 8000L
    ): SpiderPluginClient.PluginCallResult? {
        val client = pluginClient ?: return null
        val rt = repoManager.getRuntimeForSite(site) ?: return SpiderPluginClient.PluginCallResult(ok = false, nullSpider = true)
        return client.callSpider(
            repoId = rt.repoId,
            mainJar = rt.mainJar,
            rawKey = site.rawKey,
            api = site.api,
            ext = site.ext,
            jar = site.jar,
            op = op,
            extraParams = extraParams,
            timeoutMs = timeoutMs
        )
    }

    private suspend fun <T> runHardTimeout(timeoutMs: Long, block: () -> T?): T? = withContext(Dispatchers.IO) {
        val future = spiderExecutor.submit(Callable {
            try {
                block()
            } catch (t: Throwable) {
                Log.w(TAG, "Spider task threw: ${t.message}")
                null
            }
        })
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: Throwable) {
            future.cancel(true)
            null
        }
    }

    suspend fun fetchHome(site: SiteConfig, timeoutMs: Long = 5500L): HomePayload? {
        val start = System.currentTimeMillis()
        val result = runHardTimeout(timeoutMs) {
            when (site.type) {
                3 -> {
                    val isolated = invokeIsolatedSpider(site, "home", timeoutMs = timeoutMs)
                    if (isolated != null) {
                        if (!isolated.ok || isolated.nullSpider) return@runHardTimeout null
                        var payload = parseHomeJson(isolated.data, site)
                        if (payload != null && payload.items.isEmpty() && isolated.extra.isNotBlank()) {
                            payload = payload.copy(items = parseVodListJson(isolated.extra, site))
                        }
                        payload
                    } else {
                        val sp = obtainSpider(site)
                        if (sp is SpiderNull) return@runHardTimeout null
                        val homeJson = sp.homeContent(false)
                        var payload = parseHomeJson(homeJson, site)
                        if (payload != null && payload.items.isEmpty()) {
                            val extra = runCatching { sp.homeVideoContent() }.getOrNull()
                            if (!extra.isNullOrBlank()) {
                                val extraItems = parseVodListJson(extra, site)
                                payload = payload.copy(items = extraItems)
                            }
                        }
                        payload
                    }
                }
                1, 4 -> {
                    val url = buildCmsUrl(site.api, mapOf("ac" to "videolist"))
                    val text = httpGet(url, timeoutMs) ?: return@runHardTimeout null
                    parseHomeJson(text, site)
                }
                0 -> {
                    val text = httpGet(site.api, timeoutMs) ?: return@runHardTimeout null
                    parseHomeXml(text, site)
                }
                else -> null
            }
        }
        val elapsed = System.currentTimeMillis() - start
        if (result != null && (result.categories.isNotEmpty() || result.items.isNotEmpty())) {
            if (result.categories.isNotEmpty()) categoryCache[site.key] = result.categories
            healthEngine.recordApiSuccess(site.key, elapsed)
            Log.i(TAG, "fetchHome ok [${site.repoTag}·${site.displayName}] cats=${result.categories.size} items=${result.items.size} in ${elapsed}ms")
            return result
        }
        healthEngine.recordFailure(site.key)
        Log.w(TAG, "fetchHome empty/timeout [${site.repoTag}·${site.displayName}] in ${elapsed}ms")
        return null
    }

    suspend fun fetchCategory(
        site: SiteConfig,
        tid: String,
        page: Int = 1,
        filters: Map<String, String> = emptyMap(),
        timeoutMs: Long = 6000L
    ): List<VodItem> {
        val start = System.currentTimeMillis()
        val items = runHardTimeout(timeoutMs) {
            when (site.type) {
                3 -> {
                    val isolated = invokeIsolatedSpider(
                        site,
                        "category",
                        JSONObject().apply {
                            put("tid", tid)
                            put("page", page.toString())
                            if (filters.isNotEmpty()) {
                                put("filters", JSONObject().apply {
                                    for ((k, v) in filters) put(k, v)
                                })
                            }
                        },
                        timeoutMs = timeoutMs
                    )
                    if (isolated != null) {
                        if (!isolated.ok || isolated.nullSpider) return@runHardTimeout emptyList()
                        parseVodListJson(isolated.data, site)
                    } else {
                        val sp = obtainSpider(site)
                        if (sp is SpiderNull) return@runHardTimeout emptyList()
                        val extMap = HashMap(filters)
                        val json = sp.categoryContent(tid, page.toString(), extMap.isNotEmpty(), extMap)
                        parseVodListJson(json, site)
                    }
                }
                1, 4 -> {
                    val params = linkedMapOf("ac" to "detail", "t" to tid, "pg" to page.toString())
                    val text = httpGet(buildCmsUrl(site.api, params), timeoutMs) ?: return@runHardTimeout emptyList()
                    parseVodListJson(text, site)
                }
                0 -> {
                    val params = linkedMapOf("ac" to "videolist", "t" to tid, "pg" to page.toString())
                    val text = httpGet(buildCmsUrl(site.api, params), timeoutMs) ?: return@runHardTimeout emptyList()
                    parseVodListXml(text, site)
                }
                else -> emptyList()
            }
        } ?: emptyList()

        val elapsed = System.currentTimeMillis() - start
        if (items.isNotEmpty()) {
            healthEngine.recordApiSuccess(site.key, elapsed)
            Log.i(TAG, "fetchCategory ok [${site.repoTag}·${site.displayName}] tid=$tid pg=$page count=${items.size} in ${elapsed}ms")
        } else {
            healthEngine.recordFailure(site.key)
        }
        return items
    }

    suspend fun search(site: SiteConfig, keyword: String, timeoutMs: Long = 5500L): List<VodItem> {
        if (!site.searchable || keyword.isBlank()) return emptyList()
        val start = System.currentTimeMillis()
        val items = runHardTimeout(timeoutMs) {
            when (site.type) {
                3 -> {
                    val isolated = invokeIsolatedSpider(
                        site,
                        "search",
                        JSONObject().apply {
                            put("keyword", keyword)
                            put("quick", true)
                        },
                        timeoutMs = timeoutMs
                    )
                    if (isolated != null) {
                        if (!isolated.ok || isolated.nullSpider) return@runHardTimeout emptyList()
                        parseVodListJson(isolated.data, site)
                    } else {
                        val sp = obtainSpider(site)
                        if (sp is SpiderNull) return@runHardTimeout emptyList()
                        val json = sp.searchContent(keyword, true)
                        parseVodListJson(json, site)
                    }
                }
                1, 4 -> {
                    val url = buildCmsUrl(site.api, mapOf("ac" to "detail", "wd" to keyword))
                    val text = httpGet(url, timeoutMs) ?: return@runHardTimeout emptyList()
                    parseVodListJson(text, site)
                }
                0 -> {
                    val url = buildCmsUrl(site.api, mapOf("wd" to keyword))
                    val text = httpGet(url, timeoutMs) ?: return@runHardTimeout emptyList()
                    parseVodListXml(text, site)
                }
                else -> emptyList()
            }
        } ?: emptyList()

        val elapsed = System.currentTimeMillis() - start
        if (items.isNotEmpty()) {
            healthEngine.recordApiSuccess(site.key, elapsed)
            Log.i(TAG, "search ok [${site.repoTag}·${site.displayName}] q=$keyword count=${items.size} in ${elapsed}ms")
        }
        return items
    }

    suspend fun fetchDetail(site: SiteConfig, vodId: String, timeoutMs: Long = 8000L): VodDetail? {
        val start = System.currentTimeMillis()
        val detail = runHardTimeout(timeoutMs) {
            when (site.type) {
                3 -> {
                    val isolated = invokeIsolatedSpider(
                        site,
                        "detail",
                        JSONObject().apply { put("vodId", vodId) },
                        timeoutMs = timeoutMs
                    )
                    if (isolated != null) {
                        if (!isolated.ok || isolated.nullSpider) return@runHardTimeout null
                        parseDetailJson(isolated.data, site, vodId)
                    } else {
                        val sp = obtainSpider(site)
                        if (sp is SpiderNull) return@runHardTimeout null
                        val json = sp.detailContent(listOf(vodId))
                        parseDetailJson(json, site, vodId)
                    }
                }
                1, 4 -> {
                    val url = buildCmsUrl(site.api, mapOf("ac" to "detail", "ids" to vodId))
                    val text = httpGet(url, timeoutMs) ?: return@runHardTimeout null
                    parseDetailJson(text, site, vodId)
                }
                0 -> {
                    val url = buildCmsUrl(site.api, mapOf("ac" to "videolist", "ids" to vodId))
                    val text = httpGet(url, timeoutMs) ?: return@runHardTimeout null
                    parseDetailXml(text, site, vodId)
                }
                else -> null
            }
        }

        val elapsed = System.currentTimeMillis() - start
        if (detail != null && detail.flagGroups.isNotEmpty()) {
            healthEngine.recordApiSuccess(site.key, elapsed)
            Log.i(TAG, "fetchDetail ok [${site.repoTag}·${site.displayName}] flags=${detail.flagGroups.size} eps=${detail.flagGroups.first().episodes.size} in ${elapsed}ms")
        } else if (detail != null && detail.flagGroups.isEmpty() && detail.filteredPanFlagCount > 0) {
            // Every single play line returned by this site was a cloud-drive line -> auto-learn & blacklist
            if (!site.api.contains("libvio", ignoreCase = true)) {
                PanFilter.markRuntimePanSite(site.api)
                repoManager.removeRuntimeLearnedPanSites()
            }
            healthEngine.recordFailure(site.key)
            Log.i(TAG, "fetchDetail pan-only [${site.repoTag}·${site.displayName}] filtered=${detail.filteredPanFlagCount}, learned & removed")
        } else if (detail == null) {
            healthEngine.recordFailure(site.key)
        }
        return detail
    }

    suspend fun resolvePlayUrl(
        site: SiteConfig,
        flagName: String,
        episodeUrl: String,
        timeoutMs: Long = 10_000L
    ): ResolvedPlayUrl {
        if (PanFilter.isPanPlayUrl(episodeUrl) || PanFilter.isPanPlayFlag(flagName)) {
            return ResolvedPlayUrl(errorMessage = "已拦截网盘线路", isPanCookieError = true)
        }
        val runtime = repoManager.getRuntimeForSite(site)
        val vipFlags = runtime?.parses?.flatMap { it.flags }?.distinct() ?: emptyList()

        return runHardTimeout(timeoutMs) {
            var rawUrl = episodeUrl
            val headers = LinkedHashMap<String, String>()
            var parseFlag = 0
            var jxFlag = 0
            var danmaku = ""
            var subUrl = ""

            if (site.type == 3) {
                val resJson = invokeIsolatedSpider(
                    site,
                    "player",
                    JSONObject().apply {
                        put("flag", flagName)
                        put("episodeUrl", episodeUrl)
                        put("vipFlags", JSONArray(vipFlags))
                    },
                    timeoutMs = timeoutMs
                )?.let { if (it.ok && !it.nullSpider) it.data else null }
                    ?: run {
                        if (pluginClient != null) null
                        else {
                            val sp = obtainSpider(site)
                            if (sp !is SpiderNull) sp.playerContent(flagName, episodeUrl, vipFlags) else null
                        }
                    }
                if (!resJson.isNullOrBlank()) {
                    val obj = JSONObject(resJson)
                    rawUrl = obj.optString("url", episodeUrl).trim()
                    parseFlag = obj.optInt("parse", 0)
                    jxFlag = obj.optInt("jx", 0)
                    danmaku = obj.optString("danmaku", "").trim()
                    subUrl = obj.optString("subt", "").trim()
                    val msg = obj.optString("msg", "").trim()
                    if (PanFilter.isPanCookieErrorMsg(msg) || PanFilter.isPanCookieErrorMsg(rawUrl)) {
                        PanFilter.markRuntimePanSite(site.api)
                        repoManager.removeRuntimeLearnedPanSites()
                        return@runHardTimeout ResolvedPlayUrl(
                            errorMessage = msg.ifEmpty { "检测到隐蔽网盘源（需网盘Cookie），已自动拉黑" },
                            isPanCookieError = true
                        )
                    }
                    parseHeaders(obj.opt("header"), headers)
                } else if (!looksPlayable(episodeUrl)) {
                    // Fail fast when isolated spider returns empty/error on an opaque ID instead of wasting 22s sniffing it.
                    return@runHardTimeout ResolvedPlayUrl(errorMessage = "插件解析失败，切换备用源")
                }
            } else if (site.type == 4) {
                val url = buildCmsUrl(site.api, mapOf("play" to episodeUrl, "flag" to flagName))
                val resJson = httpGet(url, timeoutMs)
                if (!resJson.isNullOrBlank()) {
                    val obj = JSONObject(resJson)
                    rawUrl = obj.optString("url", episodeUrl).trim()
                    parseFlag = obj.optInt("parse", 0)
                    jxFlag = obj.optInt("jx", 0)
                    parseHeaders(obj.opt("header"), headers)
                }
            }

            if (PanFilter.isPanPlayUrl(rawUrl) || PanFilter.isPanCookieErrorMsg(rawUrl)) {
                if (!site.api.contains("libvio", ignoreCase = true)) {
                    PanFilter.markRuntimePanSite(site.api)
                    repoManager.removeRuntimeLearnedPanSites()
                }
                return@runHardTimeout ResolvedPlayUrl(errorMessage = "已拦截网盘播放地址并自动拉黑该源", isPanCookieError = true)
            }

            if (rawUrl.isNotBlank() && parseFlag == 0 && jxFlag == 0 && looksPlayable(rawUrl)) {
                Log.i(TAG, "resolvePlayUrl direct [${site.repoTag}·${site.displayName}] -> ${rawUrl.take(80)}")
                return@runHardTimeout ResolvedPlayUrl(
                    url = rawUrl,
                    headers = headers,
                    parseNeeded = false,
                    danmakuUrl = danmaku,
                    subtitleUrl = subUrl
                )
            }

            if (rawUrl.isNotBlank() && (parseFlag == 1 || jxFlag == 1 || !looksPlayable(rawUrl))) {
                val parses = runtime?.parses.orEmpty()
                val matchingJsonParses = parses.filter { it.type == 1 && (it.flags.isEmpty() || it.flags.any { f -> flagName.contains(f, true) }) }
                    .ifEmpty { parses.filter { it.type == 1 } }

                for (p in matchingJsonParses.take(3)) {
                    val parsed = tryJsonParse(p, rawUrl)
                    if (parsed != null && parsed.url.isNotBlank()) {
                        return@runHardTimeout parsed.copy(
                            danmakuUrl = danmaku.ifEmpty { parsed.danmakuUrl },
                            subtitleUrl = subUrl.ifEmpty { parsed.subtitleUrl }
                        )
                    }
                }

                if (site.playUrl.isNotBlank() && !rawUrl.startsWith(site.playUrl)) {
                    return@runHardTimeout ResolvedPlayUrl(
                        url = rawUrl,
                        headers = headers,
                        parseNeeded = true,
                        jxUrl = site.playUrl + rawUrl,
                        danmakuUrl = danmaku,
                        subtitleUrl = subUrl
                    )
                }

                val webParse = parses.firstOrNull { it.type == 0 }
                val targetJx = if (webParse != null) webParse.url + rawUrl else rawUrl
                return@runHardTimeout ResolvedPlayUrl(
                    url = rawUrl,
                    headers = headers,
                    parseNeeded = !looksPlayable(rawUrl),
                    jxUrl = targetJx,
                    danmakuUrl = danmaku,
                    subtitleUrl = subUrl
                )
            }

            ResolvedPlayUrl(url = rawUrl, headers = headers, errorMessage = if (rawUrl.isBlank()) "源未返回播放地址" else "")
        } ?: ResolvedPlayUrl(errorMessage = "解析播放地址超时")
    }

    private fun tryJsonParse(parse: ParseRule, rawUrl: String): ResolvedPlayUrl? {
        return try {
            val reqUrl = parse.url + URLEncoder.encode(rawUrl, "UTF-8")
            val b = Request.Builder().url(reqUrl).header("User-Agent", UA)
            parse.headers.forEach { (k, v) -> b.header(k, v) }
            OkHttp.client(4000L).newCall(b.build()).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body?.string() ?: return null
                val obj = JSONObject(body)
                val url = obj.optString("url").trim()
                if (url.isBlank() || !url.startsWith("http", true)) return null
                val hdrs = LinkedHashMap<String, String>()
                parseHeaders(obj.opt("header"), hdrs)
                ResolvedPlayUrl(url = url, headers = hdrs, parseNeeded = false)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun looksPlayable(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("http://127.0.0.1:") || lower.startsWith("http://localhost:")) return true
        if (lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".flv")
            || lower.contains(".mkv") || lower.contains(".ts") || lower.contains(".mpd")
            || lower.contains("m3u8") || lower.contains("rtsp://") || lower.contains("rtmp://")
        ) return true
        // Avoid treating HTML pages as direct video
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.contains("v.qq.com")
            || lower.contains("iqiyi.com") || lower.contains("youku.com") || lower.contains("mgtv.com")
        ) return false
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private fun parseHeaders(raw: Any?, out: MutableMap<String, String>) {
        when (raw) {
            is JSONObject -> raw.keys().forEach { k ->
                val v = raw.optString(k)
                if (v.isNotBlank()) out[k] = v
            }
            is String -> if (raw.trim().startsWith("{")) {
                runCatching {
                    val o = JSONObject(raw)
                    o.keys().forEach { k ->
                        val v = o.optString(k)
                        if (v.isNotBlank()) out[k] = v
                    }
                }
            }
        }
    }

    private fun parseHomeJson(json: String?, site: SiteConfig): HomePayload? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val classes = mutableListOf<RawCategory>()
        val classArr = obj.optJSONArray("class")
        if (classArr != null) {
            for (i in 0 until classArr.length()) {
                val c = classArr.optJSONObject(i) ?: continue
                val id = c.optString("type_id").trim()
                val name = c.optString("type_name").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    if (site.categories.isEmpty() || site.categories.any { name.contains(it, true) }) {
                        classes.add(RawCategory(id, name))
                    }
                }
            }
        }
        val items = parseVodArray(obj.optJSONArray("list"), site)
        return HomePayload(classes, items)
    }

    private fun parseVodListJson(json: String?, site: SiteConfig): List<VodItem> {
        if (json.isNullOrBlank()) return emptyList()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        return parseVodArray(obj.optJSONArray("list"), site)
    }

    private fun sanitizeYear(raw: String): String {
        val m = Regex("(19|20)\\d{2}").find(raw.trim()) ?: return ""
        val y = m.value.toIntOrNull() ?: return ""
        return if (y in 1900..2035) y.toString() else ""
    }

    private fun sanitizePerson(raw: String): String {
        val s = raw.trim()
        if (PanFilter.isGarbageMetaText(s)) return ""
        // Strip spider garbage hashes (e.g. 32~128 char hex strings) or pure numbers
        if (s.matches(Regex("^[0-9a-fA-F]{16,}$")) || s.matches(Regex("^\\d+$"))) return ""
        return s
    }

    private fun parseVodArray(arr: JSONArray?, site: SiteConfig): List<VodItem> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<VodItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("vod_id").trim()
            val name = o.optString("vod_name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val remarks = o.optString("vod_remarks").trim()
            val year = sanitizeYear(o.optString("vod_year"))
            val typeName = o.optString("type_name").trim()
            if (PanFilter.isTrailerOrNoiseItem(name, remarks, typeName, year)) continue
            val rawScore = o.optString("vod_douban_score").ifBlank { o.optString("vod_score") }.trim()
            val parsedScore = rawScore.toFloatOrNull()?.takeIf { it in 0.5f..10.0f } ?: 0f
            list.add(
                VodItem(
                    siteKey = site.key,
                    siteName = site.displayName,
                    repoTag = site.repoTag,
                    vodId = id,
                    title = name,
                    pic = o.optString("vod_pic").trim(),
                    remarks = remarks,
                    year = year,
                    area = o.optString("vod_area").trim(),
                    language = o.optString("vod_lang").trim(),
                    duration = sanitizeDuration(o.optString("vod_duration")),
                    typeName = typeName,
                    rating = parsedScore,
                    actor = sanitizePerson(o.optString("vod_actor")),
                    director = sanitizePerson(o.optString("vod_director")),
                    content = cleanHtml(o.optString("vod_content").trim()),
                    playFrom = o.optString("vod_play_from").trim(),
                    playUrl = o.optString("vod_play_url").trim()
                )
            )
        }
        return list
    }

    private fun parseDetailJson(json: String?, site: SiteConfig, fallbackVodId: String): VodDetail? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("list")
        val o = if (arr != null && arr.length() > 0) arr.optJSONObject(0) else obj
        if (o == null) return null

        val playFrom = o.optString("vod_play_from").trim()
        val playUrl = o.optString("vod_play_url").trim()
        val (groups, filteredPan) = parsePlayGroups(playFrom, playUrl)

        return VodDetail(
            siteKey = site.key,
            siteName = site.displayName,
            repoTag = site.repoTag,
            vodId = o.optString("vod_id").ifBlank { fallbackVodId },
            title = o.optString("vod_name").trim(),
            pic = o.optString("vod_pic").trim(),
            year = sanitizeYear(o.optString("vod_year")),
            area = o.optString("vod_area").trim(),
            duration = sanitizeDuration(o.optString("vod_duration")),
            typeName = o.optString("type_name").trim(),
            actor = sanitizePerson(o.optString("vod_actor")),
            director = sanitizePerson(o.optString("vod_director")),
            remarks = o.optString("vod_remarks").trim(),
            content = cleanHtml(o.optString("vod_content").trim()),
            flagGroups = groups,
            filteredPanFlagCount = filteredPan
        )
    }

    private fun parseHomeXml(xml: String, site: SiteConfig): HomePayload {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val classes = doc.select("class > ty").mapNotNull { el ->
            val id = el.attr("id").trim()
            val name = el.text().trim()
            if (id.isNotEmpty() && name.isNotEmpty()) RawCategory(id, name) else null
        }
        val items = parseVodListXml(xml, site)
        return HomePayload(classes, items)
    }

    private fun parseVodListXml(xml: String, site: SiteConfig): List<VodItem> {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        return doc.select("list > video").mapNotNull { el ->
            val id = el.selectFirst("id")?.text()?.trim().orEmpty()
            val name = el.selectFirst("name")?.text()?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            val remarks = el.selectFirst("note")?.text()?.trim().orEmpty()
            val year = sanitizeYear(el.selectFirst("year")?.text()?.trim().orEmpty())
            val typeName = el.selectFirst("type")?.text()?.trim().orEmpty()
            if (PanFilter.isTrailerOrNoiseItem(name, remarks, typeName, year)) return@mapNotNull null
            VodItem(
                siteKey = site.key,
                siteName = site.displayName,
                repoTag = site.repoTag,
                vodId = id,
                title = name,
                pic = el.selectFirst("pic")?.text()?.trim().orEmpty(),
                remarks = remarks,
                year = year,
                area = el.selectFirst("area")?.text()?.trim().orEmpty(),
                duration = sanitizeDuration(el.selectFirst("duration")?.text()),
                typeName = typeName
            )
        }
    }

    private fun parseDetailXml(xml: String, site: SiteConfig, fallbackVodId: String): VodDetail? {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val el = doc.selectFirst("list > video") ?: return null
        val dds = el.select("dl > dd")
        val flags = dds.map { it.attr("flag").ifBlank { "默认线路" } }
        val urls = dds.map { it.text().trim() }
        val (groups, filteredPan) = parsePlayGroups(flags.joinToString("$$$"), urls.joinToString("$$$"))
        return VodDetail(
            siteKey = site.key,
            siteName = site.displayName,
            repoTag = site.repoTag,
            vodId = el.selectFirst("id")?.text()?.trim().orEmpty().ifEmpty { fallbackVodId },
            title = el.selectFirst("name")?.text()?.trim().orEmpty(),
            pic = el.selectFirst("pic")?.text()?.trim().orEmpty(),
            year = el.selectFirst("year")?.text()?.trim().orEmpty(),
            area = el.selectFirst("area")?.text()?.trim().orEmpty(),
            duration = sanitizeDuration(el.selectFirst("duration")?.text()),
            typeName = el.selectFirst("type")?.text()?.trim().orEmpty(),
            actor = el.selectFirst("actor")?.text()?.trim().orEmpty(),
            director = el.selectFirst("director")?.text()?.trim().orEmpty(),
            remarks = el.selectFirst("note")?.text()?.trim().orEmpty(),
            content = cleanHtml(el.selectFirst("des")?.text()?.trim().orEmpty()),
            flagGroups = groups,
            filteredPanFlagCount = filteredPan
        )
    }

    fun parsePlayGroups(playFrom: String, playUrl: String): Pair<List<PlayFlagGroup>, Int> {
        if (playUrl.isBlank()) return emptyList<PlayFlagGroup>() to 0
        val flags = playFrom.split("$$$")
        val urlBlocks = playUrl.split("$$$")
        val groups = mutableListOf<PlayFlagGroup>()
        var filteredPanCount = 0

        for (i in urlBlocks.indices) {
            val flag = flags.getOrNull(i)?.trim().orEmpty().ifEmpty { "线路${i + 1}" }
            if (PanFilter.isPanPlayFlag(flag)) {
                filteredPanCount++
                continue
            }
            val block = urlBlocks[i].trim()
            if (block.isEmpty()) continue
            val eps = mutableListOf<PlayEpisode>()
            val rawEps = block.split("#")
            for (rawEp in rawEps) {
                val trimmed = rawEp.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split("$", limit = 2)
                val epName = if (parts.size == 2) parts[0].trim() else "第${eps.size + 1}集"
                val epUrl = if (parts.size == 2) parts[1].trim() else parts[0].trim()
                if (epUrl.isEmpty() || PanFilter.isPanPlayUrl(epUrl) || PanFilter.isTrailerEpisodeName(epName)) continue
                eps.add(PlayEpisode(index = eps.size, name = epName.ifEmpty { "第${eps.size + 1}集" }, url = epUrl))
            }
            if (eps.isNotEmpty()) {
                groups.add(PlayFlagGroup(flagName = flag, episodes = eps))
            } else {
                filteredPanCount++
            }
        }
        // Prefer complete play lines (most episodes first) so full seasons are chosen over short teasers
        groups.sortByDescending { it.episodes.size }
        return groups to filteredPanCount
    }

    private fun buildCmsUrl(api: String, params: Map<String, String>): String {
        val builder = Uri.parse(api).buildUpon()
        params.forEach { (k, v) -> builder.appendQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun httpGet(url: String, timeoutMs: Long): String? {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            OkHttp.client(timeoutMs).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                res.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        val cleaned = Jsoup.parse(raw).text().replace(Regex("\\s+"), " ").trim()
        return if (PanFilter.isGarbageMetaText(cleaned)) "" else cleaned
    }
}
