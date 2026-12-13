package com.glint.tv.core.config

import com.glint.tv.core.model.SiteConfig
import java.util.Locale

/**
 * Cross-repo semantic site deduplicator inspired by PandaTv's TvBoxRouteDedup.
 * Earlier enabled repos own an equivalent site so multi-repo setups (e.g. Fantaiying +
 * WangErXiao + Nanfeng) don't waste search/probe budget querying identical spider endpoints
 * under different site keys.
 */
object SiteDeduplicator {

    data class DedupResult(
        val sites: List<SiteConfig>,
        val removedCount: Int
    )

    fun canonicalUrl(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        return s.substringBefore(";md5;")
            .substringBefore("#")
            .trim()
            .trimEnd('/')
            .lowercase(Locale.ROOT)
    }

    private fun canonicalApi(site: SiteConfig): String {
        val api = site.api.trim()
        return when (site.type) {
            0, 1, 4 -> canonicalUrl(api)
            else -> {
                if (api.startsWith("http://", true) || api.startsWith("https://", true) || api.endsWith(".js", true)) {
                    canonicalUrl(api)
                } else {
                    api.removePrefix("csp_").removePrefix("CSP_").trim().lowercase(Locale.ROOT)
                }
            }
        }
    }

    private fun canonicalExt(ext: String): String {
        val trimmed = ext.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return canonicalUrl(trimmed)
        }
        return trimmed.replace(Regex("\\s+"), " ")
    }

    fun semanticSignature(site: SiteConfig, repoMainJar: String = ""): String {
        val api = canonicalApi(site)
        val ext = canonicalExt(site.ext)
        val effectiveJar = canonicalUrl(site.jar.ifBlank { repoMainJar })
        return when (site.type) {
            0, 1, 4 -> "${site.type}|$api|$ext"
            else -> {
                if (site.api.endsWith(".js", true) || site.api.contains("drpy", true)) {
                    "js|$api|$ext"
                } else {
                    // For csp_ spiders: identical (className + jar + ext) across repos is strictly equivalent.
                    "csp|$api|$effectiveJar|$ext"
                }
            }
        }
    }

    fun deduplicate(
        sites: List<SiteConfig>,
        repoMainJarById: Map<String, String> = emptyMap()
    ): DedupResult {
        if (sites.size <= 1) return DedupResult(sites, 0)
        val seenKeys = HashSet<String>(sites.size)
        val seenSigs = HashSet<String>(sites.size)
        val kept = ArrayList<SiteConfig>(sites.size)
        var removed = 0
        for (site in sites) {
            val sig = semanticSignature(site, repoMainJarById[site.repoId].orEmpty())
            if (seenKeys.add(site.key) && seenSigs.add(sig)) {
                kept.add(site)
            } else {
                removed++
            }
        }
        return DedupResult(kept, removed)
    }
}
