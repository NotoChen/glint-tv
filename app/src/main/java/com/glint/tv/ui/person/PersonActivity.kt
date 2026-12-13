package com.glint.tv.ui.person

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.glint.tv.R
import com.glint.tv.core.catalog.DoubanHotService
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.databinding.ActivityPersonBinding
import com.glint.tv.ui.common.AmbientColorExtractor
import com.glint.tv.ui.common.PosterAdapter
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.detail.DetailActivity
import com.glint.tv.ui.search.SearchActivity
import kotlinx.coroutines.launch

/**
 * Actor / Director filmography page inspired by PandaTv's PersonScreen.
 * Reached directly by clicking any director or cast chip inside DetailActivity.
 */
class PersonActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PERSON_NAME = "extra_person_name"
        const val EXTRA_ROLE_HINT = "extra_role_hint"
    }

    private lateinit var binding: ActivityPersonBinding
    private lateinit var adapter: PosterAdapter

    private var personName: String = ""
    private var roleHint: String = ""
    private var allWorks: List<CanonicalWork> = emptyList()
    private var sortMode: String = "代表作"
    private val sortOptions = listOf("代表作", "高分优先", "最新优先")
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
                            AmbientColorExtractor.animateRadialCinemaOrb(binding.personAmbientOrb, tint)
                        }

                        override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
                    })
            }
        }
    }

    private fun updatePersonAmbientOrb(url: String?) {
        if (url.isNullOrBlank() || url == ambientOrbPendingUrl) return
        ambientOrbPendingUrl = url
        binding.personAmbientOrb.removeCallbacks(ambientOrbRunnable)
        binding.personAmbientOrb.postDelayed(ambientOrbRunnable, 160L)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPersonBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.enableImmersive(this)
        AmbientColorExtractor.animateRadialCinemaOrb(
            binding.personAmbientOrb,
            AmbientColorExtractor.DEFAULT_CINEMA_TINT
        )

        personName = intent.getStringExtra(EXTRA_PERSON_NAME).orEmpty().trim()
        roleHint = intent.getStringExtra(EXTRA_ROLE_HINT).orEmpty().trim()
        if (personName.isEmpty()) {
            finish()
            return
        }

        binding.tvPersonName.text = personName
        binding.tvPersonMonogram.text = personName.firstOrNull()?.uppercaseChar()?.toString() ?: "影"
        binding.tvPersonEyebrow.text = when (roleHint) {
            "导演" -> "FILMOGRAPHY · DIRECTOR"
            "主演" -> "FILMOGRAPHY · CAST"
            else -> "FILMOGRAPHY"
        }
        binding.tvPersonSubtitle.text = if (roleHint.isNotBlank()) "$roleHint · 豆瓣影视作品墙" else "影人作品墙"

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearchAllSources.setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java).apply {
                putExtra(SearchActivity.EXTRA_QUERY, personName)
                putExtra(SearchActivity.EXTRA_IS_PERSON, true)
            })
        }

        adapter = PosterAdapter(
            isGridMode = true,
            onWorkClick = { work ->
                startActivity(DetailActivity.createIntent(this, work))
            },
            onWorkFocused = { work ->
                updatePersonAmbientOrb(work.pic)
                binding.tvFocusPreview.visibility = View.VISIBLE
                binding.tvFocusPreview.text = buildString {
                    append(work.displayTitle)
                    if (work.ratingText.isNotBlank()) append(" · ${work.ratingText}")
                    if (work.year.isNotBlank()) append(" · ${work.year}")
                    if (work.area.isNotBlank()) append(" · ${work.area}")
                    if (work.genre.isNotBlank()) append(" · ${work.genre}")
                }
            }
        )
        binding.rvPersonWorks.layoutManager = GridLayoutManager(this, 6)
        binding.rvPersonWorks.adapter = adapter
        binding.rvPersonWorks.itemAnimator = null

        renderSortPills()
        loadPersonWorks()
    }

    private fun renderSortPills() {
        UiUtils.rebuildPillsPreservingFocus(binding.llSortPills) {
            for (opt in sortOptions) {
                val pill = TextView(this, null, 0, R.style.Glint_PillButton).apply {
                    text = opt
                    textSize = 12f
                    isSelected = (opt == sortMode)
                    setPadding(UiUtils.dp(context, 12), UiUtils.dp(context, 5), UiUtils.dp(context, 12), UiUtils.dp(context, 5))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = UiUtils.dp(context, 6) }
                    setOnClickListener {
                        if (sortMode != opt) {
                            sortMode = opt
                            renderSortPills()
                            applySortAndRender()
                        }
                    }
                }
                binding.llSortPills.addView(pill)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        adapter.refreshWatchedBadgesOnly()
    }

    override fun onDestroy() {
        binding.personAmbientOrb.removeCallbacks(ambientOrbRunnable)
        super.onDestroy()
    }

    private fun loadPersonWorks() {
        binding.loadingBox.visibility = View.VISIBLE
        binding.tvLoadingHint.text = "正在搜寻「$personName」的代表作品..."
        lifecycleScope.launch {
            val works = DoubanHotService.fetchPersonWorks(personName)
            if (isFinishing || isDestroyed) return@launch
            binding.loadingBox.visibility = View.GONE
            allWorks = works
            if (works.isEmpty()) {
                binding.tvPersonSubtitle.text = "暂未找到豆瓣档案，可点击右上角「全仓搜片」检索直连源"
                UiUtils.requestTvFocus(binding.btnSearchAllSources)
                return@launch
            }
            val rolePrefix = if (roleHint.isNotBlank()) "$roleHint · " else ""
            binding.tvPersonSubtitle.text = "${rolePrefix}共找到 ${works.size} 部豆瓣收录作品 · 点选海报即刻跨仓找源"
            applySortAndRender()
            binding.rvPersonWorks.post {
                val target = binding.rvPersonWorks.findViewHolderForAdapterPosition(0)?.itemView
                UiUtils.requestTvFocus(target)
            }
        }
    }

    private fun applySortAndRender() {
        val sorted = when (sortMode) {
            "高分优先" -> allWorks.sortedByDescending { it.rating }
            "最新优先" -> allWorks.sortedByDescending { it.year.take(4).toIntOrNull() ?: 0 }
            else -> allWorks
        }
        adapter.submitList(sorted)
        sorted.firstOrNull()?.pic?.let { updatePersonAmbientOrb(it) }
    }
}
