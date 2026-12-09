package com.glint.tv.ui.history

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.db.FavoriteEntity
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.databinding.ActivityHistoryBinding
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.detail.DetailActivity
import com.glint.tv.ui.player.PlayerActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class HistoryActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_SHOW_FAVORITES = "extra_show_favorites"

        fun createIntent(context: Context, showFavorites: Boolean = false): Intent =
            Intent(context, HistoryActivity::class.java).apply {
                putExtra(EXTRA_SHOW_FAVORITES, showFavorites)
            }
    }

    private lateinit var binding: ActivityHistoryBinding
    private lateinit var historyAdapter: HistoryRowAdapter
    private lateinit var favoriteAdapter: FavoriteRowAdapter

    private var showingFavorites = false
    private var latestHistory: List<WatchHistoryEntity> = emptyList()
    private var latestFavorites: List<FavoriteEntity> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnTabHistory.setOnClickListener { switchMode(false) }
        binding.btnTabFavorites.setOnClickListener { switchMode(true) }
        binding.btnClearAllHistory.setOnClickListener {
            lifecycleScope.launch {
                if (showingFavorites) {
                    GlintApp.instance.database.clearAllFavorites()
                } else {
                    GlintApp.instance.database.clearAllHistory()
                }
            }
        }

        historyAdapter = HistoryRowAdapter(
            onResume = { h ->
                startActivity(
                    PlayerActivity.createResumeIntent(
                        context = this,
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
            },
            onDetail = { h ->
                val work = CanonicalWork(
                    canonicalKey = h.canonicalKey,
                    displayTitle = h.displayTitle,
                    pic = h.pic,
                    year = h.year,
                    area = h.area,
                    variants = emptyList()
                )
                startActivity(DetailActivity.createIntent(this, work, autoPlay = false))
            },
            onDelete = { h ->
                lifecycleScope.launch {
                    GlintApp.instance.database.deleteHistory(h.canonicalKey)
                }
            }
        )

        favoriteAdapter = FavoriteRowAdapter(
            onOpen = { fav ->
                startActivity(DetailActivity.createIntent(this, fav.toCanonicalWork(), autoPlay = false))
            },
            onRemove = { fav ->
                lifecycleScope.launch {
                    GlintApp.instance.database.removeFavorite(fav.canonicalKey)
                }
            }
        )

        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        switchMode(intent.getBooleanExtra(EXTRA_SHOW_FAVORITES, false))

        lifecycleScope.launch {
            GlintApp.instance.database.recentFlow.collectLatest { list ->
                latestHistory = list
                historyAdapter.submit(list)
                binding.btnTabHistory.text = "观看历史 (${list.size})"
                if (!showingFavorites) updateEmptyState()
            }
        }

        lifecycleScope.launch {
            GlintApp.instance.database.favoritesFlow.collectLatest { list ->
                latestFavorites = list
                favoriteAdapter.submit(list)
                binding.btnTabFavorites.text = "我的收藏 (${list.size})"
                if (showingFavorites) updateEmptyState()
            }
        }
    }

    private fun switchMode(showFavs: Boolean) {
        showingFavorites = showFavs
        binding.btnTabHistory.isSelected = !showFavs
        binding.btnTabFavorites.isSelected = showFavs
        binding.rvHistory.adapter = if (showFavs) favoriteAdapter else historyAdapter
        binding.btnClearAllHistory.text = if (showFavs) "清空全部收藏" else "清空全部历史"
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val empty = if (showingFavorites) latestFavorites.isEmpty() else latestHistory.isEmpty()
        binding.tvEmptyHistory.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvEmptyHistory.text = if (showingFavorites) {
            "暂无追剧收藏，在影片详情页点击「☆ 追剧收藏」即可加入这里和首页"
        } else {
            "暂无观看记录，播放任意影片后将自动同步到这里与首页「继续观看」"
        }
    }

    private class HistoryRowAdapter(
        private val onResume: (WatchHistoryEntity) -> Unit,
        private val onDetail: (WatchHistoryEntity) -> Unit,
        private val onDelete: (WatchHistoryEntity) -> Unit
    ) : RecyclerView.Adapter<HistoryRowAdapter.VH>() {

        private val items = ArrayList<WatchHistoryEntity>()

        fun submit(list: List<WatchHistoryEntity>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val h = items[position]
            holder.tvTitle.text = h.displayTitle
            val ep = buildString {
                if (h.seasonLabel.isNotBlank()) append("${h.seasonLabel} · ")
                append(UiUtils.formatEpisodeLabel(h.episodeName, h.episodeIndex))
                if (h.positionMs > 0) {
                    append(" · 观看到 ${UiUtils.formatDuration(h.positionMs)}")
                    if (h.durationMs > 0) append(" / ${UiUtils.formatDuration(h.durationMs)} (${h.progressPercent}%)")
                }
            }
            holder.tvProgressMeta.text = ep
            holder.tvSourceMeta.text = "上次播放源：[${h.repoTag}] ${h.siteName} · ${h.flagName}"
            UiUtils.loadPoster(holder.ivPoster, h.pic)
            holder.btnResume.text = "▶ 继续播放"
            holder.btnResume.setOnClickListener { onResume(h) }
            holder.btnOpenDetail.visibility = View.VISIBLE
            holder.btnOpenDetail.setOnClickListener { onDetail(h) }
            holder.btnDelete.text = "删除"
            holder.btnDelete.setOnClickListener { onDelete(h) }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivPoster: ImageView = v.findViewById(R.id.ivPoster)
            val tvTitle: TextView = v.findViewById(R.id.tvTitle)
            val tvProgressMeta: TextView = v.findViewById(R.id.tvProgressMeta)
            val tvSourceMeta: TextView = v.findViewById(R.id.tvSourceMeta)
            val btnResume: TextView = v.findViewById(R.id.btnResume)
            val btnOpenDetail: TextView = v.findViewById(R.id.btnOpenDetail)
            val btnDelete: TextView = v.findViewById(R.id.btnDelete)
        }
    }

    private class FavoriteRowAdapter(
        private val onOpen: (FavoriteEntity) -> Unit,
        private val onRemove: (FavoriteEntity) -> Unit
    ) : RecyclerView.Adapter<HistoryRowAdapter.VH>() {

        private val items = ArrayList<FavoriteEntity>()

        fun submit(list: List<FavoriteEntity>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryRowAdapter.VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history_row, parent, false)
            return HistoryRowAdapter.VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: HistoryRowAdapter.VH, position: Int) {
            val fav = items[position]
            holder.tvTitle.text = fav.displayTitle
            val meta = listOfNotNull(
                if (fav.rating > 0.1f) String.format("★ %.1f", fav.rating) else null,
                fav.year.takeIf { it.isNotBlank() },
                fav.area.takeIf { it.isNotBlank() },
                fav.language.takeIf { it.isNotBlank() },
                fav.genre.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            holder.tvProgressMeta.text = meta.ifBlank { "已加入追剧收藏" }
            holder.tvSourceMeta.text = fav.remarks.ifBlank { "点击进入详情页自动匹配最新直连源" }
            UiUtils.loadPoster(holder.ivPoster, fav.pic)
            holder.btnResume.text = "进入详情"
            holder.btnResume.setOnClickListener { onOpen(fav) }
            holder.btnOpenDetail.visibility = View.GONE
            holder.btnDelete.text = "取消收藏"
            holder.btnDelete.setOnClickListener { onRemove(fav) }
        }
    }
}
