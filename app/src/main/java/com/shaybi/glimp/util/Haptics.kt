package com.shaybi.glimp.util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View

object Haptics {
    enum class Kind { Light, Medium, Heavy }

    fun perform(view: View, kind: Kind = Kind.Light) {
        val constant = when (kind) {
            Kind.Light -> HapticFeedbackConstants.KEYBOARD_TAP
            Kind.Medium -> HapticFeedbackConstants.CONFIRM
            Kind.Heavy -> HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(constant)
        vibrate(view.context, kind)
    }

    fun vibrate(context: Context, kind: Kind = Kind.Light) {
        val vibrator = vibrator(context) ?: return
        if (!vibrator.hasVibrator()) return
        val duration = when (kind) {
            Kind.Light -> 20L
            Kind.Medium -> 40L
            Kind.Heavy -> 80L
        }
        val amplitude = when (kind) {
            Kind.Light -> 80
            Kind.Medium -> 140
            Kind.Heavy -> VibrationEffect.DEFAULT_AMPLITUDE
        }
        vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude))
    }

    private fun vibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }
}
