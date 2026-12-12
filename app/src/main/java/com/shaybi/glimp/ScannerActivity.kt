package com.shaybi.glimp

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AnimationUtils
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.updatePadding
import com.google.ar.core.ArCoreApk
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.UnavailableException
import com.shaybi.glimp.ar.ArCameraControls
import com.shaybi.glimp.ar.BackgroundRenderer
import com.shaybi.glimp.ar.DisplayRotationHelper
import com.shaybi.glimp.ar.FocusRingView
import com.shaybi.glimp.ar.PageTracker
import com.shaybi.glimp.ar.PageTrackerListener
import com.shaybi.glimp.ar.SpinnerQuadRenderer
import com.shaybi.glimp.ar.VideoQuadRenderer
import com.shaybi.glimp.match.MatchResult
import com.shaybi.glimp.match.ScanController
import com.shaybi.glimp.match.ScanControllerListener
import com.shaybi.glimp.match.ScanStatus
import com.shaybi.glimp.notifications.GlimpAppForeground
import com.shaybi.glimp.util.Haptics
import com.shaybi.glimp.video.OverlayAudioTap
import com.shaybi.glimp.video.RecordingPreferences
import com.shaybi.glimp.video.VideoCacheManager
import com.shaybi.glimp.video.VideoOverlayConfig
import com.shaybi.glimp.video.VideoOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10

