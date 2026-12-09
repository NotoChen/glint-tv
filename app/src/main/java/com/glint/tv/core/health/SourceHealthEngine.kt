package com.glint.tv.core.health

import android.content.Context
import android.content.SharedPreferences
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.model.SourceHealthRecord
import com.glint.tv.core.model.SpeedTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class ProbeProgress(
    val running: Boolean = false,
    val total: Int = 0,
    val completed: Int = 0,
    val fastCount: Int = 0,
    val usableCount: Int = 0,
    val brokenCount: Int = 0
)

/**
 * Persisted source health & latency scoring engine.
 * Tracks API response latency + real playback TTFB, classifies sources into FAST/MEDIUM/SLOW/BROKEN,
 * and ensures fast healthy sources always bubble to the top across all repos.
 */
class SourceHealthEngine(private val prefs: SharedPreferences? = null) {

    private val records = ConcurrentHashMap<String, SourceHealthRecord>()
    private val _probeProgress = MutableStateFlow(ProbeProgress())
    val probeProgress: StateFlow<ProbeProgress> = _probeProgress.asStateFlow()

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    companion object {
        private const val KEY_HEALTH_JSON = "source_health_records_v1"

        fun create(context: Context): SourceHealthEngine {
            val sp = context.getSharedPreferences("glint_source_health", Context.MODE_PRIVATE)
            return SourceHealthEngine(sp).also { it.loadFromDisk() }
        }
    }

    fun loadFromDisk() {
        val raw = prefs?.getString(KEY_HEALTH_JSON, null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("siteKey")
                if (key.isBlank()) continue
                records[key] = SourceHealthRecord(
                    siteKey = key,
                    avgApiMs = obj.optLong("avgApiMs", -1L),
                    avgPlayTtfbMs = obj.optLong("avgPlayTtfbMs", -1L),
                    successCount = obj.optInt("successCount", 0),
                    failCount = obj.optInt("failCount", 0),
                    consecutiveFailures = obj.optInt("consecutiveFailures", 0),
                    lastCheckedAt = obj.optLong("lastCheckedAt", 0L)
                )
            }
        } catch (_: Throwable) {
        }
    }

    fun persist() {
        val sp = prefs ?: return
        try {
            val arr = JSONArray()
            for (rec in records.values) {
                arr.put(JSONObject().apply {
                    put("siteKey", rec.siteKey)
                    put("avgApiMs", rec.avgApiMs)
                    put("avgPlayTtfbMs", rec.avgPlayTtfbMs)
                    put("successCount", rec.successCount)
                    put("failCount", rec.failCount)
                    put("consecutiveFailures", rec.consecutiveFailures)
                    put("lastCheckedAt", rec.lastCheckedAt)
                })
            }
            sp.edit().putString(KEY_HEALTH_JSON, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun recordApiSuccess(siteKey: String, latencyMs: Long) {
        val clamped = latencyMs.coerceIn(1L, 30_000L)
        val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
        val nextAvg = if (prev.avgApiMs <= 0) clamped else (prev.avgApiMs * 2 + clamped) / 3
        records[siteKey] = prev.copy(
            avgApiMs = nextAvg,
            successCount = prev.successCount + 1,
            consecutiveFailures = 0,
            lastCheckedAt = System.currentTimeMillis()
        )
        bumpVersion()
    }

    fun recordPlayTtfb(siteKey: String, ttfbMs: Long) {
        val clamped = ttfbMs.coerceIn(1L, 30_000L)
        val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
        val nextTtfb = if (prev.avgPlayTtfbMs <= 0) clamped else (prev.avgPlayTtfbMs + clamped) / 2
        records[siteKey] = prev.copy(
            avgPlayTtfbMs = nextTtfb,
            successCount = prev.successCount + 1,
            consecutiveFailures = 0,
            lastCheckedAt = System.currentTimeMillis()
        )
        bumpVersion()
        persist()
    }

    fun recordFailure(siteKey: String) {
        val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
        records[siteKey] = prev.copy(
            failCount = prev.failCount + 1,
            consecutiveFailures = prev.consecutiveFailures + 1,
            lastCheckedAt = System.currentTimeMillis()
        )
        bumpVersion()
    }

    fun getRecord(siteKey: String): SourceHealthRecord =
        records[siteKey] ?: SourceHealthRecord(siteKey)

    fun getLatencyMs(siteKey: String): Long = getRecord(siteKey).effectiveLatencyMs

    fun sortSitesByHealth(sites: List<SiteConfig>): List<SiteConfig> {
        return sites.sortedWith(
            compareBy<SiteConfig>(
                { getRecord(it.key).tier.rank },
                {
                    val ms = getRecord(it.key).effectiveLatencyMs
                    if (ms > 0) ms else Long.MAX_VALUE
                },
                { getRecord(it.key).consecutiveFailures }
            )
        )
    }

    fun updateProbeProgress(progress: ProbeProgress) {
        _probeProgress.value = progress
    }

    fun summaryStats(siteKeys: Collection<String>): Triple<Int, Int, Int> {
        var fast = 0
        var usable = 0
        var broken = 0
        for (k in siteKeys) {
            when (getRecord(k).tier) {
                SpeedTier.FAST -> {
                    fast++; usable++
                }
                SpeedTier.MEDIUM, SpeedTier.SLOW -> usable++
                SpeedTier.BROKEN -> broken++
                SpeedTier.UNKNOWN -> {}
            }
        }
        return Triple(fast, usable, broken)
    }

    fun clearAll() {
        records.clear()
        prefs?.edit()?.remove(KEY_HEALTH_JSON)?.apply()
        bumpVersion()
    }

    private fun bumpVersion() {
        _version.value = System.currentTimeMillis()
    }
}
