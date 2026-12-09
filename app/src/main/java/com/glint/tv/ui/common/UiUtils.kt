package com.glint.tv.ui.common

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.glint.tv.R
import kotlinx.coroutines.launch
import java.security.MessageDigest

object UiUtils {

    private val PLACEHOLDER = ColorDrawable(Color.parseColor("#161B26"))
    private const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    fun enableImmersive(activity: Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        WindowInsetsControllerCompat(activity.window, activity.window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /**
     * Suppresses intrusive third-party spider overlays (e.g. "正在加载 Go 代理 so" / "正在下载 MyCrypto so"
     * progress banners injected directly into Activity decorView or android.R.id.content) while letting
     * the underlying spider proxy initialize silently in the background without crashing.
     */
    fun installSpiderOverlayGuard(activity: Activity) {
        val decor = activity.window?.decorView as? android.view.ViewGroup ?: return
        val guardTagKey = R.id.tvBrand
        if (decor.getTag(guardTagKey) == true) return
        decor.setTag(guardTagKey, true)

        fun neutralizeForeignOverlay(child: android.view.View, hostName: String) {
            android.util.Log.i("SpiderOverlayGuard", "Neutralized foreign spider overlay in $hostName: ${child.javaClass.name}")
            child.visibility = android.view.View.GONE
            child.alpha = 0f
            child.scaleX = 0f
            child.scaleY = 0f
            child.translationY = -10000f
            child.isClickable = false
            child.isFocusable = false
            val lp = child.layoutParams
            if (lp != null) {
                lp.width = 0
                lp.height = 0
                child.layoutParams = lp
            }
            if (child is android.view.ViewGroup) {
                child.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
            child.post {
                child.visibility = android.view.View.GONE
                child.alpha = 0f
            }
        }

        fun isSystemDecorChild(child: android.view.View): Boolean {
            if (child.id == android.R.id.statusBarBackground || child.id == android.R.id.navigationBarBackground) return true
            if (child.findViewById<android.view.View>(android.R.id.content) != null) return true
            val cls = child.javaClass.name
            if (cls.startsWith("com.android.internal.") || cls.startsWith("com.glint.")) return true
            return false
        }

        // 1. Guard window.decorView against spider-injected top banners
        for (i in 0 until decor.childCount) {
            val c = decor.getChildAt(i)
            if (!isSystemDecorChild(c)) {
                neutralizeForeignOverlay(c, "decorView")
            }
        }
        decor.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: android.view.View?, child: android.view.View?) {
                if (child != null && !isSystemDecorChild(child)) {
                    neutralizeForeignOverlay(child, "decorView")
                }
            }
            override fun onChildViewRemoved(parent: android.view.View?, child: android.view.View?) {}
        })

        // 2. Guard android.R.id.content against any second foreign child added on top of our layout root
        val contentRoot = activity.findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        for (i in 1 until contentRoot.childCount) {
            val c = contentRoot.getChildAt(i)
            if (!c.javaClass.name.startsWith("com.glint.")) {
                neutralizeForeignOverlay(c, "contentRoot")
            }
        }
        contentRoot.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: android.view.View?, child: android.view.View?) {
                val vg = parent as? android.view.ViewGroup ?: return
                if (child != null && vg.childCount > 1 && child !== vg.getChildAt(0) &&
                    !child.javaClass.name.startsWith("com.glint.")
                ) {
                    neutralizeForeignOverlay(child, "contentRoot")
                }
            }
            override fun onChildViewRemoved(parent: android.view.View?, child: android.view.View?) {}
        })
    }

    private fun buildGlideModel(rawUrl: String): Any {
        val parts = rawUrl.split("@")
        val cleanUrl = parts[0].trim()
        val headers = LazyHeaders.Builder().addHeader("User-Agent", DEFAULT_UA)
        for (i in 1 until parts.size) {
            val kv = parts[i].split("=", limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank() && kv[1].isNotBlank()) {
                headers.addHeader(kv[0].trim(), kv[1].trim())
            }
        }
        return GlideUrl(cleanUrl, headers.build())
    }

    fun loadPoster(imageView: ImageView, url: String?, fallbackTitle: String = "") {
        val fallback = if (fallbackTitle.isNotBlank()) CinemaPosterFallbackDrawable(fallbackTitle) else PLACEHOLDER
        if (url.isNullOrBlank()) {
            imageView.tag = null
            imageView.setImageDrawable(fallback)
            return
        }
        if (url == imageView.tag) return
        imageView.tag = url
        runCatching {
            Glide.with(imageView)
                .load(buildGlideModel(url))
                .placeholder(fallback)
                .error(fallback)
                .override(320, 480)
                .format(DecodeFormat.PREFER_RGB_565)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .centerCrop()
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean
                    ): Boolean {
                        if (imageView.tag == url) imageView.tag = null
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean = false
                })
                .transition(DrawableTransitionOptions.withCrossFade(150))
                .into(imageView)
        }
    }

    /**
     * Loads a silky cinema-blurred ambient backdrop onto tiny 120×68 RGB_565 bitmaps (~32KB RAM, <2ms CPU)
     * so portraits NEVER show awkwardly sliced faces while delivering rich Apple TV+ color aura!
     */
    fun loadBackdrop(imageView: ImageView, url: String?) {
        if (url.isNullOrBlank()) {
            imageView.tag = null
            imageView.setImageDrawable(ColorDrawable(Color.parseColor("#080A0F")))
            return
        }
        if (url == imageView.tag) return
        imageView.tag = url
        runCatching {
            Glide.with(imageView)
                .load(buildGlideModel(url))
                .override(120, 68)
                .format(DecodeFormat.PREFER_RGB_565)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .transform(CenterCrop(), CinemaBlurTransformation(radius = 8))
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean
                    ): Boolean {
                        if (imageView.tag == url) imageView.tag = null
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean = false
                })
                .transition(DrawableTransitionOptions.withCrossFade(340))
                .into(imageView)
        }
    }

    fun formatEpisodeLabel(rawName: String, fallbackIndex: Int): String {
        val clean = rawName.trim()
        if (clean.isEmpty()) return "第${fallbackIndex + 1}集"
        if (clean.matches(Regex("^\\d{1,4}$"))) return "第${clean}集"
        return clean
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    fun formatLatency(ms: Long): String = when {
        ms <= 0L -> "未测速"
        ms < 1000L -> "${ms}ms"
        else -> String.format("%.1fs", ms / 1000f)
    }

    fun latencyColor(context: Context, ms: Long): Int = when {
        ms in 1..799 -> context.getColor(R.color.sy_accent_green)
        ms in 800..2000 -> context.getColor(R.color.sy_accent_amber)
        ms > 2000 -> context.getColor(R.color.sy_accent_red)
        else -> context.getColor(R.color.sy_text_secondary)
    }

    fun generateQrCode(text: String, sizePx: Int = 360): Bitmap? {
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    fun attachGlassFocusScale(view: android.view.View, scale: Float = 1.055f) {
        val interp = android.view.animation.DecelerateInterpolator(2f)
        fun animate(active: Boolean) {
            view.animate()
                .scaleX(if (active) scale else 1.0f)
                .scaleY(if (active) scale else 1.0f)
                .translationZ(if (active) 10f else 0f)
                .setDuration(150L)
                .setInterpolator(interp)
                .start()
        }
        view.setOnFocusChangeListener { _, hasFocus -> animate(hasFocus) }
        view.setOnHoverListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER -> animate(true)
                android.view.MotionEvent.ACTION_HOVER_EXIT -> if (!view.isFocused) animate(false)
            }
            false
        }
    }

    fun dp(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Apple TV-style long-press OK / right-click quick action menu on any movie/series poster card.
     */
    fun showWorkQuickMenu(
        context: Context,
        work: com.glint.tv.core.model.CanonicalWork,
        onStateChanged: (() -> Unit)? = null
    ) {
        val app = com.glint.tv.GlintApp.instance
        val isWatched = app.database.watchedKeys.contains(work.canonicalKey)
        val firstPerson = work.director.split(Regex("[/,，、|\\s]+")).firstOrNull { it.length >= 2 }
            ?: work.cast.split(Regex("[/,，、|\\s]+")).firstOrNull { it.length >= 2 }

        val options = mutableListOf<Pair<String, () -> Unit>>(
            "▶ 立即全屏播放" to {
                context.startActivity(
                    com.glint.tv.ui.detail.DetailActivity.createIntent(context, work, autoPlay = true)
                )
            },
            "☆ 收藏 / 取消追剧" to {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                    app.database.toggleFavorite(work)
                    onStateChanged?.invoke()
                }
            },
            (if (isWatched) "✕ 取消「已看」标记" else "✓ 标记为「已看」") to {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                    if (isWatched) {
                        app.database.watchedKeys.remove(work.canonicalKey)
                        app.database.deleteHistory(work.canonicalKey)
                    } else {
                        app.database.watchedKeys.add(work.canonicalKey)
                        app.database.upsertHistory(
                            com.glint.tv.core.db.WatchHistoryEntity(
                                canonicalKey = work.canonicalKey,
                                displayTitle = work.displayTitle,
                                pic = work.pic,
                                year = work.year,
                                area = work.area,
                                siteKey = work.primarySource?.siteKey.orEmpty(),
                                siteName = work.primarySource?.siteName.orEmpty(),
                                repoTag = work.primarySource?.repoTag.orEmpty(),
                                vodId = work.primarySource?.vodId.orEmpty(),
                                seasonLabel = "",
                                flagName = "",
                                episodeIndex = 0,
                                episodeName = "已看完",
                                positionMs = 100L,
                                durationMs = 100L,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    onStateChanged?.invoke()
                }
            }
        )
        if (!firstPerson.isNullOrBlank()) {
            options.add("🎬 搜索「$firstPerson」全部作品" to {
                context.startActivity(
                    android.content.Intent(context, com.glint.tv.ui.search.SearchActivity::class.java).apply {
                        putExtra(com.glint.tv.ui.search.SearchActivity.EXTRA_QUERY, firstPerson)
                        putExtra(com.glint.tv.ui.search.SearchActivity.EXTRA_IS_PERSON, true)
                    }
                )
            })
        }

        androidx.appcompat.app.AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(work.displayTitle)
            .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                options.getOrNull(which)?.second?.invoke()
            }
            .show()
    }
}

