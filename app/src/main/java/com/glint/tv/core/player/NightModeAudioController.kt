package com.glint.tv.core.player

import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log

/**
 * Cinema Night Mode (Dynamic Range Compression) using Android's native DynamicsProcessing (API 28+).
 * Compresses sudden explosion / music peaks while lifting quiet dialogue for late-night living room viewing.
 * Safely degrades to a no-op on Android < 9 or TV audio HALs that reject DynamicsProcessing.
 */
class NightModeAudioController {

    companion object {
        private const val TAG = "NightModeDRC"
    }

    private var processor: Any? = null
    private var attachedSessionId: Int = 0
    @Volatile
    var isActive: Boolean = false
        private set

    fun apply(audioSessionId: Int, enabled: Boolean): Boolean {
        if (!enabled) {
            release()
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || audioSessionId <= 0) {
            isActive = false
            return false
        }
        if (processor != null && attachedSessionId == audioSessionId) {
            runCatching {
                (processor as? DynamicsProcessing)?.enabled = true
                isActive = true
            }
            return isActive
        }
        release()
        return runCatching {
            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                false, 0, // preEq
                true, 1,  // 1-band MBC (multi-band compressor)
                false, 0, // postEq
                true      // peak limiter
            ).build()

            val dp = DynamicsProcessing(0, audioSessionId, cfg)
            // Gentle dialogue-preserving DRC curve
            val mbcBand = DynamicsProcessing.MbcBand(
                true,
                20000f,  // full spectrum cutoff
                12f,     // attackTime ms (catch explosions fast)
                220f,    // releaseTime ms (smooth recovery without pumping)
                4.2f,    // compression ratio 4.2:1
                -26f,    // threshold dB
                6f,      // kneeWidth dB
                -68f,    // noiseGateThreshold dB (don't boost background hiss)
                1.0f,    // expanderRatio
                0f,      // preGain dB
                4.5f     // postGain dB (lift quiet whispers)
            )
            dp.setMbcBandAllChannelsTo(0, mbcBand)

            // Brickwall safety limiter so sudden explosions stay gentle at night
            val limiter = DynamicsProcessing.Limiter(
                true,   // inUse
                true,   // enabled
                0,      // linkGroup
                4f,     // attackTime ms
                120f,   // releaseTime ms
                10f,    // ratio 10:1
                -3.5f,  // threshold dB
                0f      // postGain dB
            )
            dp.setLimiterAllChannelsTo(limiter)
            dp.enabled = true

            processor = dp
            attachedSessionId = audioSessionId
            isActive = true
            Log.i(TAG, "Night Mode DRC active on session=$audioSessionId")
            true
        }.getOrElse { t ->
            Log.w(TAG, "DynamicsProcessing unavailable on this TV HAL: ${t.message}")
            release()
            false
        }
    }

    fun release() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val dp = processor as? DynamicsProcessing
                dp?.enabled = false
                dp?.release()
            }
        }
        processor = null
        attachedSessionId = 0
        isActive = false
    }
}
