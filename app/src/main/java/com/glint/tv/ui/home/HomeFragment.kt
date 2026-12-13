package com.glint.tv.ui.home

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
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

    private val continueAdapter = ContinueWatchingAdapter(
        onClick = { openContinueItem(it) },
        onLongClick = { showContinueQuickMenu(it) }
    )
    private val sharedPosterPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(0, 28)
    }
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
    private var hasAppliedInitialHeroFocus = false
    private var spotlightIndex = 0
    private var lastLoadedSnapshotVersion = -1L
    private var feedJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var heroPausedByUser = false

    private val autoRotateRunnable = object : Runnable {
        override fun run() {
            val b = _binding
            if (isAdded && !isHidden && b != null && spotlightList.size > 1 &&
                !heroPausedByUser && !b.heroCard.hasFocus()
            ) {
                spotlightIndex = (spotlightIndex + 1) % spotlightList.size
                renderHero(spotlightList[spotlightIndex])
            }
            if (isAdded && !isHidden && _binding != null && spotlightList.size > 1) {
                mainHandler.postDelayed(this, 8000L)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Edge-to-edge full-bleed Billboard (zero boxed outline clipping!)
        binding.ivHeroBackdrop.imageAlpha = 225
        binding.heroPosterCard.cornerRadiusDp = 16f
        binding.heroPosterCard.focusScale = 1.0f
        binding.rvContinue.layoutManager = com.glint.tv.ui.widget.TvHorizontalLayoutManager(requireContext(), peekPaddingDp = 120)
        binding.rvContinue.setHasFixedSize(true)
        binding.rvContinue.isNestedScrollingEnabled = false
        binding.rvContinue.itemAnimator = null
        binding.rvContinue.adapter = continueAdapter

        favoritesAdapter = PosterAdapter(
            isGridMode = false,
            onWorkClick = { openDetail(it) },
            onWorkFocused = { (activity as? MainActivity)?.updateAmbientBackdrop(it.pic) },
            updateBadgeProvider = { w -> GlintApp.instance.database.favoriteUpdatesFlow.value[w.canonicalKey] }
        )
        binding.rvFavorites.layoutManager = com.glint.tv.ui.widget.TvHorizontalLayoutManager(requireContext())
        binding.rvFavorites.setRecycledViewPool(sharedPosterPool)
        binding.rvFavorites.setItemViewCacheSize(2)
        binding.rvFavorites.setHasFixedSize(true)
        binding.rvFavorites.isNestedScrollingEnabled = false
        binding.rvFavorites.itemAnimator = null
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
        UiUtils.attachGlassFocusScale(binding.btnHeroPlay)
        UiUtils.attachGlassFocusScale(binding.btnHeroDetail)
        UiUtils.attachGlassFocusScale(binding.btnHeroRandom)
        binding.heroCard.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> heroPausedByUser = true
                MotionEvent.ACTION_HOVER_EXIT -> heroPausedByUser = false
            }
            false
        }

        val consoleUrl = CatVodHost.getAddress(false)
        binding.tvEmptyConsoleUrl.text = "手机/电脑控制台：$consoleUrl"

        // Live Continue Watching stream from Room (graduate finished >=95% movies cleanly to History)
        var historyPosterHealTriggered = false
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.database.recentFlow.collectLatest { fullList ->
                val list = fullList.filter { it.progressPercent < 95 }.take(16)
                if (list.isEmpty()) {
                    binding.continueSection.visibility = View.GONE
                } else {
                    binding.continueSection.visibility = View.VISIBLE
                    continueAdapter.submitList(list)
                    if (!historyPosterHealTriggered) {
                        val needsHeal = list.filter { !it.pic.contains("doubanio.com", ignoreCase = true) }.take(4)
                        if (needsHeal.isNotEmpty()) {
                            historyPosterHealTriggered = true
                            GlintApp.instance.appScope.launch {
                                val healed = HashMap<String, String>()
                                for (h in needsHeal) {
                                    val found = runCatching {
                                        com.glint.tv.core.catalog.DoubanHotService.searchSubjects(h.displayTitle, count = 3)
                                            .firstOrNull { it.pic.contains("doubanio.com", ignoreCase = true) }
                                    }.getOrNull()
                                    if (found != null) {
                                        healed[h.canonicalKey] = found.pic
                                    }
                                }
                                if (healed.isNotEmpty()) {
                                    GlintApp.instance.database.healHistoryPosters(healed)
                                }
                            }
                        }
                    }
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

        // Refresh favorite update badges whenever background/detail/player updates alerts
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.database.favoriteUpdatesFlow.collectLatest {
                favoritesAdapter.refreshWatchedBadgesOnly()
            }
        }

        // Refresh empty-onboarding QR whenever TV LAN IP becomes available or changes
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.lanAddressVersion.collectLatest {
                if (_binding != null && binding.emptyOnboarding.visibility == View.VISIBLE) {
                    val liveConsoleUrl = GlintApp.instance.webServer.consoleUrlWithPairing()
                    binding.tvEmptyConsoleUrl.text = "手机/电脑控制台：${CatVodHost.getAddress(false)}"
                    binding.ivEmptyQr.setImageBitmap(UiUtils.generateQrCode(liveConsoleUrl, 280))
                }
            }
        }

        // Observe repo snapshot changes and load unified Home feed
        viewLifecycleOwner.lifecycleScope.launch {
            GlintApp.instance.repoManager.snapshot.collectLatest { snap ->
                val enabledRepos = snap.repos.count { it.enabled }
                binding.tvRepoHealthSummary.text =
                    "${enabledRepos} 仓聚合 · ${snap.sites.size} 直连源"

                if (snap.repos.isEmpty()) {
                    binding.emptyOnboarding.visibility = View.VISIBLE
                    val liveConsoleUrl = GlintApp.instance.webServer.consoleUrlWithPairing()
                    binding.tvEmptyConsoleUrl.text = "手机/电脑控制台：${CatVodHost.getAddress(false)}"
                    binding.ivEmptyQr.setImageBitmap(UiUtils.generateQrCode(liveConsoleUrl, 280))
                    binding.heroCard.visibility = View.GONE
                    binding.loadingBox.visibility = View.GONE
                    binding.swimlanesContainer.removeAllViews()
                    laneViews.clear()
                    laneAdapters.clear()
                    laneNextPages.clear()
                    laneExhausted.clear()
                    curatedViews.clear()
                    curatedAdapters.clear()
                    curatedLoadingMore.clear()
                    curatedExhausted.clear()
                    spotlightList = emptyList()
                    lastLoadedSnapshotVersion = -1L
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
        // Keep Home clean, spacious and uncrowded: no recommended-movie Hero spotlight banner
        spotlightList = feed.spotlight
        binding.heroCard.visibility = View.GONE
        mainHandler.removeCallbacks(autoRotateRunnable)
        val firstPic = feed.swimlanes[StandardCategory.MOVIE]?.firstOrNull()?.pic
            ?: feed.swimlanes.values.firstOrNull()?.firstOrNull()?.pic
            ?: feed.spotlight.firstOrNull()?.work?.pic
        if (!firstPic.isNullOrBlank()) {
            (activity as? MainActivity)?.updateAmbientBackdrop(firstPic)
        }
        if (!hasAppliedInitialHeroFocus && !isHidden && isResumed) {
            focusHeroPlayIfIdle()
        }

        // Auto-heal any legacy watch history items whose poster came from a broken/non-Douban spider CDN
        val posterByKey = HashMap<String, String>(64)
        for (sp in feed.spotlight) {
            if (sp.work.pic.contains("doubanio.com", true)) posterByKey[sp.work.canonicalKey] = sp.work.pic
        }
        for (list in feed.swimlanes.values) {
            for (w in list) {
                if (w.pic.contains("doubanio.com", true)) posterByKey.putIfAbsent(w.canonicalKey, w.pic)
            }
        }
        if (posterByKey.isNotEmpty()) {
            GlintApp.instance.appScope.launch {
                GlintApp.instance.database.healHistoryPosters(posterByKey)
            }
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
                val tvSub = laneView.findViewById<TextView>(R.id.tvLaneSub)
                val btnPrev = laneView.findViewById<TextView>(R.id.btnLanePrev)
                val btnNext = laneView.findViewById<TextView>(R.id.btnLaneNext)
                val tvMore = laneView.findViewById<TextView>(R.id.tvLaneMore)
                val rv = laneView.findViewById<RecyclerView>(R.id.rvLaneItems)

                tvTitle.text = laneTitles[cat] ?: cat.label
                tvSub?.text = when (cat) {
                    StandardCategory.MOVIE -> "MOVIES"
                    StandardCategory.SERIES -> "SERIES"
                    StandardCategory.ANIME -> "ANIME"
                    StandardCategory.VARIETY -> "VARIETY"
                    StandardCategory.SHORT_DRAMA -> "SHORTS"
                    else -> ""
                }
                tvMore.setOnClickListener {
                    (activity as? MainActivity)?.switchTab(cat, focusTabPill = true)
                }

                val lm = com.glint.tv.ui.widget.TvHorizontalLayoutManager(requireContext())
                rv.layoutManager = lm
                rv.setRecycledViewPool(sharedPosterPool)
                rv.setItemViewCacheSize(2)
                rv.setHasFixedSize(true)
                rv.isNestedScrollingEnabled = false
                rv.itemAnimator = null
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
        favoritesAdapter.refreshWatchedBadgesOnly()
        laneAdapters.values.forEach { it.refreshWatchedBadgesOnly() }
        curatedAdapters.values.forEach { it.refreshWatchedBadgesOnly() }
        if (!isHidden && spotlightList.size > 1) {
            mainHandler.removeCallbacks(autoRotateRunnable)
            mainHandler.postDelayed(autoRotateRunnable, 8000L)
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(autoRotateRunnable)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        mainHandler.removeCallbacks(autoRotateRunnable)
    }

    fun focusHeroPlayIfIdle() {
        val b = _binding ?: return
        if (isHidden || !isResumed) return
        b.homeScrollView.post {
            val act = activity as? MainActivity ?: return@post
            if (act.hasUserNavigated) return@post
            val isSplashGone = act.findViewById<View>(R.id.brandSplashOverlay)?.visibility != View.VISIBLE
            if (_binding != null && !isHidden && isResumed && isSplashGone) {
                val target = findFirstHomeFocusTarget(b) ?: return@post
                hasAppliedInitialHeroFocus = true
                UiUtils.requestTvFocus(target)
            }
        }
    }

    private fun findFirstHomeFocusTarget(b: FragmentHomeBinding): View? {
        if (b.continueSection.visibility == View.VISIBLE && b.rvContinue.childCount > 0) {
            return b.rvContinue.getChildAt(0)?.findViewById(R.id.cardContainer) ?: b.rvContinue.getChildAt(0)
        }
        val firstLane = b.swimlanesContainer.getChildAt(0)
        val firstRv = firstLane?.findViewById<RecyclerView>(R.id.rvLaneItems)
        if (firstRv != null && firstRv.childCount > 0) {
            return firstRv.getChildAt(0)?.findViewById(R.id.cardContainer) ?: firstRv.getChildAt(0)
        }
        return null
    }

    fun scrollToTopIfScrolled(): Boolean {
        val b = _binding ?: return false
        if (b.homeScrollView.scrollY > 40) {
            b.homeScrollView.smoothScrollTo(0, 0)
            findFirstHomeFocusTarget(b)?.let { UiUtils.requestTvFocus(it) }
            return true
        }
        return false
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
                val tvSub = laneView.findViewById<TextView>(R.id.tvLaneSub)
                val btnPrev = laneView.findViewById<TextView>(R.id.btnLanePrev)
                val btnNext = laneView.findViewById<TextView>(R.id.btnLaneNext)
                val tvMore = laneView.findViewById<TextView>(R.id.tvLaneMore)
                val rv = laneView.findViewById<RecyclerView>(R.id.rvLaneItems)

                tvTitle.text = title
                tvSub?.text = if (colId.contains("top250")) "CLASSICS" else "CURATED"
                tvMore.visibility = View.GONE
                val lm = com.glint.tv.ui.widget.TvHorizontalLayoutManager(requireContext())
                rv.layoutManager = lm
                rv.setRecycledViewPool(sharedPosterPool)
                rv.setItemViewCacheSize(2)
                rv.setHasFixedSize(true)
                rv.isNestedScrollingEnabled = false
                rv.itemAnimator = null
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
                    GlintApp.instance.database.setFavoriteUpdateAlert(fav.canonicalKey, label)
                    changed = true
                }
            } else if (fav.categoryKey in setOf("series", "anime", "variety") && !fav.remarks.contains("全") && !fav.remarks.contains("完结")) {
                uncheckedOngoing.add(fav)
            }
        }
        if (changed) favoritesAdapter.refreshWatchedBadgesOnly()

        // Low-frequency background check (throttled to 6h, max 5 ongoing favorites) for shows outside Home top-24
        val now = System.currentTimeMillis()
        if (uncheckedOngoing.isNotEmpty() && now - lastFavBgCheckMs > 6L * 60L * 60L * 1000L) {
            lastFavBgCheckMs = now
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val sem = Semaphore(2)
                for (fav in uncheckedOngoing.take(5)) {
                    sem.withPermit {
                        val hits = DoubanHotService.searchSubjects(fav.displayTitle, count = 3)
                        val match = hits.firstOrNull { it.canonicalKey == fav.canonicalKey } ?: return@withPermit
                        val liveRemarks = match.remarks.ifBlank {
                            DoubanHotService.lookupMetadata(fav.displayTitle)?.remarks.orEmpty()
                        }
                        val liveEp = EpisodeMatcher.extractEpisodeNumber(liveRemarks) ?: return@withPermit
                        val savedEp = EpisodeMatcher.extractEpisodeNumber(fav.remarks) ?: 0
                        if (liveEp > savedEp) {
                            GlintApp.instance.database.setFavoriteUpdateAlert(fav.canonicalKey, "新更 · 第${liveEp}集")
                        }
                    }
                }
            }
        }
    }

    private fun renderHero(pick: SpotlightPick) {
        val work = pick.work
        val titleChanged = binding.tvHeroTitle.text?.toString() != work.displayTitle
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
            work.remarks.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank {
            work.primarySource?.let { "[${it.repoTag}] ${UiUtils.cleanSiteLabel(it.siteName)}" } ?: "跨仓直连自动寻源"
        }
        binding.tvHeroMeta.text = meta
        val hook = when {
            work.synopsis.isNotBlank() && !com.glint.tv.core.config.PanFilter.isGarbageMetaText(work.synopsis) ->
                work.synopsis.trim()
            work.cast.isNotBlank() -> "主演：${work.cast}"
            else -> ""
        }
        if (hook.isNotEmpty()) {
            binding.tvHeroSynopsis.visibility = View.VISIBLE
            binding.tvHeroSynopsis.text = hook
        } else {
            binding.tvHeroSynopsis.visibility = View.GONE
        }
        if (titleChanged && com.glint.tv.ui.common.TvMotion.richAnimationsEnabled(requireContext())) {
            binding.tvHeroTitle.alpha = 0.55f
            binding.tvHeroMeta.alpha = 0.55f
            binding.tvHeroTitle.animate().alpha(1f).setDuration(180L).start()
            binding.tvHeroMeta.animate().alpha(1f).setDuration(200L).start()
        }
        UiUtils.loadPoster(binding.ivHeroPoster, work.pic, fallbackTitle = work.displayTitle)
        UiUtils.loadHeroBokeh(binding.ivHeroBackdrop, work.pic)
        applyHeroAmbientAura(work.pic)
        // Only update the full-screen ambient backdrop when user isn't actively browsing swimlanes below
        val curFocus = activity?.currentFocus
        val browsingBelow = curFocus != null && !binding.heroCard.hasFocus() && curFocus.id != R.id.btnHeroPlay && curFocus.id != R.id.btnHeroDetail && curFocus.id != R.id.btnHeroRandom
        if (!browsingBelow) {
            (activity as? MainActivity)?.updateAmbientBackdrop(work.pic)
        }

        binding.btnHeroPlay.setOnClickListener { openDetail(work, autoPlay = true) }
        binding.btnHeroDetail.setOnClickListener { openDetail(work, autoPlay = false) }
        binding.btnHeroRandom.setOnClickListener { openTonightRandomPick() }

        // Render minimalist spotlight title pills without dropping D-Pad focus
        UiUtils.rebuildPillsPreservingFocus(binding.llHeroPicks, preferredIndex = spotlightIndex) {
            spotlightList.forEachIndexed { idx, item ->
                val pill = TextView(requireContext(), null, 0, R.style.Glint_PillButton).apply {
                    val label = item.work.displayTitle
                    text = if (label.length > 8) label.take(8) + "…" else label
                    textSize = 11f
                    isSelected = (idx == spotlightIndex)
                    setPadding(
                        UiUtils.dp(requireContext(), 11),
                        UiUtils.dp(requireContext(), 3),
                        UiUtils.dp(requireContext(), 11),
                        UiUtils.dp(requireContext(), 3)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = UiUtils.dp(requireContext(), 8)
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

    private fun applyHeroAmbientAura(picUrl: String?) {
        val ctx = context ?: return
        val cleanUrl = UiUtils.unwrapProxyImageUrl(picUrl.orEmpty())
        if (cleanUrl.isBlank()) {
            com.glint.tv.ui.common.AmbientColorExtractor.applySubtleAuraScrim(
                binding.heroAmbientAura,
                com.glint.tv.ui.common.AmbientColorExtractor.DEFAULT_CINEMA_TINT
            )
            return
        }
        com.bumptech.glide.Glide.with(ctx)
            .asBitmap()
            .load(cleanUrl)
            .override(48, 72)
            .into(object : com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                override fun onResourceReady(
                    resource: android.graphics.Bitmap,
                    transition: com.bumptech.glide.request.transition.Transition<in android.graphics.Bitmap>?
                ) {
                    val b = _binding ?: return
                    val tint = com.glint.tv.ui.common.AmbientColorExtractor.extractCinemaTint(resource)
                    com.glint.tv.ui.common.AmbientColorExtractor.applySubtleAuraScrim(b.heroAmbientAura, tint)
                }

                override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
            })
    }

    private fun openTonightRandomPick() {
        val watchedKeys = GlintApp.instance.database.recentFlow.value.map { it.canonicalKey }.toSet()
        val pool = LinkedHashMap<String, CanonicalWork>()
        spotlightList.forEach { pool[it.work.canonicalKey] = it.work }
        laneAdapters.values.forEach { adapter ->
            for (i in 0 until adapter.itemCount) {
                val item = adapter.getItemAt(i) ?: continue
                pool.putIfAbsent(item.canonicalKey, item)
            }
        }
        curatedAdapters.values.forEach { adapter ->
            for (i in 0 until adapter.itemCount) {
                val item = adapter.getItemAt(i) ?: continue
                pool.putIfAbsent(item.canonicalKey, item)
            }
        }
        val candidates = pool.values.toList()
        val highUnwatched = candidates.filter { it.rating >= 7.5f && it.canonicalKey !in watchedKeys }
        val highAny = candidates.filter { it.rating >= 7.0f }
        val chosen = (highUnwatched.ifEmpty { highAny }.ifEmpty { candidates }).randomOrNull()
        if (chosen == null) {
            android.widget.Toast.makeText(requireContext(), "片单正在聚合中，请稍候再试", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val scoreStr = if (chosen.ratingText.isNotBlank()) " · ${chosen.ratingText}" else ""
        android.widget.Toast.makeText(requireContext(), "🎲 今晚推荐：《${chosen.displayTitle}》$scoreStr", android.widget.Toast.LENGTH_SHORT).show()
        openDetail(chosen, autoPlay = false)
    }

    private fun showContinueQuickMenu(h: WatchHistoryEntity) {
        val ctx = context ?: return
        val actions = arrayOf("▶ 继续播放", "ℹ 查看影片详情", "🗑 移出继续观看")
        androidx.appcompat.app.AlertDialog.Builder(ctx, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle(h.displayTitle)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openContinueItem(h)
                    1 -> {
                        val work = com.glint.tv.core.model.CanonicalWork(
                            canonicalKey = h.canonicalKey,
                            displayTitle = h.displayTitle,
                            pic = h.pic,
                            year = h.year,
                            area = h.area,
                            variants = emptyList()
                        )
                        openDetail(work, autoPlay = false)
                    }
                    2 -> {
                        GlintApp.instance.appScope.launch {
                            GlintApp.instance.database.deleteHistory(h.canonicalKey)
                        }
                    }
                }
            }
            .show()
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
