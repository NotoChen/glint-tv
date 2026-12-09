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
import com.glint.tv.ui.common.UiUtils
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repoAdapter: RepoAdapter

    private val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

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

        binding.btnRefreshRepos.setOnClickListener {
            GlintApp.instance.appScope.launch {
                GlintApp.instance.repoManager.refreshAll(forceNetwork = true)
                GlintApp.instance.catalogService.clearCache()
            }
        }

        binding.btnRunSpeedTest.setOnClickListener {
            GlintApp.instance.appScope.launch {
                GlintApp.instance.catalogService.runSpeedTestAll()
            }
        }

        binding.btnResetLearnedPan.setOnClickListener {
            PanFilter.clearLearnedPanApis()
            GlintApp.instance.appScope.launch {
                GlintApp.instance.repoManager.refreshAll(forceNetwork = false)
                GlintApp.instance.catalogService.clearCache()
            }
        }

        setupPlaybackDefaultControls()

        val consoleUrl = CatVodHost.getAddress(false)
        binding.tvConsoleUrl.text = consoleUrl
        binding.ivConsoleQr.setImageBitmap(UiUtils.generateQrCode(consoleUrl, 240))

        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        binding.tvBrandBuildInfo.text =
            "v${com.glint.tv.BuildConfig.VERSION_NAME} (${com.glint.tv.BuildConfig.APPLICATION_ID}) · $abi · 独立正式签名"

        repoAdapter = RepoAdapter(
            onToggle = { repo ->
                GlintApp.instance.repoManager.toggleRepo(repo.id, !repo.enabled)
                GlintApp.instance.appScope.launch {
                    GlintApp.instance.repoManager.refreshAll(forceNetwork = false)
                    GlintApp.instance.catalogService.clearCache()
                }
            },
            onDelete = { repo ->
                GlintApp.instance.repoManager.deleteRepo(repo.id)
                GlintApp.instance.catalogService.clearCache()
            }
        )
        binding.rvRepos.layoutManager = LinearLayoutManager(this)
        binding.rvRepos.adapter = repoAdapter

        lifecycleScope.launch {
            GlintApp.instance.repoManager.snapshot.collectLatest { snap ->
                repoAdapter.submit(snap.repos)
                val adCut = M3u8AdFilterProxy.getTotalRemovedSegments()
                binding.tvPanStats.text =
                    "静态拦截网盘源 ${snap.totalFilteredPanSites} 个 · 自学习拉黑 ${PanFilter.getLearnedPanCount()} 个 · 已去插播广告 $adCut 片 · 可用 ${snap.sites.size} 源"
                if (snap.isRefreshing) {
                    binding.tvSpeedTestStatus.text = "正在后台拉取仓库配置..."
                } else {
                    val (fast, usable, broken) = GlintApp.instance.healthEngine.summaryStats(snap.sites.map { it.key })
                    binding.tvSpeedTestStatus.text =
                        "共 ${snap.repos.count { it.enabled }} 个启用仓 · ${snap.sites.size} 直连源（极速 $fast · 可用 $usable · 异常 $broken）"
                }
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

    private fun setupPlaybackDefaultControls() {
        val s = GlintApp.instance.settings
        fun refreshLabels() {
            binding.btnDefaultDecoder.text = "解码模式：${s.decoderMode.label}（点击切换）"
            binding.btnDefaultSpeed.text = "默认倍速：${s.defaultSpeed}x（点击切换）"
            binding.btnDefaultSkipIntro.text = "默认跳过片头：${s.skipIntroSec} 秒（点击 +30s）"
            binding.btnDefaultSkipOutro.text = "默认跳过片尾：${s.skipOutroSec} 秒（点击 +30s）"
            binding.btnDefaultAspect.text = "默认画面比例：${s.aspectMode.label}（点击切换）"
            binding.btnDefaultDanmaku.text = "默认全网弹幕：${if (s.danmakuEnabled) "开启" else "关闭"}（点击切换）"
            binding.btnDefaultAdFilter.text = "M3U8 智能去插播广告：${if (s.adFilterEnabled) "开启" else "关闭"}（点击切换）"
            binding.btnDefaultFilterCam.text = "过滤枪版/偷拍版（TC/TS）：${if (s.filterCamEnabled) "开启" else "关闭"}（点击切换）"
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
            s.skipIntroSec = (s.skipIntroSec + 30) % 180
            refreshLabels()
        }
        binding.btnDefaultSkipOutro.setOnClickListener {
            s.skipOutroSec = (s.skipOutroSec + 30) % 210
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
        renderChannelToggles()
    }

    private fun renderChannelToggles() {
        val s = GlintApp.instance.settings
        val hidden = s.hiddenCategories
        binding.llChannelToggles.removeAllViews()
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
                }
            }
            binding.llChannelToggles.addView(pill)
        }
    }

    private class RepoAdapter(
        private val onToggle: (RepoEntry) -> Unit,
        private val onDelete: (RepoEntry) -> Unit
    ) : RecyclerView.Adapter<RepoAdapter.RH>() {

        private val items = ArrayList<RepoEntry>()

        fun submit(list: List<RepoEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_repo_row, parent, false)
            return RH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RH, position: Int) {
            val r = items[position]
            holder.tvName.text = r.name + if (r.enabled) "" else "（已停用）"
            holder.tvUrl.text = r.url
            holder.tvStats.text = buildString {
                append("可用直连 ${r.usableSites} 源 · 拦截网盘 ${r.filteredPanCount}")
                if (r.lastError.isNotBlank()) append(" · ${r.lastError}")
            }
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
