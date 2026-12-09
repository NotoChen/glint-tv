package com.glint.tv.core.merge

import com.glint.tv.core.config.PanFilter
import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.PlayEpisode
import com.glint.tv.core.model.SourceVodRef
import com.glint.tv.core.model.StandardCategory
import com.glint.tv.core.model.VodItem
import com.glint.tv.core.model.WorkVariant
import java.util.Locale

data class ParsedWorkTitle(
    val canonicalKey: String,
    val baseTitle: String,
    val seasonNumber: Int?,
    val seasonLabel: String,
    val languageLabel: String,
    val versionLabel: String
)

/**
 * Normalizes messy multi-repo video titles so same-work, multi-season, and multi-language entries
 * merge cleanly into a single CanonicalWork card (with ascending season/language switching inside Detail).
 */
object WorkNormalizer {

    private val CN_NUM_MAP = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10
    )

    private val BRACKET_NOISE_REGEX = Regex("[\\[【(（]([^\\]】)）]{1,18})[\\]】)）]")
    private val SEASON_CN_REGEX = Regex("第([一二两三四五六七八九十百0-9]{1,4})[季部辑]")
    private val SEASON_EN_REGEX = Regex("(?i)(?:season\\s*|s)(\\d{1,2})(?!\\d)")
    private val TRAILING_SEASON_NUM_REGEX = Regex("^(.{2,}?)\\s*([2-9]|1[0-5])$")
    private val QUALITY_NOISE_REGEX = Regex(
        "(?i)(?:4K|2K|1080P|720P|480P|HDR10?|DV|杜比|蓝光|原盘|超清|高清|标清|枪版|抢先版?|TC|TS|HD|BD|DVD|WEB-DL|未删减版?|加长版|导演剪辑版|修复版|重制版|全集|完结|更新至\\S*)"
    )

    private val LANGUAGE_TAGS = listOf(
        "国粤双语" to "国粤双语",
        "中英双语" to "中英双语",
        "双语" to "双语",
        "国语" to "国语",
        "普通话" to "国语",
        "粤语" to "粤语",
        "英语" to "英语",
        "日语" to "日语",
        "韩语" to "韩语",
        "原声" to "原声",
        "台配" to "台配"
    )

    fun parse(rawTitle: String): ParsedWorkTitle {
        var working = rawTitle.trim()
            .replace('\u3000', ' ')
            .replace("：", ":")
            .replace("·", " ")
            .replace(Regex("\\s+"), " ")

        var language = ""
        var seasonNumber: Int? = null
        var qualityTag = ""

        // 1. Inspect bracketed annotations for language / quality / year / season before removing noise
        working = BRACKET_NOISE_REGEX.replace(working) { match ->
            val inner = match.groupValues[1].trim()
            if (language.isEmpty()) {
                language = extractLanguage(inner)
            }
            if (seasonNumber == null) {
                seasonNumber = extractSeasonNumber(inner)
            }
            if (qualityTag.isEmpty() && inner.contains("4K", true)) {
                qualityTag = "4K"
            }
            // Strip year/quality/language/edition brackets, keep meaningful subtitle if none of those
            val isNoise = inner.matches(Regex("^\\d{4}$"))
                || extractLanguage(inner).isNotEmpty()
                || extractSeasonNumber(inner) != null
                || QUALITY_NOISE_REGEX.containsMatchIn(inner)
                || inner.contains("版") || inner.contains("字") || inner.contains("配")
            if (isNoise) "" else " $inner "
        }

        // 2. Extract language outside brackets
        if (language.isEmpty()) {
            language = extractLanguage(working)
        }
        for ((token, _) in LANGUAGE_TAGS) {
            working = working.replace(token, " ")
        }
        working = working.replace(Regex("(?:中字|中文字幕|双字|国配|粤配|版)$"), "")

        // 3. Extract explicit season markers ("第X季", "Season N", "S02")
        val cnMatch = SEASON_CN_REGEX.find(working)
        if (cnMatch != null) {
            seasonNumber = parseChineseOrArabicNumber(cnMatch.groupValues[1])
            working = working.removeRange(cnMatch.range)
        } else {
            val enMatch = SEASON_EN_REGEX.find(working)
            if (enMatch != null) {
                seasonNumber = enMatch.groupValues[1].toIntOrNull()
                working = working.removeRange(enMatch.range)
            }
        }

        // 4. Strip quality/resolution suffixes
        if (qualityTag.isEmpty() && working.contains("4K", true)) {
            qualityTag = "4K"
        }
        working = QUALITY_NOISE_REGEX.replace(working, " ")
        working = working.replace(Regex("[:：\\-_/|]+$"), "").trim()
        working = working.replace(Regex("\\s+"), " ").trim()

        // 5. Handle trailing sequel/season number like "庆余年2" or "庆余年 2" (but NOT titles like "2012" or "1942")
        if (seasonNumber == null) {
            val trailing = TRAILING_SEASON_NUM_REGEX.find(working)
            if (trailing != null) {
                val stem = trailing.groupValues[1].trim()
                val num = trailing.groupValues[2].toIntOrNull()
                // Avoid splitting numeric movie titles like "007", "911", "九龙城寨" etc.
                if (num != null && stem.any { !it.isDigit() } && !stem.endsWith("20") && !stem.endsWith("19")) {
                    seasonNumber = num
                    working = stem
                }
            }
        }

        val baseTitle = working.replace(Regex("^[:：\\-_/|\\s]+|[:：\\-_/|\\s]+$"), "").trim()
            .ifEmpty { rawTitle.trim() }

        val canonicalKey = buildCanonicalKey(baseTitle)
        val seasonLabel = seasonNumber?.let { "第${it}季" } ?: ""
        val versionLabel = buildString {
            if (seasonLabel.isNotEmpty()) append(seasonLabel)
            if (language.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(language)
            }
            if (isEmpty() && qualityTag.isNotEmpty()) {
                append(qualityTag)
            }
            if (isEmpty()) append("默认")
        }

        return ParsedWorkTitle(
            canonicalKey = canonicalKey,
            baseTitle = baseTitle,
            seasonNumber = seasonNumber,
            seasonLabel = seasonLabel,
            languageLabel = language,
            versionLabel = versionLabel
        )
    }

    fun buildCanonicalKey(title: String): String {
        return title.lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\p{Punct}\\p{IsPunctuation}·—–～~]+"), "")
            .ifEmpty { title.trim().lowercase(Locale.ROOT) }
    }

    private fun extractLanguage(text: String): String {
        for ((token, canonical) in LANGUAGE_TAGS) {
            if (text.contains(token, ignoreCase = true)) return canonical
        }
        return ""
    }

    private fun extractSeasonNumber(text: String): Int? {
        SEASON_CN_REGEX.find(text)?.let {
            return parseChineseOrArabicNumber(it.groupValues[1])
        }
        SEASON_EN_REGEX.find(text)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    fun parseChineseOrArabicNumber(token: String): Int? {
        token.toIntOrNull()?.let { return it }
        if (token.isEmpty()) return null
        if (token == "十") return 10
        var total = 0
        var current = 0
        for (ch in token) {
            val v = CN_NUM_MAP[ch] ?: return null
            if (v == 10) {
                total += (if (current == 0) 1 else current) * 10
                current = 0
            } else {
                current = v
            }
        }
        total += current
        return if (total > 0) total else null
    }
}

