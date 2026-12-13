package com.glint.tv.ui.widget

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.glint.tv.ui.common.UiUtils

/**
 * 10-foot TV horizontal LayoutManager inspired by Apple TV+ & Wholphin.
 * Keeps a generous horizontal peek margin (140dp) ahead of the focused card so pressing
 * DPAD_RIGHT/LEFT glides smoothly while always revealing the next 1-2 upcoming posters.
 */
class TvHorizontalLayoutManager(
    context: Context,
    private val peekPaddingDp: Int = 140
) : LinearLayoutManager(context, HORIZONTAL, false) {

    private val peekPx: Int = UiUtils.dp(context, peekPaddingDp)

    init {
        initialPrefetchItemCount = 4
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        val parentLeft = paddingLeft
        val parentRight = width - paddingRight
        val childLeft = child.left + rect.left - child.scrollX
        val childRight = childLeft + rect.width()

        val desiredLeft = parentLeft + peekPx
        val desiredRight = parentRight - peekPx

        val dx = when {
            childRight > desiredRight -> childRight - desiredRight
            childLeft < desiredLeft -> childLeft - desiredLeft
            else -> 0
        }
        if (dx == 0) return false
        if (immediate) {
            parent.scrollBy(dx, 0)
        } else {
            parent.smoothScrollBy(dx, 0)
        }
        return true
    }
}
