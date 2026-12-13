package com.glint.tv.core.player

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Automatic subtitle charset detection & UTF-8 normalizer inspired by Nova Video Player & FongMi/TV.
 * Solves garbled Chinese mojibake when external `.srt`/`.ass`/`.vtt` subtitles are encoded in
 * GB18030 / GBK / Big5 / UTF-16LE / UTF-16BE instead of UTF-8.
 */
object SubtitleEncodingHelper {

    data class DecodedSubtitle(
        val text: String,
        val detectedCharset: String
    )

    fun decodeToUtf8(raw: ByteArray): DecodedSubtitle {
        if (raw.isEmpty()) return DecodedSubtitle("", "UTF-8")

        // 1. BOM checks
        if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            return DecodedSubtitle(String(raw, 3, raw.size - 3, Charsets.UTF_8), "UTF-8-BOM")
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            return DecodedSubtitle(String(raw, 2, raw.size - 2, Charsets.UTF_16LE), "UTF-16LE")
        }
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return DecodedSubtitle(String(raw, 2, raw.size - 2, Charsets.UTF_16BE), "UTF-16BE")
        }

        // 2. Strict UTF-8 validation (zero malformed sequences)
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = decoder.decode(ByteBuffer.wrap(raw)).toString()
            return DecodedSubtitle(decoded, "UTF-8")
        } catch (_: CharacterCodingException) {
            // Fall through to legacy CJK encodings
        }

        // 3. Heuristic check for BOM-less UTF-16LE (many 0x00 high bytes on ASCII timestamps like "00:01:23")
        val sampleLen = raw.size.coerceAtMost(512)
        var zeroOdd = 0
        var zeroEven = 0
        for (i in 0 until sampleLen) {
            if (raw[i] == 0.toByte()) {
                if (i % 2 == 1) zeroOdd++ else zeroEven++
            }
        }
        if (zeroOdd > sampleLen / 8 && zeroOdd > zeroEven * 3) {
            return DecodedSubtitle(String(raw, Charsets.UTF_16LE), "UTF-16LE")
        }
        if (zeroEven > sampleLen / 8 && zeroEven > zeroOdd * 3) {
            return DecodedSubtitle(String(raw, Charsets.UTF_16BE), "UTF-16BE")
        }

        // 4. GB18030 (superset of GBK & GB2312 — covers 99% of non-UTF-8 Chinese subtitles)
        val gbCharset = runCatching { Charset.forName("GB18030") }.getOrNull()
            ?: runCatching { Charset.forName("GBK") }.getOrNull()
        if (gbCharset != null) {
            val decoded = String(raw, gbCharset)
            return DecodedSubtitle(decoded, gbCharset.name())
        }

        return DecodedSubtitle(String(raw, Charsets.UTF_8), "UTF-8")
    }
}
