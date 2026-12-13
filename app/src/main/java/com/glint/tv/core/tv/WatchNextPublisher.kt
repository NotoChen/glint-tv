package com.glint.tv.core.tv

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.util.Log
import java.net.URLEncoder

/**
 * Publishes active "Continue Watching" items to the Android TV / Google TV Launcher's
 * system "Watch Next" row (content://android.media.tv/watch_next_program) with zero extra dependencies.
 * Gracefully no-ops on custom TV launchers (e.g. Skyworth/Coocaa) without throwing errors.
 */
object WatchNextPublisher {

    private const val TAG = "WatchNextPublisher"
    private val watchNextUri: Uri by lazy { Uri.parse("content://android.media.tv/watch_next_program") }

    // Standard TvContract.WatchNextPrograms column names (Android Framework public contract)
    private const val COL_TYPE = "type"
    private const val COL_WATCH_NEXT_TYPE = "watch_next_type"
    private const val COL_LAST_ENGAGEMENT_TIME = "last_engagement_time_utc_millis"
    private const val COL_TITLE = "title"
    private const val COL_SHORT_DESCRIPTION = "short_description"
    private const val COL_POSTER_ART_URI = "poster_art_uri"
    private const val COL_POSTER_ART_ASPECT_RATIO = "poster_art_aspect_ratio"
    private const val COL_INTENT_URI = "intent_uri"
    private const val COL_INTERNAL_PROVIDER_ID = "internal_provider_id"
    private const val COL_DURATION_MILLIS = "duration_millis"
    private const val COL_LAST_PLAYBACK_POS_MILLIS = "last_playback_position_millis"

    private const val TYPE_MOVIE = 0
    private const val TYPE_TV_EPISODE = 3
    private const val WATCH_NEXT_TYPE_CONTINUE = 0
    private const val ASPECT_RATIO_2_3 = 4

    fun buildDeepLinkUri(canonicalKey: String, title: String): String {
        val encKey = URLEncoder.encode(canonicalKey, "UTF-8")
        val encTitle = URLEncoder.encode(title, "UTF-8")
        return "glinttv://watch?key=$encKey&title=$encTitle"
    }

    fun publishOrRemove(
        context: Context,
        canonicalKey: String,
        title: String,
        episodeLabel: String,
        posterUrl: String,
        positionMs: Long,
        durationMs: Long,
        isSeries: Boolean
    ) {
        if (canonicalKey.isBlank() || title.isBlank()) return
        val completed = durationMs > 60_000L && positionMs.toFloat() / durationMs.toFloat() >= 0.92f
        if (completed) {
            remove(context, canonicalKey)
            return
        }
        if (positionMs < 15_000L) return

        runCatching {
            val resolver = context.contentResolver
            val existingId = findProgramId(context, canonicalKey)
            val values = ContentValues().apply {
                put(COL_TYPE, if (isSeries) TYPE_TV_EPISODE else TYPE_MOVIE)
                put(COL_WATCH_NEXT_TYPE, WATCH_NEXT_TYPE_CONTINUE)
                put(COL_LAST_ENGAGEMENT_TIME, System.currentTimeMillis())
                put(COL_TITLE, title)
                put(COL_SHORT_DESCRIPTION, if (episodeLabel.isNotBlank()) "继续观看 · $episodeLabel" else "继续观看")
                if (posterUrl.startsWith("http")) {
                    put(COL_POSTER_ART_URI, posterUrl)
                    put(COL_POSTER_ART_ASPECT_RATIO, ASPECT_RATIO_2_3)
                }
                put(COL_INTENT_URI, buildDeepLinkUri(canonicalKey, title))
                put(COL_INTERNAL_PROVIDER_ID, canonicalKey)
                if (durationMs > 0L) {
                    put(COL_DURATION_MILLIS, durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
                put(COL_LAST_PLAYBACK_POS_MILLIS, positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
            if (existingId != null) {
                resolver.update(Uri.withAppendedPath(watchNextUri, existingId.toString()), values, null, null)
            } else {
                resolver.insert(watchNextUri, values)
            }
        }.onFailure { t ->
            Log.d(TAG, "WatchNext unavailable on this TV launcher: ${t.message}")
        }
    }

    fun remove(context: Context, canonicalKey: String) {
        if (canonicalKey.isBlank()) return
        runCatching {
            val existingId = findProgramId(context, canonicalKey) ?: return
            context.contentResolver.delete(Uri.withAppendedPath(watchNextUri, existingId.toString()), null, null)
        }
    }

    private fun findProgramId(context: Context, canonicalKey: String): Long? {
        val cursor = context.contentResolver.query(
            watchNextUri,
            arrayOf("_id", COL_INTERNAL_PROVIDER_ID),
            null,
            null,
            null
        ) ?: return null
        cursor.use {
            val idIdx = it.getColumnIndex("_id")
            val provIdx = it.getColumnIndex(COL_INTERNAL_PROVIDER_ID)
            if (idIdx < 0 || provIdx < 0) return null
            while (it.moveToNext()) {
                if (it.getString(provIdx) == canonicalKey) {
                    return it.getLong(idIdx)
                }
            }
        }
        return null
    }
}
