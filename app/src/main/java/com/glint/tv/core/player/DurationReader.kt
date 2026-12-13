package com.glint.tv.core.player

/**
 * Pure JVM pre-playback duration reader inspired by PandaTv's DurationReader.
 * Reads total duration without instantiating ExoPlayer:
 * - HLS playlists: sums `#EXTINF` segment durations when `#EXT-X-ENDLIST` is present
 * - MP4 containers: parses `mvhd` atom (v0 32-bit and v1 64-bit timescale/duration) from head bytes
 * Used to detect ultra-short login-tip clips / truncated samples early and aid timeline alignment.
 */
object DurationReader {

    data class DurationReading(
        val seconds: Double?,
        val source: String
    ) {
        val isValid: Boolean get() = seconds != null && seconds.isFinite() && seconds > 0.0
    }

    private val MVHD = byteArrayOf('m'.code.toByte(), 'v'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte())

    fun parseHls(playlistText: String): DurationReading {
        if ("#EXT-X-ENDLIST" !in playlistText) return DurationReading(null, "live-or-incomplete")
        var total = 0.0
        var seen = false
        for (raw in playlistText.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXTINF:")) continue
            val v = line.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: continue
            if (!v.isFinite() || v <= 0.0) continue
            total += v
            seen = true
        }
        return if (seen && total > 0.0) DurationReading(total, "hls-extinf") else DurationReading(null, "missing")
    }

    fun parseMp4Mvhd(headBytes: ByteArray): DurationReading {
        val idx = indexOfPattern(headBytes, MVHD)
        if (idx < 4 || idx + 24 > headBytes.size) return DurationReading(null, "missing")
        val version = headBytes[idx + 4].toInt() and 0xFF
        val base = idx + 8 // skip "mvhd" (4) + version (1) + flags (3)
        return when (version) {
            0 -> {
                if (base + 16 > headBytes.size) return DurationReading(null, "truncated")
                val timescale = readUInt32(headBytes, base + 8)
                val duration = readUInt32(headBytes, base + 12)
                if (timescale > 0L && duration > 0L) {
                    DurationReading(duration.toDouble() / timescale.toDouble(), "mp4-mvhd-v0")
                } else {
                    DurationReading(null, "zero")
                }
            }
            1 -> {
                if (base + 28 > headBytes.size) return DurationReading(null, "truncated")
                val timescale = readUInt32(headBytes, base + 16)
                val duration = readUInt64(headBytes, base + 20)
                if (timescale > 0L && duration > 0L) {
                    DurationReading(duration.toDouble() / timescale.toDouble(), "mp4-mvhd-v1")
                } else {
                    DurationReading(null, "zero")
                }
            }
            else -> DurationReading(null, "unsupported-version")
        }
    }

    private fun indexOfPattern(data: ByteArray, pattern: ByteArray): Int {
        val limit = data.size - pattern.size
        outer@ for (i in 0..limit) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readUInt32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun readUInt64(b: ByteArray, off: Int): Long =
        (readUInt32(b, off) shl 32) or readUInt32(b, off + 4)
}
