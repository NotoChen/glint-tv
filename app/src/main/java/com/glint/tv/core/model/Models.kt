package com.glint.tv.core.model

import java.io.Serializable

enum class StandardCategory(val key: String, val label: String) {
    HOME("home", "首页"),
    MOVIE("movie", "电影"),
    SERIES("series", "剧集"),
    VARIETY("variety", "综艺"),
    ANIME("anime", "动漫"),
    SHORT_DRAMA("short", "短剧");

    companion object {
        val BROWSE_TABS = listOf(HOME, MOVIE, SERIES, VARIETY, ANIME, SHORT_DRAMA)
        val CONTENT_CATEGORIES = listOf(MOVIE, SERIES, VARIETY, ANIME, SHORT_DRAMA)
        fun fromKey(key: String?): StandardCategory =
            values().firstOrNull { it.key == key } ?: HOME
    }
}

data class RepoEntry(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val addedAt: Long = System.currentTimeMillis(),
    val totalSites: Int = 0,
    val filteredPanCount: Int = 0,
    val usableSites: Int = 0,
    val lastUpdatedAt: Long = 0L,
    val lastError: String = ""
) : Serializable

data class ParseRule(
    val name: String,
    val type: Int,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val flags: List<String> = emptyList()
) : Serializable

data class SiteConfig(
    val key: String,
    val rawKey: String,
    val name: String,
    val displayName: String,
    val repoId: String,
    val repoTag: String,
    val repoName: String,
    val type: Int,
    val api: String,
    val ext: String = "",
    val jar: String = "",
    val searchable: Boolean = true,
    val quickSearch: Boolean = true,
    val filterable: Boolean = true,
    val categories: List<String> = emptyList(),
    val playUrl: String = "",
    val playerType: Int = 0
) : Serializable

data class RawCategory(
    val typeId: String,
    val typeName: String
) : Serializable

data class VodItem(
    val siteKey: String,
    val siteName: String,
    val repoTag: String,
    val vodId: String,
    val title: String,
    val pic: String = "",
    val remarks: String = "",
    val year: String = "",
    val area: String = "",
    val language: String = "",
    val duration: String = "",
    val typeName: String = "",
    val rating: Float = 0f,
    val actor: String = "",
    val director: String = "",
    val content: String = "",
    val playFrom: String = "",
    val playUrl: String = ""
) : Serializable

data class SourceVodRef(
    val siteKey: String,
    val siteName: String,
    val repoTag: String,
    val vodId: String,
    val rawTitle: String,
    val remarks: String = "",
    val pic: String = "",
    val year: String = "",
    val area: String = "",
    val latencyMs: Long = -1L
) : Serializable {
    val qualityLabel: String
        get() = com.glint.tv.core.config.PanFilter.extractQualityLabel(rawTitle, remarks)

    val qualityRank: Int
        get() = com.glint.tv.core.config.PanFilter.qualityRank(rawTitle, remarks)

    val isCam: Boolean
        get() = com.glint.tv.core.config.PanFilter.isCamQuality(rawTitle, remarks)
}

data class WorkVariant(
    val variantKey: String,
    val seasonNumber: Int?,
    val seasonLabel: String,
    val languageLabel: String,
    val versionLabel: String,
    val sources: List<SourceVodRef>
) : Serializable