object WorkAggregator {

    fun aggregate(
        items: List<VodItem>,
        latencyProvider: (String) -> Long = { -1L },
        categoryHint: StandardCategory? = null
    ): List<CanonicalWork> {
        if (items.isEmpty()) return emptyList()

        // Preserve insertion order of first-seen canonical works so grid never violently reshuffles
        val workGroups = LinkedHashMap<String, MutableList<Pair<VodItem, ParsedWorkTitle>>>()
        for (item in items) {
            if (item.title.isBlank()) continue
            val parsed = WorkNormalizer.parse(item.title)
            workGroups.getOrPut(parsed.canonicalKey) { mutableListOf() }.add(item to parsed)
        }

        val result = ArrayList<CanonicalWork>(workGroups.size)
        for ((canonicalKey, entries) in workGroups) {
            val hasAnySeasonNumber = entries.any { it.second.seasonNumber != null }

            // Group by (effectiveSeasonNumber, languageLabel)
            val variantBuckets = LinkedHashMap<String, MutableList<Pair<VodItem, ParsedWorkTitle>>>()
            for (pair in entries) {
                val parsed = pair.second
                val effectiveSeason = parsed.seasonNumber ?: if (hasAnySeasonNumber) 1 else null
                val seasonLabel = effectiveSeason?.let { "第${it}季" } ?: ""
                val lang = parsed.languageLabel
                val vKey = "${effectiveSeason ?: 0}|$lang"
                val adjustedParsed = parsed.copy(
                    seasonNumber = effectiveSeason,
                    seasonLabel = seasonLabel,
                    versionLabel = buildString {
                        if (seasonLabel.isNotEmpty()) append(seasonLabel)
                        if (lang.isNotEmpty()) {
                            if (isNotEmpty()) append(" · ")
                            append(lang)
                        }
                        if (isEmpty()) append("默认")
                    }
                )
                variantBuckets.getOrPut(vKey) { mutableListOf() }.add(pair.first to adjustedParsed)
            }

            val variants = variantBuckets.entries.map { (vKey, vList) ->
                val sampleParsed = vList.first().second
                // Deduplicate identical siteKey inside same variant so a site never appears twice in source bar
                val rawSources = vList.distinctBy { it.first.siteKey }
                    .map { (vod, _) ->
                        SourceVodRef(
                            siteKey = vod.siteKey,
                            siteName = vod.siteName,
                            repoTag = vod.repoTag,
                            vodId = vod.vodId,
                            rawTitle = vod.title,
                            remarks = vod.remarks,
                            pic = vod.pic,
                            year = vod.year,
                            area = vod.area,
                            latencyMs = latencyProvider(vod.siteKey)
                        )
                    }
                // If any real HD/non-CAM source exists, drop CAM/TC/TS sources automatically
                val hasNonCam = rawSources.any { !it.isCam }
                val filteredSources = if (hasNonCam) rawSources.filterNot { it.isCam } else rawSources
                val dedupedSources = filteredSources.sortedWith(
                    compareBy<SourceVodRef>(
                        { if (it.isCam) 1 else 0 },
                        { if (it.latencyMs in 1..15000) 0 else 1 },
                        {
                            if (it.latencyMs > 0) {
                                val bonus = when (it.qualityRank) {
                                    0 -> 180L // 4K
                                    1 -> 120L // 蓝光
                                    2 -> 60L  // 1080P
                                    else -> 0L
                                }
                                (it.latencyMs - bonus).coerceAtLeast(1L)
                            } else {
                                Long.MAX_VALUE - (10 - it.qualityRank)
                            }
                        }
                    )
                )

                WorkVariant(
                    variantKey = vKey,
                    seasonNumber = sampleParsed.seasonNumber,
                    seasonLabel = sampleParsed.seasonLabel,
                    languageLabel = sampleParsed.languageLabel,
                    versionLabel = sampleParsed.versionLabel,
                    sources = dedupedSources
                )
            }.sortedWith(
                compareBy<WorkVariant>(
                    { it.seasonNumber ?: 0 },
                    { if (it.languageLabel.isEmpty()) 0 else 1 },
                    { it.languageLabel }
                )
            )

            // When CAM filtering is enabled, drop pure-CAM-only works that have zero real HD sources
            if (PanFilter.filterCamEnabled && variants.all { v -> v.sources.all { it.isCam } }) {
                continue
            }

            val bestPic = entries.firstOrNull { it.first.pic.startsWith("http", true) }?.first?.pic
                ?: entries.first().first.pic
            val bestTitle = entries.first().second.baseTitle
            val bestYear = entries.firstOrNull { it.first.year.isNotBlank() }?.first?.year ?: ""
            val bestArea = entries.firstOrNull { it.first.area.isNotBlank() }?.first?.area ?: ""
            val bestLanguage = entries.firstOrNull { it.first.language.isNotBlank() }?.first?.language ?: ""
            val bestDuration = entries.firstOrNull { it.first.duration.isNotBlank() }?.first?.duration ?: ""
            val bestGenre = entries.firstOrNull { it.first.typeName.isNotBlank() }?.first?.typeName ?: ""
            val bestRating = entries.maxOfOrNull { it.first.rating } ?: 0f
            val bestDirector = entries.map { it.first.director }.firstOrNull { !PanFilter.isGarbageMetaText(it) } ?: ""
            val bestCast = entries.map { it.first.actor }.firstOrNull { !PanFilter.isGarbageMetaText(it) } ?: ""
            val bestSynopsis = entries.map { it.first.content }.firstOrNull { !PanFilter.isGarbageMetaText(it) } ?: ""
            val bestRemarks = entries.firstOrNull { it.first.remarks.isNotBlank() && !PanFilter.isCamQuality("", it.first.remarks) }?.first?.remarks
                ?: entries.firstOrNull { it.first.remarks.isNotBlank() }?.first?.remarks ?: ""

            result.add(
                CanonicalWork(
                    canonicalKey = canonicalKey,
                    displayTitle = bestTitle,
                    pic = bestPic,
                    year = bestYear,
                    area = bestArea,
                    language = bestLanguage,
                    duration = bestDuration,
                    genre = bestGenre,
                    rating = bestRating,
                    director = bestDirector,
                    cast = bestCast,
                    synopsis = bestSynopsis,
                    remarks = bestRemarks,
                    categoryHint = categoryHint,
                    variants = variants
                )
            )
        }
        return result
    }
}

