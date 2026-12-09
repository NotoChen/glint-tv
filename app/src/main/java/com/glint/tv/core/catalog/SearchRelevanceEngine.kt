package com.glint.tv.core.catalog

import com.glint.tv.core.merge.WorkNormalizer
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.StandardCategory
import kotlin.math.roundToInt

enum class MatchTier(val label: String) {
    EXACT("精准"),
    HIGH("高匹配"),
    PARTIAL("相关")
}

data class ScoredSearchWork(
    val work: CanonicalWork,
    val matchPercent: Int,
    val tier: MatchTier,
    val isShortDramaClone: Boolean,
    val matchReason: String = ""
) {
    val matchLabel: String
        get() = when {
            matchReason.isNotBlank() -> matchReason
            tier == MatchTier.EXACT -> "${matchPercent}% 精准"
            tier == MatchTier.HIGH -> "${matchPercent}% 高匹配"
            else -> "${matchPercent}% 相关"
        }
}

/**
 * Multi-signal search relevance engine inspired by FongMi/TV exact mode, Stremio Top Match,
 * and Jellyfin/BM25 lexical + source-consensus ranking:
 * - Drops completely unrelated spider fallback garbage (0% overlap).
 * - Scores exact canonical matches at 100% (multi-season works like 庆余年 1/2/3 already fold cleanly).
 * - Penalizes clickbait SEO short-drama clones (e.g. "庆余年之帝王业", "流浪地球之大夏战狼")
 *   so they never pollute the default "精准匹配" view unless the user switches to "全部相关".
 */
object SearchRelevanceEngine {

    private val SHORT_DRAMA_KEYWORDS = listOf(
        "短剧", "爽剧", "微剧", "战神", "霸总", "穿越年代", "逆袭", "神豪", "赘婿", "龙王"
    )

    private val LEGIT_EDITION_MARKERS = listOf(
        "特别", "剧场版", "电影版", "番外", "加长", "纪录", "再次冒险", "重制", "修复", "前传", "续集", "篇", "季", "部"
    )

    fun scoreAndRank(
        rawQuery: String,
        works: List<CanonicalWork>,
        isPersonQuery: Boolean = false
    ): List<ScoredSearchWork> {
        val query = rawQuery.trim()
        if (query.isEmpty() || works.isEmpty()) return emptyList()

        val parsedQuery = WorkNormalizer.parse(query)
        val qKey = parsedQuery.canonicalKey
        val qLower = query.lowercase()
        val queryWantsShortDrama = SHORT_DRAMA_KEYWORDS.any { query.contains(it) }

        val scored = ArrayList<ScoredSearchWork>(works.size)
        for (work in works) {
            val tKey = work.canonicalKey
            val tLower = work.displayTitle.lowercase()
            val rawTitles = work.variants.flatMap { v -> v.sources.map { it.rawTitle.lowercase() } }

            // 1. Check lexical title relevance AND director/cast person relevance
            val exactCanonical = (tKey == qKey) || (tLower == qLower)
            val exactRawVariant = rawTitles.any { WorkNormalizer.parse(it).canonicalKey == qKey }
            val startsWithQ = tKey.startsWith(qKey) || tLower.startsWith(qLower)
            val containsQ = tKey.contains(qKey) || tLower.contains(qLower) || rawTitles.any { it.contains(qLower) }
            val charOverlap = computeCharOverlapRatio(qKey, tKey)

            val matchedDirector = qLower.length >= 2 && work.director.lowercase().contains(qLower)
            val matchedCast = qLower.length >= 2 && work.cast.lowercase().contains(qLower)
            val matchedPerson = matchedDirector || matchedCast

            if (!exactCanonical && !exactRawVariant && !containsQ && !matchedPerson && charOverlap < 0.65f) {
                // Spider returned unrelated hot fallback garbage — discard cleanly!
                continue
            }

            // 2. Detect SEO clickbait short-drama clones (e.g. "庆余年之帝王业", "流浪地球之大夏战狼")
            val isShortGenre = work.categoryHint == StandardCategory.SHORT_DRAMA
                || SHORT_DRAMA_KEYWORDS.any { work.genre.contains(it) || work.remarks.contains(it) }
            val suffixAfterQuery = if (tKey.startsWith(qKey) && tKey.length > qKey.length) {
                tKey.substring(qKey.length)
            } else {
                ""
            }
            val isClonePattern = !exactCanonical && !matchedPerson && suffixAfterQuery.startsWith("之") &&
                LEGIT_EDITION_MARKERS.none { suffixAfterQuery.contains(it) }
            val isShortDramaClone = !exactCanonical && !matchedPerson && !queryWantsShortDrama && (isShortGenre || isClonePattern)

            // 3. Compute 0..100 relevance percentage
            val lengthRatio = if (tKey.isNotEmpty()) {
                (qKey.length.toFloat() / tKey.length.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }

            val personReason = when {
                matchedDirector && matchedCast -> "自导自演"
                matchedDirector -> "导演作品"
                matchedCast -> "参演作品"
                else -> ""
            }

            val baseScore = when {
                exactCanonical || exactRawVariant -> 100
                matchedDirector -> if (isPersonQuery) 98 else 94
                matchedCast -> if (isPersonQuery) 97 else 92
                startsWithQ && !isShortDramaClone -> {
                    val hasLegitMarker = LEGIT_EDITION_MARKERS.any { suffixAfterQuery.contains(it) }
                    val rawPct = (76f + lengthRatio * 20f + if (hasLegitMarker) 4f else 0f).roundToInt()
                    rawPct.coerceIn(78, 96)
                }
                containsQ && !isShortDramaClone -> {
                    (58f + lengthRatio * 24f).roundToInt().coerceIn(58, 82)
                }
                isShortDramaClone -> {
                    // Demote clickbait short-drama clones cleanly below precision threshold (< 75%)
                    (40f + lengthRatio * 18f).roundToInt().coerceIn(38, 56)
                }
                else -> {
                    (charOverlap * 68f).roundToInt().coerceIn(40, 68)
                }
            }

            val tier = when {
                baseScore >= 97 -> MatchTier.EXACT
                baseScore >= 76 -> MatchTier.HIGH
                else -> MatchTier.PARTIAL
            }

            scored.add(
                ScoredSearchWork(
                    work = work,
                    matchPercent = baseScore,
                    tier = tier,
                    isShortDramaClone = isShortDramaClone,
                    matchReason = personReason
                )
            )
        }

        // Rank: for person queries rank by rating & recency first; for title queries rank by exact match & consensus
        return if (isPersonQuery) {
            scored.sortedWith(
                compareByDescending<ScoredSearchWork> { it.matchReason.isNotBlank() }
                    .thenByDescending { it.work.rating }
                    .thenByDescending { it.work.yearNumeric }
                    .thenByDescending { it.work.totalSources }
            )
        } else {
            scored.sortedWith(
                compareByDescending<ScoredSearchWork> { it.tier == MatchTier.EXACT }
                    .thenByDescending { it.matchPercent }
                    .thenByDescending { it.work.totalSources }
                    .thenByDescending { it.work.rating }
                    .thenByDescending { it.work.yearNumeric }
            )
        }
    }

    private fun computeCharOverlapRatio(qKey: String, tKey: String): Float {
        if (qKey.isEmpty() || tKey.isEmpty()) return 0f
        var hits = 0
        for (ch in qKey) {
            if (tKey.contains(ch)) hits++
        }
        return hits.toFloat() / qKey.length.toFloat()
    }
}
