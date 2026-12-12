package com.shaybi.glimp.ar

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.DisplayManager.DisplayListener
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.google.ar.core.Session

class DisplayRotationHelper(context: Context) : DisplayListener {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val display: Display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
    private var viewportChanged = false
    private var viewportWidth = 0
    private var viewportHeight = 0

    val rotation: Int get() = display.rotation

    val rotationDegrees: Int
        get() = when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    fun onResume() {
        displayManager.registerDisplayListener(this, null)
    }

    fun onPause() {
        displayManager.unregisterDisplayListener(this)
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        viewportChanged = true
    }

    fun updateSessionIfNeeded(session: Session) {
        if (!viewportChanged) return
        session.setDisplayGeometry(display.rotation, viewportWidth, viewportHeight)
        viewportChanged = false
    }

    /**
     * Camera sensor is typically 90° from a portrait display for the back camera.
     * JPEG for `/match` must be upright as the user sees it.
     */
    fun imageRotationDegrees(sensorOrientation: Int): Int {
        return (sensorOrientation - rotationDegrees + 360) % 360
    }

    override fun onDisplayAdded(displayId: Int) {}
    override fun onDisplayRemoved(displayId: Int) {}
    override fun onDisplayChanged(displayId: Int) {
        viewportChanged = true
    }
}
