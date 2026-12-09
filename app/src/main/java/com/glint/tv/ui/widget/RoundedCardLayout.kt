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

    var cornerRadiusDp: Float = 14f
        set(value) {
            field = value
            invalidateOutline()
        }

    var focusScale: Float = 1.06f
    var onActiveListener: (() -> Unit)? = null
    var onFocusStateChanged: ((Boolean) -> Unit)? = null

    private val interpolator = DecelerateInterpolator(2f)

    init {
        isFocusable = true
        isClickable = true
        isFocusableInTouchMode = false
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
        val targetZ = if (active) 18f else 0f
        animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .translationZ(targetZ)
            .setDuration(185L)
            .setInterpolator(interpolator)
            .start()
        onFocusStateChanged?.invoke(active)
    }
}
