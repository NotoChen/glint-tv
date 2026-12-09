package com.glint.tv.ui.home

import android.content.Intent
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.catvod.CatVodHost
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.catalog.DoubanHotService
import com.glint.tv.core.catalog.HomeFeed
import com.glint.tv.core.catalog.SpotlightPick
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.merge.EpisodeMatcher
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.databinding.FragmentHomeBinding
import com.glint.tv.ui.MainActivity
import com.glint.tv.ui.common.ContinueWatchingAdapter
import com.glint.tv.ui.common.PosterAdapter
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.detail.DetailActivity
import com.glint.tv.ui.history.HistoryActivity
import com.glint.tv.ui.player.PlayerActivity
import com.glint.tv.ui.settings.SettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val continueAdapter = ContinueWatchingAdapter { openContinueItem(it) }
    private lateinit var favoritesAdapter: PosterAdapter
    private val laneAdapters = LinkedHashMap<StandardCategory, PosterAdapter>()
    private val laneViews = LinkedHashMap<StandardCategory, View>()
    private val laneNextPages = HashMap<StandardCategory, Int>()
    private val laneLoadingMore = HashSet<StandardCategory>()
    private val laneExhausted = HashSet<StandardCategory>()
    private val curatedAdapters = LinkedHashMap<String, PosterAdapter>()
    private val curatedViews = LinkedHashMap<String, View>()
    private val curatedLoadingMore = HashSet<String>()
    private val curatedExhausted = HashSet<String>()
    private var lastFavBgCheckMs = 0L
    private var spotlightList: List<SpotlightPick> = emptyList()
    private val favoriteUpdateAlerts = HashMap<String, String>()
    private var spotlightIndex = 0
    private var lastLoadedSnapshotVersion = -1L
    private var feedJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var heroPausedByUser = false

    private val autoRotateRunnable = object : Runnable {
        override fun run() {
            if (isAdded && _binding != null && spotlightList.size > 1 && !heroPausedByUser) {
                spotlightIndex = (spotlightIndex + 1) % spotlightList.size
                renderHero(spotlightList[spotlightIndex])
            }
            mainHandler.postDelayed(this, 8000L)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Clip Hero card with smooth rounded corners
        binding.heroCard.clipToOutline = true
        binding.heroCard.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, UiUtils.dp(requireContext(), 22).toFloat())
            }
        }

        binding.heroPosterCard.cornerRadiusDp = 10f
        binding.heroPosterCard.focusScale = 1.0f
        binding.rvContinue.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.rvContinue.adapter = continueAdapter

        favoritesAdapter = PosterAdapter(
            isGridMode = false,
            onWorkClick = { openDetail(it) },
            onWorkFocused = { (activity as? MainActivity)?.updateAmbientBackdrop(it.pic) },
            updateBadgeProvider = { w -> favoriteUpdateAlerts[w.canonicalKey] }
        )
        binding.rvFavorites.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.rvFavorites.adapter = favoritesAdapter

        binding.btnOpenSettingsFromEmpty.setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }
        binding.btnContinueAll.setOnClickListener {
            startActivity(HistoryActivity.createIntent(requireContext(), showFavorites = false))
        }
        binding.btnFavoritesAll.setOnClickListener {
            startActivity(HistoryActivity.createIntent(requireContext(), showFavorites = true))
        }
        binding.heroCard.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> heroPausedByUser = true
                MotionEvent.ACTION_HOVER_EXIT -> heroPausedByUser = false
            }
            false
        }

        val consoleUrl = CatVodHost.getAddress(false)
        binding.tvEmptyConsoleUrl.text = "手机/电脑控制台：$consoleUrl"
        binding.ivEmptyQr.setImageBitmap(UiUtils.generateQrCode(consoleUrl, 280))

        // Live Continue Watching stream from Room (graduate finished >=95% movies cleanly to History)
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.database.recentFlow.collectLatest { fullList ->
                val list = fullList.filter { it.progressPercent < 95 }.take(16)
                if (list.isEmpty()) {
                    binding.continueSection.visibility = View.GONE
                } else {
                    binding.continueSection.visibility = View.VISIBLE
                    continueAdapter.submitList(list)
                }
            }
        }

        // Live Favorites / Watchlist stream from Room
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.database.favoritesFlow.collectLatest { favs ->
                if (favs.isEmpty()) {
                    binding.favoritesSection.visibility = View.GONE
                } else {
                    binding.favoritesSection.visibility = View.VISIBLE
                    favoritesAdapter.submitList(favs.take(20).map { it.toCanonicalWork() })
                }
            }
        }

        // Observe repo snapshot changes and load unified Home feed
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.repoManager.snapshot.collectLatest { snap ->
                val enabledRepos = snap.repos.count { it.enabled }
                binding.tvRepoHealthSummary.text =
                    "已聚合 ${enabledRepos} 仓 · ${snap.sites.size} 直连源 · 拦截 ${snap.totalFilteredPanSites} 网盘源"

                if (snap.repos.isEmpty()) {
                    binding.emptyOnboarding.visibility = View.VISIBLE
                    binding.heroCard.visibility = View.GONE
                    binding.loadingBox.visibility = View.GONE
                    binding.swimlanesContainer.removeAllViews()
                    laneViews.clear()
                    laneAdapters.clear()
                    return@collectLatest
                }

                binding.emptyOnboarding.visibility = View.GONE
                if (snap.sites.isEmpty()) {
                    binding.loadingBox.visibility = View.VISIBLE
                    binding.tvLoadingHint.text = if (snap.isRefreshing) "正在拉取多仓配置并过滤网盘源..." else "当前仓库暂无可用直连源，请检查网络或在设置中刷新"
                    return@collectLatest
                }

                if (snap.version != lastLoadedSnapshotVersion) {
                    lastLoadedSnapshotVersion = snap.version
                    loadFeed()
                }
            }
        }
    }

    private fun loadFeed() {
        feedJob?.cancel()
        feedJob = viewLifecycleOwner.lifecycleScope.launch {
            if (spotlightList.isEmpty()) {
                binding.loadingBox.visibility = View.VISIBLE
                binding.tvLoadingHint.text = "正在从多个健康源聚合首页影视..."
            }
            GlintApp.instance.catalogService.streamHomeFeed().collectLatest { feed ->
                if (!isAdded || _binding == null) return@collectLatest
                if (feed.spotlight.isNotEmpty() || feed.swimlanes.isNotEmpty()) {
                    binding.loadingBox.visibility = View.GONE
                    renderFeed(feed)
                }
            }
            if (isAdded && _binding != null) {
                binding.loadingBox.visibility = View.GONE
            }
        }
    }

    private fun renderFeed(feed: HomeFeed) {
        spotlightList = feed.spotlight
        if (spotlightList.isNotEmpty()) {
            spotlightIndex = spotlightIndex.coerceIn(0, spotlightList.lastIndex)
            binding.heroCard.visibility = View.VISIBLE
            renderHero(spotlightList[spotlightIndex])
            mainHandler.removeCallbacks(autoRotateRunnable)
            mainHandler.postDelayed(autoRotateRunnable, 8000L)
        } else {
            binding.heroCard.visibility = View.GONE
        }

        val laneTitles = mapOf(
            StandardCategory.MOVIE to "热映电影",
            StandardCategory.SERIES to "热播剧集",
            StandardCategory.ANIME to "精选动漫",
            StandardCategory.VARIETY to "热门综艺",
            StandardCategory.SHORT_DRAMA to "人气短剧"
        )

        // In-place swimlane update so streaming emissions NEVER destroy/rebind visible RecyclerViews!
        val orderedCats = listOf(
            StandardCategory.MOVIE,
            StandardCategory.SERIES,
            StandardCategory.ANIME,
            StandardCategory.VARIETY,
            StandardCategory.SHORT_DRAMA
        )
        val hiddenCats = GlintApp.instance.settings.hiddenCategories
        val inflater = LayoutInflater.from(requireContext())
        for (cat in orderedCats) {
            if (cat.key in hiddenCats) {
                laneViews[cat]?.visibility = View.GONE
                continue
            }
            val works = feed.swimlanes[cat].orEmpty()
            if (works.isEmpty()) continue
            val existingAdapter = laneAdapters[cat]
            if (existingAdapter != null) {
                existingAdapter.submitList(works)
                laneViews[cat]?.visibility = View.VISIBLE
            } else {
                val laneView = inflater.inflate(R.layout.item_swimlane, binding.swimlanesContainer, false)
                val tvTitle = laneView.findViewById<TextView>(R.id.tvLaneTitle)
                val btnPrev = laneView.findViewById<TextView>(R.id.btnLanePrev)
                val btnNext = laneView.findViewById<TextView>(R.id.btnLaneNext)
                val tvMore = laneView.findViewById<TextView>(R.id.tvLaneMore)
                val rv = laneView.findViewById<RecyclerView>(R.id.rvLaneItems)

                tvTitle.text = laneTitles[cat] ?: cat.label
                tvMore.setOnClickListener {
                    (activity as? MainActivity)?.switchTab(cat)
                }

                val lm = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
                rv.layoutManager = lm
                val adapter = PosterAdapter(
                    isGridMode = false,
                    onWorkClick = { openDetail(it) },
                    onWorkFocused = { (activity as? MainActivity)?.updateAmbientBackdrop(it.pic) }
                )
                adapter.submitList(works)
                rv.adapter = adapter
                laneAdapters[cat] = adapter
                laneViews[cat] = laneView
                laneNextPages[cat] = 2

                // Mouse-friendly ‹ / › horizontal glide buttons + infinite horizontal load-more
                btnPrev.setOnClickListener {
                    rv.smoothScrollBy(-UiUtils.dp(requireContext(), 640), 0)
                }
                btnNext.setOnClickListener {
                    rv.smoothScrollBy(UiUtils.dp(requireContext(), 640), 0)
                    val lastVis = lm.findLastVisibleItemPosition()
                    if (lastVis >= adapter.itemCount - 8) {
                        loadMoreLaneItems(cat, adapter)
                    }
                }
                rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        if (dx <= 0) return
                        val lastVis = lm.findLastVisibleItemPosition()
                        if (lastVis >= adapter.itemCount - 6) {
                            loadMoreLaneItems(cat, adapter)
                        }
                    }
                })

                // Insert in canonical category order
                val insertPos = orderedCats.indexOf(cat).let { targetOrd ->
                    (0 until binding.swimlanesContainer.childCount).count { childIdx ->
                        val child = binding.swimlanesContainer.getChildAt(childIdx)
                        val childCat = laneViews.entries.firstOrNull { it.value === child }?.key
                        childCat != null && orderedCats.indexOf(childCat) < targetOrd
                    }
                }
                binding.swimlanesContainer.addView(laneView, insertPos)
            }
        }
        detectFavoriteEpisodeUpdates(feed)
        loadCuratedCinemaLanesIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        val hiddenCats = GlintApp.instance.settings.hiddenCategories
        for ((cat, view) in laneViews) {
            view.visibility = if (cat.key in hiddenCats) View.GONE else View.VISIBLE
        }
        favoritesAdapter.notifyDataSetChanged()
        laneAdapters.values.forEach { it.notifyDataSetChanged() }
        curatedAdapters.values.forEach { it.notifyDataSetChanged() }
    }

    private fun loadCuratedCinemaLanesIfNeeded() {
        val curatedSpecs = listOf(
            Triple("movie_weekly_best", "本周口碑电影榜", StandardCategory.MOVIE),
            Triple("movie_top250", "豆瓣电影 Top 250 · 影史必看", StandardCategory.MOVIE)
        )
        for ((colId, title, cat) in curatedSpecs) {
            if (curatedViews.containsKey(colId)) continue
            viewLifecycleOwner.lifecycleScope.launch {
                val items = DoubanHotService.fetchCuratedCollection(colId, cat, count = 24, start = 0)
                if (!isAdded || _binding == null || items.isEmpty() || curatedViews.containsKey(colId)) return@launch
                val laneView = LayoutInflater.from(requireContext()).inflate(R.layout.item_swimlane, binding.swimlanesContainer, false)
                val tvTitle = laneView.findViewById<TextView>(R.id.tvLaneTitle)
                val btnPrev = laneView.findViewById<TextView>(R.id.btnLanePrev)
                val btnNext = laneView.findViewById<TextView>(R.id.btnLaneNext)
                val tvMore = laneView.findViewById<TextView>(R.id.tvLaneMore)
                val rv = laneView.findViewById<RecyclerView>(R.id.rvLaneItems)

                tvTitle.text = title
                tvMore.visibility = View.GONE
                val lm = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
                rv.layoutManager = lm
                val adapter = PosterAdapter(
                    isGridMode = false,
                    onWorkClick = { openDetail(it) },
                    onWorkFocused = { (activity as? MainActivity)?.updateAmbientBackdrop(it.pic) }
                )
                adapter.submitList(items)
                rv.adapter = adapter
                curatedAdapters[colId] = adapter
                curatedViews[colId] = laneView

                fun loadMoreCurated() {
                    if (colId in curatedLoadingMore || colId in curatedExhausted) return
                    curatedLoadingMore.add(colId)
                    val startOffset = adapter.itemCount
                    viewLifecycleOwner.lifecycleScope.launch inner@{
                        try {
                            val more = DoubanHotService.fetchCuratedCollection(colId, cat, count = 24, start = startOffset)
                            if (!isAdded || _binding == null) return@inner
                            val before = adapter.itemCount
                            adapter.appendItems(more)
                            if (more.isEmpty() || adapter.itemCount == before) curatedExhausted.add(colId)
                        } finally {
                            curatedLoadingMore.remove(colId)
                        }
                    }
                }
                btnPrev.setOnClickListener { rv.smoothScrollBy(-UiUtils.dp(requireContext(), 640), 0) }
                btnNext.setOnClickListener {
                    rv.smoothScrollBy(UiUtils.dp(requireContext(), 640), 0)
                    if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 8) loadMoreCurated()
                }
                rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        if (dx > 0 && lm.findLastVisibleItemPosition() >= adapter.itemCount - 6) loadMoreCurated()
                    }
                })
                binding.swimlanesContainer.addView(laneView)
            }
        }
    }

    private fun detectFavoriteEpisodeUpdates(feed: HomeFeed) {
        val favs = GlintApp.instance.database.favoritesFlow.value
        if (favs.isEmpty()) return
        val liveByKey = HashMap<String, CanonicalWork>()
        feed.swimlanes.values.forEach { list ->
            list.forEach { w -> if (w.remarks.isNotBlank()) liveByKey[w.canonicalKey] = w }
        }
        var changed = false
        val uncheckedOngoing = mutableListOf<com.glint.tv.core.db.FavoriteEntity>()
        for (fav in favs) {
            val live = liveByKey[fav.canonicalKey]
            if (live != null) {
                val liveEp = EpisodeMatcher.extractEpisodeNumber(live.remarks) ?: continue
                val savedEp = EpisodeMatcher.extractEpisodeNumber(fav.remarks) ?: 0
                if (liveEp > savedEp) {
                    val label = "新更 · 第${liveEp}集"
                    if (favoriteUpdateAlerts[fav.canonicalKey] != label) {
                        favoriteUpdateAlerts[fav.canonicalKey] = label
                        changed = true
                    }
                }
            } else if (fav.categoryKey in setOf("series", "anime", "variety") && !fav.remarks.contains("全") && !fav.remarks.contains("完结")) {
                uncheckedOngoing.add(fav)
            }
        }
        if (changed) favoritesAdapter.notifyDataSetChanged()

        // Low-frequency background check (throttled to 6h, max 5 ongoing favorites) for shows outside Home top-24
        val now = System.currentTimeMillis()
        if (uncheckedOngoing.isNotEmpty() && now - lastFavBgCheckMs > 6L * 60L * 60L * 1000L) {
            lastFavBgCheckMs = now
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val sem = Semaphore(2)
                var bgChanged = false
                for (fav in uncheckedOngoing.take(5)) {
                    sem.withPermit {
                        val hits = DoubanHotService.searchSubjects(fav.displayTitle, count = 3)
                        val match = hits.firstOrNull { it.canonicalKey == fav.canonicalKey } ?: return@withPermit
                        val liveEp = EpisodeMatcher.extractEpisodeNumber(match.remarks) ?: return@withPermit
                        val savedEp = EpisodeMatcher.extractEpisodeNumber(fav.remarks) ?: 0
                        if (liveEp > savedEp) {
                            favoriteUpdateAlerts[fav.canonicalKey] = "新更 · 第${liveEp}集"
                            bgChanged = true
                        }
                    }
                }
                if (bgChanged && isAdded) {
                    activity?.runOnUiThread { favoritesAdapter.notifyDataSetChanged() }
                }
            }
        }
    }

    private fun renderHero(pick: SpotlightPick) {
        val work = pick.work
        binding.tvHeroTitle.text = work.displayTitle
        binding.tvHeroBadge.text = buildString {
            append(pick.reason)
            if (work.ratingText.isNotEmpty()) append(" · ").append(work.ratingText)
            if (work.year.isNotBlank()) append(" · ").append(work.year)
        }
        val meta = listOfNotNull(
            work.area.takeIf { it.isNotBlank() },
            work.effectiveLanguage.takeIf { it.isNotBlank() },
            work.shortDuration.takeIf { it.isNotBlank() },
            work.genre.takeIf { it.isNotBlank() },
            work.remarks.takeIf { it.isNotBlank() },
            work.cast.takeIf { it.isNotBlank() }?.let { "主演：$it" },
            work.sourceBadgeText.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank {
            work.primarySource?.let { "[${it.repoTag}] ${it.siteName}" } ?: "跨仓直连自动寻源"
        }
        binding.tvHeroMeta.text = meta
        UiUtils.loadPoster(binding.ivHeroPoster, work.pic)
        UiUtils.loadBackdrop(binding.ivHeroBackdrop, work.pic)
        (activity as? MainActivity)?.updateAmbientBackdrop(work.pic)

        UiUtils.attachGlassFocusScale(binding.btnHeroPlay)
        UiUtils.attachGlassFocusScale(binding.btnHeroDetail)
        binding.btnHeroPlay.setOnClickListener { openDetail(work, autoPlay = true) }
        binding.btnHeroDetail.setOnClickListener { openDetail(work, autoPlay = false) }

        // Render clickable curated spotlight pills
        binding.llHeroPicks.removeAllViews()
        spotlightList.forEachIndexed { idx, item ->
            val pill = TextView(requireContext(), null, 0, R.style.Glint_PillButton).apply {
                val label = "${item.reason} · ${item.work.displayTitle}"
                text = if (label.length > 14) label.take(14) + "…" else label
                textSize = 11.5f
                isSelected = (idx == spotlightIndex)
                setPadding(
                    UiUtils.dp(requireContext(), 11),
                    UiUtils.dp(requireContext(), 4),
                    UiUtils.dp(requireContext(), 11),
                    UiUtils.dp(requireContext(), 4)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = UiUtils.dp(requireContext(), 7)
                }
                setOnClickListener {
                    spotlightIndex = idx
                    renderHero(spotlightList[idx])
                    mainHandler.removeCallbacks(autoRotateRunnable)
                    mainHandler.postDelayed(autoRotateRunnable, 8000L)
                }
            }
            binding.llHeroPicks.addView(pill)
        }
    }

    private fun loadMoreLaneItems(cat: StandardCategory, adapter: PosterAdapter) {
        if (cat in laneLoadingMore || cat in laneExhausted) return
        laneLoadingMore.add(cat)
        val page = laneNextPages[cat] ?: 2
        val currentCount = adapter.itemCount
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val more = GlintApp.instance.catalogService.fetchMoreHomeLane(cat, currentCount, page)
                if (!isAdded || _binding == null) return@launch
                if (more.isEmpty()) {
                    laneExhausted.add(cat)
                } else {
                    val before = adapter.itemCount
                    adapter.appendItems(more)
                    laneNextPages[cat] = page + 1
                    if (adapter.itemCount == before) laneExhausted.add(cat)
                }
            } finally {
                laneLoadingMore.remove(cat)
            }
        }
    }

    private fun openDetail(work: CanonicalWork, autoPlay: Boolean = false) {
        startActivity(DetailActivity.createIntent(requireContext(), work, autoPlay))
    }

    private fun openContinueItem(h: WatchHistoryEntity) {
        startActivity(
            PlayerActivity.createResumeIntent(
                context = requireContext(),
                canonicalKey = h.canonicalKey,
                displayTitle = h.displayTitle,
                pic = h.pic,
                siteKey = h.siteKey,
                vodId = h.vodId,
                seasonLabel = h.seasonLabel,
                flagName = h.flagName,
                episodeIndex = h.episodeIndex,
                resumePositionMs = h.positionMs
            )
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mainHandler.removeCallbacks(autoRotateRunnable)
        feedJob?.cancel()
        laneViews.clear()
        laneAdapters.clear()
        curatedViews.clear()
        curatedAdapters.clear()
        _binding = null
    }
}
