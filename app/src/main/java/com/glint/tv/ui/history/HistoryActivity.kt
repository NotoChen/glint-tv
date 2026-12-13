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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.db.FavoriteEntity
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.databinding.ActivityHistoryBinding
import com.glint.tv.ui.common.AmbientColorExtractor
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
                            AmbientColorExtractor.animateRadialCinemaOrb(binding.historyAmbientOrb, tint)
                        }

                        override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
                    })
            }
        }
    }

    private fun updateHistoryAmbientOrb(url: String?) {
        if (url.isNullOrBlank() || url == ambientOrbPendingUrl) return
        ambientOrbPendingUrl = url
        binding.historyAmbientOrb.removeCallbacks(ambientOrbRunnable)
        binding.historyAmbientOrb.postDelayed(ambientOrbRunnable, 160L)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)
        AmbientColorExtractor.animateRadialCinemaOrb(
            binding.historyAmbientOrb,
            AmbientColorExtractor.DEFAULT_CINEMA_TINT
        )

        binding.btnBack.setOnClickListener { finish() }
        binding.btnTabHistory.setOnClickListener { switchMode(false) }
        binding.btnTabFavorites.setOnClickListener { switchMode(true) }
        binding.btnClearAllHistory.setOnClickListener {
            val emptyNow = if (showingFavorites) latestFavorites.isEmpty() else latestHistory.isEmpty()
            if (emptyNow) {
                android.widget.Toast.makeText(
                    this,
                    if (showingFavorites) "追剧收藏列表已经是空的" else "观看历史列表已经是空的",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val title = if (showingFavorites) "清空全部追剧收藏？" else "清空全部观看历史？"
            UiUtils.showGlassConfirmDialog(
                activity = this,
                title = title,
                message = "此操作不可撤销，确认继续？",
                confirmLabel = "确认清空"
            ) {
                lifecycleScope.launch {
                    if (showingFavorites) {
                        GlintApp.instance.database.clearAllFavorites()
                    } else {
                        GlintApp.instance.database.clearAllHistory()
                    }
                }
            }
        }
        val initialShowFavs = intent.getBooleanExtra(EXTRA_SHOW_FAVORITES, false)
        val initialFocusTab = if (initialShowFavs) binding.btnTabFavorites else binding.btnTabHistory
        initialFocusTab.post {
            if (!isFinishing && !isDestroyed && (currentFocus == null || currentFocus === binding.btnBack)) {
                UiUtils.requestTvFocus(initialFocusTab)
            }
        }

        historyAdapter = HistoryRowAdapter(
            onResume = { h ->
                val hasValidSite = h.siteKey.isNotBlank() && GlintApp.instance.repoManager.getSite(h.siteKey) != null
                if (!hasValidSite) {
                    val work = CanonicalWork(
                        canonicalKey = h.canonicalKey,
                        displayTitle = h.displayTitle,
                        pic = h.pic,
                        year = h.year,
                        area = h.area,
                        variants = emptyList()
                    )
                    startActivity(DetailActivity.createIntent(this, work, autoPlay = true))
                } else {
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
                }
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
            onDelete = { h, adapterPos ->
                lifecycleScope.launch {
                    GlintApp.instance.database.deleteHistory(h.canonicalKey)
                    restoreFocusAfterDelete(adapterPos, isFavTab = false)
                }
            },
            onFocused = { h -> updateHistoryAmbientOrb(h.pic) }
        )

        favoriteAdapter = FavoriteRowAdapter(
            onOpen = { fav ->
                startActivity(DetailActivity.createIntent(this, fav.toCanonicalWork(), autoPlay = false))
            },
            onRemove = { fav, adapterPos ->
                lifecycleScope.launch {
                    GlintApp.instance.database.removeFavorite(fav.canonicalKey)
                    restoreFocusAfterDelete(adapterPos, isFavTab = true)
                }
            },
            onFocused = { fav -> updateHistoryAmbientOrb(fav.pic) }
        )

        binding.rvHistory.layoutManager = GridLayoutManager(this, 2)
        binding.rvHistory.setHasFixedSize(true)
        binding.rvHistory.itemAnimator = null
        switchMode(intent.getBooleanExtra(EXTRA_SHOW_FAVORITES, false))

        lifecycleScope.launch {
            GlintApp.instance.database.recentFlow.collectLatest { list ->
                latestHistory = list
                historyAdapter.submit(list)
                binding.btnTabHistory.text = "观看历史 (${list.size})"
                if (!showingFavorites) {
                    updateEmptyState()
                    list.firstOrNull()?.pic?.let { updateHistoryAmbientOrb(it) }
                }
            }
        }

        lifecycleScope.launch {
            GlintApp.instance.database.favoritesFlow.collectLatest { list ->
                latestFavorites = list
                favoriteAdapter.submit(list)
                binding.btnTabFavorites.text = "我的收藏 (${list.size})"
                if (showingFavorites) {
                    updateEmptyState()
                    list.firstOrNull()?.pic?.let { updateHistoryAmbientOrb(it) }
                }
            }
        }

        lifecycleScope.launch {
            GlintApp.instance.database.favoriteUpdatesFlow.collectLatest { alerts ->
                favoriteAdapter.updateAlerts(alerts)
            }
        }
    }

    private fun restoreFocusAfterDelete(deletedPos: Int, isFavTab: Boolean) {
        binding.rvHistory.post {
            if (isFinishing || isDestroyed) return@post
            val count = if (isFavTab) favoriteAdapter.itemCount else historyAdapter.itemCount
            if (count == 0) {
                UiUtils.requestTvFocus(if (isFavTab) binding.btnTabFavorites else binding.btnTabHistory)
            } else {
                val targetPos = deletedPos.coerceIn(0, count - 1)
                val vh = binding.rvHistory.findViewHolderForAdapterPosition(targetPos) as? HistoryRowAdapter.VH
                if (vh != null) {
                    UiUtils.requestTvFocus(vh.btnDelete)
                }
            }
        }
    }

    override fun onDestroy() {
        binding.historyAmbientOrb.removeCallbacks(ambientOrbRunnable)
        super.onDestroy()
    }

    private fun switchMode(showFavs: Boolean) {
        showingFavorites = showFavs
        binding.btnTabHistory.isSelected = !showFavs
        binding.btnTabFavorites.isSelected = showFavs
        binding.rvHistory.adapter = if (showFavs) favoriteAdapter else historyAdapter
        binding.tvLibraryEyebrow.text = if (showFavs) "MY WATCHLIST" else "CONTINUE WATCHING"
        binding.tvLibraryTitle.text = if (showFavs) "我的收藏" else "观看历史"
        binding.btnClearAllHistory.text = if (showFavs) "清空全部收藏" else "清空全部历史"
        if (showFavs) {
            latestFavorites.firstOrNull()?.pic?.let { updateHistoryAmbientOrb(it) }
        } else {
            latestHistory.firstOrNull()?.pic?.let { updateHistoryAmbientOrb(it) }
        }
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
        private val onDelete: (WatchHistoryEntity, Int) -> Unit,
        private val onFocused: (WatchHistoryEntity) -> Unit
    ) : RecyclerView.Adapter<HistoryRowAdapter.VH>() {

        private val items = ArrayList<WatchHistoryEntity>()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].canonicalKey.hashCode().toLong()

        fun submit(list: List<WatchHistoryEntity>) {
            val old = ArrayList(items)
            val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = list.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean = old[o].canonicalKey == list[n].canonicalKey
                override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == list[n]
            })
            items.clear()
            items.addAll(list)
            diff.dispatchUpdatesTo(this)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val h = items[position]
            holder.tvTitle.text = h.displayTitle
            val isManualWatched = h.siteKey.isBlank() && h.durationMs <= 1000L
            val ep = if (isManualWatched) {
                "✓ 手动标记已看完"
            } else {
                buildString {
                    if (h.seasonLabel.isNotBlank()) append("${h.seasonLabel} · ")
                    append(UiUtils.formatEpisodeLabel(h.episodeName, h.episodeIndex))
                    if (h.positionMs > 0) {
                        append(" · ${UiUtils.formatDuration(h.positionMs)}")
                        if (h.durationMs > 0) {
                            append(" / ${UiUtils.formatDuration(h.durationMs)}")
                            if (h.progressPercent >= 1) append(" (${h.progressPercent}%)")
                        }
                    }
                }
            }
            holder.tvProgressMeta.text = ep
            holder.progressContainer.visibility = View.VISIBLE
            val pct = if (isManualWatched) 100 else h.progressPercent.coerceIn(4, 100)
            val parentW = holder.progressContainer.width
            if (parentW > 0) {
                val lp = holder.viewProgress.layoutParams
                lp.width = (parentW * pct) / 100
                holder.viewProgress.layoutParams = lp
            } else {
                holder.progressContainer.post {
                    val pw = holder.progressContainer.width
                    if (pw > 0) {
                        val lp = holder.viewProgress.layoutParams
                        lp.width = (pw * pct) / 100
                        holder.viewProgress.layoutParams = lp
                    }
                }
            }
            val cleanSite = UiUtils.cleanSiteLabel(h.siteName).ifBlank { h.siteName }
            holder.tvSourceMeta.text = if (cleanSite.isBlank()) {
                "点击立即全仓自动匹配直连源播放"
            } else {
                buildString {
                    append(cleanSite)
                    if (h.repoTag.isNotBlank()) append(" · ${h.repoTag}")
                    if (h.flagName.isNotBlank()) append(" · ${h.flagName}")
                }
            }
            UiUtils.loadPoster(holder.ivPoster, h.pic, fallbackTitle = h.displayTitle)
            holder.btnResume.text = if (isManualWatched) "▶ 重播" else "▶ 续播"
            holder.btnResume.setOnClickListener { onResume(h) }
            holder.btnOpenDetail.visibility = View.VISIBLE
            holder.btnOpenDetail.setOnClickListener { onDetail(h) }
            holder.btnDelete.text = "删除"
            holder.btnDelete.setOnClickListener {
                val pos = holder.bindingAdapterPosition.takeIf { it >= 0 } ?: position
                onDelete(h, pos)
            }
            val focusListener = View.OnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocused(h)
            }
            holder.btnResume.onFocusChangeListener = focusListener
            holder.btnOpenDetail.onFocusChangeListener = focusListener
            holder.btnDelete.onFocusChangeListener = focusListener
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivPoster: ImageView = v.findViewById(R.id.ivPoster)
            val tvTitle: TextView = v.findViewById(R.id.tvTitle)
            val tvProgressMeta: TextView = v.findViewById(R.id.tvProgressMeta)
            val progressContainer: View = v.findViewById(R.id.progressContainer)
            val viewProgress: View = v.findViewById(R.id.viewProgress)
            val tvSourceMeta: TextView = v.findViewById(R.id.tvSourceMeta)
            val btnResume: TextView = v.findViewById(R.id.btnResume)
            val btnOpenDetail: TextView = v.findViewById(R.id.btnOpenDetail)
            val btnDelete: TextView = v.findViewById(R.id.btnDelete)
        }
    }

    private class FavoriteRowAdapter(
        private val onOpen: (FavoriteEntity) -> Unit,
        private val onRemove: (FavoriteEntity, Int) -> Unit,
        private val onFocused: (FavoriteEntity) -> Unit
    ) : RecyclerView.Adapter<HistoryRowAdapter.VH>() {

        private val items = ArrayList<FavoriteEntity>()
        private var updateAlerts: Map<String, String> = emptyMap()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].canonicalKey.hashCode().toLong()

        fun updateAlerts(alerts: Map<String, String>) {
            updateAlerts = alerts
            if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
        }

        fun submit(list: List<FavoriteEntity>) {
            val old = ArrayList(items)
            val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = list.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean = old[o].canonicalKey == list[n].canonicalKey
                override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == list[n]
            })
            items.clear()
            items.addAll(list)
            diff.dispatchUpdatesTo(this)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryRowAdapter.VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history_row, parent, false)
            return HistoryRowAdapter.VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: HistoryRowAdapter.VH, position: Int) {
            val fav = items[position]
            val alert = updateAlerts[fav.canonicalKey]
            holder.tvTitle.text = if (!alert.isNullOrBlank()) "${fav.displayTitle}  [$alert]" else fav.displayTitle
            val meta = listOfNotNull(
                if (fav.rating > 0.1f) String.format("★ %.1f", fav.rating) else null,
                fav.year.takeIf { it.isNotBlank() },
                fav.area.takeIf { it.isNotBlank() },
                fav.language.takeIf { it.isNotBlank() },
                fav.genre.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            holder.tvProgressMeta.text = meta.ifBlank { "已加入追剧收藏" }
            holder.progressContainer.visibility = View.GONE
            holder.tvSourceMeta.text = fav.remarks.ifBlank { "点击进入详情页自动匹配最新直连源" }
            UiUtils.loadPoster(holder.ivPoster, fav.pic, fallbackTitle = fav.displayTitle)
            holder.btnResume.text = "进入详情"
            holder.btnResume.setOnClickListener { onOpen(fav) }
            holder.btnOpenDetail.visibility = View.GONE
            holder.btnDelete.text = "取消收藏"
            holder.btnDelete.setOnClickListener {
                val pos = holder.bindingAdapterPosition.takeIf { it >= 0 } ?: position
                onRemove(fav, pos)
            }
            val focusListener = View.OnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocused(fav)
            }
            holder.btnResume.onFocusChangeListener = focusListener
            holder.btnDelete.onFocusChangeListener = focusListener
        }
    }
}
