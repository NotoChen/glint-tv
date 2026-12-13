package com.glint.tv.core.player

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState

/**
 * Lightweight native Android framework MediaSession wrapper (API 21+, zero extra dependency).
 * Bridges Bluetooth headphones, HDMI-CEC TV remotes, and Android TV system media transport controls
 * directly to GlintTV's PlayerActivity.
 */
class PlayerMediaSessionHelper(
    context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onSeekTo: (Long) -> Unit,
    private val onFastForward: () -> Unit,
    private val onRewind: () -> Unit,
    private val onSkipNext: () -> Unit,
    private val onSkipPrevious: () -> Unit
) {

    private var session: MediaSession? = null

    init {
        runCatching {
            session = MediaSession(context.applicationContext, "GlintTVPlayer").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = this@PlayerMediaSessionHelper.onPlay()
                    override fun onPause() = this@PlayerMediaSessionHelper.onPause()
                    override fun onSeekTo(pos: Long) = this@PlayerMediaSessionHelper.onSeekTo(pos)
                    override fun onFastForward() = this@PlayerMediaSessionHelper.onFastForward()
                    override fun onRewind() = this@PlayerMediaSessionHelper.onRewind()
                    override fun onSkipToNext() = this@PlayerMediaSessionHelper.onSkipNext()
                    override fun onSkipToPrevious() = this@PlayerMediaSessionHelper.onSkipPrevious()
                })
                isActive = true
            }
        }
    }

    fun updateMetadata(title: String, subtitle: String, durationMs: Long) {
        val s = session ?: return
        runCatching {
            val builder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
            if (durationMs > 0L) {
                builder.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            }
            s.setMetadata(builder.build())
        }
    }

    fun updatePlaybackState(isPlaying: Boolean, isBuffering: Boolean, positionMs: Long, speed: Float) {
        val s = session ?: return
        runCatching {
            val state = when {
                isBuffering -> PlaybackState.STATE_BUFFERING
                isPlaying -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_REWIND or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, positionMs.coerceAtLeast(0L), if (isPlaying) speed else 0f)
                    .build()
            )
        }
    }

    fun release() {
        runCatching {
            session?.isActive = false
            session?.release()
        }
        session = null
    }
}
