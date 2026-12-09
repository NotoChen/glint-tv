package com.glint.tv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import androidx.multidex.MultiDexApplication
import com.github.catvod.CatVodHost
import com.glint.tv.core.catalog.UnifiedCatalogService
import com.glint.tv.core.config.MultiRepoManager
import com.glint.tv.core.db.AppDatabase
import com.glint.tv.core.health.SourceHealthEngine
import com.glint.tv.core.prefs.AppSettings
import com.glint.tv.core.server.LocalWebServer
import com.glint.tv.core.spider.SpiderEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class GlintApp : MultiDexApplication() {

    companion object {
        private const val TAG = "GlintApp"
        lateinit var instance: GlintApp
            private set
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var settings: AppSettings
        private set
    lateinit var healthEngine: SourceHealthEngine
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

    override fun onCreate() {
        super.onCreate()
        instance = this

        CatVodHost.init(this, LocalWebServer.DEFAULT_PORT)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                CatVodHost.setCurrentActivity(activity)
                com.glint.tv.ui.common.UiUtils.installSpiderOverlayGuard(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                com.glint.tv.ui.common.UiUtils.installSpiderOverlayGuard(activity)
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        settings = AppSettings(this)
        com.glint.tv.core.config.PanFilter.filterCamEnabled = settings.filterCamEnabled
        com.glint.tv.core.catalog.DoubanHotService.init(this)
        healthEngine = SourceHealthEngine.create(this)
        repoManager = MultiRepoManager(this)
        spiderEngine = SpiderEngine(repoManager, healthEngine)
        catalogService = UnifiedCatalogService(repoManager, spiderEngine, healthEngine)
        database = AppDatabase.get(this)
        webServer = LocalWebServer(
            port = LocalWebServer.DEFAULT_PORT,
            repoManager = repoManager,
            spiderEngine = spiderEngine,
            catalogService = catalogService,
            healthEngine = healthEngine
        )

        startWebServerSafely()

        // Instant startup from cached repos & history, then live refresh in background
        appScope.launch {
            database.refreshHistoryFlow()
            database.refreshFavoritesFlow()
            repoManager.loadCachedOnly()
            if (repoManager.getRepos().isNotEmpty()) {
                repoManager.refreshAll(forceNetwork = true)
            }
        }
    }

    private fun startWebServerSafely() {
        try {
            webServer.start()
            Log.i(TAG, "LocalWebServer listening at ${CatVodHost.getAddress(false)}")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to start LocalWebServer on ${LocalWebServer.DEFAULT_PORT}: ${e.message}")
        }
    }
}
