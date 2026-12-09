package com.glint.tv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()

        setupTopNav()
        switchTab(StandardCategory.HOME)
        playCinemaBrandSplash()

        // Listen for remote 9978 pushed search keywords
        lifecycleScope.launch {
            GlintApp.instance.webServer.pushedSearchEvents.collectLatest { keyword ->
                startActivity(Intent(this@MainActivity, SearchActivity::class.java).apply {
                    putExtra(SearchActivity.EXTRA_QUERY, keyword)
                })
            }
        }

        // Listen for remote 9978 direct URL cast requests
        lifecycleScope.launch {
            GlintApp.instance.webServer.castUrlEvents.collectLatest { req ->
                startActivity(PlayerActivity.createDirectCastIntent(this@MainActivity, req.title, req.url))
            }
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onResume() {
        super.onResume()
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

        for (cat in StandardCategory.BROWSE_TABS) {
            val pill = TextView(this, null, 0, R.style.Glint_NavTab).apply {
                text = cat.label
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = UiUtils.dp(this@MainActivity, 2)
                }
                setOnClickListener { switchTab(cat) }
            }
            UiUtils.attachGlassFocusScale(pill, scale = 1.05f)
            binding.llCategoryTabs.addView(pill)
            tabViews[cat] = pill
        }

        UiUtils.attachGlassFocusScale(binding.btnNavSearch, scale = 1.05f)
        UiUtils.attachGlassFocusScale(binding.btnNavHistory, scale = 1.05f)
        UiUtils.attachGlassFocusScale(binding.btnNavSettings, scale = 1.05f)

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

    fun switchTab(category: StandardCategory) {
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
    }

    fun updateAmbientBackdrop(url: String?) {
        UiUtils.loadBackdrop(binding.ivAmbientBackdrop, url)
    }

    private fun playCinemaBrandSplash() {
        val overlay = binding.brandSplashOverlay
        val content = binding.brandSplashContent
        content.alpha = 0f
        content.scaleX = 0.92f
        content.scaleY = 0.92f
        content.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(360L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .start()

        overlay.postDelayed({
            if (!isFinishing && !isDestroyed) {
                overlay.animate()
                    .alpha(0f)
                    .setDuration(420L)
                    .withEndAction { overlay.visibility = android.view.View.GONE }
                    .start()
            }
        }, 900L)
    }
}
