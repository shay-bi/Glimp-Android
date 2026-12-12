package com.shaybi.glimp.ar

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ARCore Shared Camera: the app opens the camera so torch and AF regions can be
 * set on the repeating CaptureRequest. [CameraManager.setTorchMode] cannot run
 * while ARCore holds the camera.
 *
 * Camera is opened only after the GL camera texture exists, and ARCore is resumed
 * only after the capture session is active — never wrap after a normal resume.
 */
class ArCameraControls(private val activity: Activity) {
    private val cameraManager by lazy {
        activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }
    private var session: Session? = null
    private var sharedCamera: SharedCamera? = null
    private var cameraId: String? = null
    private var cameraTextureId = -1
    private var captureSession: CameraCaptureSession? = null
    private var cameraDevice: CameraDevice? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var characteristics: CameraCharacteristics? = null
    private val lock = Any()
    private val desiredTorch = AtomicBoolean(false)
    private val opening = AtomicBoolean(false)
    private val arcoreResumed = AtomicBoolean(false)

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    var usingSharedCamera = false
        private set

    var onOpenFailed: (() -> Unit)? = null

    val isArcoreResumed: Boolean
        get() = arcoreResumed.get()

    fun createSession(): Session {
        return try {
            val created = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
            session = created
            usingSharedCamera = true
            startBackgroundThread()
            sharedCamera = created.sharedCamera
            cameraId = created.cameraConfig.cameraId
            characteristics = cameraManager.getCameraCharacteristics(cameraId!!)
            Log.d(TAG, "Shared camera session created cameraId=$cameraId")
            created
        } catch (e: Exception) {
            Log.w(TAG, "Shared camera unavailable; flash disabled", e)
            fallbackSession()
        }
    }

    fun fallbackSession(): Session {
        usingSharedCamera = false
        arcoreResumed.set(false)
        releaseCaptureLocked()
        return Session(activity).also { session = it }
    }

    fun startSharedCapture(arSession: Session, textureId: Int) {
        if (!usingSharedCamera || textureId <= 0) return
        session = arSession
        cameraTextureId = textureId
        synchronized(lock) {
            if (cameraDevice != null && captureSession != null && previewBuilder != null) {
                applyRepeating { applyTorchKeys(it, desiredTorch.get()) }
                resumeArCoreLocked()
                return
            }
        }
        if (!opening.compareAndSet(false, true)) return
        val handler = backgroundHandler
        if (handler == null) {
            opening.set(false)
            return
        }
        handler.post { openCamera() }
    }

    fun onArPaused(arSession: Session) {
        arcoreResumed.set(false)
        desiredTorch.set(false)
        try {
            arSession.pause()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            try {
                captureSession?.stopRepeating()
            } catch (_: Exception) {
            }
        }
    }

    fun hasFlash(): Boolean {
        return characteristics?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    }

    fun isTorchReady(): Boolean {
        synchronized(lock) {
            return usingSharedCamera && captureSession != null && previewBuilder != null
        }
    }

    fun setTorch(on: Boolean): Boolean {
        desiredTorch.set(on)
        return applyRepeating { applyTorchKeys(it, on) }
    }

    fun setFocusNormalized(nx: Float, ny: Float): Boolean {
        val chars = characteristics ?: return false
        val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return false
        val x = nx.coerceIn(0f, 1f)
        val y = ny.coerceIn(0f, 1f)
        val regionW = (array.width() / 8).coerceAtLeast(1)
        val regionH = (array.height() / 8).coerceAtLeast(1)
        val cx = (x * array.width()).toInt()
        val cy = (y * array.height()).toInt()
        val rect = Rect(
            (cx - regionW / 2).coerceIn(0, array.width() - 1),
            (cy - regionH / 2).coerceIn(0, array.height() - 1),
            (cx + regionW / 2).coerceIn(1, array.width()),
            (cy + regionH / 2).coerceIn(1, array.height())
        )
        val metering = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
        return applyRepeating { builder ->
            applyTorchKeys(builder, desiredTorch.get())
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
        }
    }

    fun restoreCenterFocus() {
        setFocusNormalized(0.5f, 0.5f)
    }

    fun close() {
        desiredTorch.set(false)
        arcoreResumed.set(false)
        opening.set(false)
        synchronized(lock) {
            releaseCaptureLocked()
            session = null
        }
        usingSharedCamera = false
        stopBackgroundThread()
    }

