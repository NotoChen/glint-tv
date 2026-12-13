package com.glint.tv.core.player

import android.content.Context
import com.glint.tv.core.storage.AtomicFileStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Persisted cross-source time offset cache inspired by PandaTv's `offset-cache.ts`.
 * Remembers confirmed intro/cut differences between pairs of sources for a given work (7-day TTL),
 * so switching sources mid-series lands on the exact same scene even when one source includes
 * an extra recap or opening bumper.
 */
class SourceOffsetCache(private val file: File? = null) {

    data class OffsetEntry(
        val key: String,
        val offsetMs: Long,
        val updatedAtMs: Long
    )

    companion object {
        private const val TTL_MS = 7L * 24L * 3600L * 1000L
        private const val MAX_ENTRIES = 128
        private const val MAX_ABS_OFFSET_MS = 180_000L // +/- 3 minutes max alignment delta
        private val ioExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "glint-offset-cache").apply { isDaemon = true }
        }

        fun create(context: Context): SourceOffsetCache =
            SourceOffsetCache(File(context.filesDir, "glint_source_offsets_v1.json")).also { it.load() }

        fun pairKey(canonicalKey: String, fromSiteKey: String, toSiteKey: String): String =
            "$canonicalKey|$fromSiteKey->$toSiteKey"
    }

    private val entries = ConcurrentHashMap<String, OffsetEntry>()

    fun load() {
        val target = file ?: return
        val raw = AtomicFileStore.readWithBackupFallback(target) ?: return
        val now = System.currentTimeMillis()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val k = o.optString("k")
                val off = o.optLong("off", 0L)
                val ts = o.optLong("ts", 0L)
                if (k.isNotBlank() && now - ts <= TTL_MS && kotlin.math.abs(off) <= MAX_ABS_OFFSET_MS) {
                    entries[k] = OffsetEntry(k, off, ts)
                }
            }
        }
    }

    fun getOffsetMs(canonicalKey: String, fromSiteKey: String, toSiteKey: String, nowMs: Long = System.currentTimeMillis()): Long? {
        if (canonicalKey.isBlank() || fromSiteKey.isBlank() || toSiteKey.isBlank() || fromSiteKey == toSiteKey) return null
        val direct = entries[pairKey(canonicalKey, fromSiteKey, toSiteKey)]
        if (direct != null && nowMs - direct.updatedAtMs <= TTL_MS) return direct.offsetMs
        val reverse = entries[pairKey(canonicalKey, toSiteKey, fromSiteKey)]
        if (reverse != null && nowMs - reverse.updatedAtMs <= TTL_MS) return -reverse.offsetMs
        return null
    }

    fun recordOffset(
        canonicalKey: String,
        fromSiteKey: String,
        toSiteKey: String,
        offsetMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (canonicalKey.isBlank() || fromSiteKey.isBlank() || toSiteKey.isBlank() || fromSiteKey == toSiteKey) return
        if (kotlin.math.abs(offsetMs) > MAX_ABS_OFFSET_MS || kotlin.math.abs(offsetMs) < 1_500L) return
        val key = pairKey(canonicalKey, fromSiteKey, toSiteKey)
        val prev = entries[key]
        val smoothed = if (prev != null && nowMs - prev.updatedAtMs <= TTL_MS) {
            (prev.offsetMs + offsetMs) / 2L
        } else {
            offsetMs
        }
        entries[key] = OffsetEntry(key, smoothed, nowMs)
        if (entries.size > MAX_ENTRIES) {
            val oldest = entries.values.sortedBy { it.updatedAtMs }.take(entries.size - MAX_ENTRIES)
            for (o in oldest) entries.remove(o.key)
        }
        persistAsync()
    }

    private fun persistAsync() {
        val target = file ?: return
        ioExecutor.execute {
            runCatching {
                val arr = JSONArray()
                for (e in entries.values) {
                    arr.put(JSONObject().apply {
                        put("k", e.key)
                        put("off", e.offsetMs)
                        put("ts", e.updatedAtMs)
                    })
                }
                AtomicFileStore.writeAtomic(target, arr.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }
}
