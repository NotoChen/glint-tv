package com.glint.tv.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.ui.widget.RoundedCardLayout

class PosterAdapter(
    private val isGridMode: Boolean = false,
    private val onWorkClick: (CanonicalWork) -> Unit,
    private val onWorkFocused: ((CanonicalWork) -> Unit)? = null,
    private val matchLabelProvider: ((CanonicalWork) -> Pair<String, Int>)? = null,
    private val updateBadgeProvider: ((CanonicalWork) -> String?)? = null
) : RecyclerView.Adapter<PosterAdapter.Holder>() {

    private val items = ArrayList<CanonicalWork>()

    fun submitList(newItems: List<CanonicalWork>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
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
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val work = items[position]
        holder.tvTitle.text = work.displayTitle

        // Top-Left: Compact Year + Country pill (e.g. "2026 · 韩国" or "2026 · 国产")
        val topLeft = work.topLeftMetaBadge
        if (topLeft.isNotEmpty()) {
            holder.tvYearBadge.visibility = View.VISIBLE
            holder.tvYearBadge.text = topLeft
        } else {
            holder.tvYearBadge.visibility = View.GONE
        }

        // Top-Right: Favorite New-Episode Alert -> Gold Rating (★ 8.6) -> Multi-Source (2季 · 29源) -> Fresh Premiere ("新上线")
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
        } else if (work.sourceBadgeText.isNotEmpty()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = work.sourceBadgeText
            holder.tvBadge.setBackgroundResource(R.drawable.bg_badge_pill)
            holder.tvBadge.setTextColor(holder.itemView.context.getColor(R.color.sy_text_primary))
        } else if (work.yearNumeric >= 2026) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = "新上线"
            holder.tvBadge.setBackgroundResource(R.drawable.bg_badge_pill)
            holder.tvBadge.setTextColor(holder.itemView.context.getColor(R.color.sy_accent_green))
        } else {
            holder.tvBadge.visibility = View.GONE
        }

        // Bottom-Left: Spoken Language tag (国语 / 粤语 / 韩语 / 日语 / 英语 / 多语)
        val lang = work.effectiveLanguage
        if (lang.isNotEmpty()) {
            holder.tvLangBadge.visibility = View.VISIBLE
            holder.tvLangBadge.text = lang
        } else {
            holder.tvLangBadge.visibility = View.GONE
        }

        // Bottom-Right: Pure-CAM warning -> Multi-source badge -> episode/quality remarks -> runtime duration
        val isWatched = runCatching { GlintApp.instance.database.watchedKeys.contains(work.canonicalKey) }.getOrDefault(false)
        val dur = work.shortDuration
        val bottomTag = when {
            work.isPureCam -> "枪版/TC"
            work.ratingText.isNotEmpty() && work.sourceBadgeText.isNotEmpty() -> work.sourceBadgeText
            work.remarks.isNotBlank() -> work.remarks
            dur.isNotEmpty() -> dur
            isWatched -> "✓ 已看"
            else -> ""
        }
        if (bottomTag.isNotEmpty()) {
            holder.tvRemarksBadge.visibility = View.VISIBLE
            holder.tvRemarksBadge.text = bottomTag
            holder.tvRemarksBadge.setTextColor(
                when {
                    work.isPureCam -> holder.itemView.context.getColor(R.color.sy_accent_amber)
                    bottomTag == "✓ 已看" -> holder.itemView.context.getColor(R.color.sy_accent_green)
                    else -> holder.itemView.context.getColor(R.color.sy_text_primary)
                }
            )
        } else {
            holder.tvRemarksBadge.visibility = View.GONE
        }

        // Subtitle below Title: Watched cue + Runtime (if not already in bottom-right badge) + Country + Clean Genre
        val subParts = mutableListOf<String>()
        if (isWatched && bottomTag != "✓ 已看") {
            subParts.add("✓ 已看")
        }
        if (dur.isNotEmpty() && dur != bottomTag) {
            subParts.add(dur)
        }
        if (work.shortCountry.isEmpty() && work.fullCountryLabel.isNotBlank()) {
            subParts.add(work.fullCountryLabel)
        }
        if (work.genre.isNotBlank()) {
            subParts.add(work.genre.split(Regex("[\\s/,、]+")).filter { it.isNotBlank() }.take(2).joinToString(" / "))
        }
        if (work.sourceBadgeText.isNotEmpty() && work.sourceBadgeText != bottomTag && work.ratingText.isNotEmpty()) {
            subParts.add(work.sourceBadgeText)
        }
        if (subParts.isEmpty() && work.remarks.isNotBlank() && work.remarks != bottomTag) subParts.add(work.remarks)
        if (subParts.isEmpty() && work.categoryHint != null) subParts.add(work.categoryHint.label)
        if (subParts.isEmpty() && work.fullCountryLabel.isNotBlank() && !topLeft.contains(work.fullCountryLabel)) {
            subParts.add(work.fullCountryLabel)
        }
        if (subParts.isEmpty() && work.year.isNotBlank() && !topLeft.contains(work.year)) subParts.add(work.year)
        if (subParts.isEmpty()) {
            work.primarySource?.let { subParts.add("${it.repoTag} · ${it.siteName}") }
        }
        val matchInfo = matchLabelProvider?.invoke(work)
        val baseSub = subParts.joinToString(" · ")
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
        UiUtils.loadPoster(holder.ivPoster, work.pic, work.displayTitle)

        holder.viewSpecularSheen?.alpha = 0f
        holder.tvTitle.setTextColor(android.graphics.Color.parseColor("#E2E8F0"))
        holder.card.setOnClickListener { onWorkClick(work) }
        holder.card.setOnLongClickListener {
            UiUtils.showWorkQuickMenu(holder.itemView.context, work) {
                notifyDataSetChanged()
            }
            true
        }
        holder.card.onActiveListener = { onWorkFocused?.invoke(work) }
        holder.card.onFocusStateChanged = { active ->
            holder.viewSpecularSheen?.animate()?.alpha(if (active) 0.72f else 0f)?.setDuration(180L)?.start()
            holder.tvTitle.setTextColor(if (active) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#E2E8F0"))
        }
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val card: RoundedCardLayout = itemView.findViewById(R.id.cardContainer)
        val ivPoster: ImageView = itemView.findViewById(R.id.ivPoster)
        val viewSpecularSheen: View? = itemView.findViewById(R.id.viewSpecularSheen)
        val tvYearBadge: TextView = itemView.findViewById(R.id.tvYearBadge)
        val tvBadge: TextView = itemView.findViewById(R.id.tvBadge)
        val tvLangBadge: TextView = itemView.findViewById(R.id.tvLangBadge)
        val tvRemarksBadge: TextView = itemView.findViewById(R.id.tvRemarksBadge)
        val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        val tvSubtitle: TextView = itemView.findViewById(R.id.tvSubtitle)
    }
}

