package com.glint.tv.core.player

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Pure JVM HLS chapter detector inspired by PandaTv's ChapterReader.
 * Extracts intro/outro chapter bounds from `#EXT-X-DATERANGE` + `#EXT-X-PROGRAM-DATE-TIME`
 * and merges them cleanly with user manual skip preferences.
 */
data class ChapterMarks(
    val introStartSec: Double? = null,
    val introEndSec: Double? = null,
    val outroStartSec: Double? = null
) {
    val hasIntro: Boolean get() = introEndSec != null && introEndSec > (introStartSec ?: 0.0)
    val hasOutro: Boolean get() = outroStartSec != null && outroStartSec > 0.0

    fun effectiveIntroEndSec(manualIntroSec: Int, durationSec: Double): Double? {
        if (durationSec <= 30.0) return null
        if (manualIntroSec > 0 && manualIntroSec < durationSec * 0.4) {
            return manualIntroSec.toDouble()
        }
        val end = introEndSec ?: return null
        val start = (introStartSec ?: 0.0).coerceAtLeast(0.0)
        return if (end > start + 2.0 && end < durationSec * 0.45) end else null
    }

    fun effectiveOutroStartSec(manualOutroSec: Int, durationSec: Double): Double? {
        if (durationSec <= 30.0) return null
        if (manualOutroSec > 0 && manualOutroSec < durationSec * 0.4) {
            return durationSec - manualOutroSec
        }
        val outro = outroStartSec ?: return null
        return if (outro > durationSec * 0.5 && outro < durationSec - 2.0) outro else null
    }
}

object ChapterReader {
    private val ATTR_RE = Regex("""(?:^|,)([A-Z0-9-]+)=("([^"]*)"|[^,]+)""")
    private val ISO_RE = Regex("""^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$""")

    private fun parseEpochSeconds(value: String?): Double? {
        val m = ISO_RE.matchEntire(value.orEmpty().trim()) ?: return null
        val zone = if (m.groupValues[3] == "Z") "+0000" else m.groupValues[3].replace(":", "")
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply { isLenient = false }
        val baseMs = runCatching { fmt.parse(m.groupValues[1] + zone)?.time }.getOrNull() ?: return null
        val frac = m.groupValues[2]
        val fracSec = if (frac.isNotEmpty()) "0.$frac".toDoubleOrNull() ?: 0.0 else 0.0
        return baseMs / 1000.0 + fracSec
    }

    private fun classifyKind(label: String?): String? = when (label?.trim()?.lowercase(Locale.ROOT)) {
        "intro", "opening", "opening credits", "opening_credits", "片头", "片头曲", "op" -> "intro"
        "outro", "credits", "closing credits", "end credits", "closing_credits", "片尾", "片尾曲", "ed" -> "outro"
        else -> null
    }

    fun parseHls(playlistText: String): ChapterMarks {
        if ("#EXT-X-DATERANGE:" !in playlistText || "#EXT-X-ENDLIST" !in playlistText) {
            return ChapterMarks()
        }
        val anchors = ArrayList<Pair<Double, Double>>()
        val ranges = ArrayList<Map<String, String>>()
        var duration = 0.0

        for (raw in playlistText.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> {
                    parseEpochSeconds(line.substringAfter(':'))?.let { anchors.add(it to duration) }
                }
                line.startsWith("#EXTINF:") -> {
                    val d = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                    if (d == null || !d.isFinite() || d <= 0.0) return ChapterMarks()
                    duration += d
                }
                line.startsWith("#EXT-X-DATERANGE:") -> {
                    val attrs = ATTR_RE.findAll(line.substringAfter(':')).associate {
                        it.groupValues[1] to it.groupValues[2].removeSurrounding("\"")
                    }
                    ranges.add(attrs)
                }
            }
        }
        if (duration <= 0.0 || anchors.isEmpty() || ranges.isEmpty()) return ChapterMarks()

        var introStart: Double? = null
        var introEnd: Double? = null
        var outroStart: Double? = null

        for (r in ranges) {
            val kind = classifyKind(r["X-TITLE"]) ?: classifyKind(r["CLASS"]?.substringAfterLast('.')) ?: continue
            val startEpoch = parseEpochSeconds(r["START-DATE"]) ?: continue
            val anchor = anchors.lastOrNull { it.first <= startEpoch } ?: continue
            val startSec = startEpoch - anchor.first + anchor.second
            if (startSec < 0.0 || startSec >= duration) continue

            val lengthSec = parseEpochSeconds(r["END-DATE"])?.let { it - startEpoch }
                ?: r["DURATION"]?.toDoubleOrNull()
            if (lengthSec != null && (!lengthSec.isFinite() || lengthSec <= 0.0 || startSec + lengthSec > duration + 0.5)) {
                continue
            }

            if (kind == "intro" && lengthSec != null && startSec + lengthSec < duration) {
                introStart = startSec
                introEnd = startSec + lengthSec
            } else if (kind == "outro" && startSec > 0.0 && (lengthSec == null || startSec + lengthSec >= duration - 1.0)) {
                outroStart = startSec
            }
        }
        return ChapterMarks(introStart, introEnd, outroStart)
    }
}
