package com.glint.tv.core.player

import android.content.Context
import com.glint.tv.core.storage.AtomicFileStore
import org.json.JSONArray
import java.io.File
import kotlin.math.abs

/**
 * Tracks a burst of manual viewer seeks in the opening minutes of an episode and confirms the
 * skipped intro range once the viewer continues watching smoothly at the destination for 7s.
 * Only explicit user seeks train this detector — automatic seeks never feed back into it.
 */
class OpeningSeekDetector {
    companion object {
        const val MAX_INTRO_START_SEC = 120.0
        const val MAX_INTRO_END_SEC = 210.0
        const val MIN_INTRO_LENGTH_SEC = 25.0
        const val CONFIRM_WATCH_SEC = 7.0
    }

    private var pendingStartSec: Double? = null
    private var pendingEndSec: Double? = null

    fun onManualSeek(fromSec: Double, toSec: Double) {
        val prevStart = pendingStartSec
        val prevEnd = pendingEndSec
        val anchorStart = if (prevStart != null && prevEnd != null && fromSec in prevStart..(prevEnd + CONFIRM_WATCH_SEC)) {
            prevStart
        } else {
            fromSec
        }
        if (toSec > anchorStart && anchorStart in 0.0..MAX_INTRO_START_SEC && toSec <= MAX_INTRO_END_SEC) {
            pendingStartSec = anchorStart
            pendingEndSec = toSec
        } else {
            clear()
        }
    }

    fun onPlaybackProgress(positionSec: Double): Pair<Double, Double>? {
        val start = pendingStartSec ?: return null
        val end = pendingEndSec ?: return null
        if (positionSec < end + CONFIRM_WATCH_SEC) return null
        clear()
        return if (end - start >= MIN_INTRO_LENGTH_SEC) start to end else null
    }

    fun clear() {
        pendingStartSec = null
        pendingEndSec = null
    }
}

/**
 * Self-learning per-series intro/outro memory inspired by PandaTv's ChapterHistory.
 * When a viewer skips similar intro/outro ranges across 2 consecutive episodes of a series
 * (within 8-10s tolerance and compatible episode duration), episode 3+ skips automatically!
 */
