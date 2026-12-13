package com.glint.tv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.databinding.ActivityMainBinding
import com.glint.tv.ui.category.CategoryFragment
import com.glint.tv.ui.common.UiUtils
import com.glint.tv.ui.history.HistoryActivity
import com.glint.tv.ui.home.HomeFragment
import com.glint.tv.ui.player.PlayerActivity
import com.glint.tv.ui.search.SearchActivity
import com.glint.tv.ui.settings.SettingsActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentTab: StandardCategory = StandardCategory.HOME
    private val tabViews = LinkedHashMap<StandardCategory, TextView>()
    private var lastBackPressedMs: Long = 0L
    private var appliedFontSize: com.glint.tv.core.prefs.TvFontSize = com.glint.tv.core.prefs.TvFontSize.STANDARD
    var hasUserNavigated: Boolean = false
        private set

    fun isHomeTabView(view: android.view.View?): Boolean =
        view != null && view === tabViews[StandardCategory.HOME]

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            hasUserNavigated = true
            if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                val cur = currentFocus
                if (cur != null && isDescendantOf(cur, binding.fragmentContainer)) {
                    val nextInContent = android.view.FocusFinder.getInstance()
                        .findNextFocus(binding.fragmentContainer, cur, android.view.View.FOCUS_LEFT)
                    if (nextInContent == null) {
                        val activeRail = tabViews[currentTab]
                        if (activeRail != null && activeRail.isShown && activeRail.requestFocus()) {
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isDescendantOf(child: android.view.View, ancestor: android.view.View): Boolean {
        var p: android.view.ViewParent? = child.parent
        while (p != null) {
            if (p === ancestor) return true
            p = p.parent
        }
        return false
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(UiUtils.wrapFontScaleContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appliedFontSize = GlintApp.instance.settings.tvFontSize
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.ivAmbientBackdrop.imageAlpha = 44
        hideSystemBars()

        setupTopNav()
        switchTab(StandardCategory.HOME)
        playCinemaBrandSplash()
        registerTvBackHandler()
        handleWatchNextDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWatchNextDeepLink(intent)
    }

    private fun handleWatchNextDeepLink(src: Intent?) {
        val data = src?.data ?: return
        if (data.scheme != "glinttv" || data.host != "watch") return
        val key = data.getQueryParameter("key").orEmpty().trim()
        val title = data.getQueryParameter("title").orEmpty().trim()
        if (key.isBlank() && title.isBlank()) return
        lifecycleScope.launch {
            val hist = GlintApp.instance.database.recentFlow.value.firstOrNull { it.canonicalKey == key }
            if (hist != null) {
                startActivity(
                    PlayerActivity.createResumeIntent(
                        context = this@MainActivity,
                        canonicalKey = hist.canonicalKey,
                        displayTitle = hist.displayTitle,
                        pic = hist.pic,
                        siteKey = hist.siteKey,
                        vodId = hist.vodId,
                        seasonLabel = hist.seasonLabel,
                        flagName = hist.flagName,
                        episodeIndex = hist.episodeIndex,
                        resumePositionMs = hist.positionMs
                    )
                )
            } else if (title.isNotBlank()) {
                startActivity(
                    Intent(this@MainActivity, SearchActivity::class.java).apply {
                        putExtra(SearchActivity.EXTRA_QUERY, title)
                        putExtra(SearchActivity.EXTRA_FROM_PUSH, true)
                    }
                )
            }
        }
    }

    private fun registerTvBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val activeTag = "tab_${currentTab.key}"
                val activeFrag = supportFragmentManager.findFragmentByTag(activeTag)
                if (activeFrag is CategoryFragment && activeFrag.closeFiltersIfOpen()) {
                    return
                }
                if (activeFrag is CategoryFragment && activeFrag.scrollToTopIfScrolled()) {
                    return
                }
                if (currentTab != StandardCategory.HOME) {
                    switchTab(StandardCategory.HOME)
                    UiUtils.requestTvFocus(tabViews[StandardCategory.HOME])
                    return
                }
                if (activeFrag is HomeFragment && activeFrag.scrollToTopIfScrolled()) {
                    return
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastBackPressedMs < 2000L) {
                    finish()
                } else {
                    lastBackPressedMs = now
                    Toast.makeText(this@MainActivity, "再按一次返回键退出掠影", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onResume() {
        super.onResume()
        if (GlintApp.instance.settings.tvFontSize != appliedFontSize) {
            recreate()
            return
        }
        applyHiddenCategoriesToNav()
    }

    private fun applyHiddenCategoriesToNav() {
        val hidden = GlintApp.instance.settings.hiddenCategories
        for ((cat, view) in tabViews) {
            val hide = cat != StandardCategory.HOME && cat.key in hidden
            view.visibility = if (hide) android.view.View.GONE else android.view.View.VISIBLE
        }
        if (currentTab != StandardCategory.HOME && currentTab.key in hidden) {
            switchTab(StandardCategory.HOME)
        }
    }

    private fun setupTopNav() {
        binding.llCategoryTabs.removeAllViews()
        tabViews.clear()
        val railTint = androidx.core.content.ContextCompat.getColorStateList(this, R.color.selector_rail_tint)

        fun styleRailUtility(btn: TextView) {
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(btn, railTint)
            UiUtils.attachGlassFocusScale(btn, scale = 1.05f)
        }
        styleRailUtility(binding.btnNavSearch)
        styleRailUtility(binding.btnNavHistory)
        styleRailUtility(binding.btnNavSettings)

        for (cat in StandardCategory.BROWSE_TABS) {
            val iconRes = when (cat) {
                StandardCategory.HOME -> R.drawable.ic_rail_home
                StandardCategory.MOVIE -> R.drawable.ic_rail_movie
                StandardCategory.SERIES -> R.drawable.ic_rail_series
                StandardCategory.VARIETY -> R.drawable.ic_rail_variety
                StandardCategory.ANIME -> R.drawable.ic_rail_anime
                StandardCategory.SHORT_DRAMA -> R.drawable.ic_rail_short
            }
            val railItem = TextView(this).apply {
                text = cat.label
                textSize = 9.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = false
                setBackgroundResource(R.drawable.bg_rail_item_selector)
                setTextColor(railTint)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, iconRes, 0, 0)
                compoundDrawablePadding = UiUtils.dp(this@MainActivity, 2)
                androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, railTint)
                setPadding(
                    0,
                    UiUtils.dp(this@MainActivity, 5),
                    0,
                    UiUtils.dp(this@MainActivity, 4)
                )
                layoutParams = LinearLayout.LayoutParams(
                    UiUtils.dp(this@MainActivity, 58),
                    UiUtils.dp(this@MainActivity, 44)
                ).apply {
                    bottomMargin = UiUtils.dp(this@MainActivity, 4)
                }
                setOnClickListener { switchTab(cat) }
            }
            UiUtils.attachGlassFocusScale(railItem, scale = 1.05f)
            binding.llCategoryTabs.addView(railItem)
            tabViews[cat] = railItem
        }

        binding.btnNavSearch.setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        binding.btnNavHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        binding.btnNavSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    fun switchTab(category: StandardCategory, focusTabPill: Boolean = false) {
        currentTab = category
        for ((cat, view) in tabViews) {
            view.isSelected = (cat == category)
        }
        val tag = "tab_${category.key}"
        val tx = supportFragmentManager.beginTransaction()
        // Hide all existing tab fragments to keep them warm (0ms switch, preserves scroll position!)
        for (frag in supportFragmentManager.fragments) {
            if (frag.tag?.startsWith("tab_") == true && frag.tag != tag && !frag.isHidden) {
                tx.hide(frag)
            }
        }
        val existing = supportFragmentManager.findFragmentByTag(tag)
        if (existing != null) {
            tx.show(existing)
        } else {
            val created = if (category == StandardCategory.HOME) {
                HomeFragment()
            } else {
                CategoryFragment.newInstance(category)
            }
            tx.add(R.id.fragmentContainer, created, tag)
        }
        tx.commitAllowingStateLoss()
        if (focusTabPill) {
            tabViews[category]?.post { UiUtils.requestTvFocus(tabViews[category]) }
        }
    }

    private var ambientBackdropPendingUrl: String? = null
    private val ambientBackdropRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            val targetUrl = ambientBackdropPendingUrl
            val clean = UiUtils.unwrapProxyImageUrl(targetUrl.orEmpty())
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
                            val tint = com.glint.tv.ui.common.AmbientColorExtractor.extractCinemaTint(resource)
                            com.glint.tv.ui.common.AmbientColorExtractor.animateRadialCinemaOrb(binding.ambientColorOrb, tint)
                        }

                        override fun onLoadCleared(placeholder: android.graphics.drawable.Drawable?) {}
                    })
            }
        }
    }

    fun updateAmbientBackdrop(url: String?) {
        if (url == ambientBackdropPendingUrl) return
        ambientBackdropPendingUrl = url
        binding.ivAmbientBackdrop.removeCallbacks(ambientBackdropRunnable)
        binding.ivAmbientBackdrop.postDelayed(ambientBackdropRunnable, 160L)
    }

    private fun playCinemaBrandSplash() {
        val overlay = binding.brandSplashOverlay
        val content = binding.brandSplashContent
        content.alpha = 0f
        content.scaleX = 0.95f
        content.scaleY = 0.95f
        content.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .start()

        overlay.postDelayed({
            if (!isFinishing && !isDestroyed) {
                overlay.animate()
                    .alpha(0f)
                    .setDuration(220L)
                    .withEndAction {
                        overlay.visibility = android.view.View.GONE
                        val home = supportFragmentManager.findFragmentByTag("tab_${StandardCategory.HOME.key}") as? HomeFragment
                        home?.focusHeroPlayIfIdle()
                    }
                    .start()
            }
        }, 260L)
    }
}
