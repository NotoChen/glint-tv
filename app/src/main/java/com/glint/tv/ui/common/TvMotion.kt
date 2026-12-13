package com.glint.tv.ui.common

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Adaptive TV motion governor inspired by PandaTv's TvMotion.
 * Automatically simplifies heavy spring/overshoot animations on low-RAM or older Android TV boxes
 * so D-Pad focus scrolling remains instant and jank-free.
 */
object TvMotion {

    @Volatile
    private var constrainedCached: Boolean? = null

    fun isConstrainedDevice(context: Context): Boolean {
        constrainedCached?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val constrained = Build.VERSION.SDK_INT < 26 ||
            am?.isLowRamDevice == true ||
            (am != null && am.memoryClass <= 128)
        constrainedCached = constrained
        return constrained
    }

    fun richAnimationsEnabled(context: Context): Boolean {
        if (isConstrainedDevice(context)) return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled() else true
        }.getOrDefault(true)
    }
}