class ChapterHistory(
    private val readRaw: () -> String?,
    private val writeRaw: (String) -> Unit
) {
    companion object {
        private const val MIN_EPISODE_SEC = 300.0
        private const val MAX_INTRO_START_SEC = 120.0
        private const val MAX_INTRO_END_SEC = 210.0
        private const val MIN_INTRO_LEN_SEC = 25.0
        private const val MIN_OUTRO_LEN_SEC = 20.0
        private const val MAX_OUTRO_LEN_SEC = 240.0
        private const val MAX_ENTRIES = 128

        fun create(context: Context): ChapterHistory {
            val file = File(context.filesDir, "glint_chapter_history_v1.json")
            return ChapterHistory(
                readRaw = { AtomicFileStore.readWithBackupFallback(file) },
                writeRaw = { text ->
                    runCatching { AtomicFileStore.writeAtomic(file, text.toByteArray(Charsets.UTF_8)) }
                }
            )
        }
    }

    private data class Observation(
        val seriesKey: String,
        val episodeNum: Int,
        val durationSec: Double,
        val introStartSec: Double?,
        val introEndSec: Double?,
        val outroLenSec: Double?
    )

    @Volatile
    private var cached: MutableList<Observation>? = null

    @Synchronized
    fun recordOpening(seriesKey: String, episodeNum: Int, durationSec: Double, startSec: Double, endSec: Double) {
        if (seriesKey.isBlank() || episodeNum <= 0 || durationSec < MIN_EPISODE_SEC) return
        if (!isValidIntro(startSec, endSec)) return
        save(Observation(seriesKey, episodeNum, durationSec, startSec, endSec, null))
    }

    @Synchronized
    fun recordClosing(seriesKey: String, episodeNum: Int, durationSec: Double, remainingOutroSec: Double) {
        if (seriesKey.isBlank() || episodeNum <= 0 || durationSec < MIN_EPISODE_SEC) return
        if (remainingOutroSec !in MIN_OUTRO_LEN_SEC..MAX_OUTRO_LEN_SEC) return
        save(Observation(seriesKey, episodeNum, durationSec, null, null, remainingOutroSec))
    }

    @Synchronized
    fun predictMarks(seriesKey: String, episodeNum: Int, durationSec: Double): ChapterMarks {
        if (seriesKey.isBlank() || episodeNum <= 1 || durationSec < MIN_EPISODE_SEC) return ChapterMarks()
        val earlier = load().filter { it.seriesKey == seriesKey && it.episodeNum < episodeNum }
            .sortedByDescending { it.episodeNum }

        val introPair = consecutiveCompatiblePair(earlier.filter { it.introStartSec != null && it.introEndSec != null }, durationSec)
        val outroPair = consecutiveCompatiblePair(earlier.filter { it.outroLenSec != null }, durationSec)

        var learnedIntroStart: Double? = null
        var learnedIntroEnd: Double? = null
        if (introPair.size == 2) {
            val s0 = introPair[0].introStartSec!!
            val s1 = introPair[1].introStartSec!!
            val e0 = introPair[0].introEndSec!!
            val e1 = introPair[1].introEndSec!!
            if (abs(s0 - s1) <= 10.0 && abs(e0 - e1) <= 8.0) {
                val safeStart = maxOf(s0, s1)
                val safeEnd = minOf(e0, e1)
                if (isValidIntro(safeStart, safeEnd)) {
                    learnedIntroStart = safeStart
                    learnedIntroEnd = safeEnd
                }
            }
        }

        var learnedOutroStart: Double? = null
        if (outroPair.size == 2) {
            val c0 = outroPair[0].outroLenSec!!
            val c1 = outroPair[1].outroLenSec!!
            if (abs(c0 - c1) <= 8.0) {
                val outroStart = durationSec - minOf(c0, c1)
                if (outroStart > (learnedIntroEnd ?: 0.0) + 60.0) {
                    learnedOutroStart = outroStart
                }
            }
        }
        return ChapterMarks(learnedIntroStart, learnedIntroEnd, learnedOutroStart)
    }

    private fun consecutiveCompatiblePair(list: List<Observation>, durationSec: Double): List<Observation> {
        val pair = list.take(2)
        if (pair.size != 2) return emptyList()
        if (pair[0].episodeNum != pair[1].episodeNum + 1) return emptyList()
        if (!compatibleDuration(pair[0].durationSec, durationSec)) return emptyList()
        if (!compatibleDuration(pair[1].durationSec, durationSec)) return emptyList()
        if (!compatibleDuration(pair[0].durationSec, pair[1].durationSec)) return emptyList()
        return pair
    }

    private fun compatibleDuration(a: Double, b: Double): Boolean =
        abs(a - b) <= minOf(90.0, minOf(a, b) * 0.08)

    private fun isValidIntro(start: Double, end: Double): Boolean =
        start in 0.0..MAX_INTRO_START_SEC && end <= MAX_INTRO_END_SEC && (end - start) >= MIN_INTRO_LEN_SEC

    private fun save(obs: Observation) {
        val list = load()
        val prev = list.firstOrNull {
            it.seriesKey == obs.seriesKey && it.episodeNum == obs.episodeNum && abs(it.durationSec - obs.durationSec) <= 3.0
        }
        list.removeAll { it.seriesKey == obs.seriesKey && it.episodeNum == obs.episodeNum }
        list.add(
            obs.copy(
                introStartSec = obs.introStartSec ?: prev?.introStartSec,
                introEndSec = obs.introEndSec ?: prev?.introEndSec,
                outroLenSec = obs.outroLenSec ?: prev?.outroLenSec
            )
        )
        while (list.size > MAX_ENTRIES) list.removeAt(0)
        val arr = JSONArray()
        for (it in list) {
            arr.put(JSONArray().apply {
                put(it.seriesKey)
                put(it.episodeNum)
                put(it.durationSec)
                put(it.introStartSec ?: JSONObjectNull)
                put(it.introEndSec ?: JSONObjectNull)
                put(it.outroLenSec ?: JSONObjectNull)
            })
        }
        writeRaw(arr.toString())
    }

    private fun load(): MutableList<Observation> {
        cached?.let { return it }
        val out = ArrayList<Observation>()
        val raw = readRaw()
        if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONArray(i) ?: continue
                    if (row.length() < 6) continue
                    val key = row.optString(0)
                    val ep = row.optInt(1, 0)
                    val dur = row.optDouble(2, 0.0)
                    val iStart = if (row.isNull(3)) null else row.optDouble(3)
                    val iEnd = if (row.isNull(4)) null else row.optDouble(4)
                    val oLen = if (row.isNull(5)) null else row.optDouble(5)
                    if (key.isNotBlank() && ep > 0 && dur > 0.0) {
                        out.add(Observation(key, ep, dur, iStart, iEnd, oLen))
                    }
                }
            }
        }
        cached = out
        return out
    }
}

private val JSONObjectNull: Any = org.json.JSONObject.NULL
