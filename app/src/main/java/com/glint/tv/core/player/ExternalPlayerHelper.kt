package com.glint.tv.core.player

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * External Android TV player handoff with HTTP headers, resume position, and progress return callback.
 * Inspired by OrionTV, NuvioTV, Just Player, and VLC Android TV.
 */
object ExternalPlayerHelper {

    data class ExternalPlayerTarget(
        val id: String,
        val label: String,
        val packageName: String?
    )

    private val KNOWN_PLAYERS = listOf(
        ExternalPlayerTarget("vlc", "VLC 播放器", "org.videolan.vlc"),
        ExternalPlayerTarget("just", "Just Player", "com.brouken.player"),
        ExternalPlayerTarget("mx_pro", "MX Player Pro", "com.mxtech.videoplayer.pro"),
        ExternalPlayerTarget("mx", "MX Player", "com.mxtech.videoplayer.ad"),
        ExternalPlayerTarget("nova", "Nova Video Player", "org.courville.nova"),
        ExternalPlayerTarget("kodi", "Kodi", "org.xbmc.kodi"),
        ExternalPlayerTarget("mpv_nova", "mpvNova", "com.laskco.mpvnova"),
        ExternalPlayerTarget("mpv", "mpv-android", "is.xyz.mpv")
    )

    fun detectInstalledPlayers(context: Context): List<ExternalPlayerTarget> {
        val pm = context.packageManager
        val installed = KNOWN_PLAYERS.filter { target ->
            val pkg = target.packageName ?: return@filter false
            isPackageInstalled(pm, pkg)
        }
        return installed + ExternalPlayerTarget("chooser", "系统其他播放器...", null)
    }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean = runCatching {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    fun buildLaunchIntent(
        target: ExternalPlayerTarget,
        streamUrl: String,
        title: String,
        headers: Map<String, String>,
        positionMs: Long,
        subtitleUrl: String = ""
    ): Intent {
        val uri = Uri.parse(streamUrl)
        val headerArray = buildHeaderKeyValueArray(headers)
        val base = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            putExtra("title", title)
            putExtra("return_result", true)
            putExtra("secure_uri", true)
            if (positionMs > 0L) {
                putExtra("position", positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                putExtra("from_start", false)
            }
            if (headerArray.isNotEmpty()) {
                putExtra("headers", headerArray)
            }
            if (subtitleUrl.isNotBlank()) {
                val subUri = Uri.parse(subtitleUrl)
                putExtra("subs", arrayOf(subUri))
                putExtra("subs.enable", arrayOf(subUri))
                putExtra("subtitles_location", subtitleUrl)
            }
            if (!target.packageName.isNullOrBlank()) {
                setPackage(target.packageName)
            }
        }
        return if (target.packageName.isNullOrBlank()) {
            Intent.createChooser(base, "选择外部播放器")
        } else {
            base
        }
    }

    internal fun buildHeaderKeyValueArray(headers: Map<String, String>): Array<String> {
        if (headers.isEmpty()) return emptyArray()
        val list = ArrayList<String>(headers.size * 2)
        for ((k, v) in headers) {
            if (k.isNotBlank() && v.isNotBlank()) {
                list.add(k.trim())
                list.add(v.trim())
            }
        }
        return list.toTypedArray()
    }

    /**
     * Parses playback resume position returned by VLC (`extra_position`), MX Player / Just Player / Nova (`position`).
     */
    fun extractReturnedPositionMs(data: Intent?): Long? {
        if (data == null) return null
        val extras = data.extras ?: return null
        // VLC returns Long extra_position (ms)
        if (extras.containsKey("extra_position")) {
            val v = extras.getLong("extra_position", -1L)
            if (v >= 0L) return v
        }
        // MX Player / Just Player / Nova return Int or Long "position" (ms)
        if (extras.containsKey("position")) {
            val raw = @Suppress("DEPRECATION") extras.get("position")
            val pos = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull()
                else -> null
            }
            if (pos != null && pos >= 0L) return pos
        }
        return null
    }
}
