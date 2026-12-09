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
        private val SORTS = listOf("热门最新", "高分优先", "最新优先", "多源优先")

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
    private var loadJob: Job? = null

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
            }
        )

        val gridManager = GridLayoutManager(requireContext(), 6)
        binding.rvCategoryGrid.layoutManager = gridManager
        binding.rvCategoryGrid.adapter = adapter
        binding.rvCategoryGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoading) return
                val lastVisible = gridManager.findLastVisibleItemPosition()
                if (lastVisible >= adapter.itemCount - 12) {
                    loadPage(reset = false)
                }
            }
        })

        binding.btnToggleFilters.setOnClickListener {
            val showing = binding.filterPanel.visibility == View.VISIBLE
            binding.filterPanel.visibility = if (showing) View.GONE else View.VISIBLE
            binding.btnToggleFilters.text = if (showing) "筛选 ▾" else "收起筛选 ▴"
        }

        buildFilterRows()
        updateHeaderText()
        loadPage(reset = true)
    }

    private fun buildFilterRows() {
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
        container.removeAllViews()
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

    private fun updateHeaderText() {
        val extras = listOfNotNull(
            selectedArea.takeIf { it != "全部" },
            selectedGenre.takeIf { it != "全部" },
            selectedYear.takeIf { it != "全部" },
            selectedSort.takeIf { it != "热门最新" }
        )
        binding.tvCategoryHeader.text = if (extras.isEmpty()) {
            "${category.label} · 多仓聚合"
        } else {
            "${category.label} · ${extras.joinToString(" / ")}"
        }
    }

    private fun loadPage(reset: Boolean) {
        if (reset) {
            loadJob?.cancel()
            currentPage = 1
        }
        isLoading = true
        if (reset) {
            binding.categoryLoading.visibility = View.VISIBLE
            binding.tvCategoryStatus.text = "正在跨仓聚合「${category.label}」..."
        }

        val pageToFetch = currentPage
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            var emittedAny = false
            GlintApp.instance.catalogService.streamCategoryPage(
                category = category,
                page = pageToFetch,
                area = selectedArea,
                genre = selectedGenre,
                year = selectedYear,
                sort = selectedSort
            ).collectLatest { works ->
                if (!isAdded || _binding == null) return@collectLatest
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
            if (!isAdded || _binding == null) return@launch
            isLoading = false
            if (emittedAny) {
                currentPage = pageToFetch + 1
            } else if (reset) {
                binding.categoryLoading.visibility = View.VISIBLE
                binding.tvCategoryStatus.text = "暂无匹配影片，请尝试切换筛选条件或刷新仓库"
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
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        loadJob?.cancel()
        _binding = null
    }
}
