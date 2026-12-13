package com.glint.tv.core.player

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.core.net.TlsCompat
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI

/**
 * Pre-playback admission guards inspired by PandaTv's MediaHead & HlsAdmission:
 * - Validates ISO-BMFF MP4 box headers (`ftyp`/`moov`/`mdat`/`moof`) to reject 200-OK HTML error pages
 *   before handing broken URLs to ExoPlayer.
 * - Parses `#EXT-X-MEDIA:TYPE=AUDIO` external audio playlists and `#EXT-X-BYTERANGE` ranges.
 */
object MediaAdmissionGuard {

    private const val TAG = "MediaAdmissionGuard"
    private const val PROBE_BYTES = 16 * 1024

    private val AUDIO_URI_RE = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val BYTERANGE_RE = Regex("""#EXT-X-BYTERANGE:(\d+)(?:@(\d+))?""", RegexOption.IGNORE_CASE)

    /**
     * Checks whether [bytes] begins with a valid ISO-BMFF MP4 box hierarchy
     * (`ftyp`, `moov`, `mdat`, `moof`, optionally preceded by skippable `free`/`wide`/`skip`/`uuid` boxes).
     */
    fun isMp4Head(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        var offset = 0
        var boxesChecked = 0
        while (offset + 8 <= bytes.size && boxesChecked < 8) {
            val size32 = readUInt32BE(bytes, offset)
            val type = String(bytes, offset + 4, 4, Charsets.ISO_8859_1)
            when (type) {
                "ftyp", "moov", "mdat", "moof", "styp" -> {
                    // Reject absurd box sizes smaller than header unless size==0 (extends to EOF) or size==1 (64-bit)
                    if (size32 == 0L || size32 == 1L || size32 >= 8L) return true
                    return false
                }
                "free", "wide", "skip", "uuid" -> {
                    val step: Long = when {
                        size32 == 0L -> return false
                        size32 == 1L -> {
                            if (offset + 16 > bytes.size) return false
                            readUInt64BE(bytes, offset + 8)
                        }
                        size32 < 8L -> return false
                        else -> size32
                    }
                    if (step <= 0L || offset + step > bytes.size.toLong()) return false
                    offset += step.toInt()
                    boxesChecked++
                }
                else -> return false
            }
        }
        return false
    }

    /**
     * Parses an HLS `#EXT-X-BYTERANGE:length[@offset]` tag into inclusive `(startByte, endByte)`.
     */
    fun parseHlsByteRange(tagLine: String, previousEndExclusive: Long = 0L): Pair<Long, Long>? {
        val m = BYTERANGE_RE.find(tagLine.trim()) ?: return null
        val len = m.groupValues[1].toLongOrNull() ?: return null
        if (len <= 0L) return null
        val start = m.groupValues[2].toLongOrNull() ?: previousEndExclusive.coerceAtLeast(0L)
        return start to (start + len - 1L)
    }

    /**
     * Extracts resolved absolute URIs for `#EXT-X-MEDIA:TYPE=AUDIO` tracks in an HLS master playlist.
     */
    fun extractAudioTrackUrls(masterPlaylist: String, baseUrl: String): List<String> {
        val result = ArrayList<String>(2)
        for (raw in masterPlaylist.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            if (!line.contains("TYPE=AUDIO", ignoreCase = true)) continue
            val uri = AUDIO_URI_RE.find(line)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val abs = resolveUrl(baseUrl, uri)
            if (abs.startsWith("http://", true) || abs.startsWith("https://", true)) {
                if (abs !in result) result.add(abs)
            }
        }
        return result
    }

    /**
     * Lightweight pre-play probe for direct MP4 URLs.
     * Returns `false` ONLY when the server definitively returns an error status or non-MP4 HTML/text payload.
     * Returns `true` on valid ISO-BMFF head or inconclusive network timeout so slow CDNs aren't falsely rejected.
     */
    fun verifyMp4Url(url: String, headers: Map<String, String>): Boolean {
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        if (!path.endsWith(".mp4") && !path.endsWith(".m4v") && !path.endsWith(".mov")) return true
        if (!TlsCompat.isSafePublicHttpUrl(url)) return true
        return try {
            val rb = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-${PROBE_BYTES - 1}")
            var hasUa = false
            for ((k, v) in headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                if (!k.equals("Host", ignoreCase = true) && !k.equals("Range", ignoreCase = true)) {
                    rb.header(k, v)
                }
            }
            if (!hasUa) {
                rb.header("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
            }
            OkHttp.client(4000L).newCall(rb.build()).execute().use { res ->
                val code = res.code
                if (code == 403 || code == 404 || code == 410 || code >= 500) {
                    Log.w(TAG, "MP4 admission rejected HTTP $code for ${url.take(60)}")
                    return false
                }
                val ct = res.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("text/plain")) {
                    Log.w(TAG, "MP4 admission rejected Content-Type=$ct for ${url.take(60)}")
                    return false
                }
                val body = res.body ?: return true
                val out = ByteArrayOutputStream(4096)
                val buf = ByteArray(4096)
                body.byteStream().use { stream ->
                    var total = 0
                    while (total < PROBE_BYTES) {
                        val n = stream.read(buf, 0, minOf(buf.size, PROBE_BYTES - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
                val head = out.toByteArray()
                if (head.size >= 12) {
                    val valid = isMp4Head(head)
                    if (!valid) {
                        Log.w(TAG, "MP4 admission rejected non-ISOBMFF payload for ${url.take(60)}")
                    }
                    return valid
                }
                true
            }
        } catch (t: Throwable) {
            // Do not false-reject slow or range-unfriendly CDNs on timeout
            true
        }
    }

    private fun readUInt32BE(b: ByteArray, off: Int): Long {
        return ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
    }

    private fun readUInt64BE(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        }
        return v
    }

    private fun resolveUrl(baseUrl: String, rel: String): String {
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true)) return rel
        return runCatching { URI(baseUrl).resolve(rel).toString() }.getOrDefault(rel)
    }
}
