package com.glint.tv.core.player

/**
 * Adaptive playback speed governor inspired by PandaTv's PlaybackSpeedPolicy.
 * Protects 32-bit / constrained TVs during high-speed playback (1.25x - 2.0x):
 * - Drops speed by one step when >=2 buffering stalls happen within 45s OR frame-drop ratio >= 10%
 * - Smoothly restores toward the user's requested speed after 3 consecutive smooth 10s windows (<= 2% drops).
 */
object PlaybackSpeedPolicy {

    val SPEEDS: List<Float> = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    const val WINDOW_MS = 10_000L
    const val BUFFERING_WINDOW_MS = 45_000L
    const val BUFFERING_EVENTS_TO_REDUCE = 2
    private const val MIN_WINDOW_FRAMES = 120
    private const val MIN_DROPPED_FRAMES = 8
    private const val REDUCE_DROP_RATIO = 0.10
    private const val RESTORE_DROP_RATIO = 0.02
    private const val CLEAN_WINDOWS_TO_RESTORE = 3

    data class BufferingWindow(
        val windowStartedAtMs: Long = 0L,
        val events: Int = 0
    )

    data class BufferingDecision(
        val speed: Float,
        val nextWindow: BufferingWindow,
        val changed: Boolean
    )

    data class FrameDecision(
        val speed: Float,
        val cleanWindows: Int,
        val changed: Boolean
    )

    fun observeBuffering(
        currentSpeed: Float,
        requestedSpeed: Float,
        previous: BufferingWindow,
        nowMs: Long
    ): BufferingDecision {
        if (currentSpeed <= 1.0f || requestedSpeed <= 1.0f) {
            return BufferingDecision(currentSpeed, BufferingWindow(), false)
        }
        val inWindow = previous.events > 0 && nowMs >= previous.windowStartedAtMs &&
            (nowMs - previous.windowStartedAtMs) < BUFFERING_WINDOW_MS
        val startedAt = if (inWindow) previous.windowStartedAtMs else nowMs
        val count = if (inWindow) previous.events + 1 else 1
        if (count < BUFFERING_EVENTS_TO_REDUCE) {
            return BufferingDecision(currentSpeed, BufferingWindow(startedAt, count), false)
        }
        val idx = SPEEDS.indexOfFirst { kotlin.math.abs(it - currentSpeed) < 0.01f }
        val next = if (idx > 0) SPEEDS[idx - 1].coerceAtLeast(1.0f) else 1.0f
        val changed = next < currentSpeed - 0.01f
        return BufferingDecision(
            speed = if (changed) next else currentSpeed,
            nextWindow = BufferingWindow(nowMs, 0),
            changed = changed
        )
    }

    fun evaluateFrameWindow(
        currentSpeed: Float,
        requestedSpeed: Float,
        renderedFrames: Int,
        droppedFrames: Int,
        cleanWindows: Int,
        elapsedMs: Long
    ): FrameDecision {
        if (elapsedMs < WINDOW_MS || renderedFrames < 0 || droppedFrames < 0) {
            return FrameDecision(currentSpeed, cleanWindows, false)
        }
        val idx = SPEEDS.indexOfFirst { kotlin.math.abs(it - currentSpeed) < 0.01f }
        if (idx < 0) return FrameDecision(currentSpeed, 0, false)
        val total = renderedFrames + droppedFrames
        if (total < MIN_WINDOW_FRAMES) {
            return if (renderedFrames == 0 && droppedFrames == 0) {
                maybeRestore(currentSpeed, requestedSpeed, cleanWindows + 1, idx)
            } else {
                FrameDecision(currentSpeed, 0, false)
            }
        }
        val ratio = droppedFrames.toDouble() / total.toDouble()
        if (droppedFrames >= MIN_DROPPED_FRAMES && ratio >= REDUCE_DROP_RATIO && currentSpeed > 1.01f) {
            val steppedDown = SPEEDS[idx - 1].coerceAtLeast(1.0f)
            return FrameDecision(steppedDown, 0, steppedDown < currentSpeed - 0.01f)
        }
        return if (ratio <= RESTORE_DROP_RATIO) {
            maybeRestore(currentSpeed, requestedSpeed, cleanWindows + 1, idx)
        } else {
            FrameDecision(currentSpeed, 0, false)
        }
    }

    private fun maybeRestore(
        currentSpeed: Float,
        requestedSpeed: Float,
        cleanWindows: Int,
        currentIndex: Int
    ): FrameDecision {
        if (cleanWindows >= CLEAN_WINDOWS_TO_RESTORE && currentSpeed < requestedSpeed - 0.01f) {
            val reqIdx = SPEEDS.indexOfFirst { kotlin.math.abs(it - requestedSpeed) < 0.01f }
                .takeIf { it >= 0 } ?: currentIndex
            val nextIdx = minOf(currentIndex + 1, reqIdx)
            val nextSpeed = SPEEDS[nextIdx]
            return FrameDecision(nextSpeed, 0, nextSpeed > currentSpeed + 0.01f)
        }
        return FrameDecision(currentSpeed, cleanWindows, false)
    }
}