    private fun openCamera() {
        val arSession = session
        val id = cameraId
        val shared = sharedCamera
        val handler = backgroundHandler
        if (arSession == null || id == null || shared == null || handler == null) {
            opening.set(false)
            return
        }
        try {
            if (cameraTextureId > 0) {
                arSession.setCameraTextureName(cameraTextureId)
            }
            val wrapped = shared.createARDeviceStateCallback(deviceCallback, handler)
            cameraManager.openCamera(id, wrapped, handler)
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed", e)
            opening.set(false)
            activity.runOnUiThread { onOpenFailed?.invoke() }
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            Log.d(TAG, "camera opened ${device.id}")
            synchronized(lock) { cameraDevice = device }
            opening.set(false)
            createPreviewSession()
        }

        override fun onDisconnected(device: CameraDevice) {
            Log.w(TAG, "camera disconnected")
            device.close()
            synchronized(lock) {
                if (cameraDevice === device) cameraDevice = null
            }
            opening.set(false)
            arcoreResumed.set(false)
        }

        override fun onError(device: CameraDevice, error: Int) {
            Log.e(TAG, "camera error $error")
            device.close()
            synchronized(lock) {
                if (cameraDevice === device) cameraDevice = null
            }
            opening.set(false)
            arcoreResumed.set(false)
            activity.runOnUiThread { onOpenFailed?.invoke() }
        }

        override fun onClosed(device: CameraDevice) {
            synchronized(lock) {
                if (cameraDevice === device) cameraDevice = null
            }
            opening.set(false)
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            Log.d(TAG, "capture session configured")
            synchronized(lock) { captureSession = session }
            applyRepeating { applyTorchKeys(it, desiredTorch.get()) }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            Log.e(TAG, "capture session configure failed")
            opening.set(false)
            activity.runOnUiThread { onOpenFailed?.invoke() }
        }

        override fun onActive(session: CameraCaptureSession) {
            Log.d(TAG, "capture session active")
            synchronized(lock) { resumeArCoreLocked() }
        }
    }

    private fun createPreviewSession() {
        val arSession = session ?: return
        val shared = sharedCamera ?: return
        val device: CameraDevice
        val handler = backgroundHandler ?: return
        synchronized(lock) {
            device = cameraDevice ?: return
        }
        try {
            if (cameraTextureId > 0) {
                arSession.setCameraTextureName(cameraTextureId)
            }
            val surfaces = ArrayList<Surface>(shared.arCoreSurfaces)
            if (surfaces.isEmpty()) {
                Log.w(TAG, "ARCore surfaces empty; retrying")
                handler.postDelayed({ createPreviewSession() }, 80)
                return
            }
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            for (surface in surfaces) {
                builder.addTarget(surface)
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            applyTorchKeys(builder, desiredTorch.get())
            synchronized(lock) { previewBuilder = builder }
            val wrapped = shared.createARSessionStateCallback(sessionCallback, handler)
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, wrapped, handler)
        } catch (e: Exception) {
            Log.e(TAG, "createPreviewSession failed", e)
            activity.runOnUiThread { onOpenFailed?.invoke() }
        }
    }

    private fun resumeArCoreLocked() {
        val arSession = session ?: return
        if (arcoreResumed.get()) return
        try {
            arSession.resume()
            arcoreResumed.set(true)
            val handler = backgroundHandler
            if (handler != null) {
                sharedCamera?.setCaptureCallback(dummyCaptureCallback, handler)
            }
            Log.d(TAG, "ARCore resumed with shared camera")
        } catch (e: Exception) {
            Log.e(TAG, "ARCore resume failed", e)
            arcoreResumed.set(false)
            activity.runOnUiThread { onOpenFailed?.invoke() }
        }
    }

    private val dummyCaptureCallback = object : CameraCaptureSession.CaptureCallback() {}

    private fun applyTorchKeys(builder: CaptureRequest.Builder, on: Boolean) {
        if (on) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        } else {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }
    }

    private fun applyRepeating(mutate: (CaptureRequest.Builder) -> Unit): Boolean {
        val capSession: CameraCaptureSession
        val builder: CaptureRequest.Builder
        synchronized(lock) {
            capSession = captureSession ?: return false
            builder = previewBuilder ?: return false
            mutate(builder)
        }
        return try {
            capSession.setRepeatingRequest(builder.build(), dummyCaptureCallback, backgroundHandler)
            true
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest failed", e)
            false
        }
    }

    private fun releaseCaptureLocked() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        previewBuilder = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        sharedCamera = null
        cameraId = null
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("glimp-shared-camera").also {
            it.start()
            backgroundHandler = Handler(it.looper)
        }
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(500)
        } catch (_: Exception) {
        }
        backgroundThread = null
        backgroundHandler = null
    }

    companion object {
        private const val TAG = "ArCameraControls"
    }
}