data class CanonicalWork(
    val canonicalKey: String,
    val displayTitle: String,
    val pic: String,
    val year: String = "",
    val area: String = "",
    val language: String = "",
    val duration: String = "",
    val genre: String = "",
    val rating: Float = 0f,
    val director: String = "",
    val cast: String = "",
    val synopsis: String = "",
    val remarks: String = "",
    val categoryHint: StandardCategory? = null,
    val variants: List<WorkVariant> = emptyList()
) : Serializable {
    val totalSources: Int
        get() = variants.sumOf { it.sources.size }

    val seasonCount: Int
        get() = variants.mapNotNull { it.seasonNumber }.distinct().size

    val yearNumeric: Int
        get() = Regex("(19|20)\\d{2}").find(year)?.value?.toIntOrNull() ?: 0

    val ratingText: String
        get() = if (rating > 0.1f) String.format("★ %.1f", rating) else ""

    val shortDuration: String
        get() {
            val d = duration.trim()
            if (d.isEmpty()) return ""
            // Normalize "146分钟(戛纳电影节)" -> "146分钟"
            val m = Regex("(\\d{1,3})\\s*分钟").find(d)
            if (m != null) {
                val mins = m.groupValues[1].toIntOrNull() ?: 0
                if (mins in 1..600) return "${mins}分钟"
            }
            val bare = d.toIntOrNull()
            if (bare != null && bare in 1..600) return "${bare}分钟"
            return d.take(8)
        }

    val shortCountry: String
        get() {
            val first = area.trim().split(Regex("[\\s/,、]+")).firstOrNull().orEmpty()
            return when {
                first.isEmpty() -> ""
                first.contains("中国大陆") || first == "大陆" || first == "内地" || first == "中国" -> "国产"
                first.contains("香港") -> "港"
                first.contains("台湾") -> "台"
                first.contains("美国") -> "美"
                first.contains("韩国") -> "韩"
                first.contains("日本") -> "日"
                first.contains("英国") -> "英"
                first.contains("法国") -> "法"
                first.contains("德国") -> "德"
                first.contains("泰国") -> "泰"
                first.contains("印度") -> "印"
                first.contains("俄罗斯") -> "俄"
                first.length <= 2 -> first
                else -> ""
            }
        }

    val fullCountryLabel: String
        get() {
            val first = area.trim().split(Regex("[\\s/,、]+")).firstOrNull().orEmpty()
            return when {
                first.isEmpty() -> ""
                first.contains("中国大陆") || first == "大陆" || first == "内地" -> "国产"
                else -> first.take(5)
            }
        }

    val effectiveLanguage: String
        get() {
            // 1. Explicit language from spider vod_lang or merged multi-language variants
            val variantLangs = variants.map { it.languageLabel }.filter { it.isNotBlank() }.distinct()
            val hasUnlabeledVariant = variants.any { it.languageLabel.isBlank() }
            if (variantLangs.size >= 2 || (variantLangs.size == 1 && hasUnlabeledVariant)) return "多语"
            if (variantLangs.size == 1) return variantLangs.first()

            val rawLang = language.trim()
            if (rawLang.isNotEmpty()) {
                return when {
                    rawLang.contains("国粤") || rawLang.contains("双语") -> "双语"
                    rawLang.contains("国语") || rawLang.contains("普通话") || rawLang.contains("汉语") -> "国语"
                    rawLang.contains("粤语") -> "粤语"
                    rawLang.contains("英语") -> "英语"
                    rawLang.contains("日语") -> "日语"
                    rawLang.contains("韩语") -> "韩语"
                    rawLang.contains("法语") -> "法语"
                    rawLang.contains("泰语") -> "泰语"
                    else -> rawLang.split(Regex("[\\s/,、]+")).first().take(3)
                }
            }

            // 2. Smart fallback inference from primary country/region
            val primaryArea = area.trim().split(Regex("[\\s/,、]+")).firstOrNull().orEmpty()
            return when {
                primaryArea.contains("中国大陆") || primaryArea == "大陆" || primaryArea == "内地" || primaryArea == "中国" || primaryArea.contains("台湾") -> "国语"
                primaryArea.contains("香港") -> "粤语"
                primaryArea.contains("韩国") -> "韩语"
                primaryArea.contains("日本") -> "日语"
                primaryArea.contains("美国") || primaryArea.contains("英国") || primaryArea.contains("加拿大") || primaryArea.contains("澳大利亚") || primaryArea.contains("爱尔兰") -> "英语"
                primaryArea.contains("法国") -> "法语"
                primaryArea.contains("德国") -> "德语"
                primaryArea.contains("西班牙") -> "西语"
                primaryArea.contains("泰国") -> "泰语"
                primaryArea.contains("印度") -> "印语"
                primaryArea.contains("俄罗斯") -> "俄语"
                else -> ""
            }
        }

    val topLeftMetaBadge: String
        get() {
            val y = if (yearNumeric > 0) yearNumeric.toString() else ""
            val c = shortCountry
            return when {
                y.isNotEmpty() && c.isNotEmpty() -> "$y · $c"
                y.isNotEmpty() -> y
                c.isNotEmpty() -> c
                else -> ""
            }
        }

    val sourceBadgeText: String
        get() = when {
            seasonCount > 1 -> "${seasonCount}季 · ${totalSources}源"
            variants.size > 1 && totalSources > 1 -> "${variants.size}版本 · ${totalSources}源"
            totalSources > 1 -> "${totalSources}源"
            else -> ""
        }

    val badgeText: String
        get() = when {
            ratingText.isNotEmpty() -> ratingText
            sourceBadgeText.isNotEmpty() -> sourceBadgeText
            else -> remarks.ifBlank { variants.firstOrNull()?.sources?.firstOrNull()?.repoTag ?: "" }
        }

    val primarySource: SourceVodRef?
        get() = variants.firstOrNull()?.sources?.firstOrNull()

    val isPureCam: Boolean
        get() = variants.isNotEmpty() && variants.all { v -> v.sources.isNotEmpty() && v.sources.all { it.isCam } }

    val bestQualityLabel: String
        get() = variants.asSequence()
            .flatMap { it.sources.asSequence() }
            .minByOrNull { it.qualityRank }
            ?.qualityLabel
            .orEmpty()
}