/**
 * Matches episodes accurately across heterogeneous sources (e.g. Source A has [预告, 第1集, 第2集]
 * while Source B has [第1集, 第2集]) by normalized episode number before falling back to index.
 */
object EpisodeMatcher {
    private val EP_CN_REGEX = Regex("第\\s*([0-9一二两三四五六七八九十百]{1,4})\\s*[集话期回]")
    private val EP_EN_REGEX = Regex("(?i)(?:ep|e)\\s*0*(\\d{1,4})")
    private val BARE_NUM_REGEX = Regex("(?<!\\d)0*(\\d{1,4})(?!\\d)")

    fun extractEpisodeNumber(name: String): Int? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        if (clean.contains("预告") || clean.contains("花絮") || clean.contains("彩蛋") || clean.contains("PV", true)) {
            return null
        }
        EP_CN_REGEX.find(clean)?.let {
            return WorkNormalizer.parseChineseOrArabicNumber(it.groupValues[1])
        }
        EP_EN_REGEX.find(clean)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        // Avoid treating 1080p/720p/4K/year(2024) as episode numbers
        val stripped = clean.replace(Regex("(?i)(1080p|720p|480p|2160p|4k|2k|(?:19|20)\\d{2})"), "")
        return BARE_NUM_REGEX.find(stripped)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun matchEpisodeIndex(
        targetEpisodeName: String,
        fallbackIndex: Int,
        candidates: List<PlayEpisode>
    ): Int {
        if (candidates.isEmpty()) return 0
        val cleanTarget = targetEpisodeName.trim()
        if (cleanTarget.isNotEmpty()) {
            // 1. Exact name match
            val exact = candidates.indexOfFirst { it.name.trim().equals(cleanTarget, ignoreCase = true) }
            if (exact >= 0) return exact

            // 2. Normalized episode number match
            val targetNum = extractEpisodeNumber(cleanTarget)
            if (targetNum != null) {
                val byNum = candidates.indexOfFirst { extractEpisodeNumber(it.name) == targetNum }
                if (byNum >= 0) return byNum
            }
        }
        return fallbackIndex.coerceIn(0, candidates.lastIndex)
    }
}
