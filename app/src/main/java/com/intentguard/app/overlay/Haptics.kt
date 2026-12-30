package com.intentguard.app.overlay

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 克制的 Apple 线性马达触感反馈工具。
 */
object Haptics {
    @Volatile
    var enabled: Boolean = true

    private fun vibrator(context: Context): Vibrator? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun tick(context: Context) {
        if (!enabled) return
        val v = vibrator(context) ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            } else {
                v.vibrate(VibrationEffect.createOneShot(10L, 60))
            }
        } catch (_: Throwable) {
        }
    }

    fun softBlock(context: Context) {
        if (!enabled) return
        val v = vibrator(context) ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                v.vibrate(VibrationEffect.createOneShot(18L, 110))
            }
        } catch (_: Throwable) {
        }
    }

    fun unveilSuccess(context: Context) {
        if (!enabled) return
        val v = vibrator(context) ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK))
            } else {
                v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 14, 42, 22), -1))
            }
        } catch (_: Throwable) {
        }
    }

    fun toggle(context: Context) = tick(context)
}
