package com.glint.tv.core.player

import java.util.Locale

/**
 * Lightweight timestamp shifter for external `.srt` and `.vtt` subtitles.
 * Enables ±0.5s subtitle sync adjustment cleanly across all Media3 versions without custom TextRenderer hacks.
 */
object SubtitleTimeShifter {

    private val SRT_LINE_RE = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{3})"""
    )

    fun shift(content: String, offsetMs: Long): String {
        if (offsetMs == 0L || content.isBlank()) return content
        val isVtt = content.trimStart().startsWith("WEBVTT", ignoreCase = true)
        val sep = if (isVtt) "." else ","
        return SRT_LINE_RE.replace(content) { m ->
            val startMs = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val newStart = (startMs + offsetMs).coerceAtLeast(0L)
            val newEnd = (endMs + offsetMs).coerceAtLeast(newStart + 100L)
            "${formatMs(newStart, sep)} --> ${formatMs(newEnd, sep)}"
        }
    }

    private fun toMs(h: String, m: String, s: String, ms: String): Long {
        val hh = h.toLongOrNull() ?: 0L
        val mm = m.toLongOrNull() ?: 0L
        val ss = s.toLongOrNull() ?: 0L
        val mss = ms.toLongOrNull() ?: 0L
        return ((hh * 3600L) + (mm * 60L) + ss) * 1000L + mss
    }

    private fun formatMs(totalMs: Long, sep: String): String {
        val clamped = totalMs.coerceAtLeast(0L)
        val hh = clamped / 3_600_000L
        val mm = (clamped % 3_600_000L) / 60_000L
        val ss = (clamped % 60_000L) / 1000L
        val ms = clamped % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d%s%03d", hh, mm, ss, sep, ms)
    }
}