class ScannerActivity : AppCompatActivity(), GLSurfaceView.Renderer,
    ScanControllerListener, PageTrackerListener, VideoOverlayManager.Listener {

    private val activityScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var glView: GLSurfaceView
    private lateinit var displayHelper: DisplayRotationHelper
    private lateinit var scanController: ScanController
    private val pageTracker = PageTracker()
    private val backgroundRenderer = BackgroundRenderer()
    private val videoQuadRenderer = VideoQuadRenderer()
    private val spinnerQuadRenderer = SpinnerQuadRenderer()
    private val audioTap = OverlayAudioTap()
    private val cameraControls = ArCameraControls(this)
    private lateinit var videoOverlay: VideoOverlayManager
    private lateinit var recorder: ARRecorder
    private lateinit var focusRing: FocusRingView
    private lateinit var gestureLayer: View

    private var session: Session? = null
    private var imageDatabase: AugmentedImageDatabase? = null
    private var installRequested = false
    private var sessionConfigured = false
    @Volatile private var reconfigureRequested = false

    private var width = 0
    private var height = 0
    private var surfaceChanged = false
    private var eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY
    private var eglContext = android.opengl.EGL14.EGL_NO_CONTEXT
    private var eglConfig: android.opengl.EGLConfig? = null
    private var fboId = 0
    private var fboTextureId = 0
    private var depthBufferId = 0

    private val viewMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)

    private lateinit var arUiRoot: View
    private lateinit var topBar: View
    private lateinit var btnRecord: ImageButton
    private lateinit var btnAudio: ImageButton
    private lateinit var btnFlash: ImageButton
    private lateinit var shopContainer: View
    private lateinit var zoomHud: TextView
    private lateinit var videoErrorBanner: TextView
    private var progressIndicator: RelativeLayout? = null
    private var recordWarmupAnimator: ObjectAnimator? = null
    private var shopShimmerAnimator: ObjectAnimator? = null
    private var hideErrorRunnable: Runnable? = null
    private var restoreFocusRunnable: Runnable? = null

    private var isRecording = false
    private var isAudioOn = true
    private var isFlashOn = false
    private var currentZoom = 1f
    private var zoomAtPinchStart = 1f
    private var pinchAccum = 1f
    private var lastZoomHapticStop: Float? = null
    private var ignorePinch = false
    private var inAppBrowserOpen = false
    private var holdOverlayForInfo = false
    private var lastVibratedTarget: String? = null
    private var lastVibrationTime = 0L
    private var lockOnTimeout: Runnable? = null
    private val latestVideoUrls = mutableMapOf<String, Pair<String, Long>>()
    private var sensorOrientation = 90
    private var permissionsRequested = false
    private var infoPopupScheduled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.black)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        displayHelper = DisplayRotationHelper(this)
        scanController = ScanController(scope = activityScope)
        scanController.listener = this
        pageTracker.listener = this
        videoOverlay = VideoOverlayManager(this, audioTap)
        videoOverlay.listener = this
        recorder = ARRecorder(this, audioTap)

        glView = GLSurfaceView(this)
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(createRecordableConfigChooser())
        glView.setRenderer(this)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        addContentView(glView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        gestureLayer = View(this)
        addContentView(gestureLayer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setupGestures()

        val overlay = View.inflate(this, R.layout.ar_overlay, null)
        addContentView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setupUi(overlay)

        focusRing = FocusRingView(this)
        addContentView(
            focusRing,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        progressIndicator = View.inflate(this, R.layout.progress_indicator, null) as RelativeLayout
        addContentView(progressIndicator, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setupRecorderCallbacks()
    }

    private fun setupUi(overlay: View) {
        arUiRoot = overlay.findViewById(R.id.ar_ui_root)
        topBar = overlay.findViewById(R.id.top_bar)
        btnRecord = overlay.findViewById(R.id.btn_record)
        btnAudio = overlay.findViewById(R.id.btn_audio)
        btnFlash = overlay.findViewById(R.id.btn_flash)
        shopContainer = overlay.findViewById(R.id.shop_container)
        zoomHud = overlay.findViewById(R.id.zoom_hud)
        videoErrorBanner = overlay.findViewById(R.id.video_error_banner)
        val shopShimmer = overlay.findViewById<View>(R.id.shop_shimmer)

        ViewCompat.setOnApplyWindowInsetsListener(topBar) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val density = resources.displayMetrics.density
            view.updatePadding(
                top = systemBars.top + (20 * density).toInt(),
                left = systemBars.left + (16 * density).toInt(),
                right = systemBars.right + (16 * density).toInt(),
                bottom = 0
            )
            insets
        }
        ViewCompat.requestApplyInsets(overlay)

        btnRecord.setOnClickListener {
            Haptics.perform(btnRecord, if (isRecording) Haptics.Kind.Medium else Haptics.Kind.Heavy)
            if (isRecording) stopRecording() else startRecording()
        }
        val btnShop = overlay.findViewById<Button>(R.id.btn_shop)
        shopContainer.setOnClickListener {
            Haptics.perform(shopContainer, Haptics.Kind.Medium)
            openInAppBrowser(getString(R.string.shop_url))
        }
        shopContainer.startAnimation(AnimationUtils.loadAnimation(this, R.anim.breathing))
        val gradient = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFF97316.toInt(), 0xFFFACC15.toInt(), 0xFFEC4899.toInt(), 0xFF0EA5E9.toInt())
        )
        gradient.cornerRadius = 20f * resources.displayMetrics.density
        shopContainer.background = gradient
        shopContainer.clipToOutline = true
        btnShop.background = null
        (shopContainer as FrameLayout).clipChildren = true
        shopShimmer.doOnLayout { view ->
            shopShimmerAnimator?.cancel()
            shopShimmerAnimator = ObjectAnimator.ofFloat(
                view, View.TRANSLATION_X, -view.width * 1.5f, view.width * 1.5f
            ).apply {
                duration = 3500
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }

        isAudioOn = RecordingPreferences.isMicrophoneEnabled(this)
        btnAudio.setImageResource(if (isAudioOn) R.drawable.ic_audio_on else R.drawable.ic_audio_off)
        btnAudio.setOnClickListener {
            isAudioOn = !isAudioOn
            RecordingPreferences.setMicrophoneEnabled(this, isAudioOn)
            Haptics.perform(btnAudio, Haptics.Kind.Light)
            btnAudio.setImageResource(if (isAudioOn) R.drawable.ic_audio_on else R.drawable.ic_audio_off)
        }
        btnFlash.setOnClickListener { toggleFlash() }
        val btnInfo = overlay.findViewById<ImageButton>(R.id.btn_info)
        btnInfo.setOnClickListener {
            Haptics.perform(it, Haptics.Kind.Light)
            showInfoDialog()
        }
        sizeControlButtons(btnAudio, btnFlash, btnInfo)
    }

    override fun onStart() {
        super.onStart()
        GlimpAppForeground.onActivityStarted()
    }

    override fun onStop() {
        GlimpAppForeground.onActivityStopped()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (inAppBrowserOpen) {
            inAppBrowserOpen = false
            if (progressIndicator?.visibility == View.GONE) arUiRoot.visibility = View.VISIBLE
        }
        makeFullScreen()
        displayHelper.onResume()
        if (!permissionsGranted()) {
            if (!permissionsRequested) {
                ActivityCompat.requestPermissions(this, requiredPermissions(), 0)
                permissionsRequested = true
            }
            return
        }
        if (!createSessionIfNeeded()) return
        try {
            configureSession()
        } catch (e: Exception) {
            presentError(e.localizedMessage ?: "Failed to start AR")
            session = null
            return
        }
        cameraControls.onOpenFailed = {
            Log.w(TAG, "Shared camera open failed; falling back")
            try {
                session?.close()
            } catch (_: Exception) {
            }
            session = cameraControls.fallbackSession()
            try {
                configureSession()
                session?.resume()
            } catch (e: Exception) {
                presentError(e.localizedMessage ?: "Failed to start AR")
            }
        }
        glView.onResume()
        if (cameraControls.usingSharedCamera) {
            if (backgroundRenderer.textureId > 0) {
                session?.let { cameraControls.startSharedCapture(it, backgroundRenderer.textureId) }
            }
        } else {
            try {
                session?.resume()
            } catch (e: CameraNotAvailableException) {
                presentError("Camera not available")
                session = null
                return
            } catch (e: Exception) {
                presentError(e.localizedMessage ?: "Failed to start AR")
                session = null
                return
            }
        }
        scanController.start()
        if (!hasShownInfoPopup() && !infoPopupScheduled) {
            infoPopupScheduled = true
            holdOverlayForInfo = true
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) showInfoDialog(markAsShown = true)
            }, 1000)
        }
    }

    override fun onPause() {
        if (isFlashOn) setTorch(false)
        if (isRecording) stopRecording()
        scanController.stop()
        videoOverlay.pause()
        displayHelper.onPause()
        glView.onPause()
        val arSession = session
        if (arSession != null) {
            if (cameraControls.usingSharedCamera) {
                cameraControls.onArPaused(arSession)
            } else {
                arSession.pause()
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        lockOnTimeout?.let { mainHandler.removeCallbacks(it) }
        restoreFocusRunnable?.let { mainHandler.removeCallbacks(it) }
        hideErrorRunnable?.let { mainHandler.removeCallbacks(it) }
        shopShimmerAnimator?.cancel()
        recordWarmupAnimator?.cancel()
        videoOverlay.deinit()
        cameraControls.close()
        session?.close()
        session = null
        activityScope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults.any { it != PackageManager.PERMISSION_GRANTED }) {
            presentPermissionsDenied()
        }
    }

    private fun createSessionIfNeeded(): Boolean {
        if (session != null) return true
        return try {
            when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                    installRequested = true
                    return false
                }
                ArCoreApk.InstallStatus.INSTALLED -> {}
            }
            session = cameraControls.createSession()
            true
        } catch (e: UnavailableException) {
            presentArUnsupported()
            false
        } catch (e: Exception) {
            presentError(e.localizedMessage ?: "Failed to start AR")
            false
        }
    }

    private fun configureSession() {
        val arSession = session ?: return
        val config = Config(arSession).apply {
            focusMode = Config.FocusMode.AUTO
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            depthMode = Config.DepthMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
            instantPlacementMode = Config.InstantPlacementMode.DISABLED
            val database = imageDatabase ?: AugmentedImageDatabase(arSession).also { imageDatabase = it }
            augmentedImageDatabase = database
        }
        arSession.configure(config)
        sessionConfigured = true
        try {
            val cameraId = arSession.cameraConfig.cameraId
            val chars = (getSystemService(Context.CAMERA_SERVICE) as CameraManager)
                .getCameraCharacteristics(cameraId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        } catch (_: Exception) {
            sensorOrientation = 90
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        backgroundRenderer.createOnGlThread()
        videoQuadRenderer.createOnGlThread()
        spinnerQuadRenderer.createOnGlThread()
        videoOverlay.initGl()
        eglDisplay = android.opengl.EGL14.eglGetCurrentDisplay()
        eglContext = android.opengl.EGL14.eglGetCurrentContext()
        val configId = IntArray(1)
        if (android.opengl.EGL14.eglQueryContext(eglDisplay, eglContext, android.opengl.EGL14.EGL_CONFIG_ID, configId, 0)) {
            val attribs = intArrayOf(android.opengl.EGL14.EGL_CONFIG_ID, configId[0], android.opengl.EGL14.EGL_NONE)
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val num = IntArray(1)
            android.opengl.EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0)
            eglConfig = configs[0]
        }
        session?.let { cameraControls.startSharedCapture(it, backgroundRenderer.textureId) }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        surfaceChanged = true
        displayHelper.onSurfaceChanged(w, h)
        GLES30.glViewport(0, 0, w, h)
    }

    override fun onDrawFrame(gl: GL10?) {
        val arSession = session ?: return
        if (surfaceChanged) {
            surfaceChanged = false
            initFbo(width, height)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        if (cameraControls.usingSharedCamera && !cameraControls.isArcoreResumed) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        try {
            arSession.setCameraTextureName(backgroundRenderer.textureId)
            displayHelper.updateSessionIfNeeded(arSession)

            val frame: Frame
            synchronized(arSession) {
                if (reconfigureRequested) {
                    configureSession()
                    reconfigureRequested = false
                }
                frame = arSession.update()
            }
            val camera = frame.camera
            backgroundRenderer.draw(frame)

            if (camera.trackingState == TrackingState.TRACKING) {
                camera.getViewMatrix(viewMatrix, 0)
                camera.getProjectionMatrix(projectionMatrix, 0, 0.01f, 100f)
            }

            maybeScan(frame)
            pageTracker.update(arSession)

            val activeId = pageTracker.activeTargetId
            val tracked = if (activeId != null) pageTracker.trackedImage(arSession, activeId) else null
            val textureId = videoOverlay.updateTexture()
            val hasVideo = videoOverlay.hasVideoContent
            val videoReady = hasVideo && videoOverlay.hasSignaledReady && textureId != 0
            if (tracked != null && hasVideo && !videoReady) {
                spinnerQuadRenderer.draw(
                    viewMatrix,
                    projectionMatrix,
                    tracked.centerPose,
                    tracked.extentX,
                    tracked.extentZ
                )
            } else {
                spinnerQuadRenderer.resetSpin()
            }
            if (tracked != null && videoReady) {
                videoQuadRenderer.draw(
                    viewMatrix,
                    projectionMatrix,
                    tracked.centerPose,
                    tracked.extentX,
                    tracked.extentZ,
                    textureId,
                    videoOverlay.textureTransformMatrix()
                )
            }
        } catch (e: CameraNotAvailableException) {
            Log.e(TAG, "Camera not available", e)
        } catch (e: Exception) {
            Log.e(TAG, "draw frame failed", e)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fboId)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST)

        if (isRecording) {
            eglConfig?.let { recorder.recordFrame(eglDisplay, eglContext, it, fboId, width, height) }
        }

        if (progressIndicator?.visibility != View.GONE) {
            runOnUiThread {
                progressIndicator?.visibility = View.GONE
                if (!holdOverlayForInfo) arUiRoot.visibility = View.VISIBLE
            }
        }
    }

    private fun maybeScan(frame: Frame) {
        if (!scanController.isRunning || scanController.isRequestInFlight) return
        try {
            frame.acquireCameraImage().use { image ->
                val rotation = displayHelper.imageRotationDegrees(sensorOrientation)
                scanController.process(image, rotation, frame.camera)
            }
        } catch (_: NotYetAvailableException) {
        } catch (e: Exception) {
            Log.w(TAG, "acquireCameraImage failed", e)
        }
    }

    override fun onMatch(result: MatchResult) {
        runOnUiThread {
            latestVideoUrls[result.glimpTargetId] = result.videoUrl to System.currentTimeMillis()
            playVideo(result.glimpTargetId)
            pageTracker.prepare(result)
            scheduleLockOnTimeout(result.glimpTargetId)
        }
    }

    override fun onStatus(status: ScanStatus) {
    }

    override fun onReferenceImagesUpdated() {
        val database = imageDatabase ?: return
        activityScope.launch(Dispatchers.Default) {
            // addImage() computes FREAK descriptors and can take several seconds.
            // Do not hold the AR session lock — that stalls onDrawFrame and freezes video.
            val added = pageTracker.applyPendingImages(database)
            if (added) reconfigureRequested = true
        }
    }

    override fun onStartTracking(targetId: String) {
        lockOnTimeout?.let { mainHandler.removeCallbacks(it) }
        scanController.stop()
        vibrateIfNeeded(targetId)
        val needsPlayer = videoOverlay.activeTargetId != targetId || !videoOverlay.hasVideoContent
        if (needsPlayer && !playVideo(targetId)) {
            scanController.start()
            return
        }
        videoOverlay.onTargetDetected()
    }

    override fun onLoseTracking(targetId: String) {
        if (targetId != pageTracker.activeTargetId) return
        videoOverlay.onTargetLost()
    }

    override fun onCouldNotPrepare(targetId: String) {
        if (targetId != pageTracker.activeTargetId) return
        lockOnTimeout?.let { mainHandler.removeCallbacks(it) }
        videoOverlay.stopVideo(immediate = true)
        pageTracker.setActiveTarget(null)
        mainHandler.postDelayed({
            if (!isFinishing) scanController.start()
        }, 2000)
    }

    override fun onReadyToShow() {}

    override fun onPrepared() {}

    override fun onError(message: String?) {
        runOnUiThread { showVideoLoadError(message) }
    }

    override fun onDefinitiveLoss(targetId: String?) {
        if (session != null) scanController.start()
    }

    private fun playVideo(targetId: String): Boolean {
        val config = videoConfig(targetId) ?: return false
        pageTracker.setActiveTarget(targetId)
        videoOverlay.startVideo(config, targetId)
        return true
    }

    private fun videoConfig(targetId: String): VideoOverlayConfig? {
        val entry = latestVideoUrls[targetId] ?: return null
        val fresh = System.currentTimeMillis() - entry.second < VIDEO_URL_LIFETIME_MS
        if (!fresh && !VideoCacheManager.get(this).isCached(targetId)) {
            latestVideoUrls.remove(targetId)
            return null
        }
        return VideoOverlayConfig(url = entry.first, cacheKey = targetId, autoPlay = false)
    }

    private fun scheduleLockOnTimeout(targetId: String) {
        lockOnTimeout?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            if (!pageTracker.isTracking(targetId) && session != null) {
                scanController.start()
            }
        }
        lockOnTimeout = timeout
        mainHandler.postDelayed(timeout, LOCK_ON_TIMEOUT_MS)
    }

    private fun vibrateIfNeeded(targetId: String) {
        val now = System.currentTimeMillis()
        if (targetId == lastVibratedTarget || now - lastVibrationTime < 2000) return
        lastVibratedTarget = targetId
        lastVibrationTime = now
        Haptics.vibrate(this, Haptics.Kind.Heavy)
    }

    private fun startRecording() {
        if (width <= 0 || height <= 0) return
        if (!recorder.hasEnoughStorage()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.recording_error)
                .setMessage(R.string.recording_insufficient_storage)
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        startRecordWarmupPulse()
        RecordingService.start(this)
        val recordWidth = if (width % 2 == 0) width else width - 1
        val recordHeight = if (height % 2 == 0) height else height - 1
        if (!recorder.startRecording(recordWidth, recordHeight, isAudioOn)) {
            stopRecordWarmupPulse()
            RecordingService.stop(this)
        }
    }

    private fun stopRecording() {
        recorder.stopRecording()
    }

    private fun setupRecorderCallbacks() {
        recorder.onRecordingStarted = {
            isRecording = true
            stopRecordWarmupPulse()
            btnRecord.setImageResource(R.drawable.ic_record_recording_circle)
            btnRecord.setBackgroundResource(R.drawable.btn_record_background_recording)
            setRecordingChromeVisible(false)
        }
        recorder.onRecordingStopped = { file ->
            isRecording = false
            stopRecordWarmupPulse()
            btnRecord.setImageResource(R.drawable.ic_record_idle)
            btnRecord.setBackgroundResource(R.drawable.btn_record_background)
            setRecordingChromeVisible(true)
            RecordingService.stop(this)
            if (file != null) {
                startActivity(Intent(this, VideoPreviewActivity::class.java).apply {
                    putExtra(VideoPreviewActivity.EXTRA_VIDEO_PATH, file.absolutePath)
                })
            } else {
                Toast.makeText(this, "Recording failed or too short", Toast.LENGTH_SHORT).show()
            }
        }
        recorder.onError = { error ->
            isRecording = false
            stopRecordWarmupPulse()
            btnRecord.setImageResource(R.drawable.ic_record_idle)
            btnRecord.setBackgroundResource(R.drawable.btn_record_background)
            setRecordingChromeVisible(true)
            RecordingService.stop(this)
            Toast.makeText(this, "Recording error: $error", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setRecordingChromeVisible(visible: Boolean) {
        val alpha = if (visible) 1f else 0f
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        topBar.animate().alpha(alpha).setDuration(300).withEndAction {
            topBar.visibility = visibility
        }.start()
        shopContainer.animate().alpha(alpha).setDuration(300).withEndAction {
            shopContainer.visibility = visibility
        }.start()
    }

    private fun startRecordWarmupPulse() {
        stopRecordWarmupPulse()
        recordWarmupAnimator = ObjectAnimator.ofFloat(btnRecord, View.ALPHA, 0.5f, 0.8f).apply {
            duration = 800
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopRecordWarmupPulse() {
        recordWarmupAnimator?.cancel()
        recordWarmupAnimator = null
        btnRecord.alpha = 1f
    }

    private fun toggleFlash() {
        if (session == null) {
            Toast.makeText(this, "Please wait for AR to initialize before using flash.", Toast.LENGTH_SHORT).show()
            return
        }
        val next = !isFlashOn
        if (setTorch(next)) {
            isFlashOn = next
            Haptics.perform(btnFlash, Haptics.Kind.Light)
            btnFlash.setImageResource(if (isFlashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        } else if (!cameraControls.isTorchReady()) {
            Toast.makeText(this, "Please wait for AR to initialize before using flash.", Toast.LENGTH_SHORT).show()
        } else if (!cameraControls.hasFlash()) {
            Toast.makeText(this, "Flash not supported on this device.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Unable to control camera flash.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setTorch(on: Boolean): Boolean {
        val applied = cameraControls.setTorch(on)
        if (!on) isFlashOn = false
        return applied
    }

    private fun sizeControlButtons(vararg buttons: ImageButton) {
        val density = resources.displayMetrics.density
        val widthDp = resources.displayMetrics.widthPixels / density
        val size = (maxOf(widthDp * 0.097f, 48f) * density).toInt()
        val pad = (size * 0.14f).toInt()
        buttons.forEach { button ->
            button.layoutParams = button.layoutParams.apply {
                width = size
                height = size
            }
            button.scaleType = ImageView.ScaleType.FIT_CENTER
            button.setPadding(pad, pad, pad, pad)
        }
        shopContainer.layoutParams = shopContainer.layoutParams.apply { height = size }
    }

    private fun openInAppBrowser(url: String) {
        val uri = Uri.parse(url)
        if (uri.scheme.isNullOrEmpty()) {
            Toast.makeText(this, R.string.shop_open_error, Toast.LENGTH_SHORT).show()
            return
        }
        if (isRecording) stopRecording()
        arUiRoot.visibility = View.GONE
        inAppBrowserOpen = true
        try {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                .setUrlBarHidingEnabled(true)
                .build()
                .launchUrl(this, uri)
        } catch (e: Exception) {
            inAppBrowserOpen = false
            arUiRoot.visibility = View.VISIBLE
            Toast.makeText(this, R.string.shop_open_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showInfoDialog(markAsShown: Boolean = false) {
        if (supportFragmentManager.findFragmentByTag(INFO_POPUP_TAG) != null) return
        arUiRoot.visibility = View.GONE
        val dialog = InfoPopupDialogFragment()
        dialog.onOpenSite = {
            if (markAsShown) markInfoPopupShown()
            openInAppBrowser(getString(R.string.site_url))
        }
        dialog.onClosed = {
            if (markAsShown) markInfoPopupShown()
            holdOverlayForInfo = false
            if (!inAppBrowserOpen && progressIndicator?.visibility == View.GONE) {
                arUiRoot.visibility = View.VISIBLE
            }
        }
        dialog.show(supportFragmentManager, INFO_POPUP_TAG)
    }

    private fun hasShownInfoPopup(): Boolean {
        return getSharedPreferences(INFO_POPUP_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_HAS_SHOWN_INFO_POPUP, false)
    }

    private fun markInfoPopupShown() {
        getSharedPreferences(INFO_POPUP_PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_SHOWN_INFO_POPUP, true)
            .apply()
    }

    private fun presentError(message: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.error_dialog_title)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> finish() }
            .show()
    }

    private fun presentArUnsupported() {
        AlertDialog.Builder(this)
            .setTitle(R.string.ar_not_supported_title)
            .setMessage(R.string.ar_not_supported_message)
            .setPositiveButton(R.string.ok) { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun presentPermissionsDenied() {
        AlertDialog.Builder(this)
            .setTitle(R.string.permissions_required_title)
            .setMessage(R.string.permissions_required_message)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
                finish()
            }
            .setNegativeButton(R.string.ok) { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun showVideoLoadError(message: String?) {
        val text = if (message.isNullOrBlank()) {
            getString(R.string.video_load_failed)
        } else {
            getString(R.string.video_load_failed) + "\n" + message
        }
        videoErrorBanner.text = text
        videoErrorBanner.visibility = View.VISIBLE
        hideErrorRunnable?.let { mainHandler.removeCallbacks(it) }
        val hide = Runnable { videoErrorBanner.visibility = View.GONE }
        hideErrorRunnable = hide
        mainHandler.postDelayed(hide, 3500)
    }

    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                val loc = IntArray(2)
                gestureLayer.getLocationOnScreen(loc)
                val sx = loc[0] + detector.focusX
                val sy = loc[1] + detector.focusY
                if (ignorePinch || isOnControl(sx, sy)) {
                    ignorePinch = true
                    return false
                }
                zoomAtPinchStart = currentZoom
                pinchAccum = 1f
                showZoomHud()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchAccum *= detector.scaleFactor
                applyZoom(zoomAtPinchStart * pinchAccum, rubberBand = true)
                updateZoomHud()
                hapticIfCrossingZoomStop(currentZoom)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                applyZoom(currentZoom, rubberBand = false)
                if (currentZoom <= 1.05f) hideZoomHud()
                lastZoomHapticStop = null
                ignorePinch = false
            }
        })
        val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (isOnControl(e.rawX, e.rawY) || isRecording) return false
                onTapToFocus(e.rawX, e.rawY)
                return true
            }
        })
        gestureLayer.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && isOnControl(event.rawX, event.rawY)) {
                ignorePinch = true
                return@setOnTouchListener false
            }
            if (ignorePinch) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    ignorePinch = false
                }
                return@setOnTouchListener false
            }
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) tapDetector.onTouchEvent(event)
            true
        }
    }

    private fun isOnControl(x: Float, y: Float): Boolean {
        if (arUiRoot.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        fun hit(view: View): Boolean {
            if (view.visibility != View.VISIBLE || view.alpha < 0.01f) return false
            view.getLocationOnScreen(loc)
            return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
        }
        return hit(btnRecord) || hit(topBar) || hit(shopContainer) || hit(zoomHud)
    }

    private fun onTapToFocus(x: Float, y: Float) {
        Haptics.vibrate(this, Haptics.Kind.Light)
        focusRing.showAt(x, y)
        val viewW = gestureLayer.width.coerceAtLeast(1)
        val viewH = gestureLayer.height.coerceAtLeast(1)
        cameraControls.setFocusNormalized(x / viewW, y / viewH)
        restoreFocusRunnable?.let { mainHandler.removeCallbacks(it) }
        val restore = Runnable { cameraControls.restoreCenterFocus() }
        restoreFocusRunnable = restore
        mainHandler.postDelayed(restore, 3000)
    }

    private fun applyZoom(requested: Float, rubberBand: Boolean) {
        val factor = if (rubberBand) {
            when {
                requested < MIN_ZOOM -> maxOf(MIN_ZOOM - 0.15f, MIN_ZOOM - (MIN_ZOOM - requested) * 0.2f)
                requested > MAX_ZOOM -> minOf(MAX_ZOOM + 0.35f, MAX_ZOOM + (requested - MAX_ZOOM) * 0.2f)
                else -> requested
            }
        } else {
            requested.coerceIn(MIN_ZOOM, MAX_ZOOM)
        }
        currentZoom = factor
        glView.pivotX = glView.width / 2f
        glView.pivotY = glView.height / 2f
        glView.scaleX = factor
        glView.scaleY = factor
    }

    private fun showZoomHud() {
        zoomHud.visibility = View.VISIBLE
        zoomHud.animate().alpha(1f).setDuration(120).start()
        updateZoomHud()
    }

    private fun updateZoomHud() {
        val rounded = (currentZoom * 10f).toInt() / 10f
        zoomHud.text = if (kotlin.math.abs(rounded - rounded.toInt()) < 0.05f) {
            "  ${rounded.toInt()}×  "
        } else {
            "  ${"%.1f".format(rounded)}×  "
        }
    }

    private fun hideZoomHud() {
        zoomHud.animate().alpha(0f).setDuration(180).withEndAction {
            zoomHud.visibility = View.GONE
            zoomHud.alpha = 1f
        }.start()
    }

    private fun hapticIfCrossingZoomStop(zoom: Float) {
        val stops = floatArrayOf(1f, 2f)
        for (stop in stops) {
            if (kotlin.math.abs(zoom - stop) < 0.04f && lastZoomHapticStop != stop) {
                Haptics.vibrate(this, Haptics.Kind.Light)
                lastZoomHapticStop = stop
                return
            }
        }
        if (stops.all { kotlin.math.abs(zoom - it) >= 0.1f }) {
            lastZoomHapticStop = null
        }
    }

    private fun makeFullScreen() {
        glView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LOW_PROFILE or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            )
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun permissionsGranted(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun initFbo(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (fboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(fboTextureId), 0)
            GLES30.glDeleteRenderbuffers(1, intArrayOf(depthBufferId), 0)
        }
        val fbos = IntArray(1); GLES30.glGenFramebuffers(1, fbos, 0); fboId = fbos[0]
        val textures = IntArray(1); GLES30.glGenTextures(1, textures, 0); fboTextureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTextureId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        val depths = IntArray(1); GLES30.glGenRenderbuffers(1, depths, 0); depthBufferId = depths[0]
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depthBufferId)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTextureId, 0)
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, depthBufferId)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun createRecordableConfigChooser(): GLSurfaceView.EGLConfigChooser {
        return object : GLSurfaceView.EGLConfigChooser {
            override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
                val attribList = intArrayOf(
                    EGL10.EGL_RENDERABLE_TYPE, 0x0040,
                    EGL10.EGL_RED_SIZE, 8,
                    EGL10.EGL_GREEN_SIZE, 8,
                    EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_ALPHA_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, 24,
                    0x3142, android.opengl.EGL14.EGL_TRUE,
                    EGL10.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numConfigs = IntArray(1)
                if (!egl.eglChooseConfig(display, attribList, configs, 1, numConfigs) || configs[0] == null) {
                    val fallback = intArrayOf(
                        EGL10.EGL_RENDERABLE_TYPE, 0x0040,
                        EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8,
                        EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                        EGL10.EGL_DEPTH_SIZE, 24, EGL10.EGL_NONE
                    )
                    egl.eglChooseConfig(display, fallback, configs, 1, numConfigs)
                }
                return configs[0] ?: throw RuntimeException("Unable to choose EGL config")
            }
        }
    }

    companion object {
        private const val TAG = "ScannerActivity"
        private const val INFO_POPUP_TAG = "info_popup"
        private const val INFO_POPUP_PREFS = "glimp_info_popup"
        private const val KEY_HAS_SHOWN_INFO_POPUP = "HasShownInfoPopup"
        private const val VIDEO_URL_LIFETIME_MS = 14L * 60L * 1000L
        private const val LOCK_ON_TIMEOUT_MS = 4000L
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 5f
    }
}
