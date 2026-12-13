package com.glint.tv.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.ui.widget.RoundedCardLayout

private fun stableIdForKey(key: String): Long {
    var hash = -0x340d631b7bdddcdbL
    for (i in 0 until key.length) {
        hash = hash xor key[i].code.toLong()
        hash *= 0x100000001b3L
    }
    return hash
}

class PosterAdapter(
    private val isGridMode: Boolean = false,
    private val onWorkClick: (CanonicalWork) -> Unit,
    private val onWorkFocused: ((CanonicalWork) -> Unit)? = null,
    private val matchLabelProvider: ((CanonicalWork) -> Pair<String, Int>)? = null,
    private val updateBadgeProvider: ((CanonicalWork) -> String?)? = null
) : RecyclerView.Adapter<PosterAdapter.Holder>() {

    companion object {
        const val PAYLOAD_BADGES = "payload_badges"
        private val GENRE_SPLIT_REGEX = Regex("[\\s/,、]+")
        private const val COLOR_TITLE_FOCUSED = 0xFFFFFFFF.toInt()
        private const val COLOR_TITLE_IDLE = 0xFFF3F5FA.toInt()
        private const val COLOR_REMARKS_DEFAULT = 0xFFE5E7EB.toInt()
    }

    private val items = ArrayList<CanonicalWork>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = stableIdForKey(items[position].canonicalKey)

    fun getItemAt(position: Int): CanonicalWork? = items.getOrNull(position)

    fun submitList(newItems: List<CanonicalWork>) {
        val oldItems = ArrayList(items)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldItems[oldItemPosition].canonicalKey == newItems[newItemPosition].canonicalKey

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val o = oldItems[oldItemPosition]
                val n = newItems[newItemPosition]
                return o.displayTitle == n.displayTitle &&
                    o.pic == n.pic &&
                    o.remarks == n.remarks &&
                    o.rating == n.rating &&
                    o.year == n.year &&
                    o.area == n.area &&
                    o.effectiveLanguage == n.effectiveLanguage &&
                    o.totalSources == n.totalSources &&
                    o.sourceBadgeText == n.sourceBadgeText
            }
        }, false)
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun refreshWatchedBadgesOnly() {
        if (items.isNotEmpty()) {
            notifyItemRangeChanged(0, items.size, PAYLOAD_BADGES)
        }
    }

    fun appendItems(more: List<CanonicalWork>) {
        if (more.isEmpty()) return
        val existing = items.map { it.canonicalKey }.toHashSet()
        val start = items.size
        var added = 0
        for (w in more) {
            if (existing.add(w.canonicalKey)) {
                items.add(w)
                added++
            }
        }
        if (added > 0) notifyItemRangeInserted(start, added)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layoutRes = if (isGridMode) R.layout.item_poster_grid_card else R.layout.item_poster_card
        val v = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        val holder = Holder(v)
        holder.card.setOnClickListener { holder.boundWork?.let(onWorkClick) }
        holder.card.setOnLongClickListener {
            val w = holder.boundWork ?: return@setOnLongClickListener false
            UiUtils.showWorkQuickMenu(holder.itemView.context, w) {
                refreshWatchedBadgesOnly()
            }
            true
        }
        holder.card.setOnKeyListener { view, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_MENU && event.action == android.view.KeyEvent.ACTION_UP) {
                view.performLongClick()
                true
            } else {
                false
            }
        }
        holder.card.onActiveListener = { holder.boundWork?.let { onWorkFocused?.invoke(it) } }
        holder.card.onFocusStateChanged = { active ->
            holder.tvTitle.setTextColor(if (active) COLOR_TITLE_FOCUSED else COLOR_TITLE_IDLE)
            holder.tvTitle.isSelected = active
        }
        return holder
    }

    fun indexOfKey(canonicalKey: String): Int = items.indexOfFirst { it.canonicalKey == canonicalKey }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_BADGES }) {
            bindDynamicBadgesAndSubtitle(holder, items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val work = items[position]
        holder.boundWork = work
        holder.tvTitle.text = work.displayTitle

        bindDynamicBadgesAndSubtitle(holder, work)
        UiUtils.loadPoster(holder.ivPoster, work.pic, work.displayTitle)

        val focusedNow = holder.card.isFocused || holder.card.isHovered
        holder.tvTitle.setTextColor(if (focusedNow) COLOR_TITLE_FOCUSED else COLOR_TITLE_IDLE)
        holder.tvTitle.isSelected = focusedNow
    }

    private fun bindDynamicBadgesAndSubtitle(holder: Holder, work: CanonicalWork) {
        // Top-Left ON POSTER: Year · Language (e.g. "2026 · 英语" / "2026 · 国语")
        val langShort = work.effectiveLanguage.trim().let { raw ->
            when {
                raw.contains("国语") || raw.contains("普通话") || raw.contains("中文") -> "国语"
                raw.contains("粤语") -> "粤语"
                raw.contains("英语") -> "英语"
                raw.contains("日语") -> "日语"
                raw.contains("韩语") -> "韩语"
                raw.contains("法语") -> "法语"
                raw.contains("西语") || raw.contains("西班牙") -> "西语"
                raw.contains("德语") -> "德语"
                raw.contains("俄语") -> "俄语"
                raw.contains("泰语") -> "泰语"
                raw.length > 4 -> raw.take(3)
                else -> raw
            }
        }
        val yearLang = listOfNotNull(
            work.year.takeIf { it.isNotBlank() },
            langShort.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
        if (yearLang.isNotEmpty()) {
            holder.tvYearLangBadge?.visibility = View.VISIBLE
            holder.tvYearLangBadge?.text = yearLang
        } else {
            holder.tvYearLangBadge?.visibility = View.GONE
        }

        // Top-Right ON POSTER: Favorite New-Episode Alert -> Champagne Rating (★ 8.6) -> Fresh Premiere ("新片")
        val updateAlert = updateBadgeProvider?.invoke(work).orEmpty()
        if (updateAlert.isNotEmpty()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = updateAlert
            holder.tvBadge.setBackgroundResource(R.drawable.bg_meta_chip_green)
            holder.tvBadge.setTextColor(holder.itemView.context.getColor(R.color.sy_accent_green))
        } else if (work.ratingText.isNotEmpty()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = work.ratingText
            holder.tvBadge.setBackgroundResource(R.drawable.bg_rating_badge)
            holder.tvBadge.setTextColor(holder.itemView.context.getColor(R.color.sy_accent_amber))
        } else if (work.yearNumeric >= 2026) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = "新片"
            holder.tvBadge.setBackgroundResource(R.drawable.bg_badge_pill)
            holder.tvBadge.setTextColor(holder.itemView.context.getColor(R.color.sy_accent_amber))
        } else {
            holder.tvBadge.visibility = View.GONE
        }

        // Bottom-Right inline next to Title: Watched / Cam / Clean concise status (no awkward "更新至HD" on movies)
        val isWatched = runCatching { GlintApp.instance.database.watchedKeys.contains(work.canonicalKey) }.getOrDefault(false)
        val cleanedRemark = work.remarks.trim().let { r ->
            when {
                r.isEmpty() || r.contains("评分") || r.matches(Regex("^\\d+(\\.\\d+)?分?$")) -> ""
                r.equals("更新至HD", ignoreCase = true) || r.equals("更新至BD", ignoreCase = true) ||
                    r.equals("更新至正片", ignoreCase = true) || r.equals("HD", ignoreCase = true) ||
                    r.equals("HD中字", ignoreCase = true) || r.equals("正片", ignoreCase = true) -> ""
                r.contains("4K", ignoreCase = true) -> "4K"
                r.length <= 6 -> r
                else -> ""
            }
        }
        val bottomTag = when {
            work.isPureCam -> "枪版"
            isWatched -> "✓ 已看"
            cleanedRemark.isNotEmpty() -> cleanedRemark
            else -> ""
        }
        if (bottomTag.isNotEmpty()) {
            holder.tvRemarksBadge.visibility = View.VISIBLE
            holder.tvRemarksBadge.text = bottomTag
            holder.tvRemarksBadge.setTextColor(
                when {
                    work.isPureCam -> holder.itemView.context.getColor(R.color.sy_accent_amber)
                    bottomTag == "✓ 已看" -> holder.itemView.context.getColor(R.color.sy_accent_green)
                    else -> COLOR_REMARKS_DEFAULT
                }
            )
        } else {
            holder.tvRemarksBadge.visibility = View.GONE
        }

        // Bottom Line 2 ON POSTER: Country · Genre (all 5 fields: Title + Year + Language + Country + Genre live right on the poster!)
        val subParts = mutableListOf<String>()
        val country = work.fullCountryLabel.ifBlank { work.shortCountry }
        if (country.isNotBlank()) subParts.add(country)
        if (work.genre.isNotBlank()) {
            subParts.add(work.genre.split(GENRE_SPLIT_REGEX).filter { it.isNotBlank() }.take(2).joinToString("/"))
        } else if (work.categoryHint != null) {
            subParts.add(work.categoryHint.label)
        }
        if (subParts.isEmpty() && work.shortDuration.isNotEmpty()) subParts.add(work.shortDuration)
        if (subParts.isEmpty() && work.remarks.isNotBlank() && work.remarks != bottomTag) subParts.add(work.remarks)
        if (subParts.isEmpty()) {
            work.primarySource?.let {
                val cleaned = UiUtils.cleanSiteLabel(it.siteName).ifBlank { it.siteName }
                if (cleaned.isNotBlank()) subParts.add(cleaned)
            }
        }
        val matchInfo = matchLabelProvider?.invoke(work)
        val baseSub = subParts.take(2).joinToString(" · ")
        if (matchInfo != null && matchInfo.first.isNotBlank()) {
            val tag = matchInfo.first
            val full = if (baseSub.isNotBlank()) "$tag · $baseSub" else tag
            val sp = android.text.SpannableString(full)
            sp.setSpan(
                android.text.style.ForegroundColorSpan(matchInfo.second),
                0,
                tag.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sp.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0,
                tag.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            holder.tvSubtitle.text = sp
        } else {
            holder.tvSubtitle.text = baseSub
        }
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        var boundWork: CanonicalWork? = null
        val card: RoundedCardLayout = itemView.findViewById(R.id.cardContainer)
        val ivPoster: ImageView = itemView.findViewById(R.id.ivPoster)
        val tvYearLangBadge: TextView? = itemView.findViewById(R.id.tvYearLangBadge)
        val tvBadge: TextView = itemView.findViewById(R.id.tvBadge)
        val tvRemarksBadge: TextView = itemView.findViewById(R.id.tvRemarksBadge)
        val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        val tvSubtitle: TextView = itemView.findViewById(R.id.tvSubtitle)
    }
}

class ContinueWatchingAdapter(
    private val onClick: (WatchHistoryEntity) -> Unit,
    private val onLongClick: ((WatchHistoryEntity) -> Unit)? = null
) : RecyclerView.Adapter<ContinueWatchingAdapter.Holder>() {

    private val items = ArrayList<WatchHistoryEntity>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = stableIdForKey(items[position].canonicalKey)

    fun submitList(newItems: List<WatchHistoryEntity>) {
        val oldItems = ArrayList(items)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldItems[oldItemPosition].canonicalKey == newItems[newItemPosition].canonicalKey

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldItems[oldItemPosition] == newItems[newItemPosition]
        }, false)
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_continue_card, parent, false)
        val holder = Holder(v)
        holder.card.cornerRadiusDp = 15f
        holder.card.setOnClickListener { holder.boundItem?.let(onClick) }
        holder.card.setOnLongClickListener {
            val item = holder.boundItem ?: return@setOnLongClickListener false
            onLongClick?.invoke(item)
            onLongClick != null
        }
        holder.card.setOnKeyListener { view, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_MENU && event.action == android.view.KeyEvent.ACTION_UP && onLongClick != null) {
                view.performLongClick()
                true
            } else {
                false
            }
        }
        holder.card.onFocusStateChanged = { active ->
            holder.tvTitle.isSelected = active
        }
        return holder
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val h = items[position]
        holder.boundItem = h
        holder.tvTitle.text = h.displayTitle
        holder.tvTitle.isSelected = holder.card.isFocused || holder.card.isHovered
        val epLabel = buildString {
            if (h.seasonLabel.isNotBlank()) append("${h.seasonLabel} · ")
            append(UiUtils.formatEpisodeLabel(h.episodeName, h.episodeIndex))
        }
        holder.tvMeta.text = epLabel
        val timeLabel = when {
            h.durationMs > 60_000L && h.positionMs > 0L && h.durationMs > h.positionMs -> {
                val remMin = ((h.durationMs - h.positionMs) / 60_000L).coerceAtLeast(1L)
                "剩 ${remMin}分"
            }
            h.positionMs > 0L -> UiUtils.formatDuration(h.positionMs)
            else -> "继续"
        }
        holder.tvTimeHint?.text = timeLabel
        // Soft blurred cinema backdrop + crisp intact vertical poster (never chops faces/torsos!)
        UiUtils.loadBackdrop(holder.ivBackdrop, h.pic)
        holder.ivPoster?.let { UiUtils.loadPoster(it, h.pic, h.displayTitle) }

        val pct = h.progressPercent.coerceIn(4, 100)
        val parentWidth = (holder.viewProgress.parent as? View)?.width ?: 0
        if (parentWidth > 0) {
            val lp = holder.viewProgress.layoutParams
            val targetW = (parentWidth * pct) / 100
            if (lp.width != targetW) {
                lp.width = targetW
                holder.viewProgress.layoutParams = lp
            }
        } else {
            holder.viewProgress.post {
                val pw = (holder.viewProgress.parent as? View)?.width ?: 0
                if (pw > 0 && holder.boundItem?.canonicalKey == h.canonicalKey) {
                    val lp = holder.viewProgress.layoutParams
                    lp.width = (pw * pct) / 100
                    holder.viewProgress.layoutParams = lp
                }
            }
        }
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        var boundItem: WatchHistoryEntity? = null
        val card: RoundedCardLayout = itemView.findViewById(R.id.cardContainer)
        val ivBackdrop: ImageView = itemView.findViewById(R.id.ivBackdrop)
        val ivPoster: ImageView? = itemView.findViewById(R.id.ivPoster)
        val tvTimeHint: TextView? = itemView.findViewById(R.id.tvTimeHint)
        val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        val tvMeta: TextView = itemView.findViewById(R.id.tvMeta)
        val viewProgress: View = itemView.findViewById(R.id.viewProgress)
    }
}
