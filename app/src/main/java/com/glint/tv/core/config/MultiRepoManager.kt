package com.glint.tv.core.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.github.catvod.CatVodUtil
import com.github.catvod.crawler.JarLoader
import com.github.catvod.crawler.JsLoader
import com.github.catvod.net.OkHttp
import com.glint.tv.core.model.ParseRule
import com.glint.tv.core.model.RepoEntry
import com.glint.tv.core.model.RepoSnapshot
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.spider.SpiderPluginClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Isolated multi-repo manager:
 * - Supports single repo (`sites`), multi-line (`urls`), and `storeHouse` configs.
 * - Each repo owns its own JarLoader, JsLoader, main spider jar, and parses list (zero cross-repo pollution).
 * - Built-in PanFilter automatically strips cloud-drive/magnet/live/utility sites at parse time.
 * - Instant disk-cache load on startup + background live refresh via StateFlow.
 */
class MultiRepoManager(
    private val context: Context,
    private val pluginClient: SpiderPluginClient? = null
) {

    companion object {
        private const val TAG = "MultiRepoManager"
        private const val PREF_NAME = "glint_repos_v1"
        private const val KEY_REPOS = "repos_json"
        private const val KEY_LEARNED_PAN = "learned_pan_apis"
        private const val USER_AGENT = "okhttp/4.12.0"
    }

    data class RepoRuntime(
        val repoId: String,
        val repoTag: String,
        val mainJar: String,
        val jarLoader: JarLoader,
        val jsLoader: JsLoader,
        val parses: List<ParseRule>,
        val adRules: Set<String> = emptySet()
    )

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val cacheDir: File = File(context.filesDir, "repo_cache").apply { mkdirs() }
    private val refreshMutex = Mutex()

    private val repoStoreLock = Any()
    private val jarWarmScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            Log.w(TAG, "Background jar warm error: ${t.message}")
        }
    )
    private val runtimes = ConcurrentHashMap<String, RepoRuntime>()
    @Volatile
    private var siteLookup: Map<String, SiteConfig> = emptyMap()

    private val _snapshot = MutableStateFlow(RepoSnapshot())
    val snapshot: StateFlow<RepoSnapshot> = _snapshot.asStateFlow()

    init {
        PanFilter.attachStore(object : PanFilter.LearnedStore {
            override fun load(): Set<String> {
                val raw = prefs.getString(KEY_LEARNED_PAN, null) ?: return emptySet()
                return try {
                    val arr = JSONArray(raw)
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
                } catch (_: Throwable) {
                    emptySet()
                }
            }

            override fun save(apis: Set<String>) {
                val arr = JSONArray()
                apis.forEach { arr.put(it) }
                prefs.edit().putString(KEY_LEARNED_PAN, arr.toString()).apply()
            }
        })
    }

    fun getRepos(): List<RepoEntry> {
        val raw = prefs.getString(KEY_REPOS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val url = o.optString("url").trim()
                if (url.isEmpty()) return@mapNotNull null
                RepoEntry(
                    id = o.optString("id").ifBlank { CatVodUtil.md5(url) },
                    name = o.optString("name").ifBlank { ConfigDecoder.deriveRepoTag("", url) },
                    url = url,
                    enabled = o.optBoolean("enabled", true),
                    addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                    totalSites = o.optInt("totalSites", 0),
                    filteredPanCount = o.optInt("filteredPanCount", 0),
                    usableSites = o.optInt("usableSites", 0),
                    lastUpdatedAt = o.optLong("lastUpdatedAt", 0L),
                    lastError = o.optString("lastError", "")
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveRepos(repos: List<RepoEntry>) {
        val arr = JSONArray()
        for (r in repos) {
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("name", r.name)
                put("url", r.url)
                put("enabled", r.enabled)
                put("addedAt", r.addedAt)
                put("totalSites", r.totalSites)
                put("filteredPanCount", r.filteredPanCount)
                put("usableSites", r.usableSites)
                put("lastUpdatedAt", r.lastUpdatedAt)
                put("lastError", r.lastError)
            })
        }
        prefs.edit().putString(KEY_REPOS, arr.toString()).apply()
    }

    fun addOrUpdateRepo(name: String, rawUrl: String, enabled: Boolean = true): RepoEntry = synchronized(repoStoreLock) {
        val cleanUrl = rawUrl.trim()
        val list = getRepos().toMutableList()
        val existingIdx = list.indexOfFirst { it.url.equals(cleanUrl, ignoreCase = true) }
        val finalName = name.trim().ifEmpty { ConfigDecoder.deriveRepoTag("", cleanUrl) }
        val entry = if (existingIdx >= 0) {
            list[existingIdx].copy(name = finalName, enabled = enabled, lastError = "")
                .also { list[existingIdx] = it }
        } else {
            RepoEntry(
                id = UUID.randomUUID().toString().take(8),
                name = finalName,
                url = cleanUrl,
                enabled = enabled
            ).also { list.add(it) }
        }
        saveRepos(list)
        _snapshot.value = _snapshot.value.copy(repos = list, version = System.currentTimeMillis())
        entry
    }

    fun toggleRepo(repoId: String, enabled: Boolean) = synchronized(repoStoreLock) {
        val list = getRepos().map { if (it.id == repoId) it.copy(enabled = enabled) else it }
        saveRepos(list)
        _snapshot.value = _snapshot.value.copy(repos = list, version = System.currentTimeMillis())
    }

    fun deleteRepo(repoId: String) = synchronized(repoStoreLock) {
        val list = getRepos().filterNot { it.id == repoId }
        saveRepos(list)
        runtimes.remove(repoId)?.let {
            runCatching { it.jarLoader.clear() }
            runCatching { it.jsLoader.clear() }
        }
        val remainingSites = siteLookup.values.filter { it.repoId != repoId }
        siteLookup = remainingSites.associateBy { it.key }
        _snapshot.value = _snapshot.value.copy(
            repos = list,
            sites = remainingSites,
            totalFilteredPanSites = list.filter { it.enabled }.sumOf { it.filteredPanCount },
            version = System.currentTimeMillis()
        )
    }

    fun getSite(siteKey: String): SiteConfig? = siteLookup[siteKey]

    fun getRuntimeForSite(site: SiteConfig): RepoRuntime? = runtimes[site.repoId]

    fun getAllRuntimes(): Collection<RepoRuntime> = runtimes.values

    fun getAllUsableSites(): List<SiteConfig> = _snapshot.value.sites

    fun removeRuntimeLearnedPanSites() {
        val currentSites = _snapshot.value.sites
        val filtered = currentSites.filterNot { PanFilter.isPanSite(it) }
        if (filtered.size != currentSites.size) {
            siteLookup = filtered.associateBy { it.key }
            val diff = currentSites.size - filtered.size
            _snapshot.value = _snapshot.value.copy(
                sites = filtered,
                totalFilteredPanSites = _snapshot.value.totalFilteredPanSites + diff,
                version = System.currentTimeMillis()
            )
        }
    }

    /**
     * Loads cached repo configs synchronously on IO dispatcher for instant startup,
     * then caller can call refreshAll(forceNetwork = true) in background.
     */
    suspend fun loadCachedOnly() = withContext(Dispatchers.IO) {
        refreshInternal(forceNetwork = false)
    }

    suspend fun refreshAll(forceNetwork: Boolean = true) = withContext(Dispatchers.IO) {
        refreshInternal(forceNetwork = forceNetwork)
    }

    private suspend fun refreshInternal(forceNetwork: Boolean) = refreshMutex.withLock {
        val repos = getRepos()
        if (repos.isEmpty()) {
            siteLookup = emptyMap()
            _snapshot.value = RepoSnapshot(repos = emptyList(), sites = emptyList(), isRefreshing = false, version = System.currentTimeMillis())
            return@withLock
        }

        _snapshot.value = _snapshot.value.copy(repos = repos, isRefreshing = true)

        val updatedRepos = repos.toMutableList()
        val previousMainJars = runtimes.mapValues { it.value.mainJar }
        val allSites = ArrayList<SiteConfig>()

        coroutineScope {
            val tasks = repos.mapIndexed { idx, repo ->
                async(Dispatchers.IO) {
                    if (!repo.enabled) {
                        return@async Triple(idx, repo.copy(usableSites = 0), emptyList<SiteConfig>())
                    }
                    val result = loadSingleRepo(repo, forceNetwork)
                    Triple(idx, result.first, result.second)
                }
            }
            val completed = tasks.awaitAll()
            for ((idx, updatedRepo, sites) in completed.sortedBy { it.first }) {
                updatedRepos[idx] = updatedRepo
                allSites.addAll(sites)
            }
        }

        // Merge with latest persisted repos so concurrent add/delete/toggle operations are never lost
        val latestStored = getRepos()
        val updatedById = updatedRepos.associateBy { it.id }
        val mergedRepos = latestStored.map { stored ->
            val refreshed = updatedById[stored.id]
            if (refreshed != null && refreshed.enabled == stored.enabled) {
                refreshed.copy(name = stored.name, url = stored.url)
            } else {
                stored
            }
        }
        val enabledIds = mergedRepos.filter { it.enabled }.map { it.id }.toSet()
        // Prune any orphaned runtimes whose repo was deleted or disabled during an in-flight refresh
        val orphanIds = runtimes.keys.filter { it !in enabledIds }
        for (orphanId in orphanIds) {
            runtimes.remove(orphanId)?.let { rt ->
                runCatching { rt.jarLoader.clear() }
                runCatching { rt.jsLoader.clear() }
            }
            pluginClient?.clearRepo(orphanId)
        }

        // Cross-repo semantic site deduplication (earlier enabled repo keeps ownership)
        val enabledSites = allSites.filter { it.repoId in enabledIds }
        val mainJarByRepo = runtimes.values.associate { it.repoId to it.mainJar }
        val dedupResult = SiteDeduplicator.deduplicate(enabledSites, mainJarByRepo)
        val deduped = LinkedHashMap<String, SiteConfig>(dedupResult.sites.size)
        for (s in dedupResult.sites) {
            deduped[s.key] = s
        }

        siteLookup = LinkedHashMap(deduped)
        synchronized(repoStoreLock) {
            saveRepos(mergedRepos)
        }

        val totalPan = mergedRepos.filter { it.enabled }.sumOf { it.filteredPanCount }
        val mergedAds = runtimes.values.filter { it.repoId in enabledIds }.flatMapTo(HashSet()) { it.adRules }
        M3u8AdFilterProxy.updateAdRules(mergedAds)
        // Publish snapshot immediately so UI renders in ~2s without waiting for slow multi-MB JAR downloads,
        // then pre-warm main spider JARs asynchronously in the isolated :glint_plugins process.
        _snapshot.value = RepoSnapshot(
            repos = mergedRepos,
            sites = deduped.values.toList(),
            totalFilteredPanSites = totalPan,
            isRefreshing = false,
            version = System.currentTimeMillis()
        )
        Log.i(TAG, "Multi-repo snapshot ready: repos=${mergedRepos.size}, usableSites=${deduped.size}, dedupRemoved=${dedupResult.removedCount}, filteredPan=$totalPan")

        if (forceNetwork) {
            // Only invalidate specific repos in :glint_plugins whose mainJar actually changed (never nuke warm JARs mid-flight).
            for (rt in runtimes.values) {
                val prevJar = previousMainJars[rt.repoId]
                if (prevJar != null && prevJar != rt.mainJar) {
                    pluginClient?.clearRepo(rt.repoId)
                }
            }
        }
        runtimes.values
            .filter { it.repoId in enabledIds && it.mainJar.isNotBlank() }
            .forEach { rt ->
                jarWarmScope.launch {
                    runCatching {
                        if (pluginClient != null) {
                            pluginClient.warmMainJar(rt.repoId, rt.mainJar)
                        } else {
                            rt.jarLoader.parseJar("main", rt.mainJar)
                        }
                    }.onFailure { Log.w(TAG, "Async jar warm failed for ${rt.repoTag}: ${it.message}") }
                }
            }
    }

    private fun loadSingleRepo(repo: RepoEntry, forceNetwork: Boolean): Pair<RepoEntry, List<SiteConfig>> {
        val visited = HashSet<String>()
        val collectedSites = ArrayList<SiteConfig>()
        val collectedParses = ArrayList<ParseRule>()
        val collectedAds = HashSet<String>()
        var mainJar = ""
        var totalRawSites = 0
        var filteredPan = 0
        var lastError = ""

        fun expandUrl(rawUrl: String, depth: Int) {
            if (depth > 3 || rawUrl.isBlank()) return
            val (normUrl, key) = ConfigDecoder.splitUrlAndKey(rawUrl)
            if (!visited.add(normUrl)) return

            val jsonText = fetchOrReadCache(normUrl, key, forceNetwork)
            if (jsonText.isNullOrBlank()) {
                if (lastError.isEmpty()) lastError = "拉取配置失败"
                return
            }

            val root = try {
                JSONObject(jsonText)
            } catch (e: Throwable) {
                if (lastError.isEmpty()) lastError = "JSON解析失败: ${e.message}"
                Log.w(TAG, "Failed to parse repo JSON for ${repo.name}: ${e.message}")
                return
            }

            // 1. storeHouse (multi-store)
            val storeHouse = root.optJSONArray("storeHouse")
            if (storeHouse != null && storeHouse.length() > 0) {
                for (i in 0 until storeHouse.length()) {
                    val item = storeHouse.optJSONObject(i) ?: continue
                    val subUrl = item.optString("sourceUrl").trim()
                    if (subUrl.isNotEmpty()) expandUrl(subUrl, depth + 1)
                }
            }

            // 2. urls (multi-line)
            val urlsArr = root.optJSONArray("urls")
            if (urlsArr != null && urlsArr.length() > 0) {
                // Expand up to 12 sub-lines for richer direct-play site coverage
                val limit = urlsArr.length().coerceAtMost(12)
                for (i in 0 until limit) {
                    val item = urlsArr.optJSONObject(i) ?: continue
                    val subUrl = item.optString("url").trim()
                    if (subUrl.isNotEmpty()) expandUrl(subUrl, depth + 1)
                }
            }

            // 3. spider main jar
            val spiderJar = root.optString("spider").trim()
            if (spiderJar.isNotEmpty() && mainJar.isEmpty()) {
                mainJar = spiderJar
            }

            // 4. parses
            val parsesArr = root.optJSONArray("parses")
            if (parsesArr != null) {
                for (i in 0 until parsesArr.length()) {
                    val p = parsesArr.optJSONObject(i) ?: continue
                    val pUrl = p.optString("url").trim()
                    if (pUrl.isEmpty()) continue
                    val flags = mutableListOf<String>()
                    val extObj = p.optJSONObject("ext")
                    val flagArr = extObj?.optJSONArray("flag")
                    if (flagArr != null) {
                        for (f in 0 until flagArr.length()) {
                            flagArr.optString(f).takeIf { it.isNotBlank() }?.let { flags.add(it) }
                        }
                    }
                    val headers = mutableMapOf<String, String>()
                    val hdrObj = extObj?.optJSONObject("header")
                    if (hdrObj != null) {
                        hdrObj.keys().forEach { hk -> headers[hk] = hdrObj.optString(hk) }
                    }
                    collectedParses.add(
                        ParseRule(
                            name = p.optString("name", "解析${i + 1}"),
                            type = p.optInt("type", 0),
                            url = pUrl,
                            headers = headers,
                            flags = flags
                        )
                    )
                }
            }

            // 4b. ads (host/path rules for M3U8 ad-segment stripping)
            val adsArr = root.optJSONArray("ads")
            if (adsArr != null) {
                for (i in 0 until adsArr.length()) {
                    val rule = adsArr.optString(i).trim()
                    if (rule.length >= 4) collectedAds.add(rule)
                }
            }

            // 5. sites
            val sitesArr = root.optJSONArray("sites")
            val repoTag = ConfigDecoder.deriveRepoTag(repo.name, repo.url)
            if (sitesArr != null) {
                for (i in 0 until sitesArr.length()) {
                    val s = sitesArr.optJSONObject(i) ?: continue
                    val rawKey = s.optString("key").trim()
                    val rawName = s.optString("name").trim()
                    val api = s.optString("api").trim()
                    if (rawKey.isEmpty() || api.isEmpty()) continue
                    totalRawSites++

                    val type = s.optInt("type", 3)
                    val extVal = s.opt("ext")
                    val ext = when (extVal) {
                        null, JSONObject.NULL -> ""
                        is String -> extVal.trim()
                        else -> extVal.toString()
                    }
                    val siteJar = s.optString("jar").trim().ifEmpty { spiderJar }

                    if (PanFilter.isPanOrUtilitySite(rawKey, rawName, api, ext, type)) {
                        filteredPan++
                        continue
                    }

                    // Skip python spiders (type 3 with py_ or .py) since we run pure Java/JS
                    if (api.endsWith(".py", true) || api.startsWith("py_", true)) {
                        continue
                    }

                    val cats = mutableListOf<String>()
                    val catArr = s.optJSONArray("categories")
                    if (catArr != null) {
                        for (c in 0 until catArr.length()) {
                            catArr.optString(c).takeIf { it.isNotBlank() }?.let { cats.add(it) }
                        }
                    }

                    val namespacedKey = "${repo.id}::$rawKey"
                    collectedSites.add(
                        SiteConfig(
                            key = namespacedKey,
                            rawKey = rawKey,
                            name = rawName.ifEmpty { rawKey },
                            displayName = ConfigDecoder.cleanSiteDisplayName(rawName.ifEmpty { rawKey }),
                            repoId = repo.id,
                            repoTag = repoTag,
                            repoName = repo.name,
                            type = type,
                            api = api,
                            ext = ext,
                            jar = siteJar,
                            searchable = s.optInt("searchable", 1) == 1,
                            quickSearch = s.optInt("quickSearch", 1) == 1,
                            filterable = s.optInt("filterable", 1) == 1,
                            categories = cats,
                            playUrl = s.optString("playUrl").trim(),
                            playerType = s.optInt("playerType", 0)
                        )
                    )
                }
            }
        }

        expandUrl(repo.url, 0)

        val repoTag = ConfigDecoder.deriveRepoTag(repo.name, repo.url)
        val existingRuntime = runtimes[repo.id]
        val jarLoader = if (existingRuntime != null && existingRuntime.mainJar == mainJar) {
            existingRuntime.jarLoader
        } else {
            existingRuntime?.let { runCatching { it.jarLoader.clear() } }
            JarLoader()
        }
        val jsLoader = existingRuntime?.jsLoader ?: JsLoader()

        // Do NOT block repo snapshot publishing on multi-MB spider JAR downloads;
        // JARs are pre-warmed asynchronously after snapshot publish and also lazy-loaded on demand in JarLoader.getSpider().
        runtimes[repo.id] = RepoRuntime(
            repoId = repo.id,
            repoTag = repoTag,
            mainJar = mainJar,
            jarLoader = jarLoader,
            jsLoader = jsLoader,
            parses = collectedParses,
            adRules = collectedAds
        )

        val updated = repo.copy(
            totalSites = totalRawSites,
            filteredPanCount = filteredPan,
            usableSites = collectedSites.size,
            lastUpdatedAt = if (collectedSites.isNotEmpty()) System.currentTimeMillis() else repo.lastUpdatedAt,
            lastError = if (collectedSites.isNotEmpty()) "" else lastError
        )
        return updated to collectedSites
    }

    private fun fetchOrReadCache(url: String, configKey: String?, forceNetwork: Boolean): String? {
        val cacheFile = File(cacheDir, "${CatVodUtil.md5(url)}.json")
        if (!forceNetwork && cacheFile.exists() && cacheFile.length() > 10) {
            return runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
        }

        val fetched = try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .build()
            OkHttp.client(8_500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val raw = res.body?.string() ?: return@use null
                val decoded = ConfigDecoder.decodeConfigPayload(raw, configKey)
                val resolved = ConfigDecoder.resolveRelativePaths(url, decoded)
                if (resolved.startsWith("{") || resolved.startsWith("[")) {
                    runCatching {
                        com.glint.tv.core.storage.AtomicFileStore.writeAtomic(cacheFile, resolved.toByteArray(Charsets.UTF_8))
                    }
                    resolved
                } else {
                    null
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Fetch repo failed ($url): ${e.message}")
            null
        }

        if (!fetched.isNullOrBlank()) return fetched
        return if (cacheFile.exists() && cacheFile.length() > 10) {
            runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            null
        }
    }
}
