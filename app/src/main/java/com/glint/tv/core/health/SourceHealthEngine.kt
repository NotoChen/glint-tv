package com.glint.tv.core.health

import android.content.Context
import android.content.SharedPreferences
import com.glint.tv.core.model.SiteConfig
import com.glint.tv.core.model.SourceHealthRecord
import com.glint.tv.core.model.SpeedTier
import com.glint.tv.core.storage.AtomicFileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
class SourceHealthEngine(
    private val prefs: SharedPreferences? = null,
    private val atomicFile: File? = null
) {

    private val records = ConcurrentHashMap<String, SourceHealthRecord>()
    private val updateLock = Any()
    private val persistScheduled = AtomicBoolean(false)
    @Volatile
    private var pendingPersistFuture: ScheduledFuture<*>? = null
    private val _probeProgress = MutableStateFlow(ProbeProgress())
    val probeProgress: StateFlow<ProbeProgress> = _probeProgress.asStateFlow()

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    companion object {
        private const val KEY_HEALTH_JSON = "source_health_records_v1"
        private val persistExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "glint-health-persist").apply { isDaemon = true }
        }

        fun create(context: Context, loadAsync: Boolean = false): SourceHealthEngine {
            val sp = context.getSharedPreferences("glint_source_health", Context.MODE_PRIVATE)
            val file = File(context.filesDir, "glint_source_health_v2.json")
            return SourceHealthEngine(sp, file).also { engine ->
                if (loadAsync) {
                    persistExecutor.execute { engine.loadFromDisk() }
                } else {
                    engine.loadFromDisk()
                }
            }
        }
    }

    fun loadFromDisk() {
        val raw = atomicFile?.let { AtomicFileStore.readWithBackupFallback(it) }
            ?: prefs?.getString(KEY_HEALTH_JSON, null)
            ?: return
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
                    lastCheckedAt = obj.optLong("lastCheckedAt", 0L),
                    playSeconds = obj.optDouble("playSeconds", 0.0),
                    stallSeconds = obj.optDouble("stallSeconds", 0.0),
                    observedHeight = obj.optInt("observedHeight", 0)
                )
            }
        } catch (_: Throwable) {
        }
    }

    fun persist() {
        if (atomicFile == null && prefs == null) return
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
                    if (rec.playSeconds > 0.0) put("playSeconds", rec.playSeconds)
                    if (rec.stallSeconds > 0.0) put("stallSeconds", rec.stallSeconds)
                    if (rec.observedHeight > 0) put("observedHeight", rec.observedHeight)
                })
            }
            val json = arr.toString()
            if (atomicFile != null) {
                AtomicFileStore.writeAtomic(atomicFile, json.toByteArray(Charsets.UTF_8))
            } else {
                prefs?.edit()?.putString(KEY_HEALTH_JSON, json)?.apply()
            }
        } catch (_: Throwable) {
        }
    }

    fun persistAsync(delayMs: Long = 1500L) {
        if (atomicFile == null && prefs == null) return
        if (!persistScheduled.compareAndSet(false, true)) return
        pendingPersistFuture = persistExecutor.schedule({
            persistScheduled.set(false)
            persist()
        }, delayMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
    }

    fun recordApiSuccess(siteKey: String, latencyMs: Long) {
        val clamped = latencyMs.coerceIn(1L, 30_000L)
        synchronized(updateLock) {
            val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
            val nextAvg = if (prev.avgApiMs <= 0) clamped else (prev.avgApiMs * 2 + clamped) / 3
            records[siteKey] = prev.copy(
                avgApiMs = nextAvg,
                successCount = prev.successCount + 1,
                consecutiveFailures = 0,
                lastCheckedAt = System.currentTimeMillis()
            )
        }
        bumpVersion()
    }

    fun recordPlayTtfb(siteKey: String, ttfbMs: Long) {
        val clamped = ttfbMs.coerceIn(1L, 30_000L)
        synchronized(updateLock) {
            val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
            val nextTtfb = if (prev.avgPlayTtfbMs <= 0) clamped else (prev.avgPlayTtfbMs + clamped) / 2
            records[siteKey] = prev.copy(
                avgPlayTtfbMs = nextTtfb,
                successCount = prev.successCount + 1,
                consecutiveFailures = 0,
                lastCheckedAt = System.currentTimeMillis()
            )
        }
        bumpVersion()
        // Persist off UI thread so ExoPlayer STATE_READY first frame never stalls on eMMC fsync()
        persistAsync(1500L)
    }

    fun recordPlaybackTelemetry(siteKey: String, addPlaySec: Double = 0.0, addStallSec: Double = 0.0, observedHeight: Int = 0) {
        if (siteKey.isBlank()) return
        synchronized(updateLock) {
            val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
            val nextHeight = if (observedHeight > 0) {
                if (prev.observedHeight > 0) (prev.observedHeight + observedHeight) / 2 else observedHeight
            } else {
                prev.observedHeight
            }
            records[siteKey] = prev.copy(
                playSeconds = (prev.playSeconds + addPlaySec.coerceAtLeast(0.0)).coerceAtMost(86_400.0),
                stallSeconds = (prev.stallSeconds + addStallSec.coerceAtLeast(0.0)).coerceAtMost(3_600.0),
                observedHeight = nextHeight,
                lastCheckedAt = System.currentTimeMillis()
            )
        }
        bumpVersion()
        persistAsync(2500L)
    }

    fun recordFailure(siteKey: String) {
        synchronized(updateLock) {
            val prev = records[siteKey] ?: SourceHealthRecord(siteKey)
            records[siteKey] = prev.copy(
                failCount = prev.failCount + 1,
                consecutiveFailures = prev.consecutiveFailures + 1,
                lastCheckedAt = System.currentTimeMillis()
            )
        }
        bumpVersion()
    }

    fun getRecord(siteKey: String): SourceHealthRecord =
        records[siteKey] ?: SourceHealthRecord(siteKey)

    fun getLatencyMs(siteKey: String): Long = getRecord(siteKey).effectiveLatencyMs

    fun sortSitesByHealth(sites: List<SiteConfig>): List<SiteConfig> {
        val now = System.currentTimeMillis()
        return sites.sortedWith(
            compareBy<SiteConfig>(
                { getRecord(it.key).tier.rank },
                { -getRecord(it.key).healthScore(now) },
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
