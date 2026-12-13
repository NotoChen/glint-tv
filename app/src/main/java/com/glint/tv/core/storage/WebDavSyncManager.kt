package com.glint.tv.core.storage

import android.util.Log
import com.github.catvod.net.OkHttp
import com.glint.tv.GlintApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Zero-dependency WebDAV cloud sync manager inspired by FongMi/TV, AfuseKt & VidHub.
 * Syncs multi-repo configs, settings, favorites, and watch history across TVs via any standard
 * WebDAV endpoint (Jianguoyun / Alist / Synology / Nextcloud / OpenList).
 */
object WebDavSyncManager {

    private const val TAG = "WebDavSyncManager"
    private const val BACKUP_FILENAME = "glinttv_sync_backup.json"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    data class SyncResult(
        val ok: Boolean,
        val message: String
    )

    /**
     * Normalizes a user-provided WebDAV base folder or file URL into the concrete backup file URL.
     * Examples:
     * - `https://dav.jianguoyun.com/dav/GlintTV` -> `https://dav.jianguoyun.com/dav/GlintTV/glinttv_sync_backup.json`
     * - `https://nas.local:5006/tv/backup.json` -> `https://nas.local:5006/tv/backup.json`
     */
    fun normalizeBackupUrl(rawUrl: String): String {
        val clean = rawUrl.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return ""
        val withoutQuery = clean.substringBefore('?').substringBefore('#')
        return if (withoutQuery.endsWith(".json", ignoreCase = true)) {
            clean
        } else {
            val base = clean.trimEnd('/')
            "$base/$BACKUP_FILENAME"
        }
    }

    suspend fun uploadBackup(
        rawUrl: String = GlintApp.instance.settings.webDavUrl,
        user: String = GlintApp.instance.settings.webDavUser,
        pass: String = GlintApp.instance.settings.webDavPass
    ): SyncResult = withContext(Dispatchers.IO) {
        val targetUrl = normalizeBackupUrl(rawUrl)
        if (targetUrl.isEmpty()) {
            return@withContext SyncResult(false, "请先在设置或手机控制台填写 WebDAV 地址")
        }
        try {
            val backupJson = GlintApp.instance.webServer.buildBackupJson().toString(2)
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .put(backupJson.toRequestBody(JSON_MEDIA))
                .header("User-Agent", "GlintTV-WebDAV/2.1")
            if (user.isNotBlank() || pass.isNotBlank()) {
                reqBuilder.header("Authorization", Credentials.basic(user, pass, Charsets.UTF_8))
            }
            OkHttp.client(12_000L).newCall(reqBuilder.build()).execute().use { res ->
                if (res.isSuccessful || res.code == 201 || res.code == 204) {
                    GlintApp.instance.settings.webDavLastSyncAt = System.currentTimeMillis()
                    Log.i(TAG, "WebDAV upload ok -> ${targetUrl.take(64)} (HTTP ${res.code})")
                    SyncResult(true, "已上传云备份到 WebDAV (HTTP ${res.code})")
                } else if (res.code == 401 || res.code == 403) {
                    SyncResult(false, "WebDAV 鉴权失败 (HTTP ${res.code})，请检查账号与应用密码")
                } else if (res.code == 404 || res.code == 409) {
                    SyncResult(false, "WebDAV 目录不存在 (HTTP ${res.code})，请先在网盘/NAS 创建该文件夹")
                } else {
                    SyncResult(false, "WebDAV 上传失败 (HTTP ${res.code})")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WebDAV upload error: ${t.message}")
            SyncResult(false, "WebDAV 连接异常：${t.message ?: "请检查网络与地址"}")
        }
    }

    suspend fun restoreBackup(
        rawUrl: String = GlintApp.instance.settings.webDavUrl,
        user: String = GlintApp.instance.settings.webDavUser,
        pass: String = GlintApp.instance.settings.webDavPass
    ): SyncResult = withContext(Dispatchers.IO) {
        val targetUrl = normalizeBackupUrl(rawUrl)
        if (targetUrl.isEmpty()) {
            return@withContext SyncResult(false, "请先在设置或手机控制台填写 WebDAV 地址")
        }
        try {
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .get()
                .header("User-Agent", "GlintTV-WebDAV/2.1")
            if (user.isNotBlank() || pass.isNotBlank()) {
                reqBuilder.header("Authorization", Credentials.basic(user, pass, Charsets.UTF_8))
            }
            OkHttp.client(12_000L).newCall(reqBuilder.build()).execute().use { res ->
                if (res.code == 401 || res.code == 403) {
                    return@withContext SyncResult(false, "WebDAV 鉴权失败 (HTTP ${res.code})，请检查账号与应用密码")
                }
                if (res.code == 404) {
                    return@withContext SyncResult(false, "云端尚未找到备份文件，请先在一台电视上执行「上传备份」")
                }
                if (!res.isSuccessful) {
                    return@withContext SyncResult(false, "WebDAV 下载失败 (HTTP ${res.code})")
                }
                val text = res.body?.string().orEmpty()
                if (text.isBlank() || !text.trimStart().startsWith("{")) {
                    return@withContext SyncResult(false, "云端备份文件内容无效")
                }
                val summary = GlintApp.instance.webServer.restoreBackupJson(JSONObject(text))
                GlintApp.instance.settings.webDavLastSyncAt = System.currentTimeMillis()
                Log.i(TAG, "WebDAV restore ok: $summary")
                SyncResult(true, "已从 WebDAV 恢复：$summary")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WebDAV restore error: ${t.message}")
            SyncResult(false, "WebDAV 恢复异常：${t.message ?: "请检查网络与地址"}")
        }
    }
}
