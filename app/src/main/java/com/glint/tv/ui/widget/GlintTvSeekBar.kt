package com.glint.tv.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import androidx.appcompat.widget.AppCompatSeekBar

/**
 * Custom Obsidian × Warm Champagne TV SeekBar inspired by PandaTv's TvSeekBar:
 * - Renders a clean 3-layer cinema track (obsidian base, porcelain-mist buffer, champagne->ivory played)
 * - Displays subtle warm champagne chapter zones + hairline ticks for detected/learned intro & outro
 * - Expands the thumb with a soft champagne halo when focused by the TV remote D-Pad.
 */
class GlintTvSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val chapterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66E5C07B")
    }
    private val chapterTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#DDE5C07B")
    }
    private val thumbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#44E5C07B")
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F7F6F2")
    }

    private val trackRadiusIdle = dp(2.2f)
    private val trackRadiusFocused = dp(3.0f)
    private val thumbRadiusIdle = dp(6.0f)
    private val thumbRadiusFocused = dp(8.5f)
    private val tickHalfWidth = dp(1.0f)

    private var introEndFraction: Float = 0f
    private var outroStartFraction: Float = 0f

    init {
        setBackgroundColor(Color.TRANSPARENT)
        // Suppress default Android SeekBar drawables so our custom canvas owns the exact cinema look
        thumb = null
    }

    fun setChapterZones(introEndFrac: Float, outroStartFrac: Float) {
        val nextIntro = introEndFrac.coerceIn(0f, 0.45f)
        val nextOutro = outroStartFrac.coerceIn(0f, 1f).let { if (it in 0.5f..0.995f) it else 0f }
        if (nextIntro != introEndFraction || nextOutro != outroStartFraction) {
            introEndFraction = nextIntro
            outroStartFraction = nextOutro
            invalidate()
        }
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    private var cachedGradient: LinearGradient? = null
    private var cachedGradStart = -1f
    private var cachedGradEnd = -1f
    private var cachedGradCy = -1f

    @Synchronized
    override fun onDraw(canvas: Canvas) {
        val start = paddingLeft.toFloat() + thumbRadiusFocused
        val end = (width - paddingRight).toFloat() - thumbRadiusFocused
        if (end <= start) return
        val span = end - start
        val cy = height * 0.5f
        val focused = isEnabled && (hasFocus() || isPressed)
        val r = if (focused) trackRadiusFocused else trackRadiusIdle

        val safeMax = max.coerceAtLeast(1).toFloat()
        val playedX = start + span * (progress.coerceIn(0, max) / safeMax)
        val bufferedX = start + span * (secondaryProgress.coerceIn(0, max) / safeMax)

        // 1. Base obsidian-glass track
        trackPaint.shader = null
        trackPaint.color = Color.parseColor("#2EFFFFFF")
        canvas.drawRoundRect(start, cy - r, end, cy + r, r, r, trackPaint)

        // 2. Buffered mist bar
        if (bufferedX > start) {
            trackPaint.color = Color.parseColor("#52F7F6F2")
            canvas.drawRoundRect(start, cy - r, bufferedX.coerceAtMost(end), cy + r, r, r, trackPaint)
        }

        // 3. Intro / Outro chapter zone overlays & crisp champagne ticks
        if (introEndFraction > 0.005f) {
            val introX = start + span * introEndFraction
            canvas.drawRoundRect(start, cy - r, introX, cy + r, r, r, chapterPaint)
            canvas.drawRect(introX - tickHalfWidth, cy - r * 2.1f, introX + tickHalfWidth, cy + r * 2.1f, chapterTickPaint)
        }
        if (outroStartFraction > 0.5f) {
            val outroX = start + span * outroStartFraction
            canvas.drawRoundRect(outroX, cy - r, end, cy + r, r, r, chapterPaint)
            canvas.drawRect(outroX - tickHalfWidth, cy - r * 2.1f, outroX + tickHalfWidth, cy + r * 2.1f, chapterTickPaint)
        }

        // 4. Played warm champagne -> warm porcelain ivory gradient bar (cached to avoid per-frame GC)
        if (playedX > start) {
            if (cachedGradient == null || cachedGradStart != start || cachedGradEnd != playedX || cachedGradCy != cy) {
                cachedGradStart = start
                cachedGradEnd = playedX
                cachedGradCy = cy
                cachedGradient = LinearGradient(
                    start, cy, playedX, cy,
                    Color.parseColor("#E5C07B"),
                    Color.parseColor("#F7F6F2"),
                    Shader.TileMode.CLAMP
                )
            }
            trackPaint.shader = cachedGradient
            canvas.drawRoundRect(start, cy - r, playedX.coerceAtMost(end), cy + r, r, r, trackPaint)
            trackPaint.shader = null
        }

        // 5. Porcelain thumb with focus halo
        if (isEnabled) {
            val tr = if (focused) thumbRadiusFocused else thumbRadiusIdle
            if (focused) {
                canvas.drawCircle(playedX, cy, tr * 1.65f, thumbHaloPaint)
            }
            canvas.drawCircle(playedX, cy, tr, thumbPaint)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    companion object {
        fun computeChapterFractions(
            durationSec: Double,
            introEndSec: Double?,
            outroStartSec: Double?
        ): Pair<Float, Float> {
            if (durationSec <= 30.0) return 0f to 0f
            val iFrac = introEndSec?.takeIf { it > 1.0 && it < durationSec * 0.45 }
                ?.let { (it / durationSec).toFloat() } ?: 0f
            val oFrac = outroStartSec?.takeIf { it > durationSec * 0.5 && it < durationSec - 1.0 }
                ?.let { (it / durationSec).toFloat() } ?: 0f
            return iFrac to oFrac
        }
    }
}
