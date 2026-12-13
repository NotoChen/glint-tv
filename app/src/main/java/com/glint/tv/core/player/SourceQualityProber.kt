package com.glint.tv.core.player

import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM video quality & delivery headroom evaluator inspired by PandaTv's PictureSize & DeliverySpeed:
 * 1. Parses H.264/AVC Sequence Parameter Set (SPS) NAL units via Exp-Golomb bitstream decoding
 *    to determine true decoded resolution (stopping fake "4K" labels that are actually 480P).
 * 2. Computes `playbackMargin = segmentDurationSec / downloadSec` (fluency floor 1.25x) and ranks
 *    candidate streams in two bands: fluent sources always outrank buffering ones, and within the
 *    fluent band higher real resolution wins!
 */
object SourceQualityProber {

    const val FLUENT_HEADROOM = 1.25
    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134)

    data class VideoResolution(val width: Int, val height: Int) {
        val label: String
            get() = when {
                max(width, height) >= 3600 || min(width, height) >= 2000 -> "4K"
                max(width, height) >= 1800 || min(width, height) >= 1000 -> "1080P"
                max(width, height) >= 1200 || min(width, height) >= 700 -> "720P"
                else -> "${min(width, height)}P"
            }

        val qualityScore: Double
            get() = when {
                max(width, height) >= 3600 || min(width, height) >= 2000 -> 1.0
                max(width, height) >= 1800 || min(width, height) >= 1000 -> 0.80
                max(width, height) >= 1200 || min(width, height) >= 700 -> 0.55
                else -> 0.30
            }
    }

    data class DeliveryScore(
        val resolutionScore: Double,
        val playbackMargin: Double? = null
    )

    fun playbackMargin(
        segmentDurationSec: Double,
        totalBytes: Long?,
        receivedBytes: Long,
        elapsedMs: Long,
        complete: Boolean
    ): Double? {
        if (!segmentDurationSec.isFinite() || segmentDurationSec <= 0.0 || receivedBytes <= 0L) return null
        val fraction = when {
            complete -> 1.0
            totalBytes != null && totalBytes > 0L -> min(1.0, receivedBytes.toDouble() / totalBytes.toDouble())
            else -> return null
        }
        return (segmentDurationSec * fraction * 1000.0) / max(1L, elapsedMs).toDouble()
    }

    private fun fluencyBand(score: DeliveryScore): Int = when {
        score.playbackMargin == null -> 1
        score.playbackMargin >= FLUENT_HEADROOM -> 2
        else -> 0
    }

    /**
     * Positive if `a` is better than `b`.
     * Band 2 (fluent >= 1.25x) > Band 1 (unknown speed) > Band 0 (buffering < 1.25x).
     * Within Band 2/1: higher real picture quality wins first; within Band 0: faster speed wins first.
     */
    fun compareDelivery(a: DeliveryScore, b: DeliveryScore): Int {
        val bandCmp = fluencyBand(a).compareTo(fluencyBand(b))
        if (bandCmp != 0) return bandCmp
        val speedCmp = (a.playbackMargin ?: 0.0).compareTo(b.playbackMargin ?: 0.0)
        val picCmp = a.resolutionScore.compareTo(b.resolutionScore)
        return if (fluencyBand(a) == 0) {
            if (speedCmp != 0) speedCmp else picCmp
        } else {
            if (picCmp != 0) picCmp else speedCmp
        }
    }

    private class BitReader(private val bytes: IntArray) {
        private var bitPos = 0

        fun readBit(): Int {
            if (bitPos >= bytes.size * 8) throw IndexOutOfBoundsException("SPS truncated")
            val b = (bytes[bitPos ushr 3] ushr (7 - (bitPos and 7))) and 1
            bitPos++
            return b
        }

        fun readBits(count: Int): Int {
            var v = 0
            for (i in 0 until count) v = (v shl 1) or readBit()
            return v
        }

        fun readUe(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IndexOutOfBoundsException("Invalid Exp-Golomb")
            }
            return (1 shl leadingZeros) - 1 + if (leadingZeros > 0) readBits(leadingZeros) else 0
        }

        fun readSe(): Int {
            val u = readUe()
            return if ((u and 1) != 0) (u + 1) / 2 else -(u / 2)
        }
    }

    /**
     * Decodes true width & height directly from an H.264/AVC SPS NAL unit (starting with 0x67 / type 7).
     */
    fun parseAvcSps(nalUnit: ByteArray, offset: Int = 0, length: Int = nalUnit.size - offset): VideoResolution? {
        if (length < 5 || offset < 0 || offset + length > nalUnit.size) return null
        if ((nalUnit[offset].toInt() and 0x1F) != 7) return null
        return runCatching {
            // Strip emulation prevention 0x03 bytes inside 00 00 03
            val rbsp = ArrayList<Int>(length)
            var i = offset + 1
            val end = offset + length
            while (i < end) {
                if (i >= offset + 3 &&
                    (nalUnit[i].toInt() and 0xFF) == 3 &&
                    (nalUnit[i - 1].toInt() and 0xFF) == 0 &&
                    (nalUnit[i - 2].toInt() and 0xFF) == 0
                ) {
                    i++
                    continue
                }
                rbsp.add(nalUnit[i].toInt() and 0xFF)
                i++
            }
            val br = BitReader(rbsp.toIntArray())
            val profileIdc = br.readBits(8)
            br.readBits(16) // constraint flags + level_idc
            br.readUe() // seq_parameter_set_id

            var chromaFormatIdc = 1
            if (profileIdc in HIGH_PROFILES) {
                chromaFormatIdc = br.readUe()
                if (chromaFormatIdc == 3) br.readBit() // separate_colour_plane_flag
                br.readUe() // bit_depth_luma_minus8
                br.readUe() // bit_depth_chroma_minus8
                br.readBit() // qpprime_y_zero_transform_bypass_flag
                if (br.readBit() == 1) { // seq_scaling_matrix_present_flag
                    val matrixCount = if (chromaFormatIdc != 3) 8 else 12
                    for (m in 0 until matrixCount) {
                        if (br.readBit() == 1) {
                            val size = if (m < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            for (j in 0 until size) {
                                if (nextScale != 0) {
                                    val delta = br.readSe()
                                    nextScale = (lastScale + delta + 256) % 256
                                }
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }

            br.readUe() // log2_max_frame_num_minus4
            val picOrderCntType = br.readUe()
            if (picOrderCntType == 0) {
                br.readUe()
            } else if (picOrderCntType == 1) {
                br.readBit()
                br.readSe()
                br.readSe()
                val numRef = br.readUe()
                for (r in 0 until numRef) br.readSe()
            }
            br.readUe() // max_num_ref_frames
            br.readBit() // gaps_in_frame_num_value_allowed_flag
            val picWidthInMbs = br.readUe() + 1
            val picHeightInMapUnits = br.readUe() + 1
            val frameMbsOnlyFlag = br.readBit()
            if (frameMbsOnlyFlag == 0) br.readBit() // mb_adaptive_frame_field_flag
            br.readBit() // direct_8x8_inference_flag

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (br.readBit() == 1) { // frame_cropping_flag
                cropLeft = br.readUe()
                cropRight = br.readUe()
                cropTop = br.readUe()
                cropBottom = br.readUe()
            }
            val cropUnitX = if (chromaFormatIdc == 0) 1 else if (chromaFormatIdc == 3) 1 else 2
            val cropUnitY = (if (chromaFormatIdc == 0 || chromaFormatIdc == 3) 1 else 2) * (2 - frameMbsOnlyFlag)
            val width = picWidthInMbs * 16 - (cropLeft + cropRight) * cropUnitX
            val height = picHeightInMapUnits * 16 * (2 - frameMbsOnlyFlag) - (cropTop + cropBottom) * cropUnitY
            if (width in 160..8192 && height in 90..4320) VideoResolution(width, height) else null
        }.getOrNull()
    }
}
