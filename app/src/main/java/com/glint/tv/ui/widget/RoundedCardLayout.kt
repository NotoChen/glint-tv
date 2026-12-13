package com.glint.tv.ui.widget

import android.content.Context
import android.graphics.Outline
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout

/**
 * Hardware-clipped concentric rounded card container (pure dp, zero AutoSize).
 * Supports both TV D-Pad focus and Mouse hover/click with smooth Apple TV scale elevation.
 */
class RoundedCardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var cornerRadiusDp: Float = 16f
        set(value) {
            field = value
            invalidateOutline()
        }

    var focusScale: Float = 1.065f
    var onActiveListener: (() -> Unit)? = null
    var onFocusStateChanged: ((Boolean) -> Unit)? = null

    companion object {
        private val FOCUS_IN_INTERPOLATOR = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)
        private val FOCUS_OUT_INTERPOLATOR = DecelerateInterpolator(2.0f)
    }

    init {
        val androidNs = "http://schemas.android.com/apk/res/android"
        if (attrs?.getAttributeValue(androidNs, "focusable") == null) {
            isFocusable = true
        }
        if (attrs?.getAttributeValue(androidNs, "clickable") == null) {
            isClickable = true
        }
        if (attrs?.getAttributeValue(androidNs, "focusableInTouchMode") == null) {
            isFocusableInTouchMode = false
        }
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    cornerRadiusDp,
                    view.resources.displayMetrics
                )
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        animateFocusState(gainFocus)
        if (gainFocus) onActiveListener?.invoke()
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER -> {
                isHovered = true
                animateFocusState(true)
                onActiveListener?.invoke()
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                isHovered = false
                if (!isFocused) animateFocusState(false)
            }
        }
        return super.onHoverEvent(event)
    }

    private fun animateFocusState(active: Boolean) {
        val targetScale = if (active) focusScale else 1.0f
        if (com.glint.tv.ui.common.TvMotion.richAnimationsEnabled(context)) {
            // Pure GPU matrix transform (scaleX/scaleY only) — avoids per-frame Mali shadow re-rasterization
            animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(if (active) 165L else 125L)
                .setInterpolator(if (active) FOCUS_IN_INTERPOLATOR else FOCUS_OUT_INTERPOLATOR)
                .start()
        } else {
            animate().cancel()
            scaleX = targetScale
            scaleY = targetScale
        }
        onFocusStateChanged?.invoke(active)
    }
}