/**
 * Ultra-fast, zero-dependency 2-pass separable box blur for Glide ambient cinema backdrops.
 * Operating on 120×68 bitmaps takes <1.5ms and ~32KB RAM on Android 11 32-bit TVs.
 */
class CinemaBlurTransformation(private val radius: Int = 8) : BitmapTransformation() {

    companion object {
        private const val ID = "com.glint.tv.CinemaBlurTransformation.v1"
    }

    override fun transform(pool: BitmapPool, toTransform: Bitmap, outWidth: Int, outHeight: Int): Bitmap {
        val w = toTransform.width.coerceAtLeast(1)
        val h = toTransform.height.coerceAtLeast(1)
        val pixels = IntArray(w * h)
        val tmp = IntArray(w * h)
        toTransform.getPixels(pixels, 0, w, 0, 0, w, h)

        val r = radius.coerceIn(2, 16)
        // Two passes of separable box blur approximate a smooth Gaussian blur
        repeat(2) {
            boxBlurHorizontal(pixels, tmp, w, h, r)
            boxBlurVertical(tmp, pixels, w, h, r)
        }

        val out = pool.get(w, h, Bitmap.Config.RGB_565)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var rSum = 0; var gSum = 0; var bSum = 0
            for (i in -r..r) {
                val p = src[row + i.coerceIn(0, w - 1)]
                rSum += (p shr 16) and 0xFF
                gSum += (p shr 8) and 0xFF
                bSum += p and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val addP = src[row + (x + r + 1).coerceIn(0, w - 1)]
                val subP = src[row + (x - r).coerceIn(0, w - 1)]
                rSum += ((addP shr 16) and 0xFF) - ((subP shr 16) and 0xFF)
                gSum += ((addP shr 8) and 0xFF) - ((subP shr 8) and 0xFF)
                bSum += (addP and 0xFF) - (subP and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (x in 0 until w) {
            var rSum = 0; var gSum = 0; var bSum = 0
            for (i in -r..r) {
                val p = src[i.coerceIn(0, h - 1) * w + x]
                rSum += (p shr 16) and 0xFF
                gSum += (p shr 8) and 0xFF
                bSum += p and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val addP = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                val subP = src[(y - r).coerceIn(0, h - 1) * w + x]
                rSum += ((addP shr 16) and 0xFF) - ((subP shr 16) and 0xFF)
                gSum += ((addP shr 8) and 0xFF) - ((subP shr 8) and 0xFF)
                bSum += (addP and 0xFF) - (subP and 0xFF)
            }
        }
    }

    override fun equals(other: Any?): Boolean = other is CinemaBlurTransformation && other.radius == radius
    override fun hashCode(): Int = ID.hashCode() * 31 + radius
    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        messageDigest.update("$ID:$radius".toByteArray(Charsets.UTF_8))
    }
}

/**
 * Editorial dark gradient typographic poster fallback when a spider poster URL is blank or 404s.
 */
class CinemaPosterFallbackDrawable(private val title: String) : Drawable() {
    private val palettes = arrayOf(
        intArrayOf(Color.parseColor("#1B2438"), Color.parseColor("#0D111A")),
        intArrayOf(Color.parseColor("#261D35"), Color.parseColor("#110D18")),
        intArrayOf(Color.parseColor("#182A2E"), Color.parseColor("#0B1316")),
        intArrayOf(Color.parseColor("#2D211C"), Color.parseColor("#140E0C")),
        intArrayOf(Color.parseColor("#1C2530"), Color.parseColor("#0E131B"))
    )
    private val palette = palettes[kotlin.math.abs(title.hashCode()) % palettes.size]
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textAlign = Paint.Align.CENTER
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        bgPaint.shader = LinearGradient(
            0f, 0f, b.width().toFloat(), b.height().toFloat(),
            palette[0], palette[1], Shader.TileMode.CLAMP
        )
        canvas.drawRect(b, bgPaint)

        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val clean = title.trim()
        textPaint.textSize = (b.width() * 0.135f).coerceIn(18f, 36f)
        if (clean.length <= 6) {
            canvas.drawText(clean, cx, cy, textPaint)
        } else {
            val mid = (clean.length / 2).coerceAtLeast(4)
            canvas.drawText(clean.take(mid), cx, cy - textPaint.textSize * 0.45f, textPaint)
            canvas.drawText(clean.drop(mid).take(8), cx, cy + textPaint.textSize * 0.85f, textPaint)
        }
        subPaint.textSize = (b.width() * 0.068f).coerceIn(11f, 18f)
        canvas.drawText("掠影 · GLINT", cx, b.bottom - b.height() * 0.14f, subPaint)
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        textPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        textPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
