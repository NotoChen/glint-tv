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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

        // CORS preflight
        if (method == Method.OPTIONS) {
            return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
        }

        // 1. CatVod Spider local proxy endpoint
        if (uri == "/proxy" || uri.startsWith("/proxy/")) {
            return handleSpiderProxy(queryParams, session.headers)
        }

        // 1b. Built-in M3U8 Ad-Filter Proxy endpoint
        if (uri == "/m3u8") {
            return handleM3u8AdProxy(queryParams)
        }

        // 2. REST APIs
        return when {
            uri == "/" || uri == "/index.html" -> {
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", buildConsoleHtml())
            }
            uri == "/api/status" -> handleStatus()
            uri == "/api/nowplaying" -> handleNowPlaying()
            uri == "/api/remote" && method == Method.POST -> handleRemoteCommand(session)
            uri == "/api/cast" && method == Method.POST -> handleCastUrl(session)
            uri == "/api/subtitle" && method == Method.POST -> handlePushSubtitle(session)
            uri == "/api/repos" && method == Method.GET -> handleGetRepos()
            uri == "/api/repos/add" && method == Method.POST -> handleAddRepo(session)
            uri == "/api/repos/toggle" && method == Method.POST -> handleToggleRepo(session)
            uri == "/api/repos/delete" && method == Method.POST -> handleDeleteRepo(session)
            uri == "/api/repos/refresh" && method == Method.POST -> handleRefreshRepos()
            uri == "/api/speedtest" && method == Method.POST -> handleSpeedTest()
            uri == "/api/search" -> handlePushSearch(session, queryParams)
            uri == "/api/pan/clear" && method == Method.POST -> handleClearLearnedPan()
            uri == "/api/backup/export" && method == Method.GET -> handleExportBackup()
            uri == "/api/backup/import" && method == Method.POST -> handleImportBackup(session)
            // Legacy TVBox `/action` compatibility for phone push tools
            uri == "/action" -> handleLegacyAction(session, queryParams)
            else -> withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json; charset=utf-8", """{"error":"not_found"}"""))
        }
    }

    private fun handleSpiderProxy(params: Map<String, String>, headers: Map<String, String>): Response {
        val merged = LinkedHashMap<String, String>(params)
        headers.forEach { (k, v) -> merged.putIfAbsent(k, v) }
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
            put("version", "2.1.0")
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
        val action = readJsonBody(session).optString("action").trim()
        if (action.isEmpty()) return jsonError("缺少遥控指令")
        _remoteCommands.tryEmit(action)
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

    private fun handleExportBackup(): Response {
        return try {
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
            val root = JSONObject().apply {
                put("app", "掠影 · GlintTV")
                put("backupVersion", 1)
                put("exportedAt", System.currentTimeMillis())
                put("repos", reposArr)
                put("settings", GlintApp.instance.settings.exportToJson())
                put("favorites", favsArr)
                put("history", histArr)
            }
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
            body.optJSONObject("settings")?.let { GlintApp.instance.settings.importFromJson(it) }
            val db = GlintApp.instance.database
            runBlocking(Dispatchers.IO) {
                body.optJSONArray("favorites")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val key = o.optString("canonicalKey").trim()
                        val title = o.optString("displayTitle").trim()
                        if (key.isNotEmpty() && title.isNotEmpty()) {
                            db.upsertFavoriteEntity(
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
                            restoredFavs++
                        }
                    }
                }
                body.optJSONArray("history")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val key = o.optString("canonicalKey").trim()
                        val title = o.optString("displayTitle").trim()
                        if (key.isNotEmpty() && title.isNotEmpty()) {
                            db.upsertHistory(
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
                            restoredHist++
                        }
                    }
                }
            }
            if (restoredRepos > 0) {
                scope.launch {
                    repoManager.refreshAll(forceNetwork = true)
                    catalogService.clearCache()
                }
            }
            jsonOk(JSONObject().apply {
                put("ok", true)
                put("repos", restoredRepos)
                put("favorites", restoredFavs)
                put("history", restoredHist)
            })
        } catch (t: Throwable) {
            jsonError("恢复失败：${t.message}")
        }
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

    private fun readUtf8Body(session: IHTTPSession): String {
        return try {
            val contentLen = session.headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLen <= 0) return ""
            val buf = ByteArray(contentLen)
            var read = 0
            val ins = session.inputStream
            while (read < contentLen) {
                val n = ins.read(buf, read, contentLen - read)
                if (n <= 0) break
                read += n
            }
            String(buf, 0, read, StandardCharsets.UTF_8)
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

    private fun withCors(resp: Response): Response {
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        resp.addHeader("Access-Control-Allow-Headers", "Content-Type")
        return resp
    }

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
    <div id="npMeta" class="sub" style="margin-bottom:12px"></div>
    <div class="row">
      <button class="ghost" onclick="sendRemote('seek_back')">⏪ -15秒</button>
      <button id="btnRemotePlay" onclick="sendRemote('play_pause')">⏯ 播放 / 暂停</button>
      <button class="ghost" onclick="sendRemote('seek_fwd')">+15秒 ⏩</button>
      <button class="ghost" onclick="sendRemote('prev_ep')">⏮ 上一集</button>
      <button class="ghost" onclick="sendRemote('next_ep')">下一集 ⏭</button>
      <button class="danger" onclick="sendRemote('back')">退出播放</button>
    </div>
    <div class="row" style="margin-top:10px">
      <input id="suburl" placeholder="推送外挂字幕链接（.srt / .vtt / .ass）到正在播放的视频" onkeydown="if(event.key==='Enter')pushSubtitle()" />
      <button class="ghost" onclick="pushSubtitle()">加载字幕</button>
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
    </div>
  </div>

  <div class="card">
    <h2>已配置仓库</h2>
    <div id="repoList">加载中...</div>
  </div>

  <div class="card">
    <h2>配置 / 收藏 / 观看进度一键备份与恢复</h2>
    <div class="row">
      <button onclick="exportBackup()">⬇ 导出备份 JSON</button>
      <button class="ghost" onclick="document.getElementById('backupFile').click()">⬆ 导入备份恢复</button>
      <input id="backupFile" type="file" accept="application/json,.json" style="display:none" onchange="importBackup(event)" />
    </div>
  </div>
</div>
<div class="toast" id="toast"></div>
<script>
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
    document.getElementById('npTitle').textContent = np.title + (np.episode ? ' · ' + np.episode : '');
    document.getElementById('npMeta').textContent = (np.isPlaying ? '▶ 播放中' : '❚❚ 已暂停') + ' · ' + fmtTime(np.positionMs) + ' / ' + fmtTime(np.durationMs) + (np.source ? ' · ' + np.source : '');
    document.getElementById('btnRemotePlay').textContent = np.isPlaying ? '❚❚ 暂停' : '▶ 继续播放';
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
function fmtTime(ms){ms=Math.max(0,Math.floor((ms||0)/1000));const m=Math.floor(ms/60),s=ms%60;return String(m).padStart(2,'0')+':'+String(s).padStart(2,'0');}
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
async function sendRemote(action){await fetch('/api/remote',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action})});toast('已发送指令');setTimeout(load,400);}
async function pushSubtitle(){
  const url=document.getElementById('suburl').value.trim();
  if(!url){toast('请输入字幕链接');return;}
  const r=await fetch('/api/subtitle',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({url})}).then(x=>x.json());
  if(r.error){toast(r.error);return;}
  document.getElementById('suburl').value=''; toast('外挂字幕已推送至电视播放器');
}
async function castUrl(){
  const url=document.getElementById('curl').value.trim();
  const title=document.getElementById('ctitle').value.trim();
  if(!url){toast('请输入视频直链');return;}
  const r=await fetch('/api/cast',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({url,title})}).then(x=>x.json());
  if(r.error){toast(r.error);return;}
  document.getElementById('curl').value=''; toast('已投屏到电视播放'); setTimeout(load,1500);
}
async function addRepo(){
  const name=document.getElementById('rname').value.trim();
  const url=document.getElementById('rurl').value.trim();
  if(!url){toast('请输入仓库 URL');return;}
  await fetch('/api/repos/add',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name,url})});
  document.getElementById('rname').value=''; document.getElementById('rurl').value='';
  toast('已添加，正在后台拉取配置'); setTimeout(load,1500);
}
async function toggleRepo(id,enabled){await fetch('/api/repos/toggle',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({id,enabled})});toast('已更新');setTimeout(load,800);}
async function delRepo(id){await fetch('/api/repos/delete',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({id})});toast('已删除');load();}
async function refreshAll(){await fetch('/api/repos/refresh',{method:'POST'});toast('正在刷新全部仓库');setTimeout(load,2000);}
async function runSpeed(){await fetch('/api/speedtest',{method:'POST'});toast('测速已启动');}
async function pushSearch(){
  const q=document.getElementById('q').value.trim();
  if(!q){toast('请输入关键词');return;}
  await fetch('/api/search',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({q})});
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
    const res=await fetch('/api/backup/import',{method:'POST',headers:{'Content-Type':'application/json'},body:text}).then(r=>r.json());
    if(res.error){toast(res.error);return;}
    toast('恢复成功：'+res.repos+'仓 · '+res.favorites+'收藏 · '+res.history+'历史');
    setTimeout(load,1200);
  }catch(e){toast('读取备份文件失败');}
  ev.target.value='';
}
load(); setInterval(load, 6000);
</script>
</body>
</html>
    """.trimIndent()
}
