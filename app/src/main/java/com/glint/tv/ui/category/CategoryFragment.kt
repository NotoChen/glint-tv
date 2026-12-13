package com.glint.tv.ui.category

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.databinding.FragmentCategoryBinding
import com.glint.tv.ui.MainActivity
import com.glint.tv.ui.common.PosterAdapter
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.detail.DetailActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class CategoryFragment : Fragment() {

    companion object {
        private const val ARG_CATEGORY = "arg_category"
        private val AREAS = listOf("全部", "大陆", "香港", "台湾", "美国", "日本", "韩国", "英国")
        private val YEARS = listOf("全部", "2026", "2025", "2024", "2023", "2022", "2021", "2020")
        private val SORTS = listOf("热门最新", "今年必看", "最新优先", "高分经典", "直连片库")

        private fun genresFor(cat: StandardCategory): List<String> = when (cat) {
            StandardCategory.ANIME -> listOf("全部", "动画", "奇幻", "冒险", "科幻", "喜剧", "动作", "悬疑")
            StandardCategory.VARIETY -> listOf("全部", "真人秀", "脱口秀", "音乐", "喜剧", "歌舞")
            StandardCategory.SHORT_DRAMA -> listOf("全部", "都市", "古装", "悬疑", "喜剧", "爱情", "奇幻")
            else -> listOf("全部", "剧情", "喜剧", "动作", "科幻", "悬疑", "惊悚", "犯罪", "爱情", "古装", "奇幻", "战争")
        }

        fun newInstance(category: StandardCategory): CategoryFragment = CategoryFragment().apply {
            arguments = Bundle().apply { putString(ARG_CATEGORY, category.key) }
        }
    }

    private var _binding: FragmentCategoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var category: StandardCategory
    private lateinit var adapter: PosterAdapter

    private var selectedArea = "全部"
    private var selectedGenre = "全部"
    private var selectedYear = "全部"
    private var selectedSort = "热门最新"
    private var currentPage = 1
    private var isLoading = false
    private var isExhausted = false
    private var loadJob: Job? = null
    private var loadSeq = 0L

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCategoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        category = StandardCategory.fromKey(arguments?.getString(ARG_CATEGORY))

        adapter = PosterAdapter(
            isGridMode = true,
            onWorkClick = { work -> startActivity(DetailActivity.createIntent(requireContext(), work, false)) },
            onWorkFocused = { work ->
                (activity as? MainActivity)?.updateAmbientBackdrop(work.pic)
                updateFocusPreview(work)
                // Focus-driven seamless pagination so D-Pad users never stall at page bottom
                if (!isLoading && !isExhausted) {
                    val idx = adapter.indexOfKey(work.canonicalKey)
                    if (idx >= 0 && idx >= adapter.itemCount - 12) {
                        loadPage(reset = false)
                    }
                }
            }
        )

        val gridManager = GridLayoutManager(requireContext(), 6).apply {
            initialPrefetchItemCount = 12
        }
        binding.rvCategoryGrid.layoutManager = gridManager
        binding.rvCategoryGrid.setHasFixedSize(true)
        binding.rvCategoryGrid.setItemViewCacheSize(8)
        binding.rvCategoryGrid.itemAnimator = null
        binding.rvCategoryGrid.adapter = adapter
        binding.rvCategoryGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoading || isExhausted) return
                val lastVisible = gridManager.findLastVisibleItemPosition()
                if (lastVisible >= adapter.itemCount - 12) {
                    loadPage(reset = false)
                }
            }
        })

        binding.btnToggleFilters.setOnClickListener {
            val showing = binding.filterPanel.visibility == View.VISIBLE
            binding.filterPanel.visibility = if (showing) View.GONE else View.VISIBLE
            updateHeaderText()
        }

        buildFilterRows()
        updateHeaderText()
        loadPage(reset = true)
    }

    private fun buildFilterRows() {
        // Inline quick-sort strip right in header bar
        val activeSortIdx = SORTS.indexOf(selectedSort).takeIf { it >= 0 }
        UiUtils.rebuildPillsPreservingFocus(binding.llQuickSortPills, preferredIndex = activeSortIdx) {
            for (opt in SORTS) {
                val pill = TextView(requireContext(), null, 0, R.style.Glint_PillButton).apply {
                    text = opt
                    textSize = 12f
                    isSelected = (opt == selectedSort)
                    setPadding(
                        UiUtils.dp(requireContext(), 13),
                        UiUtils.dp(requireContext(), 5),
                        UiUtils.dp(requireContext(), 13),
                        UiUtils.dp(requireContext(), 5)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = UiUtils.dp(requireContext(), 7)
                    }
                    setOnClickListener {
                        if (selectedSort != opt) {
                            selectedSort = opt
                            buildFilterRows()
                            updateHeaderText()
                            loadPage(reset = true)
                        }
                    }
                }
                binding.llQuickSortPills.addView(pill)
            }
        }

        populatePills(binding.llAreaPills, "地区：", AREAS, selectedArea) {
            selectedArea = it
            buildFilterRows()
            updateHeaderText()
            loadPage(reset = true)
        }
        populatePills(binding.llGenrePills, "题材：", genresFor(category), selectedGenre) {
            selectedGenre = it
            buildFilterRows()
            updateHeaderText()
            loadPage(reset = true)
        }
        populatePills(binding.llYearPills, "年份：", YEARS, selectedYear) {
            selectedYear = it
            buildFilterRows()
            updateHeaderText()
            loadPage(reset = true)
        }
        populatePills(binding.llSortPills, "排序：", SORTS, selectedSort) {
            selectedSort = it
            buildFilterRows()
            updateHeaderText()
            loadPage(reset = true)
        }
    }

    private fun populatePills(
        container: LinearLayout,
        prefix: String,
        options: List<String>,
        active: String,
        onSelect: (String) -> Unit
    ) {
        val activeChildIdx = options.indexOf(active).let { if (it >= 0) it + 1 else null }
        UiUtils.rebuildPillsPreservingFocus(container, preferredIndex = activeChildIdx) {
            val label = TextView(requireContext()).apply {
                text = prefix
                setTextColor(requireContext().getColor(R.color.sy_text_secondary))
                textSize = 13f
                setPadding(0, 0, UiUtils.dp(requireContext(), 8), 0)
            }
            container.addView(label)

            for (opt in options) {
                val pill = TextView(requireContext(), null, 0, R.style.Glint_PillButton).apply {
                    text = opt
                    textSize = 12f
                    isSelected = (opt == active)
                    setPadding(
                        UiUtils.dp(requireContext(), 13),
                        UiUtils.dp(requireContext(), 6),
                        UiUtils.dp(requireContext(), 13),
                        UiUtils.dp(requireContext(), 6)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = UiUtils.dp(requireContext(), 7)
                    }
                    setOnClickListener { onSelect(opt) }
                }
                container.addView(pill)
            }
        }
    }

    private fun updateHeaderText() {
        val activeFilterCount = listOf(selectedArea, selectedGenre, selectedYear).count { it != "全部" }
        val extras = listOfNotNull(
            selectedArea.takeIf { it != "全部" },
            selectedGenre.takeIf { it != "全部" },
            selectedYear.takeIf { it != "全部" }
        )
        binding.tvCategoryHeader.text = if (extras.isEmpty()) {
            category.label
        } else {
            "${category.label} · ${extras.joinToString(" / ")}"
        }
        val isExpanded = binding.filterPanel.visibility == View.VISIBLE
        binding.btnToggleFilters.isSelected = activeFilterCount > 0
        binding.btnToggleFilters.text = when {
            isExpanded -> "收起筛选 ▴"
            activeFilterCount > 0 -> "筛选 ($activeFilterCount) ▾"
            else -> "筛选 ▾"
        }
    }

    fun closeFiltersIfOpen(): Boolean {
        val b = _binding ?: return false
        if (b.filterPanel.visibility == View.VISIBLE) {
            b.filterPanel.visibility = View.GONE
            updateHeaderText()
            UiUtils.requestTvFocus(b.btnToggleFilters)
            return true
        }
        return false
    }

    fun scrollToTopIfScrolled(): Boolean {
        val b = _binding ?: return false
        val gm = b.rvCategoryGrid.layoutManager as? GridLayoutManager ?: return false
        val firstVisible = gm.findFirstVisibleItemPosition()
        if (firstVisible > 0 || b.rvCategoryGrid.computeVerticalScrollOffset() > 80) {
            b.rvCategoryGrid.scrollToPosition(0)
            b.rvCategoryGrid.post {
                val topHolder = b.rvCategoryGrid.findViewHolderForAdapterPosition(0)
                if (topHolder != null) {
                    UiUtils.requestTvFocus(topHolder.itemView)
                } else {
                    UiUtils.requestTvFocus(b.btnToggleFilters)
                }
            }
            return true
        }
        return false
    }

    private fun loadPage(reset: Boolean) {
        if (reset) {
            loadJob?.cancel()
            currentPage = 1
            isExhausted = false
            binding.rvCategoryGrid.scrollToPosition(0)
        } else if (isLoading || isExhausted) {
            return
        }
        val mySeq = ++loadSeq
        isLoading = true
        if (reset) {
            binding.categoryLoading.visibility = View.VISIBLE
            binding.pbCategoryLoading.visibility = View.VISIBLE
            binding.tvCategoryStatus.text = "正在跨仓聚合「${category.label}」..."
        }

        val pageToFetch = currentPage
        val countBeforePage = adapter.itemCount
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            var emittedAny = false
            try {
                GlintApp.instance.catalogService.streamCategoryPage(
                    category = category,
                    page = pageToFetch,
                    area = selectedArea,
                    genre = selectedGenre,
                    year = selectedYear,
                    sort = selectedSort
                ).collectLatest { works ->
                    if (!isAdded || _binding == null || mySeq != loadSeq) return@collectLatest
                    if (works.isNotEmpty()) {
                        emittedAny = true
                        binding.categoryLoading.visibility = View.GONE
                        if (reset) {
                            adapter.submitList(works)
                            updateFocusPreview(works.first())
                        } else {
                            // Stream emits progressively accumulated page items; appendItems deduplicates cleanly
                            adapter.appendItems(works)
                        }
                    }
                }
            } finally {
                if (mySeq == loadSeq) {
                    isLoading = false
                }
            }
            if (!isAdded || _binding == null || mySeq != loadSeq) return@launch
            if (emittedAny && (reset || adapter.itemCount > countBeforePage)) {
                currentPage = pageToFetch + 1
            } else if (reset) {
                adapter.submitList(emptyList())
                binding.categoryLoading.visibility = View.VISIBLE
                binding.pbCategoryLoading.visibility = View.GONE
                binding.tvCategoryStatus.text = "暂无匹配影片，请尝试切换筛选条件或刷新仓库"
                isExhausted = true
            } else {
                isExhausted = true
            }
        }
    }

    private fun updateFocusPreview(work: com.glint.tv.core.model.CanonicalWork) {
        if (!isAdded || _binding == null) return
        val parts = listOfNotNull(
            work.displayTitle.takeIf { it.isNotBlank() },
            work.ratingText.takeIf { it.isNotBlank() },
            work.year.takeIf { it.isNotBlank() },
            work.area.takeIf { it.isNotBlank() },
            work.effectiveLanguage.takeIf { it.isNotBlank() },
            work.shortDuration.takeIf { it.isNotBlank() },
            work.genre.takeIf { it.isNotBlank() },
            work.remarks.takeIf { it.isNotBlank() },
            work.cast.takeIf { it.isNotBlank() }?.let { "主演：$it" },
            work.synopsis.takeIf { it.isNotBlank() }?.take(60)
        )
        if (parts.isNotEmpty()) {
            binding.tvFocusPreviewStrip.visibility = View.VISIBLE
            binding.tvFocusPreviewStrip.text = parts.joinToString("  ·  ")
        }
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) adapter.refreshWatchedBadgesOnly()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        loadJob?.cancel()
        _binding = null
    }
}
