package com.glint.tv.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.catvod.CatVodHost
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.model.RepoEntry
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.databinding.ActivitySettingsBinding
import com.glint.tv.ui.common.AmbientColorExtractor
import com.glint.tv.ui.common.UiUtils
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repoAdapter: RepoAdapter

    private val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var activeSettingsTab = 0

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
        ) {
            val cur = currentFocus
            if (cur != null && isDescendantOf(cur, binding.settingsStageContainer)) {
                val inTextMiddle = (cur is android.widget.EditText) && cur.selectionStart > 0
                if (!inTextMiddle) {
                    val nextInStage = android.view.FocusFinder.getInstance()
                        .findNextFocus(binding.settingsStageContainer, cur, View.FOCUS_LEFT)
                    if (nextInStage == null) {
                        val navViews = listOf(
                            binding.navRepos, binding.navPlayback, binding.navAudio,
                            binding.navFilter, binding.navSync, binding.navAbout
                        )
                        val activeNav = navViews.getOrNull(activeSettingsTab)
                        if (activeNav != null && activeNav.requestFocus()) {
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isDescendantOf(child: View, ancestor: View): Boolean {
        var p: android.view.ViewParent? = child.parent
        while (p != null) {
            if (p === ancestor) return true
            p = p.parent
        }
        return false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)

        binding.btnBack.setOnClickListener { finish() }

        binding.btnAddRepo.setOnClickListener {
            val name = binding.etRepoName.text.toString().trim()
            val url = binding.etRepoUrl.text.toString().trim()
            if (url.isEmpty()) {
                binding.etRepoUrl.error = "请输入仓库地址"
                binding.etRepoUrl.requestFocus()
                return@setOnClickListener
            }
            GlintApp.instance.repoManager.addOrUpdateRepo(name, url, enabled = true)
            binding.etRepoName.setText("")
            binding.etRepoUrl.setText("")
            GlintApp.instance.appScope.launch {
                GlintApp.instance.repoManager.refreshAll(forceNetwork = true)
                GlintApp.instance.catalogService.clearCache()
            }
        }

        binding.etRepoUrl.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO
            ) {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                binding.btnAddRepo.performClick()
                true
            } else {
                false
            }
        }

        binding.btnRefreshRepos.setOnClickListener {
            android.widget.Toast.makeText(this, "正在重新拉取并过滤全部仓库...", android.widget.Toast.LENGTH_SHORT).show()
            GlintApp.instance.appScope.launch {
                GlintApp.instance.repoManager.refreshAll(forceNetwork = true)
                GlintApp.instance.catalogService.clearCache()
            }
        }

        binding.btnRunSpeedTest.setOnClickListener {
            android.widget.Toast.makeText(this, "开始全源并发测速...", android.widget.Toast.LENGTH_SHORT).show()
            GlintApp.instance.appScope.launch {
                GlintApp.instance.catalogService.runSpeedTestAll()
            }
        }

        binding.btnResetLearnedPan.setOnClickListener {
            val prevCount = PanFilter.getLearnedPanCount()
            if (prevCount == 0) {
                android.widget.Toast.makeText(
                    this,
                    "当前无自学习/手动屏蔽源（播放页「换源」中可一键屏蔽网盘或广告源）",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            PanFilter.clearLearnedPanApis()
            android.widget.Toast.makeText(
                this,
                "已清空 $prevCount 条屏蔽记录，正在重新加载仓库...",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            GlintApp.instance.appScope.launch {
                GlintApp.instance.repoManager.refreshAll(forceNetwork = false)
                GlintApp.instance.catalogService.clearCache()
            }
        }

        activeSettingsTab = savedInstanceState?.getInt("settings_active_tab", 0)?.coerceIn(0, 5) ?: 0
        setupNavigationRail()

        val restoreFocusId = savedInstanceState?.getInt("settings_restore_focus_id", View.NO_ID) ?: View.NO_ID
        val initialFocusTarget = if (restoreFocusId != View.NO_ID) findViewById<View>(restoreFocusId) else null
        (initialFocusTarget ?: binding.navRepos).post {
            if (!isFinishing && !isDestroyed) {
                if (initialFocusTarget != null) {
                    UiUtils.requestTvFocus(initialFocusTarget)
                } else if (currentFocus == null || currentFocus === binding.btnBack || currentFocus === binding.etRepoName) {
                    val navViews = listOf(
                        binding.navRepos, binding.navPlayback, binding.navAudio,
                        binding.navFilter, binding.navSync, binding.navAbout
                    )
                    UiUtils.requestTvFocus(navViews.getOrElse(activeSettingsTab) { binding.navRepos })
                }
            }
        }

        setupPlaybackDefaultControls()
        renderPresetRepos(GlintApp.instance.repoManager.getRepos())

        fun refreshConsoleQr() {
            val consoleUrl = CatVodHost.getAddress(false)
            binding.tvConsoleUrl.text = consoleUrl
            val qrUrl = runCatching { GlintApp.instance.webServer.consoleUrlWithPairing() }.getOrDefault(consoleUrl)
            binding.ivConsoleQr.setImageBitmap(UiUtils.generateQrCode(qrUrl, 240))
        }
        refreshConsoleQr()
        lifecycleScope.launch {
            GlintApp.instance.lanAddressVersion.collectLatest { refreshConsoleQr() }
        }

        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        binding.tvBrandBuildInfo.text =
            "v${com.glint.tv.BuildConfig.VERSION_NAME} (${com.glint.tv.BuildConfig.APPLICATION_ID}) · $abi · 独立正式签名"

        setupUpdateCheckButton()

        repoAdapter = RepoAdapter(
            onToggle = { repo ->
                GlintApp.instance.repoManager.toggleRepo(repo.id, !repo.enabled)
                GlintApp.instance.appScope.launch {
                    GlintApp.instance.repoManager.refreshAll(forceNetwork = false)
                    GlintApp.instance.catalogService.clearCache()
                }
            },
            onDelete = { repo ->
                UiUtils.showGlassConfirmDialog(
                    activity = this,
                    title = "删除仓库「${repo.name}」？",
                    message = "删除后该仓库的直连源将不再参与聚合，可随时重新添加。",
                    confirmLabel = "确认删除"
                ) {
                    GlintApp.instance.repoManager.deleteRepo(repo.id)
                    GlintApp.instance.catalogService.clearCache()
                }
            }
        )
        binding.rvRepos.layoutManager = LinearLayoutManager(this)
        binding.rvRepos.itemAnimator = null
        binding.rvRepos.adapter = repoAdapter

        lifecycleScope.launch {
            GlintApp.instance.pluginClient.syncBrokenStatus()
            GlintApp.instance.pluginClient.brokenRepos.collectLatest { brokenMap ->
                repoAdapter.updateBrokenWarnings(brokenMap)
            }
        }

        lifecycleScope.launch {
            GlintApp.instance.repoManager.snapshot.collectLatest { snap ->
                repoAdapter.submit(snap.repos)
                renderPresetRepos(snap.repos)
                val adCut = M3u8AdFilterProxy.getTotalRemovedSegments()
                val learnedCount = PanFilter.getLearnedPanCount()
                binding.tvPanStats.text =
                    "静态拦截网盘源 ${snap.totalFilteredPanSites} 个 · 自学习/手动屏蔽 $learnedCount 个 · 已去插播广告 $adCut 片 · 可用 ${snap.sites.size} 源"
                binding.btnResetLearnedPan.text = if (learnedCount > 0) {
                    "清空黑名单 · ${learnedCount}个"
                } else {
                    "屏蔽黑名单 · 空"
                }
                if (snap.isRefreshing) {
                    binding.tvSpeedTestStatus.text = "正在后台拉取仓库配置..."
                } else {
                    val (fast, usable, broken) = GlintApp.instance.healthEngine.summaryStats(snap.sites.map { it.key })
                    binding.tvSpeedTestStatus.text =
                        "共 ${snap.repos.count { it.enabled }} 个启用仓 · ${snap.sites.size} 直连源（极速 $fast · 可用 $usable · 异常 $broken）"
                }
                binding.tvNavReposSub.text = "${snap.repos.count { it.enabled }}仓 · ${snap.sites.size}直连源"
            }
        }

        lifecycleScope.launch {
            GlintApp.instance.healthEngine.probeProgress.collectLatest { p ->
                if (p.running) {
                    binding.tvSpeedTestStatus.text =
                        "测速中：${p.completed}/${p.total}（极速 ${p.fastCount} · 可用 ${p.usableCount} · 不可用 ${p.brokenCount}）"
                }
            }
        }
    }

    private val curatedPresetRepos = listOf(
        "饭太硬" to "http://www.饭太硬.cc/tv",
        "王二小" to "https://9280.kstore.vip/newwex.json",
        "南风" to "https://raw.githubusercontent.com/yoursmile66/TVBox/main/XC.json"
    )

    private fun renderPresetRepos(existingRepos: List<RepoEntry>) {
        val existingUrls = existingRepos.map {
            com.glint.tv.core.config.ConfigDecoder.normalizeRepoUrl(it.url).trimEnd('/').lowercase()
        }.toSet()
        val existingNames = existingRepos.map { it.name.trim() }.toSet()
        val missingPresets = curatedPresetRepos.filter { (name, url) ->
            val normUrl = com.glint.tv.core.config.ConfigDecoder.normalizeRepoUrl(url).trimEnd('/').lowercase()
            normUrl !in existingUrls && name !in existingNames
        }

        UiUtils.rebuildPillsPreservingFocus(binding.llPresetRepos) {
            if (missingPresets.size > 1) {
                val addAllPill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = "⚡ 全部导入"
                    textSize = 11.5f
                    isSelected = true
                    setPadding(UiUtils.dp(context, 12), UiUtils.dp(context, 4), UiUtils.dp(context, 12), UiUtils.dp(context, 4))
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = UiUtils.dp(context, 8) }
                    setOnClickListener {
                        for ((n, u) in missingPresets) {
                            GlintApp.instance.repoManager.addOrUpdateRepo(n, u)
                        }
                        android.widget.Toast.makeText(this@SettingsActivity, "已导入 ${missingPresets.size} 个精选仓，正在极速同步...", android.widget.Toast.LENGTH_SHORT).show()
                        GlintApp.instance.appScope.launch {
                            GlintApp.instance.repoManager.refreshAll(forceNetwork = true)
                            GlintApp.instance.catalogService.clearCache()
                        }
                    }
                }
                binding.llPresetRepos.addView(addAllPill)
            }
            for ((name, url) in curatedPresetRepos) {
                val normUrl = com.glint.tv.core.config.ConfigDecoder.normalizeRepoUrl(url).trimEnd('/').lowercase()
                val added = (normUrl in existingUrls) || (name in existingNames)
                val pill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = if (added) "✓ $name" else "+ $name"
                    textSize = 11.5f
                    isSelected = added
                    setPadding(
                        UiUtils.dp(context, 11),
                        UiUtils.dp(context, 4),
                        UiUtils.dp(context, 11),
                        UiUtils.dp(context, 4)
                    )
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = UiUtils.dp(context, 7)
                    }
                    setOnClickListener {
                        if (added) {
                            android.widget.Toast.makeText(this@SettingsActivity, "「$name」已在仓库列表中", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            GlintApp.instance.repoManager.addOrUpdateRepo(name, url)
                            android.widget.Toast.makeText(this@SettingsActivity, "已添加「$name」，正在同步直连源...", android.widget.Toast.LENGTH_SHORT).show()
                            GlintApp.instance.appScope.launch {
                                GlintApp.instance.repoManager.refreshAll(forceNetwork = true)
                                GlintApp.instance.catalogService.clearCache()
                            }
                        }
                    }
                }
                binding.llPresetRepos.addView(pill)
            }
        }
    }

    private var pendingRelease: com.glint.tv.core.update.TvReleaseInfo? = null
    private var updateBusy = false

    private fun setupUpdateCheckButton() {
        binding.btnCheckUpdate.setOnClickListener {
            if (updateBusy) return@setOnClickListener
            val ready = pendingRelease
            if (ready?.asset != null) {
                updateBusy = true
                binding.btnCheckUpdate.text = "正在下载 v${ready.version} (0%)..."
                lifecycleScope.launch {
                    val file = com.glint.tv.core.update.TvUpdateService.downloadAndVerify(this@SettingsActivity, ready.asset) { pct ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                binding.btnCheckUpdate.text = "正在下载 v${ready.version} ($pct%)..."
                            }
                        }
                    }
                    updateBusy = false
                    if (isFinishing || isDestroyed) return@launch
                    if (file != null) {
                        binding.btnCheckUpdate.text = "下载完成 · 立即安装 v${ready.version}"
                        val ok = com.glint.tv.core.update.TvUpdateService.launchInstaller(this@SettingsActivity, file)
                        if (!ok) {
                            android.widget.Toast.makeText(this@SettingsActivity, "拉起系统安装器失败，请检查未知来源安装权限", android.widget.Toast.LENGTH_LONG).show()
                        }
                    } else {
                        binding.btnCheckUpdate.text = "下载失败 · 点击重试 v${ready.version}"
                        android.widget.Toast.makeText(this@SettingsActivity, "更新包下载或校验失败，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                return@setOnClickListener
            }

            updateBusy = true
            binding.btnCheckUpdate.text = "正在检查 GitHub Release..."
            lifecycleScope.launch {
                val rel = com.glint.tv.core.update.TvUpdateService.checkLatestRelease(com.glint.tv.BuildConfig.VERSION_NAME)
                updateBusy = false
                if (isFinishing || isDestroyed) return@launch
                if (rel == null) {
                    binding.btnCheckUpdate.text = "已是最新版本 (v${com.glint.tv.BuildConfig.VERSION_NAME})"
                    android.widget.Toast.makeText(this@SettingsActivity, "当前已是最新版本 v${com.glint.tv.BuildConfig.VERSION_NAME}", android.widget.Toast.LENGTH_SHORT).show()
                } else if (rel.asset != null) {
                    pendingRelease = rel
                    binding.btnCheckUpdate.text = "发现新版本 v${rel.version} · 点击下载安装"
                    binding.btnCheckUpdate.isSelected = true
                    android.widget.Toast.makeText(this@SettingsActivity, "发现新版本 v${rel.version}，再次点击即可下载安装", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    binding.btnCheckUpdate.text = "发现 v${rel.version}（暂无匹配 APK）"
                }
            }
        }
    }

    private fun setupPlaybackDefaultControls() {
        val s = GlintApp.instance.settings
        fun refreshLabels() {
            binding.btnDefaultDecoder.text = "解码 · ${s.decoderMode.label}"
            binding.btnDefaultSpeed.text = "倍速 · ${s.defaultSpeed}x"
            binding.btnDefaultSkipIntro.text = "跳片头 · ${s.skipIntroSec}秒"
            binding.btnDefaultSkipIntro.isSelected = s.skipIntroSec > 0
            binding.btnDefaultSkipOutro.text = "跳片尾 · ${s.skipOutroSec}秒"
            binding.btnDefaultSkipOutro.isSelected = s.skipOutroSec > 0
            binding.btnDefaultAspect.text = "比例 · ${s.aspectMode.label}"
            binding.btnDefaultDanmaku.text = "弹幕 · ${if (s.danmakuEnabled) "开启" else "关闭"}"
            binding.btnDefaultDanmaku.isSelected = s.danmakuEnabled
            binding.btnDefaultAdFilter.text = "去广告 · ${if (s.adFilterEnabled) "开启" else "关闭"}"
            binding.btnDefaultAdFilter.isSelected = s.adFilterEnabled
            binding.btnDefaultFilterCam.text = "过滤枪版 · ${if (s.filterCamEnabled) "开启" else "关闭"}"
            binding.btnDefaultFilterCam.isSelected = s.filterCamEnabled
            val fontShort = when (s.tvFontSize) {
                com.glint.tv.core.prefs.TvFontSize.STANDARD -> "标准"
                com.glint.tv.core.prefs.TvFontSize.LARGE -> "大号"
                com.glint.tv.core.prefs.TvFontSize.XLARGE -> "特大号"
            }
            binding.btnDefaultFontSize.text = "字体 · $fontShort"
            val boostShort = when (s.audioBoostLevel) {
                com.glint.tv.core.prefs.AudioBoostLevel.OFF -> "原声"
                com.glint.tv.core.prefs.AudioBoostLevel.SOFT -> "+4dB"
                com.glint.tv.core.prefs.AudioBoostLevel.CINEMA -> "+8dB"
                com.glint.tv.core.prefs.AudioBoostLevel.STRONG -> "+12dB"
            }
            binding.btnDefaultAudioBoost.text = "人声 · $boostShort"
            binding.btnDefaultAudioBoost.isSelected = s.audioBoostLevel != com.glint.tv.core.prefs.AudioBoostLevel.OFF
            binding.btnDefaultAfr.text = "自动帧率 · ${if (s.autoFrameRateEnabled) "开启" else "关闭"}"
            binding.btnDefaultAfr.isSelected = s.autoFrameRateEnabled
            val dohShort = when (s.dohProvider) {
                com.glint.tv.core.prefs.DohProvider.OFF -> "系统"
                com.glint.tv.core.prefs.DohProvider.ALIDNS -> "阿里DoH"
                com.glint.tv.core.prefs.DohProvider.DNSPOD -> "腾讯DoH"
                com.glint.tv.core.prefs.DohProvider.CLOUDFLARE -> "CF DoH"
            }
            binding.btnDefaultDoh.text = "DNS · $dohShort"
            binding.btnDefaultDoh.isSelected = s.dohProvider != com.glint.tv.core.prefs.DohProvider.OFF
            binding.btnDefaultNightMode.text = "夜间DRC · ${if (s.nightModeEnabled) "开启" else "关闭"}"
            binding.btnDefaultNightMode.isSelected = s.nightModeEnabled
            binding.btnDefaultTunneling.text = "4K直出 · ${if (s.tunnelingEnabled) "开启" else "关闭"}"
            binding.btnDefaultTunneling.isSelected = s.tunnelingEnabled
            binding.btnDefaultSubtitleStyle.text = "字幕 · ${s.subtitleStyle.label.take(4)}"
            binding.btnDefaultFamilySafe.text = "家庭纯净模式（过滤惊悚/限制级）：${if (s.familySafeMode) "已开启" else "已关闭"}"
            binding.btnDefaultFamilySafe.isSelected = s.familySafeMode
            val dmHost = runCatching { android.net.Uri.parse(s.customDanmuApiUrl).host.orEmpty() }.getOrDefault("")
            binding.tvCustomDanmuStatus.text = if (s.customDanmuApiUrl.isBlank()) {
                "自定义弹幕库 (danmu_api)：未配置（默认全网直连聚合，可扫码在手机控制台填写）"
            } else {
                "自定义弹幕库 (danmu_api)：已优先接入 ${dmHost.ifBlank { s.customDanmuApiUrl.take(36) }}"
            }
            val wdHost = runCatching { android.net.Uri.parse(s.webDavUrl).host.orEmpty() }.getOrDefault("")
            binding.tvWebDavStatus.text = if (s.webDavUrl.isBlank()) {
                "尚未配置 WebDAV（请扫码在手机控制台填写坚果云 / Alist / NAS 地址与密码）"
            } else {
                val syncTime = if (s.webDavLastSyncAt > 0L) {
                    val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                    " · 上次同步 ${fmt.format(java.util.Date(s.webDavLastSyncAt))}"
                } else ""
                "已连接：${wdHost.ifBlank { s.webDavUrl.take(36) }}$syncTime"
            }
            binding.tvNavPlaybackSub.text = "${s.decoderMode.label} · ${s.defaultSpeed}x"
            binding.tvNavAudioSub.text = "人声$boostShort · ${s.subtitleStyle.label.take(4)}"
            val visibleChannels = StandardCategory.CONTENT_CATEGORIES.count { it.key !in s.hiddenCategories }
            binding.tvNavFilterSub.text = "${if (s.filterCamEnabled) "过滤枪版" else "全源"} · ${visibleChannels}频道"
            binding.tvNavSyncSub.text = if (s.webDavUrl.isBlank()) "局域网扫码 · 未绑云" else "已连接 WebDAV"
            binding.tvNavAboutSub.text = "v${com.glint.tv.BuildConfig.VERSION_NAME} · 正式签名"
        }
        refreshLabels()

        binding.btnDefaultDecoder.setOnClickListener {
            s.decoderMode = s.decoderMode.next()
            refreshLabels()
        }
        binding.btnDefaultSpeed.setOnClickListener {
            val nextIdx = (speeds.indexOfFirst { kotlin.math.abs(it - s.defaultSpeed) < 0.05f } + 1) % speeds.size
            s.defaultSpeed = speeds[nextIdx]
            refreshLabels()
        }
        binding.btnDefaultSkipIntro.setOnClickListener {
            s.skipIntroSec = if (s.skipIntroSec >= 180) 0 else ((s.skipIntroSec / 30) + 1) * 30
            refreshLabels()
        }
        binding.btnDefaultSkipOutro.setOnClickListener {
            s.skipOutroSec = if (s.skipOutroSec >= 180) 0 else ((s.skipOutroSec / 30) + 1) * 30
            refreshLabels()
        }
        binding.btnDefaultAspect.setOnClickListener {
            s.aspectMode = s.aspectMode.next()
            refreshLabels()
        }
        binding.btnDefaultDanmaku.setOnClickListener {
            s.danmakuEnabled = !s.danmakuEnabled
            refreshLabels()
        }
        binding.btnDefaultAdFilter.setOnClickListener {
            s.adFilterEnabled = !s.adFilterEnabled
            refreshLabels()
        }
        binding.btnDefaultFilterCam.setOnClickListener {
            s.filterCamEnabled = !s.filterCamEnabled
            GlintApp.instance.catalogService.clearCache()
            refreshLabels()
        }
        binding.btnDefaultFontSize.setOnClickListener {
            s.tvFontSize = s.tvFontSize.next()
            refreshLabels()
            android.widget.Toast.makeText(this, "界面字体已切换为「${s.tvFontSize.label}」", android.widget.Toast.LENGTH_SHORT).show()
            recreate()
        }
        binding.btnDefaultAudioBoost.setOnClickListener {
            s.audioBoostLevel = s.audioBoostLevel.next()
            refreshLabels()
        }
        binding.btnDefaultAfr.setOnClickListener {
            s.autoFrameRateEnabled = !s.autoFrameRateEnabled
            refreshLabels()
        }
        binding.btnDefaultDoh.setOnClickListener {
            s.dohProvider = s.dohProvider.next()
            com.glint.tv.core.net.DohResolver.applyProvider(s.dohProvider)
            refreshLabels()
            android.widget.Toast.makeText(this, "DNS 模式：${s.dohProvider.label}", android.widget.Toast.LENGTH_SHORT).show()
        }
        binding.btnDefaultNightMode.setOnClickListener {
            s.nightModeEnabled = !s.nightModeEnabled
            refreshLabels()
        }
        binding.btnDefaultTunneling.setOnClickListener {
            s.tunnelingEnabled = !s.tunnelingEnabled
            refreshLabels()
        }
        binding.btnDefaultSubtitleStyle.setOnClickListener {
            s.subtitleStyle = s.subtitleStyle.next()
            refreshLabels()
        }
        binding.btnDefaultFamilySafe.setOnClickListener {
            s.familySafeMode = !s.familySafeMode
            GlintApp.instance.catalogService.clearCache()
            refreshLabels()
            android.widget.Toast.makeText(
                this,
                if (s.familySafeMode) "已开启家庭纯净模式，返回首页即刻过滤" else "已关闭家庭纯净模式",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnWebDavUpload.setOnClickListener {
            if (s.webDavUrl.isBlank()) {
                android.widget.Toast.makeText(this, "请先用手机扫描上方二维码填写 WebDAV 地址与账号", android.widget.Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            binding.btnWebDavUpload.text = "上传中..."
            lifecycleScope.launch {
                val res = com.glint.tv.core.storage.WebDavSyncManager.uploadBackup()
                if (!isFinishing && !isDestroyed) {
                    binding.btnWebDavUpload.text = "上传云备份"
                    refreshLabels()
                    android.widget.Toast.makeText(this@SettingsActivity, res.message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        binding.btnWebDavRestore.setOnClickListener {
            if (s.webDavUrl.isBlank()) {
                android.widget.Toast.makeText(this, "请先用手机扫描上方二维码填写 WebDAV 地址与账号", android.widget.Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            binding.btnWebDavRestore.text = "恢复中..."
            lifecycleScope.launch {
                val res = com.glint.tv.core.storage.WebDavSyncManager.restoreBackup()
                if (!isFinishing && !isDestroyed) {
                    binding.btnWebDavRestore.text = "云端恢复同步"
                    refreshLabels()
                    android.widget.Toast.makeText(this@SettingsActivity, res.message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        renderChannelToggles()
    }

    private fun setupNavigationRail() {
        val navItems = listOf(
            binding.navRepos,
            binding.navPlayback,
            binding.navAudio,
            binding.navFilter,
            binding.navSync,
            binding.navAbout
        )
        val panels = listOf<View>(
            binding.panelRepos,
            binding.panelPlayback,
            binding.panelAudio,
            binding.panelFilter,
            binding.panelSync,
            binding.panelAbout
        )
        val firstRightFocusIds = listOf(
            R.id.etRepoName,
            R.id.btnDefaultDecoder,
            R.id.btnDefaultAudioBoost,
            R.id.btnResetLearnedPan,
            R.id.btnWebDavUpload,
            R.id.btnCheckUpdate
        )

        val stageMeta = listOf(
            Triple("REPOSITORIES & PROBE", "影视仓库与测速", 0xFF1A2842.toInt()),
            Triple("PLAYBACK ENGINE", "画质与播放核心", 0xFF231D42.toInt()),
            Triple("AUDIO & SUBTITLES", "音效、字幕与网络", 0xFF143138.toInt()),
            Triple("PURITY & CHANNELS", "纯净过滤与频道", 0xFF153429.toInt()),
            Triple("CONSOLE & CLOUD SYNC", "控制台与云同步", 0xFF2B1E3D.toInt()),
            Triple("ABOUT GLINTTV", "关于掠影与更新", 0xFF362A17.toInt())
        )

        fun selectTab(index: Int) {
            val safe = index.coerceIn(0, panels.lastIndex)
            activeSettingsTab = safe
            navItems.forEachIndexed { idx, nav ->
                nav.isSelected = (idx == safe)
                nav.nextFocusRightId = firstRightFocusIds[idx]
            }
            panels.forEachIndexed { idx, panel ->
                panel.visibility = if (idx == safe) View.VISIBLE else View.GONE
            }
            val (eyebrow, title, orbTint) = stageMeta[safe]
            binding.tvSettingsEyebrow.text = eyebrow
            binding.tvSettingsTitle.text = title
            val repoActionVis = if (safe == 0) View.VISIBLE else View.GONE
            binding.btnRefreshRepos.visibility = repoActionVis
            binding.btnRunSpeedTest.visibility = repoActionVis
            AmbientColorExtractor.animateRadialCinemaOrb(binding.settingsAmbientOrb, orbTint)
        }

        navItems.forEachIndexed { idx, nav ->
            nav.setOnClickListener { selectTab(idx) }
            nav.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) selectTab(idx)
                val targetScale = if (hasFocus) 1.02f else 1.0f
                v.animate().scaleX(targetScale).scaleY(targetScale).setDuration(130L).start()
            }
        }
        selectTab(activeSettingsTab)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("settings_active_tab", activeSettingsTab)
        val focusedId = currentFocus?.id ?: View.NO_ID
        if (focusedId != View.NO_ID) {
            outState.putInt("settings_restore_focus_id", focusedId)
        }
    }

    private fun renderChannelToggles() {
        val s = GlintApp.instance.settings
        val hidden = s.hiddenCategories
        UiUtils.rebuildPillsPreservingFocus(binding.llChannelToggles) {
            for (cat in StandardCategory.CONTENT_CATEGORIES) {
                val isVisible = cat.key !in hidden
                val pill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = if (isVisible) "✓ ${cat.label}" else "✕ ${cat.label}"
                    textSize = 11.5f
                    isSelected = isVisible
                    setPadding(UiUtils.dp(context, 10), UiUtils.dp(context, 4), UiUtils.dp(context, 10), UiUtils.dp(context, 4))
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = UiUtils.dp(context, 6) }
                    setOnClickListener {
                        s.toggleCategoryHidden(cat.key)
                        renderChannelToggles()
                        val visibleChannels = StandardCategory.CONTENT_CATEGORIES.count { it.key !in s.hiddenCategories }
                        binding.tvNavFilterSub.text = "${if (s.filterCamEnabled) "过滤枪版" else "全源"} · ${visibleChannels}频道"
                    }
                }
                binding.llChannelToggles.addView(pill)
            }
        }
    }

    private class RepoAdapter(
        private val onToggle: (RepoEntry) -> Unit,
        private val onDelete: (RepoEntry) -> Unit
    ) : RecyclerView.Adapter<RepoAdapter.RH>() {

        private val items = ArrayList<RepoEntry>()
        private var brokenWarnings: Map<String, String> = emptyMap()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        fun submit(list: List<RepoEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        fun updateBrokenWarnings(warnings: Map<String, String>) {
            if (brokenWarnings == warnings) return
            brokenWarnings = warnings
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_repo_row, parent, false)
            return RH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RH, position: Int) {
            val r = items[position]
            val guardWarning = brokenWarnings[r.id].orEmpty()
            holder.tvName.text = r.name + if (r.enabled) "" else "（已停用）"
            holder.tvUrl.text = r.url
            holder.tvStats.text = buildString {
                append("可用直连 ${r.usableSites} 源 · 拦截网盘 ${r.filteredPanCount}")
                if (guardWarning.isNotBlank()) {
                    append(" · $guardWarning")
                } else if (r.lastError.isNotBlank()) {
                    append(" · ${r.lastError}")
                }
            }
            val colorRes = when {
                r.lastError.isNotBlank() && r.usableSites == 0 -> R.color.sy_accent_red
                guardWarning.isNotBlank() -> R.color.sy_accent_amber
                else -> R.color.sy_accent_green
            }
            holder.tvStats.setTextColor(holder.itemView.context.getColor(colorRes))
            holder.btnToggle.text = if (r.enabled) "停用" else "启用"
            holder.btnToggle.setOnClickListener { onToggle(r) }
            holder.btnDelete.setOnClickListener { onDelete(r) }
        }

        class RH(v: View) : RecyclerView.ViewHolder(v) {
            val tvName: TextView = v.findViewById(R.id.tvRepoName)
            val tvUrl: TextView = v.findViewById(R.id.tvRepoUrl)
            val tvStats: TextView = v.findViewById(R.id.tvRepoStats)
            val btnToggle: TextView = v.findViewById(R.id.btnToggleRepo)
            val btnDelete: TextView = v.findViewById(R.id.btnDeleteRepo)
        }
    }
}
