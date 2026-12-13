package com.glint.tv.core.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

data class TvUpdateAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val expectedSha256: String = ""
)

data class TvReleaseInfo(
    val version: String,
    val notes: String,
    val htmlUrl: String,
    val asset: TvUpdateAsset?
)

/**
 * In-app TV OTA update service inspired by PandaTv's TvUpdates.
 * - Queries GitHub Releases for `NotoChen/glint-tv`
 * - Automatically matches arm64 vs arm32 APK to the TV's CPU ABI
 * - Supports CN mirror fallback (`gh-proxy.com`) + SHA-256 integrity verification
 * - Installs directly via FileProvider so TV users never need to sideload via USB/ADB
 */
object TvUpdateService {

    private const val TAG = "TvUpdateService"
    private const val RELEASES_API = "https://api.github.com/repos/NotoChen/glint-tv/releases?per_page=5"
    private const val UA = "GlintTV-OTA/2.1"
    private val DOWNLOAD_PREFIXES = listOf("https://gh-proxy.com/", "")
    private val SHA256_DIGEST_RE = Regex("sha256:([0-9a-fA-F]{64})")

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')

    fun compareVersions(left: String, right: String): Int {
        val a = normalizeVersion(left).split('.').map { it.toIntOrNull() ?: 0 }
        val b = normalizeVersion(right).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun pickBestAsset(assets: List<TvUpdateAsset>, is64Bit: Boolean): TvUpdateAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null
        val preferred = if (is64Bit) {
            apks.firstOrNull { it.name.contains("arm64", true) || it.name.contains("64", true) }
        } else {
            apks.firstOrNull { it.name.contains("arm32", true) || it.name.contains("32", true) || it.name.contains("v7", true) }
        }
        return preferred ?: apks.firstOrNull()
    }

    suspend fun checkLatestRelease(
        currentVersion: String,
        is64Bit: Boolean = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
    ): TvReleaseInfo? = withContext(Dispatchers.IO) {
        val raw = runCatching {
            val req = Request.Builder()
                .url(RELEASES_API)
                .header("User-Agent", UA)
                .header("Accept", "application/vnd.github+json")
                .build()
            OkHttp.client(9000L).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                res.body?.string()
            }
        }.getOrNull() ?: return@withContext null

        try {
            val arr = JSONArray(raw)
            var latest: TvReleaseInfo? = null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
                val tag = obj.optString("tag_name").trim()
                val version = normalizeVersion(tag)
                if (version.isEmpty()) continue
                val assetsArr = obj.optJSONArray("assets") ?: JSONArray()
                val parsedAssets = ArrayList<TvUpdateAsset>()
                for (j in 0 until assetsArr.length()) {
                    val a = assetsArr.optJSONObject(j) ?: continue
                    val name = a.optString("name").trim()
                    val url = a.optString("browser_download_url").trim()
                    val size = a.optLong("size", 0L)
                    val digest = SHA256_DIGEST_RE.find(a.optString("digest").orEmpty())?.groupValues?.get(1)?.lowercase().orEmpty()
                    if (name.isNotBlank() && url.startsWith("https://")) {
                        parsedAssets.add(TvUpdateAsset(name, url, size, digest))
                    }
                }
                val candidate = TvReleaseInfo(
                    version = version,
                    notes = obj.optString("body").trim(),
                    htmlUrl = obj.optString("html_url").trim(),
                    asset = pickBestAsset(parsedAssets, is64Bit)
                )
                if (latest == null || compareVersions(candidate.version, latest.version) > 0) {
                    latest = candidate
                }
            }
            if (latest != null && compareVersions(latest.version, currentVersion) > 0) latest else null
        } catch (t: Throwable) {
            Log.w(TAG, "parse releases failed: ${t.message}")
            null
        }
    }

    suspend fun downloadAndVerify(
        context: Context,
        asset: TvUpdateAsset,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "glint_update.apk")
        val tmp = File(dir, "glint_update.apk.part")

        for (prefix in DOWNLOAD_PREFIXES) {
            val url = if (prefix.isEmpty()) asset.downloadUrl else "$prefix${asset.downloadUrl}"
            val ok = runCatching {
                if (tmp.exists()) tmp.delete()
                val req = Request.Builder().url(url).header("User-Agent", UA).build()
                OkHttp.client(60_000L).newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use false
                    val body = res.body ?: return@use false
                    val total = body.contentLength().takeIf { it > 0L } ?: asset.sizeBytes
                    val md = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(16 * 1024)
                    var readTotal = 0L
                    var lastPct = -1
                    body.byteStream().use { input ->
                        FileOutputStream(tmp).use { output ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                md.update(buf, 0, n)
                                readTotal += n
                                if (total > 0L) {
                                    val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                    if (readTotal < 1_000_000L) return@use false
                    if (asset.expectedSha256.isNotBlank()) {
                        val actual = md.digest().joinToString("") { "%02x".format(it) }
                        if (!actual.equals(asset.expectedSha256, ignoreCase = true)) {
                            Log.w(TAG, "OTA SHA-256 mismatch! expected=${asset.expectedSha256} actual=$actual")
                            return@use false
                        }
                    }
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                }
            }.getOrDefault(false)
            if (ok && target.exists()) return@withContext target
        }
        null
    }

    fun launchInstaller(context: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.getOrElse {
            Log.w(TAG, "launchInstaller failed: ${it.message}")
            false
        }
    }
}
