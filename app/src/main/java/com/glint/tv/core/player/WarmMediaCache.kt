package com.glint.tv.core.player

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.net.TlsCompat
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Shared in-flight & completed first-segment memory cache inspired by PandaTv's WarmMediaCache.
 * Strictly bounded for 32-bit Android TVs (max 3MB/segment, max 6MB total, 45s TTL).
 * Allows background next-episode prewarming to stream its first TS segment directly into ExoPlayer
 * without waiting for completion and without issuing a duplicate HTTP request.
 */
object WarmMediaCache {

    private const val TAG = "WarmMediaCache"
    private const val MAX_ITEM_BYTES = 3 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 6 * 1024 * 1024
    private const val ITEM_TTL_MS = 120_000L

    private data class CompletedSegment(
        val bytes: ByteArray,
        val expiresAtMs: Long
    )

    class SharedSegmentFlow(
        @Volatile var contentLength: Long = -1L,
        private val onComplete: (ByteArray) -> Unit
    ) {
        private val lock = ReentrantLock()
        private val cond = lock.newCondition()
        private val chunks = ArrayList<ByteArray?>(32)
        private val readers = ArrayList<Reader>(2)
        private var totalWritten = 0L
        private var cacheable = true
        private var state = 0 // 0=active, 1=ended, 2=failed
        private var activeReaders = 0

        inner class Reader {
            internal var chunkIdx = 0
            private var offsetInChunk = 0
            private var closed = false

            fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (length <= 0) return 0
                lock.withLock {
                    while (!closed) {
                        if (chunkIdx < chunks.size) {
                            val chunk = chunks[chunkIdx]
                            if (chunk == null) {
                                chunkIdx++
                                offsetInChunk = 0
                                continue
                            }
                            val avail = chunk.size - offsetInChunk
                            val n = minOf(avail, length)
                            System.arraycopy(chunk, offsetInChunk, target, offset, n)
                            offsetInChunk += n
                            if (offsetInChunk >= chunk.size) {
                                chunkIdx++
                                offsetInChunk = 0
                                if (!cacheable) pruneConsumedPrefixLocked()
                            }
                            return n
                        }
                        when (state) {
                            1 -> return -1 // EOF
                            2 -> throw java.io.IOException("Prewarm stream aborted")
                            else -> cond.awaitNanos(500_000_000L)
                        }
                    }
                    return -1
                }
            }

            fun close() {
                lock.withLock {
                    if (!closed) {
                        closed = true
                        readers.remove(this)
                        activeReaders = (activeReaders - 1).coerceAtLeast(0)
                        if (activeReaders == 0 && state != 0) chunks.clear()
                        else if (!cacheable) pruneConsumedPrefixLocked()
                        cond.signalAll()
                    }
                }
            }
        }

        private fun pruneConsumedPrefixLocked() {
            if (readers.isEmpty()) return
            var minIdx = Int.MAX_VALUE
            for (r in readers) {
                if (r.chunkIdx < minIdx) minIdx = r.chunkIdx
            }
            if (minIdx == Int.MAX_VALUE) return
            for (i in 0 until minIdx.coerceAtMost(chunks.size)) {
                chunks[i] = null
            }
        }

        fun markNonCacheableIfHasReaders(): Boolean = lock.withLock {
            if (activeReaders > 0) {
                cacheable = false
                pruneConsumedPrefixLocked()
                true
            } else {
                false
            }
        }

        fun openReader(): Reader? = lock.withLock {
            if (state == 2 || !cacheable) return null
            activeReaders++
            val r = Reader()
            readers.add(r)
            r
        }

        fun write(buf: ByteArray, len: Int): Boolean {
            if (len <= 0) return true
            val copy = buf.copyOf(len)
            lock.withLock {
                if (state != 0) return false
                totalWritten += len
                if (totalWritten > MAX_ITEM_BYTES) {
                    if (activeReaders > 0) {
                        // Never abort an active ExoPlayer reader mid-segment on >3MB 1080p/4K chunked TS segments!
                        // Stop retaining for completed cache and prune already-consumed prefix chunks instead.
                        cacheable = false
                        pruneConsumedPrefixLocked()
                        chunks.add(copy)
                        cond.signalAll()
                        return true
                    }
                    state = 2
                    chunks.clear()
                    cond.signalAll()
                    return false
                }
                chunks.add(copy)
                cond.signalAll()
                return true
            }
        }

        fun finish() {
            var whole: ByteArray? = null
            lock.withLock {
                if (state != 0) return
                state = 1
                if (cacheable && totalWritten in 1..MAX_ITEM_BYTES) {
                    val out = ByteArrayOutputStream(totalWritten.toInt())
                    for (c in chunks) {
                        if (c != null) out.write(c)
                    }
                    whole = out.toByteArray()
                }
                if (activeReaders == 0) chunks.clear()
                cond.signalAll()
            }
            whole?.let { onComplete(it) }
        }

