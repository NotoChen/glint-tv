package com.glint.tv.ui.common

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Zero-dependency cinema ambient color extractor inspired by Kodi Arctic Fuse 2 & Projectivy.
 * Samples a tiny grid from a poster Bitmap, selects a mood-rich hue, and clamps it into a deep
 * obsidian cinema luminance range so Hero & Detail surfaces radiate subtle film-matched warmth
 * without adding extra bitmap memory on 32-bit TVs.
 */
object AmbientColorExtractor {

    const val DEFAULT_CINEMA_TINT = 0xFF1A2232.toInt()

    fun extractCinemaTint(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return DEFAULT_CINEMA_TINT
        }
        val stepX = (bitmap.width / 12).coerceAtLeast(1)
        val stepY = (bitmap.height / 12).coerceAtLeast(1)
        val samples = ArrayList<Int>(144)
        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                runCatching { samples.add(bitmap.getPixel(x, y)) }
                x += stepX
            }
            y += stepY
        }
        return extractCinemaTintFromPixels(samples.toIntArray())
    }

    fun extractCinemaTintFromPixels(pixels: IntArray): Int {
        if (pixels.isEmpty()) return DEFAULT_CINEMA_TINT
        val hsv = FloatArray(3)
        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var weightSum = 0.0

        for (px in pixels) {
            if (Color.alpha(px) < 180) continue
            Color.colorToHSV(px, hsv)
            val sat = hsv[1]
            val valLum = hsv[2]
            // Favor saturated mid-tone cinema colors; ignore blown-out whites and pure blacks
            if (valLum < 0.12f || valLum > 0.94f) continue
            val weight = (0.25 + sat * 1.8) * (1.0 - kotlin.math.abs(valLum - 0.52) * 0.9)
            if (weight <= 0.05) continue
            rSum += Color.red(px) * weight
            gSum += Color.green(px) * weight
            bSum += Color.blue(px) * weight
            weightSum += weight
        }
        if (weightSum <= 0.0) return DEFAULT_CINEMA_TINT

        val avgR = (rSum / weightSum).toInt().coerceIn(0, 255)
        val avgG = (gSum / weightSum).toInt().coerceIn(0, 255)
        val avgB = (bSum / weightSum).toInt().coerceIn(0, 255)
        Color.RGBToHSV(avgR, avgG, avgB, hsv)
        // Clamp into refined dark cinema aura (rich mood, never garish neon)
        hsv[1] = hsv[1].coerceIn(0.24f, 0.56f)
        hsv[2] = hsv[2].coerceIn(0.18f, 0.28f)
        return Color.HSVToColor(0xFF, hsv)
    }

    fun applySubtleAuraScrim(targetView: View, cinemaTint: Int) {
        val topLeft = (cinemaTint and 0x00FFFFFF) or 0x66000000
        val center = (cinemaTint and 0x00FFFFFF) or 0x26000000
        val bottomRight = 0xD8050608.toInt()
        val drawable = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(topLeft, center, bottomRight)
        )
        targetView.background = drawable
    }

    /**
     * Smoothly morphs a pure HDR radial cinema spotlight orb over jet-black #050608 OLED canvas
     * (zero milky blurred-photo haze, zero bitmap allocations, 520ms ArgbEvaluator crossfade).
     */
    fun animateRadialCinemaOrb(targetView: View, targetTint: Int) {
        val prevTint = (targetView.tag as? Int) ?: DEFAULT_CINEMA_TINT
        val existingAnim = targetView.getTag(com.glint.tv.R.id.ambientColorOrb) as? android.animation.ValueAnimator
        existingAnim?.cancel()

        val hsv = FloatArray(3)
        Color.colorToHSV(targetTint, hsv)
        // Rich, deep jewel-tone cinema glow (never washed-out milky grey!)
        hsv[1] = hsv[1].coerceIn(0.38f, 0.72f)
        hsv[2] = hsv[2].coerceIn(0.24f, 0.36f)
        val jewelTint = Color.HSVToColor(0xFF, hsv)
        targetView.tag = jewelTint

        fun applyColor(c: Int) {
            val core = (c and 0x00FFFFFF) or 0x68000000
            val mid = (c and 0x00FFFFFF) or 0x20000000
            val edge = 0x00050608
            val gd = (targetView.background as? GradientDrawable)?.takeIf {
                it.gradientType == GradientDrawable.RADIAL_GRADIENT
            } ?: GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                setGradientCenter(0.76f, 0.06f)
                gradientRadius = UiUtils.dp(targetView.context, 620).toFloat()
            }
            gd.colors = intArrayOf(core, mid, edge)
            if (targetView.background !== gd) {
                targetView.background = gd
            }
        }

        if (!TvMotion.richAnimationsEnabled(targetView.context) || prevTint == jewelTint) {
            applyColor(jewelTint)
            return
        }
        val anim = android.animation.ValueAnimator.ofObject(android.animation.ArgbEvaluator(), prevTint, jewelTint).apply {
            duration = 520L
            interpolator = android.view.animation.DecelerateInterpolator(1.8f)
            addUpdateListener { va ->
                applyColor(va.animatedValue as Int)
            }
        }
        targetView.setTag(com.glint.tv.R.id.ambientColorOrb, anim)
        anim.start()
    }
}
