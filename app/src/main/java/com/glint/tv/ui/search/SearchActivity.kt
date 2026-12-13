package com.glint.tv.ui.search

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.catvod.CatVodHost
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.catalog.DoubanHotService
import com.glint.tv.core.catalog.MatchTier
import com.glint.tv.core.catalog.ScoredSearchWork
import com.glint.tv.core.catalog.SearchRelevanceEngine
import com.glint.tv.core.catalog.SearchSuggestService
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.databinding.ActivitySearchBinding
import com.glint.tv.ui.common.AmbientColorExtractor
import com.glint.tv.ui.common.PosterAdapter
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.detail.DetailActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QUERY = "extra_query"
        const val EXTRA_IS_PERSON = "extra_is_person"
        const val EXTRA_FROM_PUSH = "extra_from_push"
        private val KEYS = listOf(
            "A", "B", "C", "D", "E", "F",
            "G", "H", "I", "J", "K", "L",
            "M", "N", "O", "P", "Q", "R",
            "S", "T", "U", "V", "W", "X",
            "Y", "Z", "0", "1", "2", "3",
            "4", "5", "6", "7", "8", "9",
            "⌫", "空格", "清空", "搜索"
        )
    }

    private lateinit var binding: ActivitySearchBinding
    private lateinit var resultAdapter: PosterAdapter
    private var searchJob: Job? = null
    private var suggestJob: Job? = null
    private var latestSuggestions: List<String> = emptyList()
    private var latestSuggestionsQuery: String = ""
    private var hotSuggestions: List<String> = emptyList()
    private var hotDiscoverWorks: List<CanonicalWork> = emptyList()

    // Search relevance & precision filtering state
    private var activeEffectiveQuery = ""
    private var activeConvertedNote = ""
    private var allScoredResults: List<ScoredSearchWork> = emptyList()
    private var scoredByKey: Map<String, ScoredSearchWork> = emptyMap()
    private var precisionModeOnly = true
    private var activeTypeFilter = "全部"
    private var isPersonSearchMode = false
    private var suppressSuggestWatcher = false
    private var ambientOrbPendingUrl: String? = null
    private val ambientOrbRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            val clean = UiUtils.unwrapProxyImageUrl(ambientOrbPendingUrl.orEmpty())
            if (clean.isNotBlank()) {
                com.bumptech.glide.Glide.with(this)
                    .asBitmap()
                    .load(clean)
                    .override(40, 60)
                    .into(object : com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                        override fun onResourceReady(
                            resource: android.graphics.Bitmap,
                            transition: com.bumptech.glide.request.transition.Transition<in android.graphics.Bitmap>?
                        ) {
                            if (isFinishing || isDestroyed) return
                            val tint = AmbientColorExtractor.extractCinemaTint(resource)
                            AmbientColorExtractor.animateRadialCinemaOrb(binding.searchAmbientOrb, tint)
                        }

                        override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
                    })
            }
        }
    }

    private fun updateSearchAmbientOrb(url: String?) {
        if (url.isNullOrBlank() || url == ambientOrbPendingUrl) return
        ambientOrbPendingUrl = url
        binding.searchAmbientOrb.removeCallbacks(ambientOrbRunnable)
        binding.searchAmbientOrb.postDelayed(ambientOrbRunnable, 160L)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)
        AmbientColorExtractor.animateRadialCinemaOrb(
            binding.searchAmbientOrb,
            AmbientColorExtractor.DEFAULT_CINEMA_TINT
        )

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearchSubmit.setOnClickListener { triggerSearch(binding.etQuery.text.toString()) }
        binding.btnClearQuery.setOnClickListener {
            clearQueryAndShowHot()
        }
        binding.btnClearHistory.setOnClickListener {
            GlintApp.instance.settings.clearSearchHistory()
            renderHistoryChips()
        }

        binding.etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!suppressSuggestWatcher) {
                    scheduleSuggestions(s?.toString().orEmpty())
                }
            }
        })

        binding.etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                triggerSearch(binding.etQuery.text.toString())
                true
            } else {
                false
            }
        }

        resultAdapter = PosterAdapter(
            isGridMode = true,
            onWorkClick = { work -> startActivity(DetailActivity.createIntent(this, work, false)) },
            onWorkFocused = { work -> updateSearchAmbientOrb(work.pic) },
            matchLabelProvider = { work ->
                val scored = scoredByKey[work.canonicalKey]
                if (scored != null) {
                    val color = when (scored.tier) {
                        MatchTier.EXACT -> getColor(R.color.sy_accent_green)
                        MatchTier.HIGH -> getColor(R.color.sy_text_primary)
                        MatchTier.PARTIAL -> getColor(R.color.sy_text_secondary)
                    }
                    scored.matchLabel to color
                } else {
                    "" to getColor(R.color.sy_text_secondary)
                }
            }
        )
        binding.rvSearchResults.layoutManager = GridLayoutManager(this, 5).apply {
            initialPrefetchItemCount = 10
        }
        binding.rvSearchResults.setHasFixedSize(true)
        binding.rvSearchResults.setItemViewCacheSize(10)
        binding.rvSearchResults.itemAnimator = null
        binding.rvSearchResults.adapter = resultAdapter

        binding.rvKeypad.layoutManager = GridLayoutManager(this, 6).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return when (KEYS.getOrNull(position)) {
                        "空格", "搜索" -> 2
                        else -> 1
                    }
                }
            }
        }
        binding.rvKeypad.setHasFixedSize(true)
        binding.rvKeypad.itemAnimator = null
        binding.rvKeypad.adapter = KeypadAdapter(KEYS) { key ->
            val cur = binding.etQuery.text.toString()
            when (key) {
                "⌫" -> if (cur.isNotEmpty()) binding.etQuery.setText(cur.dropLast(1))
                "空格" -> binding.etQuery.setText("$cur ")
                "清空" -> {
                    clearQueryAndShowHot()
                    return@KeypadAdapter
                }
                "搜索" -> {
                    triggerSearch(cur)
                    return@KeypadAdapter
                }
                else -> binding.etQuery.setText(cur + key)
            }
            binding.etQuery.setSelection(binding.etQuery.text.length)
        }

        fun refreshSearchQr() {
            val consoleUrl = CatVodHost.getAddress(false)
            binding.tvSearchPushUrl.text = consoleUrl
            val qrUrl = runCatching { GlintApp.instance.webServer.consoleUrlWithPairing() }.getOrDefault(consoleUrl)
            binding.ivSearchQr.setImageBitmap(UiUtils.generateQrCode(qrUrl, 200))
        }
        refreshSearchQr()
        lifecycleScope.launch {
            GlintApp.instance.lanAddressVersion.collectLatest { refreshSearchQr() }
        }

        renderHistoryChips()
        loadInitialHotSuggestions()

        // Also listen to live pushed search events only while SearchActivity is foregrounded
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                GlintApp.instance.webServer.pushedSearchEvents.collectLatest { keyword ->
                    setQueryProgrammatically(keyword)
                    triggerSearch(keyword, allowAutoPinyinConvert = false)
                }
            }
        }

        val initialQuery = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        val initialPerson = intent.getBooleanExtra(EXTRA_IS_PERSON, false)
        val initialFromPush = intent.getBooleanExtra(EXTRA_FROM_PUSH, false)
        if (initialQuery.isNotEmpty()) {
            setQueryProgrammatically(initialQuery)
            triggerSearch(
                initialQuery,
                allowAutoPinyinConvert = !initialPerson && !initialFromPush,
                forcePersonMode = initialPerson
            )
        } else {
            // Land initial D-Pad focus on the on-screen A-Z keypad instead of top-left Back button or EditText
            binding.rvKeypad.post {
                if (!isFinishing && !isDestroyed && (currentFocus == null || currentFocus === binding.btnBack || currentFocus === binding.etQuery)) {
                    binding.rvKeypad.getChildAt(0)?.requestFocus()
                }
            }
        }
    }

    private fun clearQueryAndShowHot() {
        searchJob?.cancel()
        suggestJob?.cancel()
        latestSuggestions = emptyList()
        latestSuggestionsQuery = ""
        binding.searchProgress.visibility = View.GONE
        setQueryProgrammatically("")
        renderSuggestionChips("热搜直达", hotSuggestions)
        showHotDiscoverShelf()
    }

    private fun setQueryProgrammatically(text: String) {
        suppressSuggestWatcher = true
        suggestJob?.cancel()
        latestSuggestions = emptyList()
        latestSuggestionsQuery = ""
        binding.etQuery.setText(text)
        binding.etQuery.setSelection(text.length)
        suppressSuggestWatcher = false
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val q = intent?.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        val isPerson = intent?.getBooleanExtra(EXTRA_IS_PERSON, false) ?: false
        val fromPush = intent?.getBooleanExtra(EXTRA_FROM_PUSH, false) ?: false
        if (q.isNotEmpty()) {
            setQueryProgrammatically(q)
            triggerSearch(q, allowAutoPinyinConvert = !isPerson && !fromPush, forcePersonMode = isPerson)
        }
    }

    override fun onResume() {
        super.onResume()
        resultAdapter.refreshWatchedBadgesOnly()
    }

    override fun onDestroy() {
        binding.searchAmbientOrb.removeCallbacks(ambientOrbRunnable)
        super.onDestroy()
    }

    private fun loadInitialHotSuggestions() {
        lifecycleScope.launch {
            val series = DoubanHotService.fetchTrending(StandardCategory.SERIES, 10)
            val movies = DoubanHotService.fetchTrending(StandardCategory.MOVIE, 10)
            val combinedWorks = ArrayList<com.glint.tv.core.model.CanonicalWork>()
            val seen = HashSet<String>()
            val max = maxOf(series.size, movies.size)
            for (i in 0 until max) {
                series.getOrNull(i)?.let { if (seen.add(it.canonicalKey)) combinedWorks.add(it) }
                movies.getOrNull(i)?.let { if (seen.add(it.canonicalKey)) combinedWorks.add(it) }
            }
            hotDiscoverWorks = combinedWorks.take(15)
            hotSuggestions = hotDiscoverWorks.map { it.displayTitle }.take(10)
            if (binding.etQuery.text.isNullOrBlank()) {
                renderSuggestionChips("热搜直达", hotSuggestions)
                showHotDiscoverShelf()
            }
        }
    }

    private fun showHotDiscoverShelf() {
        activeEffectiveQuery = ""
        allScoredResults = emptyList()
        scoredByKey = emptyMap()
        binding.svSearchFilterBar.visibility = View.GONE
        binding.tvResultEyebrow.text = "TRENDING NOW"
        if (hotDiscoverWorks.isNotEmpty()) {
            binding.tvResultStatus.text = "大家都在搜 · 今日高分热播"
            resultAdapter.submitList(hotDiscoverWorks)
            updateSearchAmbientOrb(hotDiscoverWorks.firstOrNull()?.pic)
        } else {
            binding.tvResultStatus.text = "大家都在搜 · 输片名或拼音首字母全网搜"
            resultAdapter.submitList(emptyList())
        }
    }

    private fun scheduleSuggestions(raw: String) {
        suggestJob?.cancel()
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            latestSuggestions = emptyList()
            latestSuggestionsQuery = ""
            renderSuggestionChips("热搜直达", hotSuggestions)
            return
        }
        // Instant 0ms offline pinyin-initials & cached-catalog suggestions BEFORE network debounce!
        val historyExtra = GlintApp.instance.settings.getSearchHistory()
        val offlineInstant = SearchSuggestService.suggestInstantOffline(trimmed, historyExtra)
        latestSuggestions = offlineInstant
        latestSuggestionsQuery = trimmed
        if (offlineInstant.isNotEmpty()) {
            val label = if (SearchSuggestService.isPureAsciiPinyin(trimmed)) "拼音联想" else "相关片名"
            renderSuggestionChips(label, offlineInstant)
        }
        suggestJob = lifecycleScope.launch {
            delay(180L)
            val online = SearchSuggestService.suggest(trimmed)
            val merged = LinkedHashSet<String>(offlineInstant.size + online.size)
            merged.addAll(offlineInstant)
            merged.addAll(online)
            val list = merged.take(10)
            latestSuggestions = list
            latestSuggestionsQuery = trimmed
            if (list.isNotEmpty()) {
                val label = if (SearchSuggestService.isPureAsciiPinyin(trimmed)) {
                    "拼音联想"
                } else {
                    "相关片名"
                }
                renderSuggestionChips(label, list)
            } else if (SearchSuggestService.isPureAsciiPinyin(trimmed)) {
                renderSuggestionChips("拼音联想", emptyList())
            }
        }
    }

    private fun renderSuggestionChips(label: String, suggestions: List<String>) {
        binding.tvSuggestLabel.text = label
        UiUtils.rebuildPillsPreservingFocus(binding.llSuggestChips) {
            if (suggestions.isEmpty()) {
                val hint = TextView(this).apply {
                    text = "继续输入更多拼音字母获取中文片名候选，或直接点「搜索」"
                    setTextColor(getColor(R.color.sy_text_muted))
                    textSize = 12f
                }
                binding.llSuggestChips.addView(hint)
                return@rebuildPillsPreservingFocus
            }
            for (word in suggestions) {
                val pill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = word
                    textSize = 12.5f
                    setPadding(
                        UiUtils.dp(this@SearchActivity, 13),
                        UiUtils.dp(this@SearchActivity, 5),
                        UiUtils.dp(this@SearchActivity, 13),
                        UiUtils.dp(this@SearchActivity, 5)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = UiUtils.dp(this@SearchActivity, 8)
                    }
                    setOnClickListener {
                        setQueryProgrammatically(word)
                        triggerSearch(word, allowAutoPinyinConvert = false)
                    }
                }
                binding.llSuggestChips.addView(pill)
            }
            val currentRaw = binding.etQuery.text?.toString()?.trim().orEmpty()
            if (SearchSuggestService.isPureAsciiPinyin(currentRaw)) {
                val rawPill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = "原词: $currentRaw"
                    textSize = 12f
                    setPadding(
                        UiUtils.dp(this@SearchActivity, 12),
                        UiUtils.dp(this@SearchActivity, 5),
                        UiUtils.dp(this@SearchActivity, 12),
                        UiUtils.dp(this@SearchActivity, 5)
                    )
                    setOnClickListener {
                        triggerSearch(currentRaw, allowAutoPinyinConvert = false)
                    }
                }
                binding.llSuggestChips.addView(rawPill)
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etQuery.windowToken, 0)
        binding.etQuery.clearFocus()
    }

    private fun triggerSearch(
        raw: String,
        allowAutoPinyinConvert: Boolean = true,
        forcePersonMode: Boolean = false
    ) {
        val rawQuery = raw.trim()
        if (rawQuery.isEmpty()) return
        hideKeyboard()

        searchJob?.cancel()
        allScoredResults = emptyList()
        scoredByKey = emptyMap()
        precisionModeOnly = true
        activeTypeFilter = "全部"
        isPersonSearchMode = forcePersonMode
        binding.svSearchFilterBar.visibility = View.GONE
        binding.tvResultEyebrow.text = "SEARCH RESULTS"
        resultAdapter.submitList(emptyList())
        binding.searchProgress.visibility = View.VISIBLE

        searchJob = lifecycleScope.launch {
            var effectiveQuery = rawQuery
            var convertedNote = ""

            if (allowAutoPinyinConvert && SearchSuggestService.isPureAsciiPinyin(rawQuery)) {
                binding.tvResultStatus.text = "正在将「$rawQuery」智能识别为中文片名..."
                val cachedForSame = if (latestSuggestionsQuery.equals(rawQuery, ignoreCase = true)) {
                    latestSuggestions
                } else {
                    emptyList()
                }
                val suggestions = cachedForSame.ifEmpty { SearchSuggestService.suggest(rawQuery) }
                latestSuggestions = suggestions
                latestSuggestionsQuery = rawQuery
                if (suggestions.isNotEmpty()) {
                    renderSuggestionChips("拼音联想", suggestions)
                    effectiveQuery = suggestions.first()
                    convertedNote = "（已由「$rawQuery」智能转中文）"
                }
            }

            activeEffectiveQuery = effectiveQuery
            activeConvertedNote = convertedNote
            GlintApp.instance.settings.addSearchHistory(effectiveQuery)
            renderHistoryChips()
            binding.tvResultStatus.text = if (isPersonSearchMode) {
                "正在检索影人「$effectiveQuery」的全部代表作品..."
            } else {
                "正在并发搜索「$effectiveQuery」$convertedNote..."
            }

            // Concurrently query Douban full-library subject/person index + all enabled direct-play spiders!
            var latestSpiderWorks = emptyList<CanonicalWork>()
            var latestDoubanWorks = emptyList<CanonicalWork>()

            fun mergeAndApply() {
                val mergedMap = LinkedHashMap<String, CanonicalWork>()
                for (w in latestSpiderWorks) {
                    val enriched = if (w.rating <= 0.1f || w.duration.isBlank()) {
                        DoubanHotService.applyMeta(w, DoubanHotService.getCachedMeta(w.displayTitle))
                    } else w
                    mergedMap[enriched.canonicalKey] = enriched
                }
                for (dw in latestDoubanWorks) {
                    val existing = mergedMap[dw.canonicalKey]
                    if (existing != null) {
                        mergedMap[dw.canonicalKey] = existing.copy(
                            rating = if (existing.rating > 0.1f) existing.rating else dw.rating,
                            year = existing.year.ifBlank { dw.year },
                            area = existing.area.ifBlank { dw.area },
                            genre = existing.genre.ifBlank { dw.genre },
                            duration = existing.duration.ifBlank { dw.duration },
                            director = com.glint.tv.core.config.PanFilter.preferCleanChineseText(existing.director, dw.director),
                            cast = com.glint.tv.core.config.PanFilter.preferCleanChineseText(existing.cast, dw.cast),
                            pic = existing.pic.ifBlank { dw.pic }
                        )
                    } else {
                        mergedMap[dw.canonicalKey] = dw
                    }
                }
                val qLow = effectiveQuery.lowercase()
                val personHitCount = latestDoubanWorks.count {
                    it.director.lowercase().contains(qLow) || it.cast.lowercase().contains(qLow)
                }
                if (personHitCount >= 3) {
                    isPersonSearchMode = true
                }
                applyScoredSearchResults(effectiveQuery, mergedMap.values.toList())
            }

            val doubanJob = launch(Dispatchers.IO) {
                val dWorks = DoubanHotService.searchSubjects(effectiveQuery, count = 24)
                if (dWorks.isNotEmpty()) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        if (isActive && !isFinishing && !isDestroyed) {
                            latestDoubanWorks = dWorks
                            mergeAndApply()
                        }
                    }
                }
            }

            GlintApp.instance.catalogService.searchStream(effectiveQuery).collectLatest { works ->
                latestSpiderWorks = works
                mergeAndApply()
            }
            doubanJob.join()
            binding.searchProgress.visibility = View.GONE
            if (allScoredResults.isEmpty()) {
                binding.svSearchFilterBar.visibility = View.GONE
                binding.tvResultStatus.text = "未找到「$effectiveQuery」的高匹配直连结果，可点击上方候选词或更换关键词"
            } else {
                // Enrich top 8 scored matches with live Douban rating/country/genre/duration & drop unreleased trailers
                val mutable = allScoredResults.map { it.work }.toMutableList()
                val unreleasedKeys = HashSet<String>()
                var changed = false
                for (idx in 0 until mutable.size.coerceAtMost(8)) {
                    val item = mutable[idx]
                    if (item.rating <= 0.1f || item.duration.isBlank()) {
                        val meta = DoubanHotService.lookupMetadata(item.displayTitle)
                        if (meta != null) {
                            if (meta.isUnreleased) {
                                unreleasedKeys.add(item.canonicalKey)
                                changed = true
                            } else if (meta.rating > 0.1f || meta.area.isNotBlank() || meta.duration.isNotBlank()) {
                                mutable[idx] = DoubanHotService.applyMeta(item, meta)
                                changed = true
                            }
                        }
                    }
                }
                if (changed) {
                    val cleaned = if (unreleasedKeys.isEmpty()) mutable else mutable.filterNot { it.canonicalKey in unreleasedKeys }
                    applyScoredSearchResults(effectiveQuery, cleaned)
                }
            }
        }
    }

    private fun applyScoredSearchResults(query: String, works: List<CanonicalWork>) {
        allScoredResults = SearchRelevanceEngine.scoreAndRank(query, works, isPersonQuery = isPersonSearchMode)
        scoredByKey = allScoredResults.associateBy { it.work.canonicalKey }
        renderFilteredSearchResults()
    }

    private fun renderFilteredSearchResults() {
        val exactOrHigh = allScoredResults.filter { it.tier != MatchTier.PARTIAL && !it.isShortDramaClone }
        val hasPrecisionHits = exactOrHigh.isNotEmpty()
        val effectivePrecision = precisionModeOnly && hasPrecisionHits

        val modeBase = if (effectivePrecision) exactOrHigh else allScoredResults
        val finalList = if (activeTypeFilter == "全部") {
            modeBase
        } else {
            modeBase.filter { classifyResultType(it.work) == activeTypeFilter }.ifEmpty { modeBase }
        }

        resultAdapter.submitList(finalList.map { it.work })
        finalList.firstOrNull()?.work?.pic?.let { updateSearchAmbientOrb(it) }

        // Render Precision / All / Category filter pills
        if (allScoredResults.isNotEmpty()) {
            binding.svSearchFilterBar.visibility = View.VISIBLE
            UiUtils.rebuildPillsPreservingFocus(binding.llSearchFilterPills) {
                if (hasPrecisionHits) {
                    binding.llSearchFilterPills.addView(
                        createFilterPill("精准匹配 (${exactOrHigh.size})", effectivePrecision) {
                            precisionModeOnly = true
                            activeTypeFilter = "全部"
                            renderFilteredSearchResults()
                        }
                    )
                }
                binding.llSearchFilterPills.addView(
                    createFilterPill("全部相关 (${allScoredResults.size})", !effectivePrecision) {
                        precisionModeOnly = false
                        activeTypeFilter = "全部"
                        renderFilteredSearchResults()
                    }
                )

                val typeGroups = modeBase.groupingBy { classifyResultType(it.work) }.eachCount()
                    .filter { it.key.isNotEmpty() }
                if (typeGroups.size >= 2) {
                    for ((typeLabel, count) in typeGroups.entries.sortedByDescending { it.value }) {
                        binding.llSearchFilterPills.addView(
                            createFilterPill("$typeLabel ($count)", activeTypeFilter == typeLabel) {
                                activeTypeFilter = if (activeTypeFilter == typeLabel) "全部" else typeLabel
                                renderFilteredSearchResults()
                            }
                        )
                    }
                }
            }
        } else {
            binding.svSearchFilterBar.visibility = View.GONE
        }

        // Concise human-friendly summary explaining precision filtering
        val totalSrc = finalList.sumOf { it.work.totalSources }
        val hiddenNoise = (allScoredResults.size - exactOrHigh.size).coerceAtLeast(0)
        binding.tvResultStatus.text = when {
            allScoredResults.isEmpty() -> "正在等待更多源响应..."
            isPersonSearchMode ->
                "影人「$activeEffectiveQuery」共找到 ${finalList.size} 部作品（点击任意影片自动全仓寻源播放）"
            effectivePrecision && hiddenNoise > 0 ->
                "「$activeEffectiveQuery」精准命中 ${finalList.size} 部（汇聚 $totalSrc 条直连源 · 已过滤 $hiddenNoise 条衍生/低相关）$activeConvertedNote"
            else ->
                "「$activeEffectiveQuery」共匹配 ${finalList.size} 部作品（汇聚 $totalSrc 条直连源）$activeConvertedNote"
        }
    }

    private fun classifyResultType(work: CanonicalWork): String {
        val g = work.genre
        return when {
            g.contains("短剧") || g.contains("爽剧") || g.contains("穿越") || work.categoryHint == StandardCategory.SHORT_DRAMA -> "短剧"
            g.contains("动漫") || g.contains("动画") || work.categoryHint == StandardCategory.ANIME -> "动漫"
            g.contains("综艺") || g.contains("真人秀") || work.categoryHint == StandardCategory.VARIETY -> "综艺"
            g.contains("纪录") -> "纪录片"
            work.categoryHint == StandardCategory.MOVIE -> "电影"
            work.categoryHint == StandardCategory.SERIES -> "剧集"
            g.contains("电影") || g.endsWith("片") -> "电影"
            g.contains("剧") && !g.contains("剧情") && !g.contains("喜剧") && !g.contains("悲剧") -> "剧集"
            else -> ""
        }
    }

    private fun createFilterPill(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(this, null, 0, R.style.Glint_PillButton).apply {
            text = label
            textSize = 12f
            isSelected = selected
            setPadding(
                UiUtils.dp(this@SearchActivity, 13),
                UiUtils.dp(this@SearchActivity, 5),
                UiUtils.dp(this@SearchActivity, 13),
                UiUtils.dp(this@SearchActivity, 5)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = UiUtils.dp(this@SearchActivity, 7)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun renderHistoryChips() {
        UiUtils.rebuildPillsPreservingFocus(binding.llHistoryChips) {
            val list = GlintApp.instance.settings.getSearchHistory()
            if (list.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "暂无搜索历史"
                    setTextColor(getColor(R.color.sy_text_muted))
                    textSize = 12f
                }
                binding.llHistoryChips.addView(empty)
                return@rebuildPillsPreservingFocus
            }
            // Compact 2-column paired recent-search chips so all 6 fit above the fold without bottom clipping
            val pairs = list.take(6).chunked(2)
            for (pair in pairs) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = UiUtils.dp(this@SearchActivity, 5)
                    }
                }
                pair.forEachIndexed { colIdx, q ->
                    val pill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                        text = q
                        textSize = 11.5f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_clock_mini, 0, 0, 0)
                        compoundDrawablePadding = UiUtils.dp(this@SearchActivity, 5)
                        setPadding(
                            UiUtils.dp(this@SearchActivity, 9),
                            UiUtils.dp(this@SearchActivity, 5),
                            UiUtils.dp(this@SearchActivity, 8),
                            UiUtils.dp(this@SearchActivity, 5)
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f
                        ).apply {
                            if (colIdx == 0 && pair.size > 1) {
                                marginEnd = UiUtils.dp(this@SearchActivity, 5)
                            }
                        }
                        if (colIdx == 1 || pair.size == 1) {
                            nextFocusRightId = R.id.rvSearchResults
                        }
                        setOnClickListener {
                            setQueryProgrammatically(q)
                            triggerSearch(q, allowAutoPinyinConvert = false)
                        }
                        setOnLongClickListener {
                            GlintApp.instance.settings.removeSearchHistory(q)
                            android.widget.Toast.makeText(this@SearchActivity, "已删除搜索记录：$q", android.widget.Toast.LENGTH_SHORT).show()
                            renderHistoryChips()
                            true
                        }
                        setOnKeyListener { v, keyCode, event ->
                            if (keyCode == android.view.KeyEvent.KEYCODE_MENU && event.action == android.view.KeyEvent.ACTION_UP) {
                                v.performLongClick()
                                true
                            } else {
                                false
                            }
                        }
                    }
                    row.addView(pill)
                }
                if (pair.size == 1) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
                binding.llHistoryChips.addView(row)
            }
        }
    }

    private class KeypadAdapter(
        private val keys: List<String>,
        private val onTap: (String) -> Unit
    ) : RecyclerView.Adapter<KeypadAdapter.KH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): KH {
            val tv = TextView(parent.context).apply {
                setBackgroundResource(R.drawable.bg_keypad_tile)
                setTextColor(parent.context.getColorStateList(R.color.selector_pill_text))
                gravity = android.view.Gravity.CENTER
                isFocusable = true
                isClickable = true
                isFocusableInTouchMode = false
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(4, UiUtils.dp(parent.context, 6), 4, UiUtils.dp(parent.context, 6))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = UiUtils.dp(parent.context, 2)
                    setMargins(m, m, m, m)
                }
            }
            return KH(tv)
        }

        override fun getItemCount(): Int = keys.size

        override fun onBindViewHolder(holder: KH, position: Int) {
            val k = keys[position]
            holder.tv.text = k
            holder.tv.isSelected = (k == "搜索")
            holder.tv.nextFocusRightId = if ((position < 36 && position % 6 == 5) || k == "搜索") {
                R.id.rvSearchResults
            } else {
                View.NO_ID
            }
            holder.tv.setOnClickListener { onTap(k) }
        }

        class KH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    }
}
