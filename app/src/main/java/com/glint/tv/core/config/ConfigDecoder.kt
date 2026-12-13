package com.glint.tv.core.config

import java.net.IDN
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM TVBox repo URL normalizer & payload decoder:
 * - IDN punycode conversion for Chinese domain URLs (e.g. http://www.饭太硬.cc/tv)
 * - Plain JSON, JPEG-disguised `[A-Za-z0-9]{8}**` Base64, 2423..2324 Hex AES-CBC, optional `;key` AES-ECB
 * - Safe line-comment stripping without mangling `http://` inside strings
 * - Relative `./` path rewriting against repo base URL
 */
object ConfigDecoder {

    private val IMG_DISGUISE_PATTERN = Pattern.compile("[A-Za-z0-9]{8}\\*\\*")

    fun normalizeRepoUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parts = trimmed.split(";", limit = 2)
        val urlPart = parts[0].trim()
        val suffix = if (parts.size > 1) ";" + parts[1] else ""
        if (!urlPart.startsWith("http://", true) && !urlPart.startsWith("https://", true)) {
            return trimmed
        }
        return try {
            val schemeEnd = urlPart.indexOf("://") + 3
            val pathStart = urlPart.indexOf('/', schemeEnd).let { if (it < 0) urlPart.length else it }
            val authority = urlPart.substring(schemeEnd, pathStart)
            val rest = urlPart.substring(pathStart)
            val colonIdx = authority.lastIndexOf(':')
            val host = if (colonIdx > 0 && !authority.contains(']')) authority.substring(0, colonIdx) else authority
            val port = if (colonIdx > 0 && !authority.contains(']')) authority.substring(colonIdx) else ""
            val asciiHost = IDN.toASCII(host)
            urlPart.substring(0, schemeEnd) + asciiHost + port + rest + suffix
        } catch (_: Throwable) {
            trimmed
        }
    }

    fun splitUrlAndKey(rawUrl: String): Pair<String, String?> {
        val normalized = normalizeRepoUrl(rawUrl)
        val idx = normalized.indexOf(';')
        if (idx <= 0) return normalized to null
        val url = normalized.substring(0, idx).trim()
        val key = normalized.substring(idx + 1).trim().ifEmpty { null }
        return url to key
    }

    fun decodeConfigPayload(rawPayload: String, configKey: String? = null): String {
        var content = rawPayload
        if (isJsonLike(content)) return stripJsonComments(content)

        val matcher = IMG_DISGUISE_PATTERN.matcher(content)
        if (matcher.find()) {
            val marker = matcher.group()
            val b64 = content.substring(content.indexOf(marker) + 10)
            val decodedBytes = decodeBase64Flexible(b64)
            if (decodedBytes != null) {
                content = String(decodedBytes, StandardCharsets.UTF_8)
            }
        }
        content = content.trim()
        if (isJsonLike(content)) return stripJsonComments(content)

        if (content.startsWith("2423") && content.contains("2324") && content.length > 34) {
            try {
                val compact = content.replace(Regex("\\s+"), "")
                val data = compact.substring(compact.indexOf("2324") + 4, compact.length - 26)
                val ascii = String(hexToBytes(compact), StandardCharsets.UTF_8).lowercase()
                val keyRaw = ascii.substring(ascii.indexOf("\$#") + 2, ascii.indexOf("#\$"))
                val ivRaw = ascii.substring(ascii.length - 13)
                val key = rightPad(keyRaw, '0', 16)
                val iv = rightPad(ivRaw, '0', 16)
                val decrypted = aesCbcDecrypt(data, key, iv)
                if (decrypted.isNotBlank()) return stripJsonComments(decrypted)
            } catch (_: Throwable) {
            }
        } else if (!configKey.isNullOrBlank()) {
            try {
                val decrypted = aesEcbDecrypt(content, configKey)
                if (decrypted.isNotBlank()) return stripJsonComments(decrypted)
            } catch (_: Throwable) {
            }
        }

        return stripJsonComments(content)
    }

    fun resolveRelativePaths(baseUrl: String, jsonText: String): String {
        if (baseUrl.isBlank() || !jsonText.contains("./")) return jsonText
        val baseDir = try {
            val cleanBase = baseUrl.substringBefore('?').substringBefore('#')
            val schemeEnd = cleanBase.indexOf("://").let { if (it >= 0) it + 3 else 0 }
            val idx = cleanBase.lastIndexOf('/')
            if (idx >= schemeEnd) cleanBase.substring(0, idx + 1) else "$cleanBase/"
        } catch (_: Throwable) {
            return jsonText
        }
        return jsonText
            .replace("\"./", "\"$baseDir")
            .replace("'./", "'$baseDir")
    }

    fun stripJsonComments(input: String): String {
        val sb = StringBuilder(input.length)
        var inString = false
        var escaped = false
        var i = 0
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (inString) {
                sb.append(c)
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                i++
            } else {
                if (c == '"') {
                    inString = true
                    sb.append(c)
                    i++
                } else if (c == '/' && i + 1 < n && input[i + 1] == '/') {
                    i += 2
                    while (i < n && input[i] != '\n' && input[i] != '\r') i++
                } else if (c == '/' && i + 1 < n && input[i + 1] == '*') {
                    i += 2
                    while (i + 1 < n && !(input[i] == '*' && input[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                } else {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString().trim()
    }

    fun deriveRepoTag(name: String, url: String): String {
        val clean = name
            .replace(Regex("[\\p{So}\\p{Cn}🚀🔥🎬📺┃|【】\\[\\]()（）\\s]+"), "")
            .trim()
        if (clean.isNotEmpty()) {
            return if (clean.length <= 3) clean else clean.substring(0, 2)
        }
        return try {
            val host = URI(normalizeRepoUrl(url)).host ?: ""
            val core = host.removePrefix("www.").substringBefore('.')
            core.take(3).ifEmpty { "仓" }
        } catch (_: Throwable) {
            "仓"
        }
    }

    fun cleanSiteDisplayName(rawName: String): String {
        var s = rawName.trim()
        // Strip leading emoji/symbols and decorative separators
        s = s.replace(Regex("^[\\p{So}\\p{Cs}\\p{Sk}\\s🔥🚀🎬📺🌟⚡💎🎯🎈🎉👑🍀🌙☀🎵🎶]+"), "")
        s = s.replace("┃", " ").replace("|", " ").replace(Regex("\\s+"), " ").trim()
        return s.ifEmpty { rawName.trim() }
    }

    private fun isJsonLike(text: String): Boolean {
        val trimmed = text.trimStart()
        return (trimmed.startsWith("{") && trimmed.trimEnd().endsWith("}")) ||
            (trimmed.startsWith("[") && trimmed.trimEnd().endsWith("]"))
    }

    private fun decodeBase64Flexible(raw: String): ByteArray? {
        val cleaned = raw.replace(Regex("\\s+"), "")
        return try {
            Base64.getMimeDecoder().decode(cleaned)
        } catch (_: Throwable) {
            try {
                android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun rightPad(text: String, padChar: Char, length: Int): String {
        if (text.length >= length) return text.substring(0, length)
        return text + padChar.toString().repeat(length - text.length)
    }

    private fun aesCbcDecrypt(hexData: String, key: String, iv: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(StandardCharsets.UTF_8))
        )
        return String(cipher.doFinal(hexToBytes(hexData)), StandardCharsets.UTF_8)
    }

    private fun aesEcbDecrypt(hexOrRaw: String, key: String): String {
        val paddedKey = rightPad(key, '0', 16)
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(paddedKey.toByteArray(StandardCharsets.UTF_8), "AES"))
        val bytes = if (hexOrRaw.matches(Regex("^[0-9a-fA-F]+$")) && hexOrRaw.length % 2 == 0) {
            hexToBytes(hexOrRaw)
        } else {
            decodeBase64Flexible(hexOrRaw) ?: return ""
        }
        return String(cipher.doFinal(bytes), StandardCharsets.UTF_8)
    }
}
