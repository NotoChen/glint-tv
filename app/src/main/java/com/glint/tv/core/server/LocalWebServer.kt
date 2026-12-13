package com.glint.tv.core.server

import android.util.Log
import com.github.catvod.CatVodHost
import com.glint.tv.GlintApp
import com.glint.tv.core.catalog.UnifiedCatalogService
import com.glint.tv.core.config.MultiRepoManager
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.db.FavoriteEntity
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.spider.SpiderEngine
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

data class NowPlayingSnapshot(
    val active: Boolean = false,
    val title: String = "",
    val episode: String = "",
    val source: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

data class CastUrlRequest(
    val url: String,
    val title: String
)

/**
 * Built-in port 9978 local HTTP server:
 * 1. Serves `/proxy` for CatVod spiders (local m3u8/ts/image proxy).
 * 2. Serves UTF-8-safe JSON APIs & Dark Glass Web Console for phone/PC repo management & search push.
 */
class LocalWebServer(
    port: Int,
    private val repoManager: MultiRepoManager,
    private val spiderEngine: SpiderEngine,
    private val catalogService: UnifiedCatalogService,
    private val healthEngine: SourceHealthEngine
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "LocalWebServer"
        const val DEFAULT_PORT = 9978
        const val HEADER_PAIRING = "x-glint-pair"

        /**
         * Validates Host and Origin headers to block LAN DNS-rebinding & cross-site CSRF attacks.
         * Only numeric IP literals (`127.0.0.1`, `192.168.x.x`, `10.x.x.x`, `172.16-31.x.x`, `[::1]`) or `localhost`
         * are permitted as `Host`; if `Origin` is present, its host must match `Host`.
         */
        fun isAllowedHostAndOrigin(hostHeader: String?, originHeader: String?): Boolean {
            val rawHost = hostHeader?.trim()?.lowercase().orEmpty()
            if (rawHost.isNotEmpty()) {
                val hostOnly = if (rawHost.startsWith("[")) {
                    rawHost.substringBefore(']') + "]"
                } else {
                    rawHost.substringBefore(':')
                }
                val validHost = hostOnly == "localhost" ||
                    hostOnly == "[::1]" ||
                    hostOnly.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
                if (!validHost) return false
            }
            val origin = originHeader?.trim().orEmpty()
            if (origin.isNotEmpty() && !origin.equals("null", ignoreCase = true)) {
                val originHostPort = origin.substringAfter("://", "").substringBefore('/').lowercase()
                if (rawHost.isNotEmpty() && originHostPort != rawHost) {
                    return false
                }
            }
            return true
        }
    }

    private class BoundedAsyncRunner : AsyncRunner {
        private val executor = java.util.concurrent.ThreadPoolExecutor(
            4,
            16,
            30L,
            java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(64),
            { r -> Thread(r, "glint-httpd").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
        private val running = java.util.Collections.synchronizedList(ArrayList<ClientHandler>())

        override fun closeAll() {
            val snapshot = synchronized(running) { ArrayList(running) }
            for (h in snapshot) runCatching { h.close() }
            executor.shutdownNow()
        }

        override fun closed(clientHandler: ClientHandler) {
            running.remove(clientHandler)
        }

        override fun exec(code: ClientHandler) {
            running.add(code)
            try {
                executor.execute(code)
            } catch (_: Throwable) {
                running.remove(code)
                runCatching { code.close() }
            }
        }
    }

    val pairingToken: String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    fun consoleUrlWithPairing(): String {
        val base = CatVodHost.getAddress(false).trimEnd('/')
        return "$base/#pair=$pairingToken"
    }

    private fun hasValidPairingToken(headers: Map<String, String>): Boolean {
        val supplied = headers[HEADER_PAIRING]?.trim().orEmpty()
        if (supplied.isEmpty()) return false
        return java.security.MessageDigest.isEqual(
            supplied.toByteArray(StandardCharsets.UTF_8),
            pairingToken.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Uncaught LocalWebServer error: ${t.message}", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    init {
        setAsyncRunner(BoundedAsyncRunner())
    }

    override fun stop() {
        runCatching { scope.cancel() }
        super.stop()
    }

    private val _pushedSearchEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val pushedSearchEvents: SharedFlow<String> = _pushedSearchEvents.asSharedFlow()

    private val _remoteCommands = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val remoteCommands: SharedFlow<String> = _remoteCommands.asSharedFlow()

    private val _castUrlEvents = MutableSharedFlow<CastUrlRequest>(extraBufferCapacity = 4)
    val castUrlEvents: SharedFlow<CastUrlRequest> = _castUrlEvents.asSharedFlow()

    private val _pushedDanmakuEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val pushedDanmakuEvents: SharedFlow<String> = _pushedDanmakuEvents.asSharedFlow()

    private val _pushedSubtitleEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val pushedSubtitleEvents: SharedFlow<String> = _pushedSubtitleEvents.asSharedFlow()

    private val nowPlayingRef = AtomicReference(NowPlayingSnapshot())

    fun updateNowPlaying(snapshot: NowPlayingSnapshot) {
        nowPlayingRef.set(snapshot)
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method
        val queryParams = parseUtf8Query(session.queryParameterString)

        // CORS preflight (same-origin / LAN-IP only)
        if (method == Method.OPTIONS) {
            if (!isAllowedHostAndOrigin(session.headers["host"], session.headers["origin"])) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "Forbidden")
            }
            return withSecurityHeaders(newFixedLengthResponse(Response.Status.OK, "text/plain", ""), session)
        }

        // 1. CatVod Spider local proxy endpoint (loopback-only security boundary)
        if (uri == "/proxy" || uri.startsWith("/proxy/")) {
            if (!com.glint.tv.core.net.TlsCompat.isLoopbackAddress(session.remoteIpAddress)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "Loopback only")
            }
            return handleSpiderProxy(queryParams, session.headers)
        }

        // 1b. Built-in M3U8 Ad-Filter Proxy endpoint (loopback-only security boundary)
        if (uri == "/m3u8") {
            if (!com.glint.tv.core.net.TlsCompat.isLoopbackAddress(session.remoteIpAddress)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "Loopback only")
            }
            return handleM3u8AdProxy(queryParams)
        }

        // 1c. Host & Origin DNS-rebinding / LAN CSRF guard for console & REST APIs
        if (!isAllowedHostAndOrigin(session.headers["host"], session.headers["origin"])) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json; charset=utf-8", """{"error":"forbidden_origin"}""")
        }
        // Mutating API endpoints from non-loopback LAN clients require the session pairing token header
        if (method == Method.POST && uri.startsWith("/api/") &&
            !com.glint.tv.core.net.TlsCompat.isLoopbackAddress(session.remoteIpAddress) &&
            !hasValidPairingToken(session.headers)
        ) {
            return withSecurityHeaders(
                newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json; charset=utf-8", """{"error":"pairing_required"}"""),
                session
            )
        }

        // 2. REST APIs
        return when {
            uri == "/" || uri == "/index.html" -> {
                withSecurityHeaders(newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", buildConsoleHtml()), session)
            }
            uri == "/api/status" -> handleStatus()
            uri == "/api/nowplaying" -> handleNowPlaying()
            uri == "/api/remote" && method == Method.POST -> handleRemoteCommand(session)
            uri == "/api/cast" && method == Method.POST -> handleCastUrl(session)
            uri == "/api/subtitle" && method == Method.POST -> handlePushSubtitle(session)
            uri == "/api/subtitle/upload" && method == Method.POST -> handleUploadSubtitle(session)
            uri == "/api/repos" && method == Method.GET -> handleGetRepos()
            uri == "/api/repos/add" && method == Method.POST -> handleAddRepo(session)
            uri == "/api/repos/presets" && method == Method.POST -> handleImportPresetRepos()
            uri == "/api/repos/toggle" && method == Method.POST -> handleToggleRepo(session)
            uri == "/api/repos/delete" && method == Method.POST -> handleDeleteRepo(session)
            uri == "/api/repos/refresh" && method == Method.POST -> handleRefreshRepos()
            uri == "/api/speedtest" && method == Method.POST -> handleSpeedTest()
            uri == "/api/search" -> handlePushSearch(session, queryParams)
            uri == "/api/pan/clear" && method == Method.POST -> handleClearLearnedPan()
            uri == "/api/backup/export" && method == Method.GET -> handleExportBackup()
            uri == "/api/backup/import" && method == Method.POST -> handleImportBackup(session)
            uri == "/api/webdav/config" && method == Method.GET -> handleGetWebDavConfig()
            uri == "/api/webdav/config" && method == Method.POST -> handleSaveWebDavConfig(session)
            uri == "/api/webdav/upload" && method == Method.POST -> handleWebDavUpload()
            uri == "/api/webdav/restore" && method == Method.POST -> handleWebDavRestore()
            uri == "/api/danmu_server" && method == Method.GET -> handleGetDanmuServer()
            uri == "/api/danmu_server" && method == Method.POST -> handleSaveDanmuServer(session)
            // Legacy TVBox `/action` compatibility for phone push tools
            uri == "/action" -> handleLegacyAction(session, queryParams)
            else -> withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json; charset=utf-8", """{"error":"not_found"}"""))
        }
    }

    private fun handleSpiderProxy(params: Map<String, String>, headers: Map<String, String>): Response {
        val merged = LinkedHashMap<String, String>(params)
        headers.forEach { (k, v) -> if (!merged.containsKey(k)) merged[k] = v }
        val result = spiderEngine.proxyInvoke(merged)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "proxy empty")
        return try {
            val code = (result.getOrNull(0) as? Number)?.toInt() ?: 200
            val mime = (result.getOrNull(1) as? String).orEmpty().ifEmpty { "application/octet-stream" }
            val data = result.getOrNull(2)
            val status = Response.Status.lookup(code) ?: Response.Status.OK
            val resp = when (data) {
                is InputStream -> newChunkedResponse(status, mime, data)
                is ByteArray -> newFixedLengthResponse(status, mime, ByteArrayInputStream(data), data.size.toLong())
                is String -> newFixedLengthResponse(status, mime, data)
                else -> newFixedLengthResponse(status, mime, "")
            }
            @Suppress("UNCHECKED_CAST")
            val extraHeaders = result.getOrNull(3) as? Map<String, String>
            extraHeaders?.forEach { (k, v) -> resp.addHeader(k, v) }
            resp
        } catch (e: Throwable) {
            Log.w(TAG, "Spider proxy response build error: ${e.message}")
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.message ?: "proxy error")
        }
    }

    private fun handleStatus(): Response {
        val snap = repoManager.snapshot.value
        val probe = healthEngine.probeProgress.value
        val (fast, usable, broken) = healthEngine.summaryStats(snap.sites.map { it.key })
        val json = JSONObject().apply {
            put("app", "掠影 · GlintTV")
            put("version", "2.2.0")
            put("address", CatVodHost.getAddress(false))
            put("repoCount", snap.repos.size)
            put("enabledRepoCount", snap.repos.count { it.enabled })
            put("usableSiteCount", snap.sites.size)
            put("filteredPanCount", snap.totalFilteredPanSites)
            put("learnedPanCount", PanFilter.getLearnedPanCount())
            put("isRefreshing", snap.isRefreshing)
            put("speedTestRunning", probe.running)
            put("speedTestCompleted", probe.completed)
            put("speedTestTotal", probe.total)
            put("fastSiteCount", fast)
            put("healthySiteCount", usable)
            put("brokenSiteCount", broken)
            put("adSegmentsRemoved", M3u8AdFilterProxy.getTotalRemovedSegments())
        }
        return jsonOk(json)
    }

    private fun handleM3u8AdProxy(params: Map<String, String>): Response {
        val id = params["id"].orEmpty().trim()
        if (id.isEmpty()) return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "missing id")
        val filtered = M3u8AdFilterProxy.fetchAndFilter(id)
        if (filtered != null) {
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.apple.mpegurl; charset=utf-8",
                filtered.first
            ).apply {
                addHeader("Cache-Control", "no-cache")
            }
        }
        val orig = M3u8AdFilterProxy.getOriginalUrl(id)
        if (!orig.isNullOrBlank()) {
            return newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "").apply {
                addHeader("Location", orig)
            }
        }
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "expired token")
    }

    private fun handleNowPlaying(): Response {
        val np = nowPlayingRef.get()
        return jsonOk(JSONObject().apply {
            put("active", np.active)
            put("title", np.title)
            put("episode", np.episode)
            put("source", np.source)
            put("isPlaying", np.isPlaying)
            put("positionMs", np.positionMs)
            put("durationMs", np.durationMs)
        })
    }

    private fun handleRemoteCommand(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val action = body.optString("action").trim()
        if (action.isEmpty()) return jsonError("缺少遥控指令")
        if (!nowPlayingRef.get().active) return jsonError("电视当前未在播放视频")
        val cmd = if (action == "seek_to") {
            val pos = body.optLong("positionMs", -1L)
            if (pos < 0L) return jsonError("无效的跳转进度")
            "seek_to:$pos"
        } else {
            action
        }
        _remoteCommands.tryEmit(cmd)
        return jsonOk(JSONObject().apply { put("ok", true); put("action", action) })
    }

    private fun handleCastUrl(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val url = body.optString("url").trim()
        val title = body.optString("title").trim().ifEmpty { "手机投屏直连视频" }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return jsonError("请输入以 http:// 或 https:// 开头的视频地址")
        }
        _castUrlEvents.tryEmit(CastUrlRequest(url, title))
        return jsonOk(JSONObject().apply { put("ok", true); put("title", title) })
    }

    private fun handlePushSubtitle(session: IHTTPSession): Response {
        val url = readJsonBody(session).optString("url").trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return jsonError("请输入以 http:// 或 https:// 开头的字幕链接（.srt / .vtt / .ass）")
        }
        _pushedSubtitleEvents.tryEmit(url)
        return jsonOk(JSONObject().apply { put("ok", true); put("url", url) })
    }

    private fun handleUploadSubtitle(session: IHTTPSession): Response {
        if (!nowPlayingRef.get().active) return jsonError("电视当前未在播放视频，请先开始播放再上传字幕")
        val body = readJsonBody(session)
        val filename = body.optString("filename").trim()
        val b64 = body.optString("base64").trim().substringAfter(",")
        if (b64.isEmpty()) return jsonError("字幕文件内容为空")
        if (b64.length > 3 * 1024 * 1024) return jsonError("字幕文件过大（限制 2MB 以内）")
        return try {
            val rawBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val decoded = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(rawBytes)
            val ext = when {
                filename.endsWith(".vtt", true) -> "vtt"
                filename.endsWith(".ass", true) -> "ass"
                filename.endsWith(".ssa", true) -> "ssa"
                else -> "srt"
            }
            val outFile = java.io.File(GlintApp.instance.cacheDir, "glint_uploaded_sub.$ext")
            outFile.writeText(decoded.text, Charsets.UTF_8)
            val uriStr = "file://${outFile.absolutePath}"
            _pushedSubtitleEvents.tryEmit(uriStr)
            jsonOk(JSONObject().apply {
                put("ok", true)
                put("charset", decoded.detectedCharset)
                put("ext", ext)
            })
        } catch (t: Throwable) {
            jsonError("字幕解析失败：${t.message}")
        }
    }

    private fun handleGetRepos(): Response {
        val snap = repoManager.snapshot.value
        val arr = JSONArray()
        for (r in snap.repos) {
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("name", r.name)
                put("url", r.url)
                put("enabled", r.enabled)
                put("totalSites", r.totalSites)
                put("filteredPanCount", r.filteredPanCount)
                put("usableSites", r.usableSites)
                put("lastError", r.lastError)
            })
        }
        return jsonOk(JSONObject().apply {
            put("repos", arr)
            put("usableSiteCount", snap.sites.size)
            put("filteredPanCount", snap.totalFilteredPanSites)
        })
    }

    private fun handleAddRepo(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val url = body.optString("url").trim()
        val name = body.optString("name").trim()
        if (url.isEmpty()) return jsonError("仓库地址不能为空")
        val entry = repoManager.addOrUpdateRepo(name, url, enabled = true)
        scope.launch {
            repoManager.refreshAll(forceNetwork = true)
            catalogService.clearCache()
        }
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("id", entry.id)
            put("name", entry.name)
            put("url", entry.url)
        })
    }

    private fun handleToggleRepo(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val id = body.optString("id").trim()
        val enabled = body.optBoolean("enabled", true)
        if (id.isEmpty()) return jsonError("缺少仓库 ID")
        repoManager.toggleRepo(id, enabled)
        scope.launch {
            repoManager.refreshAll(forceNetwork = false)
            catalogService.clearCache()
        }
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    private fun handleDeleteRepo(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val id = body.optString("id").trim()
        if (id.isEmpty()) return jsonError("缺少仓库 ID")
        repoManager.deleteRepo(id)
        catalogService.clearCache()
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    private fun handleImportPresetRepos(): Response {
        val presets = listOf(
            "饭太硬" to "http://www.饭太硬.cc/tv",
            "王二小" to "https://9280.kstore.vip/newwex.json",
            "南风" to "https://raw.githubusercontent.com/yoursmile66/TVBox/main/XC.json"
        )
        val existing = repoManager.getRepos().map { it.url.trim().trimEnd('/').lowercase() }.toSet()
        var added = 0
        for ((name, url) in presets) {
            if (url.trim().trimEnd('/').lowercase() !in existing) {
                repoManager.addOrUpdateRepo(name, url)
                added++
            }
        }
        scope.launch {
            repoManager.refreshAll(forceNetwork = true)
            catalogService.clearCache()
        }
        return jsonOk(JSONObject().put("ok", true).put("added", added))
    }

    private fun handleRefreshRepos(): Response {
        scope.launch {
            repoManager.refreshAll(forceNetwork = true)
            catalogService.clearCache()
        }
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    private fun handleSpeedTest(): Response {
        scope.launch {
            catalogService.runSpeedTestAll()
        }
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    private fun handlePushSearch(session: IHTTPSession, queryParams: Map<String, String>): Response {
        val keyword = if (session.method == Method.POST) {
            readJsonBody(session).optString("q").ifBlank { queryParams["q"].orEmpty() }
        } else {
            queryParams["q"].orEmpty()
        }.trim()
        if (keyword.isEmpty()) return jsonError("搜索词不能为空")
        _pushedSearchEvents.tryEmit(keyword)
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("keyword", keyword)
        })
    }

    private fun handleClearLearnedPan(): Response {
        PanFilter.clearLearnedPanApis()
        scope.launch {
            repoManager.refreshAll(forceNetwork = false)
            catalogService.clearCache()
        }
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    fun buildBackupJson(): JSONObject {
        val db = GlintApp.instance.database
        val reposArr = JSONArray().apply {
            for (r in repoManager.getRepos()) {
                put(JSONObject().apply {
                    put("name", r.name)
                    put("url", r.url)
                    put("enabled", r.enabled)
                })
            }
        }
        val favsArr = JSONArray()
        val histArr = JSONArray()
        runBlocking(Dispatchers.IO) {
            for (f in db.getAllFavoritesForBackup()) {
                favsArr.put(JSONObject().apply {
                    put("canonicalKey", f.canonicalKey)
                    put("displayTitle", f.displayTitle)
                    put("pic", f.pic)
                    put("year", f.year)
                    put("area", f.area)
                    put("language", f.language)
                    put("genre", f.genre)
                    put("rating", f.rating.toDouble())
                    put("remarks", f.remarks)
                    put("categoryKey", f.categoryKey)
                    put("addedAt", f.addedAt)
                })
            }
            for (h in db.getAllHistoryForBackup()) {
                histArr.put(JSONObject().apply {
                    put("canonicalKey", h.canonicalKey)
                    put("displayTitle", h.displayTitle)
                    put("pic", h.pic)
                    put("year", h.year)
                    put("area", h.area)
                    put("siteKey", h.siteKey)
                    put("siteName", h.siteName)
                    put("repoTag", h.repoTag)
                    put("vodId", h.vodId)
                    put("seasonLabel", h.seasonLabel)
                    put("flagName", h.flagName)
                    put("episodeIndex", h.episodeIndex)
                    put("episodeName", h.episodeName)
                    put("positionMs", h.positionMs)
                    put("durationMs", h.durationMs)
                    put("updatedAt", h.updatedAt)
                })
            }
        }
        return JSONObject().apply {
            put("app", "掠影 · GlintTV")
            put("backupVersion", 1)
            put("exportedAt", System.currentTimeMillis())
            put("repos", reposArr)
            put("settings", GlintApp.instance.settings.exportToJson())
            put("favorites", favsArr)
            put("history", histArr)
        }
    }

    fun restoreBackupJson(body: JSONObject): String {
        var restoredRepos = 0
        var restoredFavs = 0
        var restoredHist = 0
        body.optJSONArray("repos")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isNotEmpty()) {
                    repoManager.addOrUpdateRepo(o.optString("name").trim(), url, o.optBoolean("enabled", true))
                    restoredRepos++
                }
            }
        }
        body.optJSONObject("settings")?.let {
            GlintApp.instance.settings.importFromJson(it)
            com.glint.tv.core.net.DohResolver.applyProvider(GlintApp.instance.settings.dohProvider)
        }
        val db = GlintApp.instance.database
        val favBatch = ArrayList<FavoriteEntity>()
        body.optJSONArray("favorites")?.let { arr ->
            for (i in 0 until arr.length().coerceAtMost(200)) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("canonicalKey").trim()
                val title = o.optString("displayTitle").trim()
                if (key.isNotEmpty() && title.isNotEmpty()) {
                    favBatch.add(
                        FavoriteEntity(
                            canonicalKey = key,
                            displayTitle = title,
                            pic = o.optString("pic"),
                            year = o.optString("year"),
                            area = o.optString("area"),
                            language = o.optString("language"),
                            genre = o.optString("genre"),
                            rating = o.optDouble("rating", 0.0).toFloat(),
                            remarks = o.optString("remarks"),
                            categoryKey = o.optString("categoryKey"),
                            addedAt = o.optLong("addedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }
        val histBatch = ArrayList<WatchHistoryEntity>()
        body.optJSONArray("history")?.let { arr ->
            for (i in 0 until arr.length().coerceAtMost(200)) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("canonicalKey").trim()
                val title = o.optString("displayTitle").trim()
                if (key.isNotEmpty() && title.isNotEmpty()) {
                    histBatch.add(
                        WatchHistoryEntity(
                            canonicalKey = key,
                            displayTitle = title,
                            pic = o.optString("pic"),
                            year = o.optString("year"),
                            area = o.optString("area"),
                            siteKey = o.optString("siteKey"),
                            siteName = o.optString("siteName"),
                            repoTag = o.optString("repoTag"),
                            vodId = o.optString("vodId"),
                            seasonLabel = o.optString("seasonLabel"),
                            flagName = o.optString("flagName"),
                            episodeIndex = o.optInt("episodeIndex", 0),
                            episodeName = o.optString("episodeName"),
                            positionMs = o.optLong("positionMs", 0L),
                            durationMs = o.optLong("durationMs", 0L),
                            updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }
        if (favBatch.isNotEmpty() || histBatch.isNotEmpty()) {
            runBlocking(Dispatchers.IO) {
                db.importBackupBatch(favBatch, histBatch)
            }
            restoredFavs = favBatch.size
            restoredHist = histBatch.size
        }
        if (restoredRepos > 0) {
            scope.launch {
                repoManager.refreshAll(forceNetwork = true)
                catalogService.clearCache()
            }
        }
        return "${restoredRepos}仓 · ${restoredFavs}收藏 · ${restoredHist}历史"
    }

    private fun handleExportBackup(): Response {
        return try {
            val root = buildBackupJson()
            withCors(
                newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", root.toString(2)).apply {
                    addHeader("Content-Disposition", "attachment; filename=\"glinttv_backup.json\"")
                }
            )
        } catch (t: Throwable) {
            jsonError("导出失败：${t.message}")
        }
    }

    private fun handleImportBackup(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        if (body.length() == 0) return jsonError("无效的备份 JSON 文件")
        return try {
            val summary = restoreBackupJson(body)
            jsonOk(JSONObject().apply {
                put("ok", true)
                put("summary", summary)
                put("repos", body.optJSONArray("repos")?.length() ?: 0)
                put("favorites", body.optJSONArray("favorites")?.length() ?: 0)
                put("history", body.optJSONArray("history")?.length() ?: 0)
            })
        } catch (t: Throwable) {
            jsonError("恢复失败：${t.message}")
        }
    }

    private fun handleGetWebDavConfig(): Response {
        val s = GlintApp.instance.settings
        return jsonOk(JSONObject().apply {
            put("url", s.webDavUrl)
            put("user", s.webDavUser)
            put("hasPass", s.webDavPass.isNotEmpty())
            put("lastSyncAt", s.webDavLastSyncAt)
        })
    }

    private fun handleSaveWebDavConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val url = body.optString("url").trim()
        val user = body.optString("user").trim()
        val pass = body.optString("pass")
        if (url.isNotEmpty() && !url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return jsonError("WebDAV 地址需以 http:// 或 https:// 开头")
        }
        val s = GlintApp.instance.settings
        s.webDavUrl = url
        s.webDavUser = user
        if (pass.isNotEmpty() || url.isEmpty()) {
            s.webDavPass = pass
        }
        return jsonOk(JSONObject().apply { put("ok", true) })
    }

    private fun handleWebDavUpload(): Response {
        val res = runBlocking(Dispatchers.IO) {
            com.glint.tv.core.storage.WebDavSyncManager.uploadBackup()
        }
        return if (res.ok) jsonOk(JSONObject().apply { put("ok", true); put("message", res.message) }) else jsonError(res.message)
    }

    private fun handleWebDavRestore(): Response {
        val res = runBlocking(Dispatchers.IO) {
            com.glint.tv.core.storage.WebDavSyncManager.restoreBackup()
        }
        return if (res.ok) jsonOk(JSONObject().apply { put("ok", true); put("message", res.message) }) else jsonError(res.message)
    }

    private fun handleGetDanmuServer(): Response {
        val s = GlintApp.instance.settings
        return jsonOk(JSONObject().apply {
            put("url", s.customDanmuApiUrl)
        })
    }

    private fun handleSaveDanmuServer(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val rawUrl = body.optString("url").trim()
        val normalized = com.glint.tv.core.danmaku.DanmakuMatchService.normalizeCustomDanmuBase(rawUrl)
        GlintApp.instance.settings.customDanmuApiUrl = normalized
        com.glint.tv.core.danmaku.DanmakuMatchService.clearCache()
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("url", normalized)
        })
    }

    private fun handleLegacyAction(session: IHTTPSession, queryParams: Map<String, String>): Response {
        val rawBody = readUtf8Body(session)
        val form = if (rawBody.contains("=")) parseUtf8Query(rawBody) else emptyMap()
        val doType = queryParams["do"] ?: form["do"] ?: ""
        return when (doType) {
            "search" -> {
                val word = (queryParams["word"] ?: form["word"] ?: "").trim()
                if (word.isNotEmpty()) _pushedSearchEvents.tryEmit(word)
                jsonOk(JSONObject().apply { put("ok", true); put("word", word) })
            }
            "api" -> {
                val url = (queryParams["url"] ?: form["url"] ?: "").trim()
                val name = (queryParams["name"] ?: form["name"] ?: "").trim()
                if (url.isNotEmpty()) {
                    repoManager.addOrUpdateRepo(name, url, true)
                    scope.launch {
                        repoManager.refreshAll(forceNetwork = true)
                        catalogService.clearCache()
                    }
                }
                jsonOk(JSONObject().apply { put("ok", true) })
            }
            "refresh" -> {
                val type = (queryParams["type"] ?: form["type"] ?: "").trim()
                val path = (queryParams["path"] ?: form["path"] ?: "").trim()
                if (type.equals("danmaku", ignoreCase = true) && path.startsWith("http", true)) {
                    _pushedDanmakuEvents.tryEmit(path)
                }
                jsonOk(JSONObject().apply { put("ok", true) })
            }
            else -> jsonOk(JSONObject().apply { put("ok", true) })
        }
    }

    private fun readUtf8Body(session: IHTTPSession, maxBytes: Int = 2 * 1024 * 1024): String {
        return try {
            val contentLen = session.headers["content-length"]?.toIntOrNull()
            if (contentLen != null) {
                if (contentLen <= 0 || contentLen > maxBytes) return ""
                val buf = ByteArray(contentLen)
                var read = 0
                val ins = session.inputStream
                while (read < contentLen) {
                    val n = ins.read(buf, read, contentLen - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, StandardCharsets.UTF_8)
            } else {
                val files = HashMap<String, String>()
                session.parseBody(files)
                val postData = files["postData"].orEmpty()
                if (postData.length > maxBytes) "" else postData
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val raw = readUtf8Body(session).trim()
        if (raw.startsWith("{")) {
            return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        }
        if (raw.contains("=")) {
            val obj = JSONObject()
            parseUtf8Query(raw).forEach { (k, v) -> obj.put(k, v) }
            return obj
        }
        return JSONObject()
    }

    private fun parseUtf8Query(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            val v = if (idx >= 0) pair.substring(idx + 1) else ""
            val dk = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
            val dv = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            map[dk] = dv
        }
        return map
    }

    private fun jsonOk(obj: JSONObject): Response =
        withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString()))

    private fun jsonError(msg: String): Response =
        withCors(newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json; charset=utf-8", JSONObject().put("error", msg).toString()))

    private fun withSecurityHeaders(resp: Response, session: IHTTPSession? = null): Response {
        resp.addHeader("X-Frame-Options", "DENY")
        resp.addHeader("X-Content-Type-Options", "nosniff")
        resp.addHeader("Referrer-Policy", "no-referrer")
        val origin = session?.headers?.get("origin")?.trim().orEmpty()
        if (origin.isNotEmpty() && isAllowedHostAndOrigin(session?.headers?.get("host"), origin)) {
            resp.addHeader("Access-Control-Allow-Origin", origin)
            resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            resp.addHeader("Access-Control-Allow-Headers", "Content-Type, X-Glint-Pair")
        }
        return resp
    }

    private fun withCors(resp: Response): Response = withSecurityHeaders(resp, null)

    private fun buildConsoleHtml(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>掠影 · GlintTV 控制台</title>
<link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'%3E%3Crect x='4' y='4' width='56' height='56' rx='14' fill='%230F172A' stroke='%2393C5FD' stroke-opacity='.5' stroke-width='2'/%3E%3Cpath d='M19 17.5C27.5 20.5 38.5 24.8 48.2 30.6c1.2.7 1.2 2.1 0 2.8L27.6 45.6c-2.4 1.4-4.8-.4-4.2-3.1l2.6-9.1-8.6-10.2c-1.8-2.2-.8-6.5 1.6-5.7z' fill='%23E2EEFF'/%3E%3C/svg%3E" />
<style>
  :root { --bg:#08090C; --card:rgba(255,255,255,0.06); --border:rgba(255,255,255,0.12); --text:#F5F7FA; --muted:#9AA4B2; --accent:#FFFFFF; }
  * { box-sizing:border-box; }
  body { margin:0; font-family:-apple-system,BlinkMacSystemFont,"SF Pro Display","PingFang SC",sans-serif; background:radial-gradient(circle at 20% 0%,#162033 0%,#08090C 55%); color:var(--text); min-height:100vh; padding:24px 16px; }
  .wrap { max-width:760px; margin:0 auto; display:grid; gap:18px; }
  .header { display:flex; justify-content:space-between; align-items:center; }
  .title { font-size:26px; font-weight:700; letter-spacing:0.5px; }
  .sub { font-size:13px; color:var(--muted); margin-top:4px; }
  .card { background:var(--card); backdrop-filter:blur(20px); border:1px solid var(--border); border-radius:20px; padding:18px 20px; }
  .card h2 { margin:0 0 12px; font-size:16px; font-weight:600; }
  .row { display:flex; gap:10px; flex-wrap:wrap; }
  input { flex:1; min-width:180px; background:rgba(0,0,0,0.4); border:1px solid var(--border); border-radius:12px; padding:11px 14px; color:var(--text); font-size:14px; outline:none; }
  input:focus { border-color:rgba(255,255,255,0.5); }
  button { background:#FFFFFF; color:#08090C; border:none; border-radius:12px; padding:10px 18px; font-weight:600; font-size:14px; cursor:pointer; }
  button.ghost { background:rgba(255,255,255,0.10); color:var(--text); }
  button.danger { background:rgba(239,68,68,0.22); color:#FCA5A5; }
  .stats { display:grid; grid-template-columns:repeat(auto-fit,minmax(130px,1fr)); gap:10px; }
  .stat { background:rgba(255,255,255,0.04); border:1px solid rgba(255,255,255,0.08); border-radius:14px; padding:12px; }
  .stat .num { font-size:22px; font-weight:700; }
  .stat .lbl { font-size:12px; color:var(--muted); margin-top:2px; }
  .repo { display:flex; justify-content:space-between; align-items:center; gap:12px; padding:12px 0; border-bottom:1px solid rgba(255,255,255,0.08); }
  .repo:last-child { border-bottom:none; }
  .repo-name { font-weight:600; font-size:15px; }
  .repo-url { font-size:12px; color:var(--muted); word-break:break-all; margin-top:3px; }
  .repo-meta { font-size:12px; color:#86EFAC; margin-top:4px; }
  .toast { position:fixed; bottom:20px; left:50%; transform:translateX(-50%); background:#FFF; color:#000; padding:10px 20px; border-radius:999px; font-weight:600; font-size:14px; display:none; }
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <div style="display:flex;align-items:center;gap:14px">
      <svg width="42" height="42" viewBox="0 0 64 64" fill="none" xmlns="http://www.w3.org/2000/svg">
        <defs><linearGradient id="bg" x1="6" y1="6" x2="58" y2="58" gradientUnits="userSpaceOnUse"><stop stop-color="#22304C"/><stop offset="1" stop-color="#080B12"/></linearGradient><linearGradient id="wing" x1="17" y1="18" x2="48" y2="44" gradientUnits="userSpaceOnUse"><stop stop-color="#FFFFFF"/><stop offset="1" stop-color="#7FB5FF"/></linearGradient></defs>
        <rect x="4" y="4" width="56" height="56" rx="14" fill="url(#bg)" stroke="#93C5FD" stroke-opacity="0.45" stroke-width="1.6"/>
        <path d="M19 17.5C27.5 20.5 38.5 24.8 48.2 30.6C49.4 31.3 49.4 32.7 48.2 33.4L27.6 45.6C25.2 47 22.8 45.2 23.4 42.5L26 33.4L17.4 23.2C15.6 21 16.6 16.7 19 17.5Z" fill="url(#wing)"/>
      </svg>
      <div>
        <div class="title">掠影 · GlintTV</div>
        <div class="sub">浮光掠影 · 纯净直连私人影院控制台</div>
      </div>
    </div>
    <div class="row">
      <button class="ghost" onclick="refreshAll()">刷新仓库</button>
      <button class="ghost" onclick="runSpeed()">一键测速</button>
    </div>
  </div>

  <div class="card">
    <div class="stats" id="stats"></div>
  </div>

  <div class="card" id="remoteCard" style="display:none">
    <h2>📱 手机遥控器 · 正在播放</h2>
    <div id="npTitle" style="font-size:16px;font-weight:700;margin-bottom:4px"></div>
    <div id="npMeta" class="sub" style="margin-bottom:10px"></div>
    <input id="npSeek" type="range" min="0" max="1000" value="0" style="width:100%;margin-bottom:12px;accent-color:#D4AF37" onchange="seekRemote(this.value)" />
    <div class="row">
      <button class="ghost" onclick="sendRemote('seek_back')">⏪ -15秒</button>
      <button id="btnRemotePlay" onclick="sendRemote('play_pause')">⏯ 播放 / 暂停</button>
      <button class="ghost" onclick="sendRemote('seek_fwd')">+15秒 ⏩</button>
      <button class="ghost" onclick="sendRemote('prev_ep')">⏮ 上一集</button>
      <button class="ghost" onclick="sendRemote('next_ep')">下一集 ⏭</button>
      <button class="danger" onclick="sendRemote('back')">退出播放</button>
    </div>
    <div class="row" style="margin-top:8px">
      <button class="ghost" onclick="sendRemote('replay_5s')">↩ -5秒没听清</button>
      <button class="ghost" onclick="sendRemote('cycle_speed')">⚡ 倍速</button>
      <button class="ghost" onclick="sendRemote('toggle_danmaku')">💬 弹幕开关</button>
      <button class="ghost" onclick="sendRemote('cycle_boost')">🔊 人声增强</button>
      <button class="ghost" onclick="sendRemote('toggle_night_mode')">🌃 夜间模式</button>
      <button class="ghost" onclick="sendRemote('next_source')">🔀 换下一源</button>
    </div>
    <div class="row" style="margin-top:8px">
      <button class="ghost" onclick="sendRemote('sub_early')">⏪ 字幕-0.5s</button>
      <button class="ghost" onclick="sendRemote('sub_late')">⏩ 字幕+0.5s</button>
      <button class="ghost" onclick="sendRemote('audio_early')">🎧 音画-50ms</button>
      <button class="ghost" onclick="sendRemote('audio_late')">🎧 音画+50ms</button>
    </div>
    <div class="row" style="margin-top:10px">
      <input id="suburl" placeholder="粘贴外挂字幕链接（.srt / .vtt / .ass）或点击右侧传本地字幕" onkeydown="if(event.key==='Enter')pushSubtitle()" />
      <button class="ghost" onclick="pushSubtitle()">加载链接</button>
      <button onclick="document.getElementById('subFile').click()">⬆ 传本地字幕</button>
      <input id="subFile" type="file" accept=".srt,.vtt,.ass,.ssa,text/plain" style="display:none" onchange="uploadSubtitleFile(event)" />
    </div>
  </div>

  <div class="card">
    <h2>推送搜片到电视</h2>
    <div class="row">
      <input id="q" placeholder="输入片名，如：庆余年 / 流浪地球" onkeydown="if(event.key==='Enter')pushSearch()" />
      <button onclick="pushSearch()">推送搜索</button>
    </div>
  </div>

  <div class="card">
    <h2>投屏直连视频链接（.m3u8 / .mp4）</h2>
    <div class="row">
      <input id="ctitle" placeholder="片名（可选）" style="max-width:190px" />
      <input id="curl" placeholder="粘贴任意 m3u8 / mp4 直链，立即在电视全屏播放" onkeydown="if(event.key==='Enter')castUrl()" />
      <button onclick="castUrl()">立即投屏</button>
    </div>
  </div>

  <div class="card">
    <h2>添加多仓 / 单仓接口</h2>
    <div class="row">
      <input id="rname" placeholder="仓库简称（如：饭太硬 / 王二小）" style="max-width:210px" />
      <input id="rurl" placeholder="仓库 URL（支持中文域名 / 单仓 / 多仓）" />
      <button onclick="addRepo()">添加并拉取</button>
      <button class="ghost" onclick="importPresets()">⚡ 一键导入精选三仓</button>
    </div>
  </div>

  <div class="card">
    <h2>已配置仓库</h2>
    <div id="repoList">加载中...</div>
  </div>

  <div class="card">
    <h2>自定义弹幕服务器（兼容 danmu_api / 自建弹弹play）</h2>
    <div class="row">
      <input id="dmUrl" placeholder="输入自建 danmu_api 地址（留空恢复内置全网聚合）" />
      <button onclick="saveDanmuServer()">保存弹幕源</button>
    </div>
  </div>

  <div class="card">
    <h2>配置 / 收藏 / 观看进度一键备份与 WebDAV 云同步</h2>
    <div class="row">
      <button onclick="exportBackup()">⬇ 导出备份 JSON</button>
      <button class="ghost" onclick="document.getElementById('backupFile').click()">⬆ 导入备份恢复</button>
      <input id="backupFile" type="file" accept="application/json,.json" style="display:none" onchange="importBackup(event)" />
    </div>
    <div class="row" style="margin-top:12px">
      <input id="wdUrl" placeholder="WebDAV 目录地址（如 https://dav.jianguoyun.com/dav/GlintTV/）" />
    </div>
    <div class="row" style="margin-top:8px">
      <input id="wdUser" placeholder="WebDAV 账号" style="max-width:210px" />
      <input id="wdPass" type="password" placeholder="应用密码（留空保持已存密码）" style="max-width:240px" />
      <button class="ghost" onclick="saveWebDav()">保存配置</button>
      <button onclick="webDavSync('upload')">☁ 上传云备份</button>
      <button class="ghost" onclick="webDavSync('restore')">☁ 云端恢复</button>
    </div>
  </div>
</div>
<div class="toast" id="toast"></div>
<script>
const GLINT_PAIR = (location.hash.match(/pair=([a-zA-Z0-9]+)/)?.[1]) || '${pairingToken}';
async function apiPostJson(url, bodyObj){
  const opts = {method:'POST',headers:{'Content-Type':'application/json','X-Glint-Pair':GLINT_PAIR}};
  if(bodyObj!==undefined) opts.body = typeof bodyObj==='string' ? bodyObj : JSON.stringify(bodyObj);
  const resp = await fetch(url, opts);
  let data = {};
  try { data = await resp.json(); } catch(_) {}
  if (!resp.ok || data.error) {
    const err = data.error === 'pairing_required' ? '请重新扫描电视二维码授权配对' : (data.error || ('请求失败 (' + resp.status + ')'));
    toast(err);
    return { _failed: true, error: err };
  }
  return data;
}
function toast(m){const t=document.getElementById('toast');t.textContent=m;t.style.display='block';setTimeout(()=>t.style.display='none',2200);}
async function load(){
  const [st,rp,np] = await Promise.all([
    fetch('/api/status').then(r=>r.json()),
    fetch('/api/repos').then(r=>r.json()),
    fetch('/api/nowplaying').then(r=>r.json()).catch(()=>({active:false}))
  ]);
  document.getElementById('stats').innerHTML = [
    ['启用仓库', st.enabledRepoCount + ' / ' + st.repoCount],
    ['可用直连源', st.usableSiteCount],
    ['已拦截网盘源', st.filteredPanCount + ' (+' + st.learnedPanCount + '自学习)'],
    ['已去插播广告', (st.adSegmentsRemoved || 0) + ' 片']
  ].map(([l,n])=>'<div class="stat"><div class="num">'+n+'</div><div class="lbl">'+l+'</div></div>').join('');
  const rc = document.getElementById('remoteCard');
  if (np && np.active) {
    rc.style.display = 'block';
    window._lastNpDur = np.durationMs || 0;
    document.getElementById('npTitle').textContent = np.title + (np.episode ? ' · ' + np.episode : '');
    document.getElementById('npMeta').textContent = (np.isPlaying ? '▶ 播放中' : '❚❚ 已暂停') + ' · ' + fmtTime(np.positionMs) + ' / ' + fmtTime(np.durationMs) + (np.source ? ' · ' + np.source : '');
    document.getElementById('btnRemotePlay').textContent = np.isPlaying ? '❚❚ 暂停' : '▶ 继续播放';
    const sk = document.getElementById('npSeek');
    if (sk && np.durationMs > 0) sk.value = Math.min(1000, Math.max(0, Math.round((np.positionMs * 1000) / np.durationMs)));
  } else {
    rc.style.display = 'none';
  }
  const list = rp.repos || [];
  document.getElementById('repoList').innerHTML = list.length ? list.map(r=>
    '<div class="repo"><div><div class="repo-name">'+esc(r.name)+(r.enabled?'':'（已停用）')+'</div>'+
    '<div class="repo-url">'+esc(r.url)+'</div>'+
    '<div class="repo-meta">可用 '+r.usableSites+' 源 · 拦截网盘 '+r.filteredPanCount+(r.lastError?' · '+esc(r.lastError):'')+'</div></div>'+
    '<div class="row"><button class="ghost" onclick="toggleRepo(\''+r.id+'\','+(!r.enabled)+')">'+(r.enabled?'停用':'启用')+'</button>'+
    '<button class="danger" onclick="delRepo(\''+r.id+'\')">删除</button></div></div>'
  ).join('') : '<div class="sub">尚未添加仓库，请在上方输入接口 URL</div>';
}
function fmtTime(ms){const total=Math.max(0,Math.floor((ms||0)/1000));const h=Math.floor(total/3600),m=Math.floor((total%3600)/60),s=total%60;return h>0?(h+':'+String(m).padStart(2,'0')+':'+String(s).padStart(2,'0')):(String(m).padStart(2,'0')+':'+String(s).padStart(2,'0'));}
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
async function sendRemote(action){const r=await apiPostJson('/api/remote',{action});if(r._failed)return;toast('已发送指令');setTimeout(load,400);}
async function seekRemote(val){
  const dur = window._lastNpDur || 0;
  if(dur<=0) return;
  const posMs = Math.round((Number(val)/1000)*dur);
  const r=await apiPostJson('/api/remote',{action:'seek_to',positionMs:posMs});
  if(r._failed)return;
  toast('已跳转至 '+fmtTime(posMs));
  setTimeout(load,400);
}
async function pushSubtitle(){
  const url=document.getElementById('suburl').value.trim();
  if(!url){toast('请输入字幕链接');return;}
  const r=await apiPostJson('/api/subtitle',{url});
  if(r._failed)return;
  document.getElementById('suburl').value=''; toast('外挂字幕已推送至电视播放器');
}
async function uploadSubtitleFile(ev){
  const f=ev.target.files&&ev.target.files[0]; if(!f)return;
  if(f.size>2*1024*1024){toast('字幕文件请小于 2MB');ev.target.value='';return;}
  const reader=new FileReader();
  reader.onload=async()=>{
    const r=await apiPostJson('/api/subtitle/upload',{filename:f.name,base64:String(reader.result||'')});
    if(!r._failed) toast('字幕已上传（识别编码 '+r.charset+'，自动转 UTF-8）');
    ev.target.value='';
  };
  reader.readAsDataURL(f);
}
async function castUrl(){
  const url=document.getElementById('curl').value.trim();
  const title=document.getElementById('ctitle').value.trim();
  if(!url){toast('请输入视频直链');return;}
  const r=await apiPostJson('/api/cast',{url,title});
  if(r._failed)return;
  document.getElementById('curl').value=''; toast('已投屏到电视播放'); setTimeout(load,1500);
}
async function addRepo(){
  const name=document.getElementById('rname').value.trim();
  const url=document.getElementById('rurl').value.trim();
  if(!url){toast('请输入仓库 URL');return;}
  const r=await apiPostJson('/api/repos/add',{name,url});
  if(r._failed)return;
  document.getElementById('rname').value=''; document.getElementById('rurl').value='';
  toast('已添加，正在后台拉取配置'); setTimeout(load,1500);
}
async function toggleRepo(id,enabled){const r=await apiPostJson('/api/repos/toggle',{id,enabled});if(r._failed)return;toast('已更新');setTimeout(load,800);}
async function delRepo(id){const r=await apiPostJson('/api/repos/delete',{id});if(r._failed)return;toast('已删除');load();}
async function refreshAll(){const r=await apiPostJson('/api/repos/refresh');if(r._failed)return;toast('正在刷新全部仓库');setTimeout(load,2000);}
async function importPresets(){const r=await apiPostJson('/api/repos/presets');if(r._failed)return;toast(r.added>0?'已导入 '+r.added+' 个精选仓，正在同步...':'精选三仓已在列表中，正在刷新...');setTimeout(load,3000);}
async function runSpeed(){const r=await apiPostJson('/api/speedtest');if(r._failed)return;toast('测速已启动');}
async function pushSearch(){
  const q=document.getElementById('q').value.trim();
  if(!q){toast('请输入关键词');return;}
  const r=await apiPostJson('/api/search',{q});
  if(r._failed)return;
  toast('已推送搜索：'+q);
}
function exportBackup(){
  window.location.href='/api/backup/export';
  toast('正在下载 掠影 · GlintTV 备份文件...');
}
async function importBackup(ev){
  const f=ev.target.files&&ev.target.files[0]; if(!f)return;
  try{
    const text=await f.text();
    const res=await apiPostJson('/api/backup/import',text);
    if(res._failed)return;
    toast('恢复成功：'+res.repos+'仓 · '+res.favorites+'收藏 · '+res.history+'历史');
    setTimeout(load,1200);
  }catch(e){toast('读取备份文件失败');}
  ev.target.value='';
}
async function loadWebDavOnce(){
  try{
    const cfg=await fetch('/api/webdav/config').then(r=>r.json());
    if(cfg.url && !document.getElementById('wdUrl').value) document.getElementById('wdUrl').value=cfg.url;
    if(cfg.user && !document.getElementById('wdUser').value) document.getElementById('wdUser').value=cfg.user;
  }catch(_){}
  try{
    const dm=await fetch('/api/danmu_server').then(r=>r.json());
    if(dm.url && !document.getElementById('dmUrl').value) document.getElementById('dmUrl').value=dm.url;
  }catch(_){}
}
async function saveDanmuServer(){
  const url=document.getElementById('dmUrl').value.trim();
  const r=await apiPostJson('/api/danmu_server',{url});
  if(!r._failed){ toast(r.url ? '已优先接入自定义弹幕库' : '已恢复内置全网弹幕聚合'); }
}
async function saveWebDav(){
  const url=document.getElementById('wdUrl').value.trim();
  const user=document.getElementById('wdUser').value.trim();
  const pass=document.getElementById('wdPass').value;
  const r=await apiPostJson('/api/webdav/config',{url,user,pass});
  if(!r._failed){ document.getElementById('wdPass').value=''; toast('WebDAV 配置已保存'); }
}
async function webDavSync(mode){
  const url=document.getElementById('wdUrl').value.trim();
  if(url){ await saveWebDav(); }
  toast(mode==='upload'?'正在上传至 WebDAV...':'正在从 WebDAV 恢复...');
  const r=await apiPostJson(mode==='upload'?'/api/webdav/upload':'/api/webdav/restore');
  if(!r._failed){ toast(r.message||'同步完成'); if(mode==='restore') setTimeout(load,1200); }
}
load(); loadWebDavOnce(); setInterval(load, 6000);
</script>
</body>
</html>
    """.trimIndent()
}
