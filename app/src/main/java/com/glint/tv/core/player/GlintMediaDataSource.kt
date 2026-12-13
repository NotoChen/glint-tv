package com.glint.tv.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayInputStream

/**
 * ExoPlayer DataSource wrapper that transparently serves pre-warmed or in-flight shared first
 * TS segments from [WarmMediaCache] in 0ms, and falls through cleanly to the underlying
 * OkHttpDataSource for all other requests while forwarding ALL [TransferListener] callbacks
 * so ExoPlayer's DefaultBandwidthMeter / ABR always receives accurate byte & bitrate telemetry.
 */
@UnstableApi
class GlintMediaDataSource(
    private val upstream: DataSource
) : DataSource {

    class Factory(private val upstreamFactory: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = GlintMediaDataSource(upstreamFactory.createDataSource())
    }

    private val transferListeners = ArrayList<TransferListener>(2)
    private var activeDataSpec: DataSpec? = null
    private var activeUri: Uri? = null
    private var memoryStream: ByteArrayInputStream? = null
    private var sharedReader: WarmMediaCache.SharedSegmentFlow.Reader? = null
    private var sharedBytesDelivered = 0L
    private var usingUpstream = false
    private var opened = false

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in transferListeners) {
            transferListeners.add(transferListener)
        }
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val isFullGet = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        if (isFullGet) {
            val warmed = WarmMediaCache.consumeWarmed(url)
            if (warmed != null) {
                notifyInitializing(dataSpec)
                activeDataSpec = dataSpec
                activeUri = dataSpec.uri
                memoryStream = ByteArrayInputStream(warmed)
                opened = true
                notifyStarted(dataSpec)
                return warmed.size.toLong()
            }
            val shared = WarmMediaCache.openSharedReader(url)
            if (shared != null) {
                notifyInitializing(dataSpec)
                activeDataSpec = dataSpec
                activeUri = dataSpec.uri
                sharedReader = shared.first
                sharedBytesDelivered = 0L
                opened = true
                notifyStarted(dataSpec)
                return if (shared.second > 0L) shared.second else C.LENGTH_UNSET.toLong()
            }
        }
        usingUpstream = true
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (usingUpstream) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val mem = memoryStream
        if (mem != null) {
            val n = mem.read(buffer, offset, length)
            if (n <= 0) return C.RESULT_END_OF_INPUT
            notifyBytes(n)
            return n
        }
        val reader = sharedReader
        if (reader != null) {
            return try {
                val n = reader.read(buffer, offset, length)
                if (n < 0) return C.RESULT_END_OF_INPUT
                if (n > 0) {
                    sharedBytesDelivered += n
                    notifyBytes(n)
                }
                n
            } catch (ioe: java.io.IOException) {
                // If prewarm aborted before delivering any byte (e.g., >3MB Content-Length), fall back transparently to upstream.
                val spec = activeDataSpec
                if (sharedBytesDelivered == 0L && spec != null) {
                    reader.close()
                    sharedReader = null
                    if (opened) {
                        opened = false
                        notifyEnded(spec)
                    }
                    usingUpstream = true
                    upstream.open(spec)
                    upstream.read(buffer, offset, length)
                } else {
                    throw ioe
                }
            }
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = if (usingUpstream) upstream.uri else activeUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (usingUpstream) upstream.responseHeaders else emptyMap()

    override fun close() {
        if (usingUpstream) {
            usingUpstream = false
            upstream.close()
            return
        }
        memoryStream = null
        sharedReader?.close()
        sharedReader = null
        activeUri = null
        if (opened) {
            opened = false
            activeDataSpec?.let { notifyEnded(it) }
            activeDataSpec = null
        }
    }

    private fun notifyInitializing(spec: DataSpec) {
        for (l in transferListeners) l.onTransferInitializing(this, spec, /* isNetwork = */ false)
    }

    private fun notifyStarted(spec: DataSpec) {
        for (l in transferListeners) l.onTransferStart(this, spec, /* isNetwork = */ false)
    }

    private fun notifyBytes(bytes: Int) {
        val spec = activeDataSpec ?: return
        for (l in transferListeners) l.onBytesTransferred(this, spec, /* isNetwork = */ false, bytes)
    }

    private fun notifyEnded(spec: DataSpec) {
        for (l in transferListeners) l.onTransferEnd(this, spec, /* isNetwork = */ false)
    }
}
