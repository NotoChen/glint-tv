package com.glint.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Lightweight PCM Audio-Video Sync Delay Processor inspired by VLC Android TV & Just Player.
 * Solves Bluetooth headphone / HDMI soundbar lip-sync drift in 50ms steps (-250ms .. +600ms):
 * - Positive delayMs (> 0): delays PCM via a circular ring buffer (fixes audio ahead of video).
 * - Negative delayMs (< 0): trims initial PCM frames after flush/start (fixes audio lagging behind video).
 * - Zero delayMs (0): processor becomes inactive for zero CPU overhead.
 */
class AudioDelayProcessor : BaseAudioProcessor() {

    companion object {
        const val MIN_DELAY_MS = -250
        const val MAX_DELAY_MS = 600
        const val STEP_MS = 50
    }

    @Volatile
    var delayMs: Int = 0
        private set

    private var ringBuffer: ByteArray = ByteArray(0)
    private var ringWritePos: Int = 0
    private var ringReadPos: Int = 0
    private var ringCount: Int = 0
    private var pendingDropBytes: Int = 0
    private var bytesPerFrame: Int = 4

    fun setDelayMs(ms: Int) {
        delayMs = ms.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
    }

    fun stepDelayMs(deltaMs: Int): Int {
        val next = (delayMs + deltaMs).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        delayMs = next
        return next
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (delayMs == 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        bytesPerFrame = inputAudioFormat.bytesPerFrame.coerceAtLeast(2)
        return inputAudioFormat
    }

    override fun onFlush() {
        val currentDelay = delayMs
        val sampleRate = inputAudioFormat.sampleRate
        if (sampleRate <= 0 || currentDelay == 0) {
            ringBuffer = ByteArray(0)
            ringWritePos = 0
            ringReadPos = 0
            ringCount = 0
            pendingDropBytes = 0
            return
        }
        val targetBytes = computeDelayBytes(sampleRate, bytesPerFrame, abs(currentDelay))
        if (currentDelay > 0) {
            ringBuffer = ByteArray(targetBytes) // pre-filled with 0 (silence)
            ringWritePos = 0
            ringReadPos = 0
            ringCount = targetBytes
            pendingDropBytes = 0
        } else {
            ringBuffer = ByteArray(0)
            ringWritePos = 0
            ringReadPos = 0
            ringCount = 0
            pendingDropBytes = targetBytes
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        // Negative delay: trim initial PCM frames cleanly on frame boundary
        if (pendingDropBytes > 0) {
            val drop = minOf(remaining, pendingDropBytes)
            inputBuffer.position(inputBuffer.position() + drop)
            pendingDropBytes -= drop
            if (!inputBuffer.hasRemaining()) return
        }

        val avail = inputBuffer.remaining()
        if (ringBuffer.isEmpty()) {
            val out = replaceOutputBuffer(avail)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = replaceOutputBuffer(avail)
        val cap = ringBuffer.size
        var left = avail
        while (left > 0) {
            // Read oldest delayed sample out, write new incoming sample in
            val chunk = minOf(left, cap - ringReadPos, cap - ringWritePos)
            if (ringCount >= chunk) {
                out.put(ringBuffer, ringReadPos, chunk)
                ringReadPos = (ringReadPos + chunk) % cap
                ringCount -= chunk
            }
            inputBuffer.get(ringBuffer, ringWritePos, chunk)
            ringWritePos = (ringWritePos + chunk) % cap
            ringCount += chunk
            left -= chunk
        }
        out.flip()
    }

    override fun onQueueEndOfStream() {
        if (ringBuffer.isNotEmpty() && ringCount > 0) {
            val out = replaceOutputBuffer(ringCount)
            val cap = ringBuffer.size
            val first = minOf(ringCount, cap - ringReadPos)
            out.put(ringBuffer, ringReadPos, first)
            val second = ringCount - first
            if (second > 0) {
                out.put(ringBuffer, 0, second)
            }
            ringCount = 0
            ringReadPos = 0
            ringWritePos = 0
            out.flip()
        }
    }

    override fun onReset() {
        ringBuffer = ByteArray(0)
        ringWritePos = 0
        ringReadPos = 0
        ringCount = 0
        pendingDropBytes = 0
    }

    internal fun computeDelayBytes(sampleRate: Int, frameSize: Int, absDelayMs: Int): Int {
        if (sampleRate <= 0 || frameSize <= 0 || absDelayMs <= 0) return 0
        val frames = (sampleRate.toLong() * absDelayMs.toLong()) / 1000L
        return (frames * frameSize.toLong()).coerceAtMost(4L * 1024L * 1024L).toInt()
    }
}
