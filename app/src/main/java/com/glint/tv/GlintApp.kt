package com.glint.tv

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.system.Os
import android.util.Log
import androidx.multidex.MultiDexApplication
import com.github.catvod.CatVodHost
import com.github.catvod.crawler.JsLoader
import com.glint.tv.core.catalog.DoubanHttpClient
import com.glint.tv.core.catalog.UnifiedCatalogService
import com.glint.tv.core.config.MultiRepoManager
import com.glint.tv.core.db.AppDatabase
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.player.WarmMediaCache
import com.glint.tv.core.prefs.AppSettings
import com.glint.tv.core.server.LocalWebServer
import com.glint.tv.core.spider.SpiderEngine
import com.glint.tv.core.spider.SpiderPluginClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class GlintApp : MultiDexApplication() {

    companion object {
        private const val TAG = "GlintApp"
        lateinit var instance: GlintApp
            private set
    }

    private val appExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Uncaught background coroutine error: ${t.message}", t)
    }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appExceptionHandler)

    lateinit var settings: AppSettings
        private set
    lateinit var healthEngine: SourceHealthEngine
        private set
    lateinit var pluginClient: SpiderPluginClient
        private set
    lateinit var repoManager: MultiRepoManager
        private set
    lateinit var spiderEngine: SpiderEngine
        private set
    lateinit var catalogService: UnifiedCatalogService
        private set
    lateinit var database: AppDatabase
        private set
    lateinit var webServer: LocalWebServer
        private set

    @Volatile
    private var isPluginProcess: Boolean = false

    @Volatile
    private var resumedActivityRef: java.lang.ref.WeakReference<Activity>? = null

    private val _lanAddressVersion = MutableStateFlow(0L)
    val lanAddressVersion: StateFlow<Long> = _lanAddressVersion.asStateFlow()

    private fun currentProcessName(): String {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching { return Application.getProcessName() }
        }
        return runCatching {
            java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n', '\r')
        }.getOrDefault("")
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Prevent Go c-shared spider .so proxies (soproxy/libwexproxy) from sending async preemption SIGURG to ART threads.
        runCatching { Os.setenv("GODEBUG", "asyncpreemptoff=1", false) }

        CatVodHost.init(this, LocalWebServer.DEFAULT_PORT)
        com.glint.tv.core.net.TlsCompat.installLegacyTlsIfNeeded()
        isPluginProcess = currentProcessName().endsWith(":glint_plugins")
        if (isPluginProcess) {
            com.glint.tv.core.spider.SpiderToastSilencer.installInPluginProcess()
            Log.i(TAG, "Started isolated :glint_plugins process")
            return
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = java.lang.ref.WeakReference(activity)
                CatVodHost.setCurrentActivity(activity)
                com.glint.tv.ui.common.UiUtils.installSpiderOverlayGuard(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                com.glint.tv.ui.common.UiUtils.installSpiderOverlayGuard(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                }
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        settings = AppSettings(this)
        com.glint.tv.core.net.DohResolver.applyProvider(settings.dohProvider)
        com.glint.tv.core.config.PanFilter.filterCamEnabled = settings.filterCamEnabled
        com.glint.tv.core.config.PanFilter.familySafeMode = settings.familySafeMode
        com.glint.tv.core.danmaku.DanmakuMatchService.customDanmuApiBaseProvider = { settings.customDanmuApiUrl }
        healthEngine = SourceHealthEngine.create(this, loadAsync = true)
        pluginClient = SpiderPluginClient(this)
        repoManager = MultiRepoManager(this, pluginClient)
        spiderEngine = SpiderEngine(repoManager, healthEngine, pluginClient)
        catalogService = UnifiedCatalogService(repoManager, spiderEngine, healthEngine)
        database = AppDatabase.get(this)

        // Pre-create lightweight webServer reference (0ms, no socket bind on Main Thread)
        webServer = LocalWebServer(
            port = LocalWebServer.DEFAULT_PORT,
            repoManager = repoManager,
            spiderEngine = spiderEngine,
            catalogService = catalogService,
            healthEngine = healthEngine
        )
        M3u8AdFilterProxy.serverPortProvider = { CatVodHost.serverPort() }
        M3u8AdFilterProxy.isServerAliveProvider = { ::webServer.isInitialized && webServer.isAlive }

        // Move blocking socket bind, ConnectivityManager IPC, and cached DB/repo hydration completely off Main Thread!
        appScope.launch {
            launch {
                startWebServerWithFallback()
                startGlobalWebConsoleDispatchers()
                registerLanNetworkCallback()
                _lanAddressVersion.value = System.currentTimeMillis()
            }
            launch {
                com.glint.tv.core.catalog.DoubanHotService.init(this@GlintApp)
            }
            launch {
                database.refreshHistoryFlow()
                database.refreshFavoritesFlow()
            }
            launch {
                repoManager.loadCachedOnly()
                if (repoManager.getRepos().isNotEmpty()) {
                    repoManager.refreshAll(forceNetwork = true)
                }
            }
        }
    }

    private fun startGlobalWebConsoleDispatchers() {
        appScope.launch(Dispatchers.Main.immediate) {
            webServer.pushedSearchEvents.collect { keyword ->
                val act = resumedActivityRef?.get() ?: return@collect
                if (act.isFinishing || act.isDestroyed) return@collect
                // SearchActivity handles pushed search directly when foregrounded
                if (act is com.glint.tv.ui.search.SearchActivity) return@collect
                runCatching {
                    act.startActivity(
                        android.content.Intent(act, com.glint.tv.ui.search.SearchActivity::class.java).apply {
                            putExtra(com.glint.tv.ui.search.SearchActivity.EXTRA_QUERY, keyword)
                            putExtra(com.glint.tv.ui.search.SearchActivity.EXTRA_FROM_PUSH, true)
                        }
                    )
                }
            }
        }
        appScope.launch(Dispatchers.Main.immediate) {
            webServer.castUrlEvents.collect { req ->
                val act = resumedActivityRef?.get() ?: return@collect
                if (act.isFinishing || act.isDestroyed) return@collect
                runCatching {
                    act.startActivity(
                        com.glint.tv.ui.player.PlayerActivity.createDirectCastIntent(act, req.title, req.url).apply {
                            addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                    )
                }
            }
        }
    }

    private fun registerLanNetworkCallback() {
        runCatching {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _lanAddressVersion.value = System.currentTimeMillis()
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                    _lanAddressVersion.value = System.currentTimeMillis()
                }
                override fun onLost(network: Network) {
                    _lanAddressVersion.value = System.currentTimeMillis()
                }
            })
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (isPluginProcess) {
            // Never lazily initialize Glide inside :glint_plugins during memory pressure!
            if (level >= TRIM_MEMORY_RUNNING_LOW) {
                runCatching { JsLoader.trimIdle(3) }
            }
            return
        }
        runCatching { com.bumptech.glide.Glide.get(this).trimMemory(level) }
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            runCatching { WarmMediaCache.clear() }
            runCatching { M3u8AdFilterProxy.clearWarmCache() }
            runCatching { DoubanHttpClient.shared.clearCache() }
            if (::pluginClient.isInitialized) {
                runCatching { pluginClient.trimPluginMemory() }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (isPluginProcess) {
            runCatching { JsLoader.trimIdle(0) }
            return
        }
        runCatching { com.bumptech.glide.Glide.get(this).clearMemory() }
        runCatching { WarmMediaCache.clear() }
        runCatching { M3u8AdFilterProxy.clearWarmCache() }
        runCatching { DoubanHttpClient.shared.clearCache() }
        if (::pluginClient.isInitialized) {
            runCatching { pluginClient.trimPluginMemory() }
        }
    }

    private fun startWebServerWithFallback() {
        val candidatePorts = (LocalWebServer.DEFAULT_PORT..LocalWebServer.DEFAULT_PORT + 20).toList() + listOf(0)
        for (port in candidatePorts) {
            val server = LocalWebServer(
                port = port,
                repoManager = repoManager,
                spiderEngine = spiderEngine,
                catalogService = catalogService,
                healthEngine = healthEngine
            )
            try {
                server.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                webServer = server
                val boundPort = server.listeningPort.takeIf { it > 0 } ?: port
                CatVodHost.setServerPort(boundPort)
                Log.i(TAG, "LocalWebServer listening at ${CatVodHost.getAddress(false)} (port=$boundPort)")
                return
            } catch (e: Throwable) {
                runCatching { server.stop() }
                Log.w(TAG, "Port $port unavailable (${e.message}), trying next port...")
            }
        }
        webServer = LocalWebServer(
            port = LocalWebServer.DEFAULT_PORT,
            repoManager = repoManager,
            spiderEngine = spiderEngine,
            catalogService = catalogService,
            healthEngine = healthEngine
        )
        Log.e(TAG, "All local server ports failed to bind; M3U8 proxy will transparently bypass to direct URLs")
    }
}
