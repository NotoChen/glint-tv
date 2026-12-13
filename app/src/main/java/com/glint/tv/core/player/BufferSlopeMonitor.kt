package com.glint.tv.core.player

/**
 * Predictive buffer-slope & frozen-playback monitor inspired by PandaTv's BufferRules & PlaybackProgressPolicy.
 * - Tracks a rolling 30s window of buffer headroom (`bufferedPosition - currentPosition`).
 * - Triggers [RecoveryAction.PREVENTIVE_KEEP_PLAYING] when headroom is critically low AND draining,
 *   allowing the player to resolve & warm a replacement source in the background WITHOUT pausing playback.
 * - Triggers [RecoveryAction.FROZEN_PLAYBACK] when playback is nominally READY/playing yet position is frozen for 20s.
 * - Never false-triggers once the stream is buffered to end (`bufferedToEnd == true`).
 */
class BufferSlopeMonitor {

    enum class RecoveryAction {
        NONE,
        PREVENTIVE_KEEP_PLAYING,
        FROZEN_PLAYBACK
    }

    data class BufferSample(
        val atMs: Long,
        val aheadSec: Double,
        val positionMs: Long,
        val bufferedToEnd: Boolean
    )

    companion object {
        private const val WINDOW_MS = 30_000L
        private const val SLOPE_MIN_SPAN_MS = 5_000L
        private const val LOW_HEADROOM_SEC = 3.5
        private const val DRAIN_SLOPE_THRESHOLD = -0.12
        private const val LOW_PERSIST_MS = 4_000L
        private const val FROZEN_POSITION_MS = 20_000L
        private const val BUFFERED_TO_END_MARGIN_MS = 2_500L
        private const val PREVENTIVE_COOLDOWN_MS = 35_000L
    }

    private val samples = ArrayDeque<BufferSample>()
    private var lowHeadroomSinceMs = 0L
    private var lastPositionMs = -1L
    private var lastPositionMoveAtMs = 0L
    private var lastPreventiveTriggerAtMs = 0L

    fun reset() {
        samples.clear()
        lowHeadroomSinceMs = 0L
        lastPositionMs = -1L
        lastPositionMoveAtMs = 0L
    }

    fun evaluate(
        nowMs: Long,
        positionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        playWhenReady: Boolean,
        isReadyState: Boolean
    ): RecoveryAction {
        val bufferedToEnd = durationMs > 0L && (durationMs - bufferedPositionMs) <= BUFFERED_TO_END_MARGIN_MS
        if (!playWhenReady || bufferedToEnd) {
            lowHeadroomSinceMs = 0L
            lastPositionMoveAtMs = nowMs
            lastPositionMs = positionMs
            return RecoveryAction.NONE
        }

        // 1. Frozen-position watchdog while nominally in READY state
        if (isReadyState) {
            if (lastPositionMs < 0L || kotlin.math.abs(positionMs - lastPositionMs) >= 200L) {
                lastPositionMs = positionMs
                lastPositionMoveAtMs = nowMs
            } else if (lastPositionMoveAtMs > 0L && nowMs - lastPositionMoveAtMs >= FROZEN_POSITION_MS) {
                lastPositionMoveAtMs = nowMs
                return RecoveryAction.FROZEN_PLAYBACK
            }
        } else {
            lastPositionMoveAtMs = nowMs
        }

        if (!isPlaying) {
            lowHeadroomSinceMs = 0L
            return RecoveryAction.NONE
        }

        val aheadSec = ((bufferedPositionMs - positionMs).coerceAtLeast(0L)) / 1000.0
        samples.addLast(BufferSample(nowMs, aheadSec, positionMs, bufferedToEnd))
        while (samples.size > 1 && nowMs - samples.first().atMs > WINDOW_MS) {
            samples.removeFirst()
        }

        if (aheadSec < LOW_HEADROOM_SEC) {
            if (lowHeadroomSinceMs == 0L) lowHeadroomSinceMs = nowMs
        } else {
            lowHeadroomSinceMs = 0L
            return RecoveryAction.NONE
        }

        if (nowMs - lowHeadroomSinceMs < LOW_PERSIST_MS) return RecoveryAction.NONE
        if (lastPreventiveTriggerAtMs > 0L && nowMs - lastPreventiveTriggerAtMs < PREVENTIVE_COOLDOWN_MS) return RecoveryAction.NONE

        val slope = computeSlopeSecPerSec(nowMs)
        if (slope != null && slope <= DRAIN_SLOPE_THRESHOLD) {
            lastPreventiveTriggerAtMs = nowMs
            lowHeadroomSinceMs = 0L
            return RecoveryAction.PREVENTIVE_KEEP_PLAYING
        }
        return RecoveryAction.NONE
    }

    fun computeSlopeSecPerSec(nowMs: Long): Double? {
        if (samples.size < 2) return null
        val newest = samples.last()
        var baseline: BufferSample? = null
        for (s in samples) {
            if (nowMs - s.atMs >= SLOPE_MIN_SPAN_MS) {
                baseline = s
            } else {
                break
            }
        }
        val ref = baseline ?: return null
        val dtSec = (newest.atMs - ref.atMs) / 1000.0
        if (dtSec <= 0.5) return null
        return (newest.aheadSec - ref.aheadSec) / dtSec
    }
}