data class PlayEpisode(
    val index: Int,
    val name: String,
    val url: String
) : Serializable

data class PlayFlagGroup(
    val flagName: String,
    val episodes: List<PlayEpisode>
) : Serializable

data class VodDetail(
    val siteKey: String,
    val siteName: String,
    val repoTag: String,
    val vodId: String,
    val title: String,
    val pic: String,
    val year: String,
    val area: String,
    val duration: String = "",
    val typeName: String,
    val actor: String,
    val director: String,
    val remarks: String,
    val content: String,
    val flagGroups: List<PlayFlagGroup>,
    val filteredPanFlagCount: Int = 0
) : Serializable

data class ResolvedPlayUrl(
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val parseNeeded: Boolean = false,
    val jxUrl: String = "",
    val danmakuUrl: String = "",
    val subtitleUrl: String = "",
    val errorMessage: String = "",
    val isPanCookieError: Boolean = false
) : Serializable

enum class SpeedTier(val label: String, val rank: Int) {
    FAST("极速", 0),
    MEDIUM("流畅", 1),
    SLOW("较慢", 2),
    UNKNOWN("待测", 3),
    BROKEN("不可用", 4)
}

data class SourceHealthRecord(
    val siteKey: String,
    val avgApiMs: Long = -1L,
    val avgPlayTtfbMs: Long = -1L,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastCheckedAt: Long = 0L
) : Serializable {
    val effectiveLatencyMs: Long
        get() = when {
            avgPlayTtfbMs > 0 && avgApiMs > 0 -> (avgApiMs + avgPlayTtfbMs * 2) / 3
            avgPlayTtfbMs > 0 -> avgPlayTtfbMs
            avgApiMs > 0 -> avgApiMs
            else -> -1L
        }

    val tier: SpeedTier
        get() {
            // Circuit-breaker cooldown: allow BROKEN sites to half-open retry after 30 minutes
            val cooldownExpired = lastCheckedAt > 0L && (System.currentTimeMillis() - lastCheckedAt) > 30L * 60L * 1000L
            return when {
                consecutiveFailures >= 3 -> if (cooldownExpired) SpeedTier.UNKNOWN else SpeedTier.BROKEN
                effectiveLatencyMs in 1..799 -> SpeedTier.FAST
                effectiveLatencyMs in 800..2000 -> SpeedTier.MEDIUM
                effectiveLatencyMs > 2000 -> SpeedTier.SLOW
                failCount > 0 && successCount == 0 -> if (cooldownExpired) SpeedTier.UNKNOWN else SpeedTier.BROKEN
                else -> SpeedTier.UNKNOWN
            }
        }
}

data class RepoSnapshot(
    val repos: List<RepoEntry> = emptyList(),
    val sites: List<SiteConfig> = emptyList(),
    val totalFilteredPanSites: Int = 0,
    val isRefreshing: Boolean = false,
    val version: Long = 0L
)
