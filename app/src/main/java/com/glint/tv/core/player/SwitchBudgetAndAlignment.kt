package com.glint.tv.core.player

import kotlin.math.abs

/**
 * Per-episode automatic failover budget & cooldown guard + cross-source duration alignment checker
 * inspired by PandaTv's SwitchBudgetRules & AlignmentRules.
 */
class SwitchBudgetTracker(
    private val maxAutoSwitchesPerEpisode: Int = 4,
    private val minIntervalMs: Long = 8_000L,
    private val failedCooldownMs: Long = 120_000L
) {
    data class Decision(
        val allowed: Boolean,
        val reason: String? = null,
        val attemptsUsed: Int = 0
    )

    private val autoSwitchTimestamps = ArrayList<Long>()
    private val cooldownUntilBySite = HashMap<String, Long>()

    fun resetForNewEpisode() {
        autoSwitchTimestamps.clear()
    }

    fun evaluateAutoSwitch(nowMs: Long, isFatalError: Boolean = false): Decision {
        val count = autoSwitchTimestamps.size
        if (count >= maxAutoSwitchesPerEpisode) {
            return Decision(false, "已达到本集自动切源上限", count)
        }
        val last = autoSwitchTimestamps.lastOrNull()
        if (!isFatalError && last != null && nowMs - last < minIntervalMs) {
            return Decision(false, "切源间隔过短，等待当前源缓冲", count)
        }
        return Decision(true, null, count)
    }

    fun recordAutoSwitch(nowMs: Long, failedSiteKey: String? = null) {
        autoSwitchTimestamps.add(nowMs)
        if (!failedSiteKey.isNullOrBlank()) {
            cooldownUntilBySite[failedSiteKey] = nowMs + failedCooldownMs
        }
    }

    fun isSiteInCooldown(siteKey: String, nowMs: Long): Boolean {
        val until = cooldownUntilBySite[siteKey] ?: return false
        if (nowMs >= until) {
            cooldownUntilBySite.remove(siteKey)
            return false
        }
        return true
    }
}

object DurationAlignment {
    private const val RATIO_TOLERANCE = 0.05
    private const val ABS_TOLERANCE_MS = 45_000L

    data class AlignmentResult(
        val safe: Boolean,
        val adjustedResumeMs: Long,
        val deltaSec: Long,
        val warningMessage: String? = null
    )

    /**
     * Checks whether switching from `prevDurationMs` to `newDurationMs` preserves timeline alignment.
     * Prevents blindly seeking past EOF or into wrong scenes when sources differ by intro/cut length.
     */
    fun evaluateSwitch(
        resumePosMs: Long,
        prevDurationMs: Long,
        newDurationMs: Long
    ): AlignmentResult {
        if (resumePosMs <= 0L || newDurationMs <= 0L) {
            return AlignmentResult(true, resumePosMs.coerceAtLeast(0L), 0L)
        }
        if (prevDurationMs <= 0L) {
            val clamped = resumePosMs.coerceAtMost((newDurationMs - 5_000L).coerceAtLeast(0L))
            return AlignmentResult(true, clamped, 0L)
        }

        val absDelta = abs(newDurationMs - prevDurationMs)
        val ratio = absDelta.toDouble() / maxOf(prevDurationMs, 1L).toDouble()
        val deltaSec = (newDurationMs - prevDurationMs) / 1000L

        if (absDelta <= ABS_TOLERANCE_MS || ratio <= RATIO_TOLERANCE) {
            val clamped = resumePosMs.coerceAtMost((newDurationMs - 5_000L).coerceAtLeast(0L))
            return AlignmentResult(true, clamped, deltaSec)
        }

        // Significant duration mismatch (e.g. cut/uncut/different intro): proportional position clamped safely
        val proportional = ((resumePosMs.toDouble() / prevDurationMs.toDouble()) * newDurationMs.toDouble()).toLong()
        val safeTarget = proportional.coerceIn(0L, (newDurationMs - 10_000L).coerceAtLeast(0L))
        val diffMin = abs(deltaSec) / 60L
        val msg = if (diffMin >= 1L) {
            "新源与原源时长相差约 ${diffMin} 分钟，已智能对齐进度"
        } else {
            "新源与原源时长相差 ${abs(deltaSec)} 秒，已自动对齐进度"
        }
        return AlignmentResult(false, safeTarget, deltaSec, msg)
    }
}
