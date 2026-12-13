package com.glint.tv.ui.detail

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.catvod.net.OkHttp
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.catalog.DoubanHotService
import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.PlayEpisode
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.core.model.VodDetail
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.databinding.ActivityDetailBinding
import com.glint.tv.ui.MainActivity
import com.glint.tv.ui.common.PosterAdapter
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.player.PlayerActivity
import com.glint.tv.ui.player.WebSnifferHelper
import com.glint.tv.ui.search.SearchActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DetailActivity"
        private const val EXTRA_WORK = "extra_work"
        private const val EXTRA_WORK_TOKEN = "extra_work_token"
        private const val EXTRA_AUTO_PLAY = "extra_auto_play"
        private const val EXTRA_STACK_DEPTH = "extra_stack_depth"
        private const val EPISODE_CHUNK_SIZE = 20

        fun createIntent(context: Context, work: CanonicalWork, autoPlay: Boolean = false, stackDepth: Int = 0): Intent {
            val token = com.glint.tv.core.NavigationPayloadStore.putWork(work)
            return Intent(context, DetailActivity::class.java).apply {
                putExtra(EXTRA_WORK_TOKEN, token)
                putExtra(EXTRA_AUTO_PLAY, autoPlay)
                putExtra(EXTRA_STACK_DEPTH, stackDepth)
            }
        }
    }

    private lateinit var binding: ActivityDetailBinding
    private lateinit var work: CanonicalWork
    private lateinit var previewSniffer: WebSnifferHelper
    private lateinit var similarAdapter: PosterAdapter
    private var autoPlayPending = false
    private var stackDepth = 0

    private var activeVariantIndex = 0
    private var activeSourceIndex = 0
    private var activeFlagIndex = 0
    private var previewEpisodeIndex = 0

    // Episode sorting & range chunking
    private var episodesReversed = false
    private var activeChunkIndex = 0
    private var fullEpisodesList: List<PlayEpisode> = emptyList()

    // Cached pre-resolved stream from embedded preview for <300ms zero-reparse fullscreen handoff
    private var preResolvedKey = ""
    private var preResolvedUrl = ""
    private var preResolvedHeaders: HashMap<String, String> = HashMap()
    private var preResolvedDanmaku = ""
    private var preResolvedSubtitle = ""

    private var isFavoriteWork = false
    private var resumeHistoryJob: Job? = null
    private var currentDetail: VodDetail? = null
    private var watchHistory: WatchHistoryEntity? = null
    private var detailJob: Job? = null
    private var discoverJob: Job? = null
    private var previewResolveJob: Job? = null

    private var previewPlayer: ExoPlayer? = null
    private var previewMuted = false
    private var previewLoadStartMs = 0L
    private var previewFailoverCount = 0
    private var previewReady = false
    private var previewSeekApplied = false
    private val previewHandler = Handler(Looper.getMainLooper())
    private val previewProgressTicker = object : Runnable {
        override fun run() {
            val exo = previewPlayer
            if (exo != null && exo.duration > 0L) {
                val parentW = (binding.viewPreviewProgress.parent as? View)?.width ?: 0
                if (parentW > 0) {
                    val ratio = (exo.currentPosition.toFloat() / exo.duration.toFloat()).coerceIn(0f, 1f)
                    val lp = binding.viewPreviewProgress.layoutParams
                    lp.width = (parentW * ratio).toInt().coerceAtLeast(4)
                    binding.viewPreviewProgress.layoutParams = lp
                }
            }
            if (previewPlayer != null) previewHandler.postDelayed(this, 600L)
        }
    }

    private val episodeAdapter = EpisodeGridAdapter { ep ->
        val resumeMs = if (watchHistory?.episodeIndex == ep.index && watchHistory?.siteKey == currentDetail?.siteKey) {
            watchHistory?.positionMs ?: 0L
        } else {
            0L
        }
        launchFullscreenPlayer(ep.index, resumeMs = resumeMs)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)
        com.glint.tv.ui.common.AmbientColorExtractor.animateRadialCinemaOrb(
            binding.detailAmbientAura,
            com.glint.tv.ui.common.AmbientColorExtractor.DEFAULT_CINEMA_TINT
        )

        val incoming = com.glint.tv.core.NavigationPayloadStore.getWork(intent.getStringExtra(EXTRA_WORK_TOKEN))
            ?: (intent.getSerializableExtra(EXTRA_WORK) as? CanonicalWork)
        if (incoming == null) {
            finish()
            return
        }
        work = incoming
        autoPlayPending = intent.getBooleanExtra(EXTRA_AUTO_PLAY, false)
        stackDepth = intent.getIntExtra(EXTRA_STACK_DEPTH, 0)
        previewSniffer = WebSnifferHelper(this)

        binding.btnBack.setOnClickListener { finish() }
        // Default remote focus to Primary Play button instead of top-left Back button
        binding.btnPlayPrimary.post {
            if (!isFinishing && !isDestroyed && (currentFocus == null || currentFocus === binding.btnBack)) {
                UiUtils.requestTvFocus(binding.btnPlayPrimary)
            }
        }
        if (stackDepth >= 1) {
            binding.btnGoHome.visibility = View.VISIBLE
            binding.btnGoHome.setOnClickListener {
                startActivity(Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
                finish()
            }
        }
        binding.btnDiscoverMoreSources.setOnClickListener { discoverAllCrossRepoSources() }

        val expandToFullscreen = View.OnClickListener {
            val detail = currentDetail
            if (detail == null) {
                // Early DPAD_CENTER while detail/sources are still loading: queue immediate fullscreen launch!
                autoPlayPending = true
                binding.btnPlayPrimary.text = "⏳ 正在准备片源..."
                if (discoverJob?.isActive != true && work.totalSources == 0) {
                    discoverAllCrossRepoSources()
                }
                return@OnClickListener
            }
            val eps = detail.flagGroups.getOrNull(activeFlagIndex)?.episodes.orEmpty()
            val epIdx = previewEpisodeIndex.coerceIn(0, (eps.lastIndex).coerceAtLeast(0))
            // Only prefer previewPlayer position once preview has actually rendered AND applied any saved history seek
            val livePos = if (previewReady && previewSeekApplied) {
                (previewPlayer?.currentPosition ?: 0L).takeIf { it > 1000L } ?: (watchHistory?.positionMs ?: 0L)
            } else {
                watchHistory?.positionMs ?: 0L
            }
            launchFullscreenPlayer(epIdx, resumeMs = livePos)
        }
        UiUtils.attachGlassFocusScale(binding.btnPlayPrimary)
        UiUtils.attachGlassFocusScale(binding.btnTryNextSource)
        UiUtils.attachGlassFocusScale(binding.btnFavorite)
        UiUtils.attachGlassFocusScale(binding.btnPreviewMute)
        binding.btnPlayPrimary.setOnClickListener(expandToFullscreen)
        binding.btnPreviewFullscreen.setOnClickListener(expandToFullscreen)
        binding.previewContainer.setOnClickListener(expandToFullscreen)

        binding.btnPreviewMute.setOnClickListener {
            previewMuted = !previewMuted
            previewPlayer?.volume = if (previewMuted) 0f else 1f
            binding.btnPreviewMute.text = if (previewMuted) "已静音" else "有声"
            binding.btnPreviewMute.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (previewMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_on,
                0,
                0,
                0
            )
        }

        binding.btnTryNextSource.setOnClickListener {
            advanceToNextSourceOrLine("手动切换至下一源试播...", manual = true)
        }

        binding.btnFavorite.setOnClickListener {
            lifecycleScope.launch {
                isFavoriteWork = GlintApp.instance.database.toggleFavorite(work)
                updateFavoriteButton()
            }
        }

        binding.btnEpisodeOrder.setOnClickListener {
            episodesReversed = !episodesReversed
            activeChunkIndex = 0
            renderEpisodesSection()
        }

        binding.rvEpisodes.layoutManager = GridLayoutManager(this, 7)
        binding.rvEpisodes.itemAnimator = null
        binding.rvEpisodes.isNestedScrollingEnabled = false
        binding.rvEpisodes.adapter = episodeAdapter

        similarAdapter = PosterAdapter(
            isGridMode = false,
            onWorkClick = { sim ->
                startActivity(createIntent(this, sim, autoPlay = false, stackDepth = (stackDepth + 1).coerceAtMost(2)))
                if (stackDepth >= 2) finish()
            }
        )
        binding.rvSimilarWorks.layoutManager = com.glint.tv.ui.widget.TvHorizontalLayoutManager(this)
        binding.rvSimilarWorks.setHasFixedSize(true)
        binding.rvSimilarWorks.isNestedScrollingEnabled = false
        binding.rvSimilarWorks.itemAnimator = null
        binding.rvSimilarWorks.adapter = similarAdapter
        binding.btnSimilarPrev.setOnClickListener {
            binding.rvSimilarWorks.smoothScrollBy(-UiUtils.dp(this, 600), 0)
        }
        binding.btnSimilarNext.setOnClickListener {
            binding.rvSimilarWorks.smoothScrollBy(UiUtils.dp(this, 600), 0)
        }

        renderBaseWorkMeta()
        enrichDoubanRatingAndSimilar()
        loadHistoryAndInit()

        if (work.totalSources < 5) {
            discoverAllCrossRepoSources()
        }
    }

    override fun onResume() {
        super.onResume()
        resumeHistoryJob?.cancel()
        resumeHistoryJob = lifecycleScope.launch {
            watchHistory = GlintApp.instance.database.getByCanonicalKey(work.canonicalKey)
            isFavoriteWork = GlintApp.instance.database.isFavorite(work.canonicalKey)
            updateFavoriteButton()
            updatePlayButtonLabel()
            val prevHighlight = episodeAdapter.highlightedIndex
            val newHighlight = watchHistory?.episodeIndex ?: -1
            episodeAdapter.highlightedIndex = newHighlight
            if (newHighlight >= 0 && currentDetail != null) {
                val maxIdx = (currentDetail?.flagGroups?.getOrNull(activeFlagIndex)?.episodes?.lastIndex ?: 0).coerceAtLeast(0)
                previewEpisodeIndex = newHighlight.coerceIn(0, maxIdx)
            }
            if (prevHighlight != newHighlight) {
                episodeAdapter.notifyDataSetChanged()
            }
            // Resume live 16:9 preview when returning from full-screen player (only if not already resolving)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                && currentDetail != null
                && previewPlayer == null
                && previewResolveJob?.isActive != true
                && !autoPlayPending
            ) {
                startEmbeddedPreview(currentDetail!!)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        resumeHistoryJob?.cancel()
        releasePreviewPlayer()
    }

    override fun onDestroy() {
        detailJob?.cancel()
        discoverJob?.cancel()
        releasePreviewPlayer()
        super.onDestroy()
    }

    private fun updateFavoriteButton() {
        binding.btnFavorite.isSelected = isFavoriteWork
        binding.btnFavorite.text = if (isFavoriteWork) "已收藏" else "追剧收藏"
        binding.btnFavorite.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (isFavoriteWork) R.drawable.ic_star_filled else R.drawable.ic_star_outline,
            0,
            0,
            0
        )
    }

    private fun enrichDoubanRatingAndSimilar() {
        lifecycleScope.launch {
            val needsEnrich = work.rating <= 0.1f
                || work.area.isBlank()
                || work.genre.isBlank()
                || work.duration.isBlank()
                || PanFilter.isGarbageMetaText(work.synopsis)
                || (work.director.isNotBlank() && !PanFilter.containsCjk(work.director))
                || (work.cast.isNotBlank() && !PanFilter.containsCjk(work.cast))
            if (needsEnrich) {
                val meta = DoubanHotService.lookupMetadata(work.displayTitle)
                if (meta != null) {
                    work = DoubanHotService.applyMeta(work, meta)
                    renderBaseWorkMeta()
                    currentDetail?.let { renderDetailInfo(it, triggerPreview = false) }
                }
            }
            val similars = DoubanHotService.fetchSimilarWorks(work.displayTitle, work.categoryHint)
            if (similars.isNotEmpty() && !isFinishing && !isDestroyed) {
                binding.sectionSimilar.visibility = View.VISIBLE
                similarAdapter.submitList(similars)
            }
        }
    }

    private fun loadHistoryAndInit() {
        lifecycleScope.launch {
            watchHistory = GlintApp.instance.database.getByCanonicalKey(work.canonicalKey)
            isFavoriteWork = GlintApp.instance.database.isFavorite(work.canonicalKey)
            updateFavoriteButton()
            watchHistory?.let { h ->
                previewEpisodeIndex = h.episodeIndex.coerceAtLeast(0)
                work.variants.forEachIndexed { vIdx, v ->
                    val sIdx = v.sources.indexOfFirst { it.siteKey == h.siteKey }
                    if (sIdx >= 0) {
                        activeVariantIndex = vIdx
                        activeSourceIndex = sIdx
                    }
                }
            }
            updatePlayButtonLabel()
            renderVariantsAndSources()
            loadSelectedSourceDetail()
        }
    }

    private fun renderBaseWorkMeta() {
        binding.tvTitle.text = work.displayTitle
        val activeVariant = work.variants.getOrNull(activeVariantIndex)
        val variantPic = activeVariant?.sources?.firstOrNull { it.pic.startsWith("http", true) }?.pic.orEmpty()
        val variantYear = activeVariant?.sources?.firstOrNull { it.year.isNotBlank() }?.year.orEmpty()
        // Always prefer verified cached Douban work.pic first so preview card & backdrop appear in 0ms
        val effectivePic = work.pic.ifBlank { variantPic }
        val effectiveYear = variantYear.ifBlank { work.year }
        if (!previewReady) {
            UiUtils.loadPoster(binding.ivPoster, effectivePic, work.displayTitle)
        }
        applyDetailAmbientAura(effectivePic)
        val cleanRemarks = work.remarks.trim().takeIf {
            it.isNotBlank() && !it.startsWith("评分") && !it.startsWith("豆瓣") &&
                !it.matches(Regex("^\\d+(\\.\\d+)?分?$"))
        }.orEmpty()
        val meta = listOfNotNull(
            work.ratingText.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_rating_badge, R.color.sy_accent_amber) },
            effectiveYear.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            work.area.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            work.effectiveLanguage.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_accent_blue) },
            work.shortDuration.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            work.genre.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_secondary) },
            cleanRemarks.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_secondary) }
        )
        renderMetaChips(meta)
        renderCastPills(work.director, work.cast)
        if (!PanFilter.isGarbageMetaText(work.synopsis)) {
            binding.tvSynopsis.text = work.synopsis
        }
    }

    private fun renderCastPills(directorRaw: String, castRaw: String) {
        val directors = splitPersonNames(directorRaw).take(2)
        val actors = splitPersonNames(castRaw).filterNot { it in directors }.take(6)
        if (directors.isEmpty() && actors.isEmpty()) {
            binding.svCastPills.visibility = View.GONE
            return
        }
        binding.svCastPills.visibility = View.VISIBLE
        UiUtils.rebuildPillsPreservingFocus(binding.llCastPills) {
            for (d in directors) {
                binding.llCastPills.addView(createPersonChip("导演 · $d", d))
            }
            for (a in actors) {
                binding.llCastPills.addView(createPersonChip(a, a))
            }
        }
    }

    private fun splitPersonNames(raw: String): List<String> {
        if (PanFilter.isGarbageMetaText(raw)) return emptyList()
        return raw.split(Regex("[/,，、|\\s]+"))
            .map { it.trim() }
            .filter { it.length >= 2 && !PanFilter.isGarbageMetaText(it) }
            .distinct()
    }

    private fun createPersonChip(label: String, queryName: String): TextView {
        return TextView(this, null, 0, R.style.Glint_PillButton).apply {
            text = label
            textSize = 11f
            setPadding(UiUtils.dp(context, 9), UiUtils.dp(context, 3), UiUtils.dp(context, 9), UiUtils.dp(context, 3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = UiUtils.dp(context, 6)
            }
            setOnClickListener {
                val roleHint = if (label.startsWith("导演")) "导演" else "主演"
                startActivity(Intent(this@DetailActivity, com.glint.tv.ui.person.PersonActivity::class.java).apply {
                    putExtra(com.glint.tv.ui.person.PersonActivity.EXTRA_PERSON_NAME, queryName)
                    putExtra(com.glint.tv.ui.person.PersonActivity.EXTRA_ROLE_HINT, roleHint)
                })
            }
        }
    }

    private fun updatePlayButtonLabel() {
        val h = watchHistory
        binding.btnPlayPrimary.text = if (h != null && h.positionMs > 5_000L) {
            val ep = UiUtils.formatEpisodeLabel(h.episodeName, h.episodeIndex)
            "▶ 续播 $ep ${UiUtils.formatDuration(h.positionMs)}"
        } else {
            "▶  全屏播放"
        }
    }

    private fun renderVariantsAndSources(fromBackground: Boolean = false) {
        val variants = work.variants
        if (variants.size > 1) {
            binding.sectionVariants.visibility = View.VISIBLE
            UiUtils.rebuildPillsPreservingFocus(binding.llVariants, preferredIndex = if (fromBackground) null else activeVariantIndex) {
                variants.forEachIndexed { idx, v ->
                    val pill = createPill("${v.versionLabel} (${v.sources.size}源)", idx == activeVariantIndex) {
                        activeVariantIndex = idx
                        activeSourceIndex = 0
                        activeFlagIndex = 0
                        previewFailoverCount = 0
                        previewReady = false
                        renderBaseWorkMeta()
                        renderVariantsAndSources()
                        loadSelectedSourceDetail()
                        refreshMetadataForActiveVariant(v)
                    }
                    binding.llVariants.addView(pill)
                }
            }
        } else {
            binding.sectionVariants.visibility = View.GONE
        }

        val activeVariant = variants.getOrNull(activeVariantIndex) ?: return
        binding.tvSourcesHeader.text = "直连片源 · ${activeVariant.sources.size} 源"
        UiUtils.rebuildPillsPreservingFocus(binding.llSources, preferredIndex = if (fromBackground) null else activeSourceIndex) {
            activeVariant.sources.forEachIndexed { idx, src ->
                val healthRec = GlintApp.instance.healthEngine.getRecord(src.siteKey)
                val lat = healthRec.effectiveLatencyMs.takeIf { it > 0 } ?: src.latencyMs
                val latLabel = if (lat > 0) " · ${UiUtils.formatLatency(lat)}" else ""
                val realQ = when {
                    healthRec.observedHeight >= 2000 -> "实测4K"
                    healthRec.observedHeight >= 1000 -> "实测1080P"
                    healthRec.observedHeight >= 700 -> "实测720P"
                    else -> ""
                }
                val qLabel = when {
                    realQ.isNotEmpty() -> " · $realQ"
                    src.qualityLabel.isNotEmpty() -> " · ${src.qualityLabel}"
                    else -> ""
                }
                val cleanSite = UiUtils.cleanSiteLabel(src.siteName).ifBlank { src.siteName }
                val label = "$cleanSite · ${src.repoTag}$qLabel$latLabel"
                val pill = createPill(label, idx == activeSourceIndex) {
                    activeSourceIndex = idx
                    activeFlagIndex = 0
                    previewFailoverCount = 0
                    renderVariantsAndSources()
                    loadSelectedSourceDetail()
                }
                binding.llSources.addView(pill)
            }
        }
    }

    private fun loadSelectedSourceDetail() {
        val activeVariant = work.variants.getOrNull(activeVariantIndex)
        val src = activeVariant?.sources?.getOrNull(activeSourceIndex)
        if (src == null) {
            binding.detailLoading.visibility = View.VISIBLE
            setPreviewStatus("● 正在全仓匹配直连源...", R.color.sy_accent_amber)
            binding.tvSourcesHeader.text = "正在全仓并发匹配直连源..."
            binding.tvEpisodesHeader.text = "正在跨仓搜寻「${work.displayTitle}」的可播剧集..."
            return
        }
        val site = GlintApp.instance.repoManager.getSite(src.siteKey)
        if (site == null) {
            binding.tvEpisodesHeader.text = "当前源不可用，请切换其他源"
            return
        }

        detailJob?.cancel()
        releasePreviewPlayer()
        clearPreResolved()
        binding.detailLoading.visibility = View.VISIBLE
        val cleanSiteName = UiUtils.cleanSiteLabel(src.siteName).ifBlank { src.siteName }
        setPreviewStatus("● 加载 $cleanSiteName · ${src.repoTag}...", R.color.sy_accent_amber)
        binding.tvEpisodesHeader.text = "正在加载 $cleanSiteName 剧集列表..."

        detailJob = lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, src.vodId)
            binding.detailLoading.visibility = View.GONE

            if (detail == null || detail.flagGroups.isEmpty()) {
                if (activeSourceIndex + 1 < activeVariant.sources.size) {
                    activeSourceIndex++
                    renderVariantsAndSources()
                    loadSelectedSourceDetail()
                } else {
                    setPreviewStatus("● 当前暂无直连线路", R.color.sy_accent_amber)
                    binding.tvEpisodesHeader.text = "该源暂无可用直连线路（网盘线路已自动过滤），可点右上角「跨仓搜全源」"
                    binding.sectionFlags.visibility = View.GONE
                    fullEpisodesList = emptyList()
                    renderEpisodesSection()
                }
                return@launch
            }

            currentDetail = detail
            renderDetailInfo(detail, triggerPreview = !autoPlayPending)
            val cur = currentFocus
            if (cur == null || cur === binding.btnBack || cur === binding.root) {
                UiUtils.requestTvFocus(binding.btnPlayPrimary)
            }

            if (autoPlayPending) {
                autoPlayPending = false
                val h = watchHistory
                val epIdx = h?.episodeIndex?.coerceIn(0, (detail.flagGroups.firstOrNull()?.episodes?.lastIndex ?: 0).coerceAtLeast(0)) ?: 0
                launchFullscreenPlayer(epIdx, resumeMs = h?.positionMs ?: 0L)
            }
        }
    }

    private fun renderDetailInfo(detail: VodDetail, triggerPreview: Boolean = true) {
        // Never overwrite a valid high-res Douban work.pic with a broken or lower-res spider detail.pic!
        if (!previewReady && work.pic.isBlank() && detail.pic.startsWith("http", true)) {
            UiUtils.loadPoster(binding.ivPoster, detail.pic, work.displayTitle)
        }
        val activeSrc = work.variants.getOrNull(activeVariantIndex)?.sources?.getOrNull(activeSourceIndex)
        val srcQuality = activeSrc?.qualityLabel.orEmpty()
        val cleanRemarks = detail.remarks.trim().takeIf {
            it.isNotBlank() && !it.startsWith("评分") && !it.startsWith("豆瓣") &&
                !it.matches(Regex("^\\d+(\\.\\d+)?分?$"))
        }.orEmpty()
        val cleanActiveSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
        val metaParts = listOfNotNull(
            work.ratingText.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_rating_badge, R.color.sy_accent_amber) },
            detail.year.ifBlank { work.year }.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            detail.area.ifBlank { work.area }.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            work.effectiveLanguage.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_accent_blue) },
            detail.duration.ifBlank { work.shortDuration }.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_primary) },
            srcQuality.takeIf { it.isNotBlank() }?.let {
                Triple(it, R.drawable.bg_meta_chip_glass, if (it == "枪版") R.color.sy_accent_amber else R.color.sy_accent_blue)
            },
            detail.typeName.ifBlank { work.genre }.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_secondary) },
            cleanRemarks.takeIf { it.isNotBlank() }?.let { Triple(it, R.drawable.bg_meta_chip_glass, R.color.sy_text_secondary) },
            Triple("● $cleanActiveSite", R.drawable.bg_meta_chip_glass, R.color.sy_accent_green)
        )
        renderMetaChips(metaParts)

        val cleanDirector = PanFilter.preferCleanChineseText(work.director, detail.director)
        val cleanCast = PanFilter.preferCleanChineseText(work.cast, detail.actor)
        renderCastPills(cleanDirector, cleanCast)
        binding.tvSynopsis.text = PanFilter.preferCleanChineseText(work.synopsis, detail.content).ifBlank { "暂无剧情简介" }

        val flags = detail.flagGroups
        if (activeFlagIndex >= flags.size) activeFlagIndex = 0

        if (flags.size > 1) {
            binding.sectionFlags.visibility = View.VISIBLE
            binding.tvFlagsHeader.text = "直连线路"
            UiUtils.rebuildPillsPreservingFocus(binding.llFlags, preferredIndex = activeFlagIndex) {
                flags.forEachIndexed { idx, fg ->
                    val suffix = if (fg.episodes.size > 1) " (${fg.episodes.size})" else ""
                    val pill = createPill("${UiUtils.cleanFlagLabel(fg.flagName)}$suffix", idx == activeFlagIndex, compact = true) {
                        activeFlagIndex = idx
                        previewFailoverCount = 0
                        clearPreResolved()
                        renderDetailInfo(detail, triggerPreview = true)
                    }
                    binding.llFlags.addView(pill)
                }
            }
        } else {
            binding.sectionFlags.visibility = View.GONE
        }

        val activeGroup = flags.getOrNull(activeFlagIndex)
        fullEpisodesList = activeGroup?.episodes.orEmpty()
        if (fullEpisodesList.isNotEmpty()) {
            val latestRemarks = detail.remarks.ifBlank {
                if (fullEpisodesList.size > 1) "更新至第${fullEpisodesList.size}集" else ""
            }
            lifecycleScope.launch {
                GlintApp.instance.database.acknowledgeFavoriteEpisode(work.canonicalKey, latestRemarks)
            }
        }
        val highlight = if (watchHistory?.siteKey == detail.siteKey) watchHistory?.episodeIndex ?: -1 else -1
        previewEpisodeIndex = (if (highlight >= 0) highlight else 0).coerceIn(0, (fullEpisodesList.lastIndex).coerceAtLeast(0))
        // Jump chunk to currently watched episode automatically
        if (fullEpisodesList.size > EPISODE_CHUNK_SIZE + 4 && !episodesReversed && highlight >= 0) {
            activeChunkIndex = highlight / EPISODE_CHUNK_SIZE
        } else {
            activeChunkIndex = 0
        }
        renderEpisodesSection()

        if (triggerPreview && fullEpisodesList.isNotEmpty()) {
            startEmbeddedPreview(detail)
        }
    }

    private fun applyDetailAmbientAura(picUrl: String?) {
        val cleanUrl = UiUtils.unwrapProxyImageUrl(picUrl.orEmpty())
        if (cleanUrl.isBlank()) return
        com.bumptech.glide.Glide.with(this)
            .asBitmap()
            .load(cleanUrl)
            .override(48, 72)
            .into(object : com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                override fun onResourceReady(
                    resource: android.graphics.Bitmap,
                    transition: com.bumptech.glide.request.transition.Transition<in android.graphics.Bitmap>?
                ) {
                    if (isFinishing || isDestroyed) return
                    val tint = com.glint.tv.ui.common.AmbientColorExtractor.extractCinemaTint(resource)
                    com.glint.tv.ui.common.AmbientColorExtractor.animateRadialCinemaOrb(binding.detailAmbientAura, tint)
                }

                override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
            })
    }

    private fun renderEpisodesSection() {
        val total = fullEpisodesList.size
        // Single-item movies (1 episode like "HD中字"/"正片") don't need a redundant 1-button episode row —
        // collapsing it keeps "相关推荐" posters and titles 100% cleanly above the fold on 1080p!
        if (total <= 1) {
            binding.sectionEpisodes.visibility = View.GONE
            return
        }
        binding.sectionEpisodes.visibility = View.VISIBLE
        binding.tvEpisodesHeader.text = "选集 · 共 $total 集"
        binding.btnEpisodeOrder.visibility = if (total > 1) View.VISIBLE else View.GONE
        binding.btnEpisodeOrder.text = if (episodesReversed) "倒序 ↓" else "正序 ↑"

        val ordered = if (episodesReversed) fullEpisodesList.asReversed() else fullEpisodesList
        val highlight = if (watchHistory?.siteKey == currentDetail?.siteKey) watchHistory?.episodeIndex ?: -1 else -1

        if (total > EPISODE_CHUNK_SIZE + 4) {
            binding.svEpisodeChunks.visibility = View.VISIBLE
            val chunkCount = (total + EPISODE_CHUNK_SIZE - 1) / EPISODE_CHUNK_SIZE
            activeChunkIndex = activeChunkIndex.coerceIn(0, chunkCount - 1)
            UiUtils.rebuildPillsPreservingFocus(binding.llEpisodeChunks, preferredIndex = activeChunkIndex) {
                for (c in 0 until chunkCount) {
                    val startIdx = c * EPISODE_CHUNK_SIZE
                    val endIdx = ((c + 1) * EPISODE_CHUNK_SIZE).coerceAtMost(total)
                    val firstEpNum = ordered[startIdx].index + 1
                    val lastEpNum = ordered[endIdx - 1].index + 1
                    val label = "$firstEpNum-$lastEpNum"
                    val pill = createPill(label, c == activeChunkIndex) {
                        activeChunkIndex = c
                        renderEpisodesSection()
                    }
                    binding.llEpisodeChunks.addView(pill)
                }
            }
            val start = activeChunkIndex * EPISODE_CHUNK_SIZE
            val end = (start + EPISODE_CHUNK_SIZE).coerceAtMost(total)
            episodeAdapter.submit(ordered.subList(start, end), highlight)
        } else {
            binding.svEpisodeChunks.visibility = View.GONE
            episodeAdapter.submit(ordered, highlight)
        }
    }

    private fun startEmbeddedPreview(detail: VodDetail) {
        val group = detail.flagGroups.getOrNull(activeFlagIndex) ?: return
        val ep = group.episodes.getOrNull(previewEpisodeIndex) ?: group.episodes.firstOrNull() ?: return
        val site = GlintApp.instance.repoManager.getSite(detail.siteKey) ?: return

        releasePreviewPlayer()
        clearPreResolved()
        previewReady = false
        binding.ivPoster.visibility = View.VISIBLE
        binding.previewLoading.visibility = View.VISIBLE
        val cleanPreviewSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
        setPreviewStatus("● 正在试播 $cleanPreviewSite · ${detail.repoTag}...", R.color.sy_accent_blue)
        previewLoadStartMs = System.currentTimeMillis()

        val resolveKey = "${detail.siteKey}|$activeFlagIndex|$previewEpisodeIndex"
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        previewResolveJob = lifecycleScope.launch {
            val resolved = GlintApp.instance.spiderEngine.resolvePlayUrl(site, group.flagName, ep.url, timeoutMs = 8500L)
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch

            if (resolved.isPanCookieError) {
                advanceToNextSourceOrLine("已拉黑隐蔽网盘源，自动切下一源...")
                return@launch
            }
            if (resolved.url.isBlank() && resolved.jxUrl.isBlank()) {
                advanceToNextSourceOrLine("解析失败，自动切下一源试播...")
                return@launch
            }
            if (resolved.parseNeeded && resolved.jxUrl.isNotBlank()) {
                setPreviewStatus("● 正在嗅探流地址...", R.color.sy_accent_blue)
                previewSniffer.sniff(resolved.jxUrl, timeoutMs = 9000L) { sniffedUrl, sniffHeaders ->
                    if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@sniff
                    if (!sniffedUrl.isNullOrBlank()) {
                        val mergedHeaders = resolved.headers + sniffHeaders
                        cachePreResolved(resolveKey, sniffedUrl, mergedHeaders, resolved.danmakuUrl, resolved.subtitleUrl)
                        startPreviewExo(detail, sniffedUrl, mergedHeaders)
                    } else if (resolved.url.startsWith("http", true)) {
                        cachePreResolved(resolveKey, resolved.url, resolved.headers, resolved.danmakuUrl, resolved.subtitleUrl)
                        startPreviewExo(detail, resolved.url, resolved.headers)
                    } else {
                        advanceToNextSourceOrLine("嗅探超时，自动切下一源...")
                    }
                }
            } else {
                cachePreResolved(resolveKey, resolved.url, resolved.headers, resolved.danmakuUrl, resolved.subtitleUrl)
                startPreviewExo(detail, resolved.url, resolved.headers)
            }
        }
    }

    private fun cachePreResolved(
        key: String,
        url: String,
        headers: Map<String, String>,
        danmaku: String,
        subtitle: String
    ) {
        preResolvedKey = key
        preResolvedUrl = url
        preResolvedHeaders = HashMap(headers)
        preResolvedDanmaku = danmaku
        preResolvedSubtitle = subtitle
    }

    private fun clearPreResolved() {
        preResolvedKey = ""
        preResolvedUrl = ""
        preResolvedHeaders.clear()
        preResolvedDanmaku = ""
        preResolvedSubtitle = ""
    }

    private fun startPreviewExo(detail: VodDetail, streamUrl: String, headers: Map<String, String>) {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        // Ensure any previous preview instance is cleanly released before allocating a new hardware decoder
        if (previewPlayer != null) {
            binding.previewPlayerView.player = null
            previewPlayer?.release()
            previewPlayer = null
        }
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(8_000, 20_000, 1_000, 2_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .build()

        val media3AudioAttrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(media3AudioAttrs, /* handleAudioFocus = */ !previewMuted)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo.volume = if (previewMuted) 0f else 1f

        val finalPlayUrl = if (GlintApp.instance.settings.adFilterEnabled) {
            M3u8AdFilterProxy.wrapUrl(streamUrl, headers)
        } else {
            streamUrl
        }
        val okFactory = OkHttpDataSource.Factory(OkHttp.player())
        val safeHeaders = headers.filterKeys { !it.equals("Host", ignoreCase = true) }
        if (safeHeaders.isNotEmpty()) {
            okFactory.setDefaultRequestProperties(safeHeaders)
        }
        val warmFactory = com.glint.tv.core.player.GlintMediaDataSource.Factory(okFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, warmFactory))
        previewSeekApplied = false

        val itemBuilder = MediaItem.Builder().setUri(Uri.parse(finalPlayUrl))
        if (finalPlayUrl.contains("/m3u8?") || M3u8AdFilterProxy.isProxyableM3u8(streamUrl)) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        } else if (streamUrl.substringBefore('?').endsWith(".mpd", true)) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        }

        var recordedTtfb = false
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    // Fake-preview / truncated-sample guard: if full movie (>=40 min) loads a <7 min clip, auto-skip!
                    val expectedMins = Regex("(\\d{1,3})").find(detail.duration.ifBlank { work.shortDuration })?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val isShortDrama = work.categoryHint == StandardCategory.SHORT_DRAMA || detail.typeName.contains("短剧")
                    val isUltraShortTip = !isShortDrama && exo.duration in 1_000L..25_000L
                    val isTruncatedSample = !isShortDrama && expectedMins >= 40 && exo.duration in 5_000L..420_000L
                    if (isUltraShortTip || isTruncatedSample) {
                        Log.w(TAG, "Preview detected invalid clip (${exo.duration / 1000}s vs ${expectedMins}m) on ${detail.siteName}")
                        GlintApp.instance.healthEngine.recordFailure(detail.siteKey)
                        clearPreResolved()
                        val msg = if (isUltraShortTip) "检测到网盘登录/异常短片，自动切下一源..." else "检测到试看切片，自动切下一源..."
                        advanceToNextSourceOrLine(msg)
                        return
                    }
                    binding.previewLoading.visibility = View.GONE
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val ttfb = (System.currentTimeMillis() - previewLoadStartMs).coerceAtLeast(1L)
                    if (!recordedTtfb) {
                        recordedTtfb = true
                        GlintApp.instance.healthEngine.recordPlayTtfb(detail.siteKey, ttfb)
                    }
                    val resume = watchHistory?.takeIf { it.siteKey == detail.siteKey && it.episodeIndex == previewEpisodeIndex }?.positionMs ?: 0L
                    if (!previewSeekApplied && resume > 5000L && exo.currentPosition < 2000L) {
                        exo.seekTo(resume)
                    }
                    previewSeekApplied = true
                    val vs = exo.videoSize
                    val qBadge = when {
                        vs.width >= 3000 || vs.height >= 1800 -> "4K"
                        vs.width >= 1600 || vs.height >= 900 -> "1080P"
                        vs.width >= 1000 || vs.height >= 600 -> "720P"
                        vs.width > 0 && vs.height > 0 -> "${vs.height}P"
                        else -> ""
                    }
                    val resPart = if (qBadge.isNotEmpty()) "$qBadge · " else ""
                    setPreviewStatus("● 实时试播 · ${resPart}${UiUtils.formatLatency(ttfb)}", R.color.sy_accent_green)
                }
            }

            override fun onRenderedFirstFrame() {
                previewReady = true
                binding.ivPoster.visibility = View.GONE
                binding.previewLoading.visibility = View.GONE
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0 && previewReady) {
                    val qBadge = when {
                        videoSize.width >= 3000 || videoSize.height >= 1800 -> "4K"
                        videoSize.width >= 1600 || videoSize.height >= 900 -> "1080P"
                        videoSize.width >= 1000 || videoSize.height >= 600 -> "720P"
                        else -> "${videoSize.height}P"
                    }
                    val lat = GlintApp.instance.healthEngine.getLatencyMs(detail.siteKey)
                    val latStr = if (lat > 0) " · ${UiUtils.formatLatency(lat)}" else ""
                    setPreviewStatus("● 实时试播 · $qBadge$latStr", R.color.sy_accent_green)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Preview Exo error [${detail.siteName}]: ${error.errorCodeName}")
                GlintApp.instance.healthEngine.recordFailure(detail.siteKey)
                clearPreResolved()
                advanceToNextSourceOrLine("当前源起播失败，自动切下一源...")
            }
        })

        previewPlayer = exo
        binding.previewPlayerView.player = exo
        val initialResume = watchHistory?.takeIf { it.siteKey == detail.siteKey && it.episodeIndex == previewEpisodeIndex }?.positionMs ?: 0L
        val mediaSource = mediaSourceFactory.createMediaSource(itemBuilder.build())
        if (initialResume > 5000L) {
            previewSeekApplied = true
            exo.setMediaSource(mediaSource, initialResume)
        } else {
            exo.setMediaSource(mediaSource)
        }
        exo.prepare()
        exo.playWhenReady = true
        previewHandler.removeCallbacks(previewProgressTicker)
        previewHandler.post(previewProgressTicker)
    }

    private fun advanceToNextSourceOrLine(reason: String, manual: Boolean = false) {
        if (manual) {
            previewFailoverCount = 0
        } else if (previewFailoverCount >= 4) {
            binding.previewLoading.visibility = View.GONE
            setPreviewStatus("● 试播未就绪（可手动切换其他源）", R.color.sy_accent_amber)
            return
        } else {
            previewFailoverCount++
        }
        setPreviewStatus("● $reason", R.color.sy_accent_amber)

        val detail = currentDetail
        if (!manual && detail != null && activeFlagIndex + 1 < detail.flagGroups.size) {
            activeFlagIndex++
            renderDetailInfo(detail, triggerPreview = true)
            return
        }
        val activeVariant = work.variants.getOrNull(activeVariantIndex)
        if (activeVariant != null && activeVariant.sources.size > 1) {
            if (activeSourceIndex + 1 < activeVariant.sources.size) {
                activeSourceIndex++
            } else if (manual) {
                activeSourceIndex = 0
            } else {
                binding.previewLoading.visibility = View.GONE
                setPreviewStatus("● 已试完全部源，可点右上角「跨仓搜全源」", R.color.sy_accent_amber)
                return
            }
            activeFlagIndex = 0
            renderVariantsAndSources()
            loadSelectedSourceDetail()
        } else if (detail != null && detail.flagGroups.size > 1) {
            activeFlagIndex = (activeFlagIndex + 1) % detail.flagGroups.size
            renderDetailInfo(detail, triggerPreview = true)
        } else {
            binding.previewLoading.visibility = View.GONE
            setPreviewStatus("● 已试完全部源，可点右上角「跨仓搜全源」", R.color.sy_accent_amber)
        }
    }

    private fun setPreviewStatus(text: String, colorRes: Int) {
        binding.tvPreviewStatus.text = text
        binding.tvPreviewStatus.setTextColor(getColor(colorRes))
    }

    private fun releasePreviewPlayer() {
        previewHandler.removeCallbacks(previewProgressTicker)
        previewResolveJob?.cancel()
        if (::previewSniffer.isInitialized) previewSniffer.cancel()
        if (::binding.isInitialized) {
            binding.previewPlayerView.player = null
        }
        previewPlayer?.release()
        previewPlayer = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::binding.isInitialized) {
            val lp = binding.viewPreviewProgress.layoutParams
            lp.width = 0
            binding.viewPreviewProgress.layoutParams = lp
        }
    }

    private fun renderMetaChips(chips: List<Triple<String, Int, Int>>) {
        binding.llMetaChips.removeAllViews()
        val pillItems = chips.filter { it.second != R.drawable.bg_meta_chip_glass }
        val plainTexts = chips.filter { it.second == R.drawable.bg_meta_chip_glass }.map { it.first }

        for ((text, bgRes, colorRes) in pillItems) {
            val tv = TextView(this).apply {
                this.text = text
                textSize = 11.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(getColor(colorRes))
                setBackgroundResource(bgRes)
                setPadding(UiUtils.dp(context, 9), UiUtils.dp(context, 3), UiUtils.dp(context, 9), UiUtils.dp(context, 3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = UiUtils.dp(context, 10)
                }
            }
            binding.llMetaChips.addView(tv)
        }
        if (plainTexts.isNotEmpty()) {
            val metaLine = TextView(this).apply {
                text = plainTexts.joinToString("  ·  ")
                textSize = 12.5f
                setTextColor(getColor(R.color.sy_text_secondary))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            binding.llMetaChips.addView(metaLine)
        }
    }

    private fun refreshMetadataForActiveVariant(variant: com.glint.tv.core.model.WorkVariant) {
        val seasonNum = variant.seasonNumber ?: return
        val queryTitle = if (seasonNum >= 2) "${work.displayTitle}$seasonNum" else work.displayTitle
        lifecycleScope.launch {
            val meta = DoubanHotService.lookupMetadata(queryTitle) ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            work = work.copy(
                rating = if (meta.rating > 0.1f) meta.rating else work.rating,
                year = meta.year.ifBlank { work.year },
                duration = meta.duration.ifBlank { work.duration },
                director = PanFilter.preferCleanChineseText(meta.director, work.director),
                cast = PanFilter.preferCleanChineseText(meta.cast, work.cast),
                synopsis = PanFilter.preferCleanChineseText(meta.intro, work.synopsis)
            )
            renderBaseWorkMeta()
            currentDetail?.let { renderDetailInfo(it, triggerPreview = false) }
        }
    }

    private fun discoverAllCrossRepoSources() {
        discoverJob?.cancel()
        val neededInitialLoad = (work.totalSources == 0)
        var initialDetailTriggered = !neededInitialLoad
        binding.tvProbeStatus.visibility = View.VISIBLE
        binding.tvProbeStatus.text = "正在跨仓匹配直连源..."
        discoverJob = lifecycleScope.launch {
            fun matchFromResults(results: List<CanonicalWork>, queryTerm: String): CanonicalWork? {
                val qKey = com.glint.tv.core.merge.WorkNormalizer.buildCanonicalKey(queryTerm)
                return results.firstOrNull { it.canonicalKey == work.canonicalKey || it.canonicalKey == qKey }
                    ?: results.firstOrNull { it.displayTitle.equals(work.displayTitle, ignoreCase = true) || it.displayTitle.equals(queryTerm, ignoreCase = true) }
                    ?: results.firstOrNull {
                        it.displayTitle.startsWith(queryTerm, ignoreCase = true)
                            || queryTerm.startsWith(it.displayTitle, ignoreCase = true)
                            || it.canonicalKey.contains(qKey) && qKey.length >= 2
                    }
            }

            fun integrateMatch(matched: CanonicalWork) {
                // Union sources across Stage 1 (primary title) and Stage 2 (aliases) instead of dropping smaller sets
                val existingSiteKeys = work.variants.flatMap { it.sources }.map { it.siteKey }.toSet()
                val newSources = matched.variants.flatMap { it.sources }.filter { it.siteKey !in existingSiteKeys }
                if (newSources.isEmpty() && matched.totalSources <= work.totalSources) return
                val mergedVariants = if (work.variants.isEmpty() || matched.totalSources > work.totalSources) {
                    val mKeys = matched.variants.flatMap { it.sources }.map { it.siteKey }.toSet()
                    val carryOver = work.variants.flatMap { it.sources }.filter { it.siteKey !in mKeys }
                    if (carryOver.isEmpty()) matched.variants else {
                        matched.variants.mapIndexed { idx, v ->
                            if (idx == 0) v.copy(sources = v.sources + carryOver) else v
                        }
                    }
                } else {
                    work.variants.mapIndexed { idx, v ->
                        if (idx == 0) v.copy(sources = v.sources + newSources) else v
                    }
                }
                val prevSiteKey = work.variants.getOrNull(activeVariantIndex)?.sources?.getOrNull(activeSourceIndex)?.siteKey
                work = matched.copy(
                    variants = mergedVariants,
                    pic = work.pic.ifBlank { matched.pic },
                    rating = if (work.rating > 0f) work.rating else matched.rating,
                    year = work.year.ifBlank { matched.year },
                    area = work.area.ifBlank { matched.area },
                    language = work.language.ifBlank { matched.language },
                    genre = work.genre.ifBlank { matched.genre },
                    duration = work.duration.ifBlank { matched.duration },
                    director = PanFilter.preferCleanChineseText(work.director, matched.director),
                    cast = PanFilter.preferCleanChineseText(work.cast, matched.cast),
                    synopsis = PanFilter.preferCleanChineseText(work.synopsis, matched.synopsis)
                )
                if (prevSiteKey != null) {
                    work.variants.forEachIndexed { vIdx, v ->
                        val sIdx = v.sources.indexOfFirst { it.siteKey == prevSiteKey }
                        if (sIdx >= 0) {
                            activeVariantIndex = vIdx
                            activeSourceIndex = sIdx
                        }
                    }
                } else {
                    activeVariantIndex = 0
                    activeSourceIndex = 0
                }
                renderBaseWorkMeta()
                renderVariantsAndSources(fromBackground = true)
                binding.tvProbeStatus.visibility = View.VISIBLE
                binding.tvProbeStatus.text = if (work.variants.size > 1) {
                    "${work.variants.size} 版本 · ${work.totalSources} 直连源"
                } else {
                    "${work.totalSources} 条直连源"
                }
                if (!initialDetailTriggered && work.totalSources > 0) {
                    initialDetailTriggered = true
                    loadSelectedSourceDetail()
                }
            }

            // Stage 1: Exact display title search
            GlintApp.instance.catalogService.searchStream(work.displayTitle).collectLatest { results ->
                matchFromResults(results, work.displayTitle)?.let { integrateMatch(it) }
            }

            // Stage 2: Automatic fallback search via main title (strip colon subtitle) & Douban aliases (aka)
            if (work.totalSources < 3) {
                val fallbacks = LinkedHashSet<String>()
                val stripped = work.displayTitle
                    .split(Regex("[:：·(（\\-—]"))
                    .firstOrNull()?.trim().orEmpty()
                if (stripped.length >= 2 && stripped != work.displayTitle) fallbacks.add(stripped)
                val meta = DoubanHotService.getCachedMeta(work.displayTitle)
                    ?: DoubanHotService.lookupMetadata(work.displayTitle)
                meta?.aka?.forEach { alias ->
                    val cleanAlias = alias.trim()
                    if (cleanAlias.length >= 2 && cleanAlias != work.displayTitle) fallbacks.add(cleanAlias)
                }
                for (altQuery in fallbacks.take(2)) {
                    if (work.totalSources >= 6) break
                    binding.tvProbeStatus.text = "正以别名「$altQuery」扩展跨仓直连源..."
                    GlintApp.instance.catalogService.searchStream(altQuery).collectLatest { results ->
                        matchFromResults(results, altQuery)?.let { integrateMatch(it) }
                    }
                }
            }

            if (work.totalSources == 0) {
                binding.detailLoading.visibility = View.GONE
                binding.previewLoading.visibility = View.GONE
                setPreviewStatus("● 暂未匹配到直连源", R.color.sy_accent_amber)
                binding.tvProbeStatus.visibility = View.VISIBLE
                binding.tvProbeStatus.text = "暂未匹配到直连源"
                binding.tvSourcesHeader.text = "跨仓直连源 · 暂无匹配"
                binding.tvEpisodesHeader.text = "可尝试前往设置添加更多仓库或使用搜索页搜片"
            } else if (binding.tvProbeStatus.text.contains("正在") || binding.tvProbeStatus.text.contains("二次")) {
                binding.tvProbeStatus.visibility = View.VISIBLE
                binding.tvProbeStatus.text = "${work.totalSources} 条直连源"
            }
        }
    }

    private fun launchFullscreenPlayer(episodeIndex: Int, resumeMs: Long) {
        val detail = currentDetail ?: return
        val group = detail.flagGroups.getOrNull(activeFlagIndex) ?: return
        if (group.episodes.isEmpty()) return
        val variant = work.variants.getOrNull(activeVariantIndex)
        val altSources = variant?.sources.orEmpty()
        val safeEpIdx = episodeIndex.coerceIn(0, group.episodes.lastIndex)

        // Reuse already-resolved preview stream URL for instant (<300ms) fullscreen handoff!
        val handoffKey = "${detail.siteKey}|$activeFlagIndex|$safeEpIdx"
        val usePreResolved = (handoffKey == preResolvedKey && preResolvedUrl.isNotBlank())

        // Release preview player BEFORE full-screen player initializes so hardware decoder is freed cleanly
        releasePreviewPlayer()

        startActivity(
            PlayerActivity.createPlayIntent(
                context = this,
                canonicalKey = work.canonicalKey,
                displayTitle = work.displayTitle,
                pic = work.pic.ifBlank { detail.pic },
                year = detail.year.ifBlank { work.year },
                area = detail.area.ifBlank { work.area },
                detail = detail,
                seasonLabel = variant?.seasonLabel.orEmpty(),
                flagIndex = activeFlagIndex,
                episodeIndex = safeEpIdx,
                resumePositionMs = resumeMs,
                alternativeSources = ArrayList(altSources),
                preResolvedUrl = if (usePreResolved) preResolvedUrl else "",
                preResolvedHeaders = if (usePreResolved) preResolvedHeaders else HashMap(),
                preResolvedDanmaku = if (usePreResolved) preResolvedDanmaku else "",
                preResolvedSubtitle = if (usePreResolved) preResolvedSubtitle else "",
                expectedDurationMin = Regex("(\\d{1,3})").find(detail.duration.ifBlank { work.shortDuration })?.groupValues?.get(1)?.toIntOrNull() ?: 0
            )
        )
    }

    private fun createPill(label: String, selected: Boolean, compact: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(this, null, 0, R.style.Glint_PillButton).apply {
            text = label
            textSize = if (compact) 11.5f else 12f
            isSelected = selected
            val padH = UiUtils.dp(context, if (compact) 12 else 13)
            val padV = UiUtils.dp(context, if (compact) 4 else 6)
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = UiUtils.dp(context, 7)
            }
            setOnClickListener { onClick() }
        }
    }

    private class EpisodeGridAdapter(
        private val onClick: (PlayEpisode) -> Unit
    ) : RecyclerView.Adapter<EpisodeGridAdapter.EpHolder>() {

        private val episodes = ArrayList<PlayEpisode>()
        var highlightedIndex = -1

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = episodes[position].index.toLong()

        fun submit(list: List<PlayEpisode>, highlight: Int) {
            episodes.clear()
            episodes.addAll(list)
            highlightedIndex = highlight
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpHolder {
            val tv = TextView(parent.context, null, 0, R.style.Glint_PillButton).apply {
                setBackgroundResource(R.drawable.bg_episode_tile)
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(
                    UiUtils.dp(parent.context, 14),
                    UiUtils.dp(parent.context, 10),
                    UiUtils.dp(parent.context, 14),
                    UiUtils.dp(parent.context, 10)
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = UiUtils.dp(parent.context, 5)
                    setMargins(m, m, m, m)
                }
            }
            return EpHolder(tv)
        }

        override fun getItemCount(): Int = episodes.size

        override fun onBindViewHolder(holder: EpHolder, position: Int) {
            val ep = episodes[position]
            holder.tv.text = ep.name
            holder.tv.isSelected = (ep.index == highlightedIndex)
            holder.tv.setOnClickListener { onClick(ep) }
        }

        class EpHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)
    }
}
