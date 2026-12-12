package com.shaybi.glimp.video

import android.content.Context

object RecordingPreferences {
    private const val PREFS = "glimp_recording"
    private const val KEY_MICROPHONE = "RecordingMicrophoneEnabled"

    fun isMicrophoneEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_MICROPHONE)) {
            prefs.edit().putBoolean(KEY_MICROPHONE, true).apply()
            return true
        }
        return prefs.getBoolean(KEY_MICROPHONE, true)
    }

    fun setMicrophoneEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MICROPHONE, enabled)
            .apply()
    }
}
