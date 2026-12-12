package com.shaybi.glimp.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class VideoOverlayManager(
    private val context: Context,
    private val audioTap: OverlayAudioTap
) {
    enum class VideoState { Idle, Loading, Ready, Playing, Paused, Stopped, Error }

    interface Listener {
        fun onReadyToShow()
        fun onPrepared()
        fun onError(message: String?)
        fun onDefinitiveLoss(targetId: String?)
    }

    var listener: Listener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = AtomicReference(VideoState.Idle)
    private val startGeneration = AtomicInteger(0)
    private var exoPlayer: ExoPlayer? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var videoTextureId: Int = 0
    private var textureInitialized = false
    private val frameAvailable = AtomicBoolean(false)
    private val textureTransform = FloatArray(16)
    @Volatile private var signaledReady = false
    @Volatile private var hasDetectedTarget = false
    private var isPausedByUser = false
    private var lastKnownConfig: VideoOverlayConfig? = null
    private var loseJob: Runnable? = null
    private var firstFrameTimeout: Runnable? = null
    private var retriedRemoteAfterCacheFailure = false
    private var playbackUsedRemoteUrl = false

    var activeTargetId: String? = null
        private set

    val hasSignaledReady: Boolean
        get() = signaledReady

    val hasVideoContent: Boolean
        get() {
            val s = state.get()
            return s == VideoState.Playing ||
                s == VideoState.Ready ||
                s == VideoState.Loading ||
                s == VideoState.Paused
        }

    fun initGl() {
        if (textureInitialized) return
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        videoTextureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(videoTextureId).also {
            it.setOnFrameAvailableListener { frameAvailable.set(true) }
        }
        surface = Surface(surfaceTexture)
        textureInitialized = true
        mainHandler.post { exoPlayer?.setVideoSurface(surface) }
    }

    fun startVideo(config: VideoOverlayConfig, targetId: String, forceRemote: Boolean = false) {
        lastKnownConfig = config
        if (!forceRemote && activeTargetId == targetId && exoPlayer != null) {
            val s = state.get()
            if (s == VideoState.Playing || s == VideoState.Loading || s == VideoState.Ready) {
                if (hasDetectedTarget && s != VideoState.Playing) play()
                return
            }
            if (s == VideoState.Stopped || s == VideoState.Paused) {
                play()
                return
            }
        }

        val generation = startGeneration.incrementAndGet()
        activeTargetId = targetId
        signaledReady = false
        if (!forceRemote) retriedRemoteAfterCacheFailure = false
        state.set(VideoState.Loading)
        Log.d(TAG, "startVideo id=${targetId.takeLast(12)} gen=$generation detected=$hasDetectedTarget remote=$forceRemote")

        mainHandler.post {
            if (generation != startGeneration.get() || activeTargetId != targetId) return@post
            val player = exoPlayer ?: buildPlayer().also { exoPlayer = it }
            val local = if (forceRemote) null else config.resolvedPlaybackFile(context)
            val playback = local?.toURI()?.toString() ?: config.url
            playbackUsedRemoteUrl = local == null
            player.stop()
            player.clearMediaItems()
            player.repeatMode = if (config.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            player.volume = if (config.muted) 0f else 1f
            player.setMediaItem(MediaItem.fromUri(playback))
            val shouldPlay = hasDetectedTarget || config.autoPlay
            player.playWhenReady = shouldPlay
            player.prepare()
            if (shouldPlay) {
                player.play()
                state.set(VideoState.Playing)
                scheduleFirstFrameTimeout(generation)
            }
            if (playbackUsedRemoteUrl) {
                VideoCacheManager.get(context).scheduleCache(config.url, config.cacheKey)
            }
            listener?.onPrepared()
        }
    }

    fun onTargetDetected() {
        hasDetectedTarget = true
        loseJob?.let { mainHandler.removeCallbacks(it) }
        play()
        if (signaledReady) {
            mainHandler.post { listener?.onReadyToShow() }
        }
    }

    fun onTargetLost() {
        if (isPausedByUser) return
        val hadTarget = hasDetectedTarget || hasVideoContent || state.get() == VideoState.Loading
        if (!hadTarget) return
        hasDetectedTarget = false
        if (state.get() == VideoState.Playing) {
            pause()
            val lostId = activeTargetId
            val job = Runnable {
                if (state.get() == VideoState.Paused && !hasDetectedTarget) {
                    stopVideo(immediate = false)
                    listener?.onDefinitiveLoss(lostId)
                }
            }
            loseJob = job
            mainHandler.postDelayed(job, TARGET_LOST_TIMEOUT_MS)
        } else {
            listener?.onDefinitiveLoss(activeTargetId)
        }
    }

    fun play() {
        if (isPausedByUser) return
        val generation = startGeneration.get()
        mainHandler.post {
            val player = exoPlayer ?: return@post
            if (player.playbackState == Player.STATE_IDLE) return@post
            player.playWhenReady = true
            player.play()
            if (player.playbackState == Player.STATE_READY) {
                state.set(VideoState.Playing)
            }
            if (player.currentPosition > 50L && !signaledReady) {
                signalReady()
            } else {
                scheduleFirstFrameTimeout(generation)
            }
            Log.d(TAG, "play() state=${player.playbackState} playWhenReady=${player.playWhenReady}")
        }
    }

    fun pause() {
        state.set(VideoState.Paused)
        mainHandler.post {
            exoPlayer?.playWhenReady = false
            exoPlayer?.pause()
        }
    }

    fun stopVideo(immediate: Boolean) {
        loseJob?.let { mainHandler.removeCallbacks(it) }
        cancelFirstFrameTimeout()
        val stoppingId = activeTargetId
        if (immediate) {
            startGeneration.incrementAndGet()
        }
        mainHandler.post {
            if (immediate && activeTargetId != stoppingId) return@post
            exoPlayer?.pause()
            if (immediate) {
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
                if (activeTargetId == stoppingId) {
                    activeTargetId = null
                    lastKnownConfig = null
                }
                state.set(VideoState.Idle)
            } else {
                state.set(VideoState.Stopped)
            }
        }
        signaledReady = false
        hasDetectedTarget = false
    }

    fun updateTexture(): Int {
        if (!textureInitialized) initGl()
        if (frameAvailable.compareAndSet(true, false)) {
            try {
                surfaceTexture?.updateTexImage()
                surfaceTexture?.getTransformMatrix(textureTransform)
                if (!signaledReady) {
                    signalReady()
                }
            } catch (e: Exception) {
                Log.e(TAG, "updateTexImage failed", e)
            }
        }
        val s = state.get()
        return if (signaledReady ||
            s == VideoState.Ready ||
            s == VideoState.Playing ||
            s == VideoState.Paused ||
            s == VideoState.Loading
        ) {
            videoTextureId
        } else {
            0
        }
    }

    fun textureTransformMatrix(): FloatArray = textureTransform

    fun isLoading(): Boolean {
        val s = state.get()
        return s == VideoState.Loading || s == VideoState.Ready
    }

    fun deinit() {
        startGeneration.incrementAndGet()
        cancelFirstFrameTimeout()
        mainHandler.post {
            try {
                exoPlayer?.release()
            } catch (_: Exception) {
            }
            exoPlayer = null
        }
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        videoTextureId = 0
        textureInitialized = false
        state.set(VideoState.Idle)
    }

    private fun signalReady() {
        if (signaledReady) return
        signaledReady = true
        cancelFirstFrameTimeout()
        mainHandler.post { listener?.onReadyToShow() }
    }

    private fun scheduleFirstFrameTimeout(generation: Int) {
        cancelFirstFrameTimeout()
        if (signaledReady) return
        val task = Runnable {
            if (generation != startGeneration.get() || signaledReady) return@Runnable
            val s = state.get()
            if (s == VideoState.Playing || s == VideoState.Ready) {
                signalReady()
            }
        }
        firstFrameTimeout = task
        mainHandler.postDelayed(task, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun cancelFirstFrameTimeout() {
        firstFrameTimeout?.let { mainHandler.removeCallbacks(it) }
        firstFrameTimeout = null
    }

    private fun retryRemoteAfterCacheFailure() {
        val config = lastKnownConfig ?: return
        val targetId = activeTargetId ?: return
        if (playbackUsedRemoteUrl || retriedRemoteAfterCacheFailure) return
        retriedRemoteAfterCacheFailure = true
        VideoCacheManager.get(context).remove(config.cacheKey)
        Log.w(TAG, "cache playback failed; retrying remote")
        startVideo(config, targetId, forceRemote = true)
    }

    private fun buildPlayer(): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500, 5000, 500, 1000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(audioTap))
                    .build()
            }
        }
        return ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setRenderersFactory(renderersFactory)
            .build()
            .apply {
                val player = this
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                if (hasDetectedTarget && !isPausedByUser) {
                                    player.playWhenReady = true
                                    player.play()
                                    state.set(VideoState.Playing)
                                    scheduleFirstFrameTimeout(startGeneration.get())
                                    Log.d(TAG, "STATE_READY → playing")
                                } else if (state.get() == VideoState.Loading) {
                                    state.set(VideoState.Ready)
                                    Log.d(TAG, "STATE_READY waiting for tracking")
                                }
                            }
                            Player.STATE_ENDED -> {
                                if (player.repeatMode != Player.REPEAT_MODE_OFF) {
                                    player.seekTo(0)
                                    player.play()
                                }
                            }
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            surfaceTexture?.setDefaultBufferSize(videoSize.width, videoSize.height)
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        Log.e(TAG, "player error", error)
                        if (!playbackUsedRemoteUrl && !retriedRemoteAfterCacheFailure) {
                            retryRemoteAfterCacheFailure()
                            return
                        }
                        state.set(VideoState.Error)
                        listener?.onError(error.localizedMessage)
                    }
                })
                setVideoSurface(surface)
            }
    }

    companion object {
        private const val TAG = "VideoOverlay"
        private const val TARGET_LOST_TIMEOUT_MS = 2000L
        private const val FIRST_FRAME_TIMEOUT_MS = 500L
    }
}