class ContinueWatchingAdapter(
    private val onClick: (WatchHistoryEntity) -> Unit
) : RecyclerView.Adapter<ContinueWatchingAdapter.Holder>() {

    private val items = ArrayList<WatchHistoryEntity>()

    fun submitList(newItems: List<WatchHistoryEntity>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_continue_card, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val h = items[position]
        holder.card.cornerRadiusDp = 16f
        holder.tvTitle.text = h.displayTitle
        val epLabel = buildString {
            if (h.seasonLabel.isNotBlank()) append("${h.seasonLabel} · ")
            append(UiUtils.formatEpisodeLabel(h.episodeName, h.episodeIndex))
            if (h.positionMs > 0) append(" · ${UiUtils.formatDuration(h.positionMs)}")
        }
        holder.tvMeta.text = epLabel
        UiUtils.loadPoster(holder.ivBackdrop, h.pic, h.displayTitle)

        holder.viewProgress.post {
            val parentWidth = (holder.viewProgress.parent as? View)?.width ?: 0
            if (parentWidth > 0) {
                val pct = h.progressPercent.coerceIn(4, 100)
                val lp = holder.viewProgress.layoutParams
                lp.width = (parentWidth * pct) / 100
                holder.viewProgress.layoutParams = lp
            }
        }
        holder.card.setOnClickListener { onClick(h) }
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val card: RoundedCardLayout = itemView.findViewById(R.id.cardContainer)
        val ivBackdrop: ImageView = itemView.findViewById(R.id.ivBackdrop)
        val tvTitle: TextView = itemView.findViewById(R.id.tvTitle)
        val tvMeta: TextView = itemView.findViewById(R.id.tvMeta)
        val viewProgress: View = itemView.findViewById(R.id.viewProgress)
    }
}
