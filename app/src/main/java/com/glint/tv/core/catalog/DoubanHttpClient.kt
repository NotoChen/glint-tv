package com.glint.tv.core.catalog

import android.util.Log
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Singleflight, rate-paced, byte-capped Douban HTTP client inspired by PandaTv's DoubanHttp.
 * - Deduplicates concurrent requests to the exact same URL (`flights` map -> 1 network hit).
 * - Enforces gentle request pacing + bounded concurrency + HTTP 429 Retry-After backoff so rapid
 *   TV tab switching / grid scrolling never triggers Douban IP throttling.
 * - Caps in-memory response cache strictly by both entry count and byte footprint (32-bit TV safe).
 */
class DoubanHttpClient(
    private val maxConcurrent: Int = 4,
    private val minIntervalMs: Long = 120L,
    private val maxEntries: Int = 96,
    private val maxBytes: Int = 3 * 1024 * 1024,
    private val cacheTtlMs: Long = 20 * 60 * 1000L,
    private val networkFetch: (suspend (url: String, referer: String, timeoutMs: Long) -> HttpResult)? = null
) {
    companion object {
        private const val TAG = "DoubanHttpClient"
        private const val MOBILE_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"
        val shared = DoubanHttpClient()
    }

    data class HttpResult(
        val statusCode: Int,
        val body: String?,
        val retryAfterSec: Long? = null
    )

    private data class CacheItem(
        val body: String,
        val bytes: Int,
        val expiresAtMs: Long
    )

    private val lock = Any()
    private val cache = LinkedHashMap<String, CacheItem>(32, 0.75f, true)
    private var totalCacheBytes = 0
    private val flights = HashMap<String, CompletableDeferred<String?>>()

    private val semaphore = Semaphore(maxConcurrent)
    private val paceMutex = Mutex()
    private var lastDispatchMs = 0L
    @Volatile
    private var backoffUntilMs = 0L

    suspend fun getJson(
        url: String,
        referer: String,
        timeoutMs: Long = 6000L,
        ttlMs: Long = cacheTtlMs
    ): String? {
        val now = System.currentTimeMillis()
        // 1. Fast cache hit
        synchronized(lock) {
            val hit = cache[url]
            if (hit != null) {
                if (hit.expiresAtMs > now) return hit.body
                cache.remove(url)
                totalCacheBytes = (totalCacheBytes - hit.bytes).coerceAtLeast(0)
            }
        }

        // 2. Singleflight: join in-flight request for the exact same URL if already running
        var owner = false
        val deferred: CompletableDeferred<String?> = synchronized(lock) {
            val existing = flights[url]
            if (existing != null) {
                existing
            } else {
                owner = true
                CompletableDeferred<String?>().also { flights[url] = it }
            }
        }
        if (!owner) {
            return runCatching { deferred.await() }.getOrNull()
        }

        return try {
            val body = executeWithPacingAndBackoff(url, referer, timeoutMs)
            if (!body.isNullOrBlank()) {
                putCache(url, body, ttlMs)
            }
            deferred.complete(body)
            body
        } catch (t: Throwable) {
            deferred.complete(null)
            null
        } finally {
            synchronized(lock) {
                if (flights[url] === deferred) flights.remove(url)
            }
        }
    }

    private suspend fun executeWithPacingAndBackoff(
        url: String,
        referer: String,
        timeoutMs: Long
    ): String? = semaphore.withPermit {
        for (attempt in 0..1) {
            paceMutex.withLock {
                val now = System.currentTimeMillis()
                val waitForBackoff = (backoffUntilMs - now).coerceAtLeast(0L).coerceAtMost(4000L)
                val waitForPace = (lastDispatchMs + minIntervalMs - now).coerceAtLeast(0L)
                val waitMs = maxOf(waitForBackoff, waitForPace)
                if (waitMs > 0L) delay(waitMs)
                lastDispatchMs = System.currentTimeMillis()
            }

            val res = if (networkFetch != null) {
                networkFetch.invoke(url, referer, timeoutMs)
            } else {
                defaultFetch(url, referer, timeoutMs)
            }

            if (res.statusCode in 200..299 && !res.body.isNullOrBlank()) {
                return@withPermit res.body
            }
            if (res.statusCode == 429 || res.statusCode == 503) {
                val retrySec = (res.retryAfterSec ?: 2L).coerceIn(1L, 10L)
                backoffUntilMs = System.currentTimeMillis() + retrySec * 1000L
                Log.w(TAG, "Douban HTTP ${res.statusCode}, backing off ${retrySec}s")
                if (attempt == 0) {
                    delay(retrySec * 1000L)
                    continue
                }
            }
            return@withPermit null
        }
        null
    }

    private suspend fun defaultFetch(url: String, referer: String, timeoutMs: Long): HttpResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_UA)
                .header("Referer", referer)
                .header("Accept", "application/json")
                .build()
            OkHttp.client(timeoutMs).newCall(req).execute().use { res ->
                val retryAfter = res.header("Retry-After")?.trim()?.toLongOrNull()
                HttpResult(
                    statusCode = res.code,
                    body = if (res.isSuccessful) res.body?.string() else null,
                    retryAfterSec = retryAfter
                )
            }
        } catch (t: Throwable) {
            HttpResult(statusCode = 0, body = null)
        }
    }

    private fun putCache(url: String, body: String, ttlMs: Long) {
        val bytes = body.length * 2
        if (bytes > maxBytes / 2) return
        val expires = System.currentTimeMillis() + ttlMs
        synchronized(lock) {
            cache.remove(url)?.let { totalCacheBytes = (totalCacheBytes - it.bytes).coerceAtLeast(0) }
            cache[url] = CacheItem(body, bytes, expires)
            totalCacheBytes += bytes
            val iter = cache.entries.iterator()
            while (iter.hasNext() && (cache.size > maxEntries || totalCacheBytes > maxBytes)) {
                val eldest = iter.next()
                totalCacheBytes = (totalCacheBytes - eldest.value.bytes).coerceAtLeast(0)
                iter.remove()
            }
        }
    }

    fun clearCache() {
        synchronized(lock) {
            cache.clear()
            totalCacheBytes = 0
        }
    }
}