        fun fail() {
            lock.withLock {
                if (state != 0) return
                state = 2
                chunks.clear()
                cond.signalAll()
            }
        }
    }

    private val lock = Any()
    private val completed = LinkedHashMap<String, CompletedSegment>(8, 0.75f, true)
    private var totalCachedBytes = 0
    private val inFlight = ConcurrentHashMap<String, SharedSegmentFlow>()
    private val warmExecutor = Executors.newFixedThreadPool(2)

    fun extractFirstMediaSegmentUrl(filteredM3u8: String): String? {
        for (raw in filteredM3u8.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("http://", true) || line.startsWith("https://", true)) {
                return line
            }
        }
        return null
    }

    fun warmSegmentAsync(segmentUrl: String, headers: Map<String, String>) {
        if (!TlsCompat.isSafePublicHttpUrl(segmentUrl)) return
        if (hasWarmedOrInFlight(segmentUrl)) return
        warmExecutor.execute {
            warmSegmentBlocking(segmentUrl, headers)
        }
    }

    fun warmSegmentBlocking(segmentUrl: String, headers: Map<String, String>) {
        if (!TlsCompat.isSafePublicHttpUrl(segmentUrl)) return
        if (hasWarmedOrInFlight(segmentUrl)) return
        // Register inFlight BEFORE OkHttp.execute() so ExoPlayer and concurrent warmers coalesce from ms 0.
        val flow = SharedSegmentFlow(-1L) { bytes ->
            putCompleted(segmentUrl, bytes)
        }
        if (inFlight.putIfAbsent(segmentUrl, flow) != null) return
        try {
            val rb = Request.Builder().url(segmentUrl)
            var hasUa = false
            for ((k, v) in headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                if (!k.equals("Host", ignoreCase = true)) rb.header(k, v)
            }
            if (!hasUa) {
                rb.header("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
            }
            OkHttp.player().newCall(rb.build()).execute().use { res ->
                if (!res.isSuccessful) {
                    flow.fail()
                    return
                }
                val body = res.body ?: run {
                    flow.fail()
                    return
                }
                val cl = body.contentLength()
                flow.contentLength = cl
                if (cl > MAX_ITEM_BYTES && !flow.markNonCacheableIfHasReaders()) {
                    flow.fail()
                    return
                }
                val buf = ByteArray(16 * 1024)
                val stream = body.byteStream()
                var ok = true
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    if (!flow.write(buf, n)) {
                        ok = false
                        break
                    }
                }
                if (ok) flow.finish() else flow.fail()
            }
        } catch (t: Throwable) {
            flow.fail()
            Log.d(TAG, "warmSegment skipped (${segmentUrl.take(50)}): ${t.message}")
        } finally {
            inFlight.remove(segmentUrl, flow)
        }
    }

    private fun hasWarmedOrInFlight(url: String): Boolean {
        if (inFlight.containsKey(url)) return true
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val entry = completed[url] ?: return false
            if (entry.expiresAtMs > now) return true
            completed.remove(url)
            totalCachedBytes = (totalCachedBytes - entry.bytes.size).coerceAtLeast(0)
            return false
        }
    }

    internal fun putCompleted(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_ITEM_BYTES) return
        val expires = System.currentTimeMillis() + ITEM_TTL_MS
        synchronized(lock) {
            completed.remove(url)?.let { totalCachedBytes = (totalCachedBytes - it.bytes.size).coerceAtLeast(0) }
            completed[url] = CompletedSegment(bytes, expires)
            totalCachedBytes += bytes.size
            val iter = completed.entries.iterator()
            while (iter.hasNext() && (completed.size > 4 || totalCachedBytes > MAX_TOTAL_BYTES)) {
                val eldest = iter.next()
                totalCachedBytes = (totalCachedBytes - eldest.value.bytes.size).coerceAtLeast(0)
                iter.remove()
            }
        }
    }

    fun consumeWarmed(url: String): ByteArray? {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val entry = completed.remove(url) ?: return null
            totalCachedBytes = (totalCachedBytes - entry.bytes.size).coerceAtLeast(0)
            return if (entry.expiresAtMs > now) entry.bytes else null
        }
    }

    fun openSharedReader(url: String): Pair<SharedSegmentFlow.Reader, Long>? {
        val flow = inFlight[url] ?: return null
        val reader = flow.openReader() ?: return null
        return reader to flow.contentLength
    }

    fun clear() {
        synchronized(lock) {
            completed.clear()
            totalCachedBytes = 0
        }
    }
}
