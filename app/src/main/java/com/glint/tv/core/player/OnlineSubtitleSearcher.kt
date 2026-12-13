package com.glint.tv.core.player

import android.content.Context
import android.util.Log
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * In-player Online Chinese Subtitle Searcher inspired by Wholphin, VLC Android TV & ChineseSubFinder.
 * Searches public Chinese subtitle indexes (Assrt / Zimuku), downloads .srt/.ass/.vtt or extracts
 * the best Simplified Chinese / bilingual subtitle from .zip packages, and auto-normalizes encoding
 * (GB18030 / UTF-16 / UTF-8 BOM) via SubtitleEncodingHelper.
 */
object OnlineSubtitleSearcher {

    private const val TAG = "OnlineSubtitle"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val MAX_DOWNLOAD_BYTES = 4 * 1024 * 1024

    data class SubtitleResult(
        val title: String,
        val detailUrl: String,
        val source: String,
        val directDownloadUrl: String = ""
    )

    data class DownloadedSubtitle(
        val file: File,
        val ext: String,
        val charset: String,
        val entryName: String
    )

    fun cleanSearchQuery(rawTitle: String, year: String = ""): String {
        val cleaned = rawTitle
            .replace(Regex("第[0-9一二三四五六七八九十百]+[季部辑集]"), " ")
            .replace(Regex("(?i)\\b(S\\d{1,2}E\\d{1,2}|EP?\\d{1,3}|4K|1080P|720P|HDR|HD|TC|TS|BD|DVD|国语|粤语|中字|双语)\\b"), " ")
            .replace(Regex("[\\[\\]【】()（）·:：/]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val y = Regex("(19|20)\\d{2}").find(year)?.value.orEmpty()
        return if (y.isNotEmpty() && cleaned.length <= 14 && !cleaned.contains(y)) "$cleaned $y" else cleaned
    }

    suspend fun search(title: String, year: String = ""): List<SubtitleResult> = withContext(Dispatchers.IO) {
        val query = cleanSearchQuery(title, year)
        if (query.isBlank()) return@withContext emptyList()
        val results = ArrayList<SubtitleResult>()
        runCatching { results.addAll(searchAssrt(query)) }
            .onFailure { Log.d(TAG, "Assrt search skipped: ${it.message}") }
        if (results.size < 4) {
            runCatching { results.addAll(searchZimuku(query)) }
                .onFailure { Log.d(TAG, "Zimuku search skipped: ${it.message}") }
        }
        results.distinctBy { it.detailUrl }.take(12)
    }

    private fun searchAssrt(query: String): List<SubtitleResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://assrt.net/sub/?searchword=$encoded"
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        val html = OkHttp.client(5500L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return emptyList()
            res.body?.string().orEmpty()
        }
        return parseAssrtSearchHtml(html)
    }

    internal fun parseAssrtSearchHtml(html: String): List<SubtitleResult> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html, "https://assrt.net/")
        val out = ArrayList<SubtitleResult>()
        val anchors = doc.select("a.introtitle[href*=/xml/sub/], a[href*=/xml/sub/]")
        for (a in anchors) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            val label = a.text().trim()
            if (href.isBlank() || label.length < 2) continue
            val fullUrl = if (href.startsWith("http")) href else "https://assrt.net$href"
            out.add(SubtitleResult(title = label, detailUrl = fullUrl, source = "伪射手"))
            if (out.size >= 8) break
        }
        return out
    }

    private fun searchZimuku(query: String): List<SubtitleResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://zimuku.org/search?q=$encoded"
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        val html = OkHttp.client(5500L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return emptyList()
            res.body?.string().orEmpty()
        }
        return parseZimukuSearchHtml(html)
    }

    internal fun parseZimukuSearchHtml(html: String): List<SubtitleResult> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html, "https://zimuku.org/")
        val out = ArrayList<SubtitleResult>()
        val anchors = doc.select("td.first a[href*=/detail/], a[href*=/detail/]")
        for (a in anchors) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }.trim()
            val label = a.attr("title").ifBlank { a.text() }.trim()
            if (href.isBlank() || label.length < 2) continue
            val fullUrl = if (href.startsWith("http")) href else "https://zimuku.org$href"
            out.add(SubtitleResult(title = label, detailUrl = fullUrl, source = "字幕库"))
            if (out.size >= 6) break
        }
        return out
    }

    suspend fun downloadAndNormalize(context: Context, item: SubtitleResult): DownloadedSubtitle? = withContext(Dispatchers.IO) {
        val downloadUrl = item.directDownloadUrl.ifBlank { resolveDownloadLink(item.detailUrl) }
        if (downloadUrl.isBlank()) return@withContext null

        val req = Request.Builder()
            .url(downloadUrl)
            .header("User-Agent", UA)
            .header("Referer", item.detailUrl)
            .build()

        val bytes = OkHttp.client(8000L).newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val body = res.body ?: return@use null
            val len = body.contentLength()
            if (len > MAX_DOWNLOAD_BYTES) return@use null
            val raw = body.bytes()
            if (raw.size > MAX_DOWNLOAD_BYTES || raw.isEmpty()) null else raw
        } ?: return@withContext null

        val extracted = if (isZipHeader(bytes)) {
            extractBestSubtitleFromZip(bytes) ?: return@withContext null
        } else {
            val ext = guessSubtitleExt(downloadUrl, item.title)
            Triple(item.title, ext, bytes)
        }

        val (entryName, ext, rawSubBytes) = extracted
        val decoded = SubtitleEncodingHelper.decodeToUtf8(rawSubBytes)
        val utf8Text = decoded.text
        val detectedCharset = decoded.detectedCharset
        if (utf8Text.isBlank()) return@withContext null

        val dir = File(context.cacheDir, "online_subtitles").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { runCatching { it.delete() } }
        val outFile = File(dir, "sub_${System.currentTimeMillis()}.$ext")
        outFile.writeText(utf8Text, StandardCharsets.UTF_8)
        DownloadedSubtitle(outFile, ext, detectedCharset, entryName)
    }

    private fun resolveDownloadLink(detailUrl: String): String {
        return runCatching {
            val req = Request.Builder().url(detailUrl).header("User-Agent", UA).build()
            val html = OkHttp.client(5500L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return ""
                res.body?.string().orEmpty()
            }
            val doc = Jsoup.parse(html, detailUrl)
            val link = doc.selectFirst("a#btn_download[href], a[href*=/download/], a[href$=.srt], a[href$=.ass], a[href$=.vtt], a[href$=.zip]")
            link?.absUrl("href").orEmpty().ifBlank { link?.attr("href").orEmpty() }
        }.getOrDefault("")
    }

    internal fun isZipHeader(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()

    internal fun scoreSubtitleEntryName(name: String): Int {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.startsWith("__macosx/") || lower.contains("/._")) return -100
        val extScore = when {
            lower.endsWith(".srt") -> 40
            lower.endsWith(".ass") || lower.endsWith(".ssa") -> 35
            lower.endsWith(".vtt") -> 30
            else -> return -100
        }
        var langScore = 0
        if (lower.contains("chs") || lower.contains("sc") || lower.contains("简") || lower.contains("zh-cn") || lower.contains("zh_cn") || lower.contains("gb")) {
            langScore += 30
        }
        if (lower.contains("双语") || lower.contains("chs&eng") || lower.contains("chs.eng") || lower.contains("bilingual")) {
            langScore += 15
        }
        if (lower.contains("cht") || lower.contains("tc") || lower.contains("繁") || lower.contains("big5")) {
            langScore += 10
        }
        return extScore + langScore
    }

    internal fun extractBestSubtitleFromZip(zipBytes: ByteArray): Triple<String, String, ByteArray>? {
        var bestScore = -1
        var bestResult: Triple<String, String, ByteArray>? = null
        runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val score = scoreSubtitleEntryName(entry.name)
                        if (score > bestScore) {
                            val data = zis.readBytes()
                            if (data.isNotEmpty() && data.size <= 2 * 1024 * 1024) {
                                val ext = entry.name.substringAfterLast('.', "srt").lowercase(Locale.ROOT)
                                    .let { if (it in setOf("srt", "vtt", "ass", "ssa")) it else "srt" }
                                bestScore = score
                                bestResult = Triple(entry.name.substringAfterLast('/'), ext, data)
                            }
                        }
                    }
                    entry = zis.nextEntry
                }
            }
        }
        return bestResult
    }

    private fun guessSubtitleExt(url: String, title: String): String {
        val combined = "$url $title".lowercase(Locale.ROOT)
        return when {
            combined.contains(".ass") || combined.contains(".ssa") -> "ass"
            combined.contains(".vtt") -> "vtt"
            else -> "srt"
        }
    }
}
