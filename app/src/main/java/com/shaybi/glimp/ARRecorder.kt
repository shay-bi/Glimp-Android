package com.shaybi.glimp

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES30
import android.os.StatFs
import android.util.Log
import android.view.Surface
import com.shaybi.glimp.video.OverlayAudioTap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import android.opengl.EGLConfig as EGL14Config
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface

/**
 * Records the AR FBO plus overlay soundtrack (and optional microphone).
 * Video is H.264 from an encoder input Surface; audio is AAC from mixed PCM.
 *
 * Video and audio share one presentation timeline starting at 0. Using wall-clock
 * [System.nanoTime] for video and 0-based counters for audio makes ExoPlayer freeze
 * on the first video frame (it clocks off audio) while Gallery plays video with no sound.
 */
class ARRecorder(
    private val context: Context,
    private val audioTap: OverlayAudioTap
) {
    enum class State { IDLE, RECORDING, STOPPING }

    var onRecordingStarted: (() -> Unit)? = null
    var onRecordingStopped: ((File?) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val state = AtomicReference(State.IDLE)
    private var outputFile: File? = null
    private var startTimeMs: Long = 0
    private val startTimeNs = AtomicLong(0)
    private var videoWidth = 0
    private var videoHeight = 0

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var encoderSurface: Surface? = null
    private var recorderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recorderEglDisplay: EGLDisplay? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private val muxerLock = Any()
    private val eglLock = Any()
    private var muxerStarted = false
    private val lastVideoPtsNs = AtomicLong(-1)
    private val lastAudioPtsUs = AtomicLong(-1)

    private var audioRecord: AudioRecord? = null
    private val recordMic = AtomicBoolean(false)
    private val audioRunning = AtomicBoolean(false)
    private var audioThread: Thread? = null
    private var drainThread: Thread? = null

    fun isRecording(): Boolean = state.get() == State.RECORDING

    init {
        cleanupStaleRecordings()
    }

    fun hasEnoughStorage(): Boolean {
        val dir = recordingsDir() ?: return false
        return try {
            StatFs(dir.absolutePath).availableBytes >= MIN_FREE_BYTES
        } catch (_: Exception) {
            false
        }
    }

    fun startRecording(width: Int, height: Int, recordAudio: Boolean = true): Boolean {
        Log.d(TAG, "startRecording: ${width}x${height}, mic=$recordAudio")
        if (!state.compareAndSet(State.IDLE, State.RECORDING)) return false
        if (!hasEnoughStorage()) {
            state.set(State.IDLE)
            onError?.invoke(context.getString(R.string.recording_insufficient_storage))
            return false
        }

        videoWidth = if (width % 2 == 0) width else width - 1
        videoHeight = if (height % 2 == 0) height else height - 1
        recordMic.set(recordAudio)
        muxerStarted = false
        videoTrack = -1
        audioTrack = -1
        lastVideoPtsNs.set(-1)
        lastAudioPtsUs.set(-1)
        audioTap.clear()

        return try {
            outputFile = createOutputFile() ?: throw IllegalStateException("Failed to create output file")
            setupVideoEncoder()
            setupAudioEncoder()
            muxer = MediaMuxer(outputFile!!.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            startTimeNs.set(System.nanoTime())
            startTimeMs = System.currentTimeMillis()
            startDrainThread()
            startAudioThread()
            onRecordingStarted?.invoke()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recorder", e)
            cleanup()
            state.set(State.IDLE)
            onError?.invoke(e.message ?: "Initialization failed")
            false
        }
    }

    fun recordFrame(
        eglDisplay: EGLDisplay,
        eglContext: EGLContext,
        eglConfig: EGL14Config,
        fboId: Int,
        width: Int,
        height: Int
    ) {
        if (state.get() != State.RECORDING) return
        val surface = encoderSurface ?: return

        synchronized(eglLock) {
            if (state.get() != State.RECORDING) return
            if (recorderSurface == EGL14.EGL_NO_SURFACE) {
                val attribs = intArrayOf(EGL14.EGL_NONE)
                recorderSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
                if (recorderSurface == EGL14.EGL_NO_SURFACE) {
                    Log.e(TAG, "Failed to create EGL window surface for recorder err=${EGL14.eglGetError()}")
                    return
                }
                recorderEglDisplay = eglDisplay
            }

            val screenDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val screenRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            val viewport = IntArray(4)
            GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, viewport, 0)

            if (!EGL14.eglMakeCurrent(eglDisplay, recorderSurface, recorderSurface, eglContext)) {
                Log.e(TAG, "makeCurrent recorder failed err=${EGL14.eglGetError()}")
                return
            }
            try {
                GLES30.glViewport(0, 0, videoWidth, videoHeight)
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fboId)
                GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
                GLES30.glBlitFramebuffer(
                    0, 0, width, height,
                    0, 0, videoWidth, videoHeight,
                    GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, recorderSurface, nextVideoPtsNs())
                EGL14.eglSwapBuffers(eglDisplay, recorderSurface)
            } finally {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
                if (screenDraw != null && screenDraw != EGL14.EGL_NO_SURFACE) {
                    val read = if (screenRead != null && screenRead != EGL14.EGL_NO_SURFACE) {
                        screenRead
                    } else {
                        screenDraw
                    }
                    if (!EGL14.eglMakeCurrent(eglDisplay, screenDraw, read, eglContext)) {
                        Log.e(TAG, "restore screen surface failed err=${EGL14.eglGetError()}")
                    }
                }
            }
        }
    }

    fun stopRecording() {
        if (!state.compareAndSet(State.RECORDING, State.STOPPING)) return
        Log.d(TAG, "stopRecording")

        val duration = System.currentTimeMillis() - startTimeMs
        if (duration < MIN_RECORDING_MS) {
            try {
                Thread.sleep(MIN_RECORDING_MS - duration)
            } catch (_: Exception) {
            }
        }

        audioRunning.set(false)
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "video EOS failed", e)
        }

        try {
            audioThread?.join(1000)
        } catch (_: Exception) {
        }
        try {
            drainThread?.join(2000)
        } catch (_: Exception) {
        }

        val resultFile = outputFile
        cleanup()
        state.set(State.IDLE)
        onRecordingStopped?.invoke(
            if (resultFile?.exists() == true && resultFile.length() > 1024) resultFile else null
        )
    }

    private fun setupVideoEncoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = codec.createInputSurface()
        codec.start()
        videoCodec = codec
    }

    private fun setupAudioEncoder() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec
    }

    private fun startAudioThread() {
        if (recordMic.get()) {
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf.coerceAtLeast(AUDIO_SAMPLE_RATE)
                )
                audioRecord?.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord start failed; soundtrack only", e)
                audioRecord = null
            }
        }
        audioRunning.set(true)
        audioThread = Thread({ audioLoop() }, "glimp-record-audio").also { it.start() }
    }

    private fun startDrainThread() {
        drainThread = Thread({ drainLoop() }, "glimp-record-drain").also { it.start() }
    }

    private fun audioLoop() {
        val frames = 1024
        val mix = ShortArray(frames * AUDIO_CHANNELS)
        val overlay = ShortArray(frames * AUDIO_CHANNELS)
        val mic = ShortArray(frames)
        val byteBuf = ByteBuffer.allocateDirect(frames * AUDIO_CHANNELS * 2).order(ByteOrder.LITTLE_ENDIAN)
        val frameNs = frames * 1_000_000_000L / AUDIO_SAMPLE_RATE
        val micRecorder = audioRecord

        while (audioRunning.get() && state.get() == State.RECORDING) {
            val loopStart = System.nanoTime()
            overlay.fill(0)
            audioTap.readPcm16Stereo44100(overlay, frames)

            mic.fill(0)
            if (micRecorder != null && recordMic.get()) {
                micRecorder.read(mic, 0, mic.size)
            }

            for (i in 0 until frames) {
                val overlayL = overlay[i * 2].toInt()
                val overlayR = overlay[i * 2 + 1].toInt()
                val micSample = if (recordMic.get()) mic[i].toInt() else 0
                mix[i * 2] = clampMix(overlayL + micSample)
                mix[i * 2 + 1] = clampMix(overlayR + micSample)
            }

            byteBuf.clear()
            for (sample in mix) byteBuf.putShort(sample)
            byteBuf.flip()
            queueAudio(byteBuf, nextAudioPtsUs(), false)

            if (micRecorder == null) {
                val elapsed = System.nanoTime() - loopStart
                val sleepNs = frameNs - elapsed
                if (sleepNs > 1_000_000L) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: Exception) {
                    }
                }
            }
        }

        byteBuf.clear()
        queueAudio(byteBuf, nextAudioPtsUs(), true)
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    private fun queueAudio(buffer: ByteBuffer, presentationUs: Long, eos: Boolean) {
        val codec = audioCodec ?: return
        try {
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) return
            val input = codec.getInputBuffer(index) ?: return
            input.clear()
            val written = if (buffer.hasRemaining()) {
                val copy = buffer.remaining().coerceAtMost(input.remaining())
                val slice = buffer.duplicate()
                slice.limit(slice.position() + copy)
                input.put(slice)
                copy
            } else {
                0
            }
            val flags = if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            codec.queueInputBuffer(index, 0, written, presentationUs, flags)
        } catch (e: Exception) {
            Log.w(TAG, "queueAudio failed", e)
        }
    }

    private fun drainLoop() {
        val videoInfo = MediaCodec.BufferInfo()
        val audioInfo = MediaCodec.BufferInfo()
        var videoDone = false
        var audioDone = false
        while (state.get() != State.IDLE && (!videoDone || !audioDone)) {
            if (!videoDone) {
                videoDone = drainCodec(videoCodec, videoInfo, isVideo = true)
            }
            if (!audioDone) {
                audioDone = drainCodec(audioCodec, audioInfo, isVideo = false)
            }
            if (state.get() == State.STOPPING && videoDone && audioDone) break
            if (!videoDone || !audioDone) {
                try {
                    Thread.sleep(2)
                } catch (_: Exception) {
                }
            }
        }
        synchronized(muxerLock) {
            try {
                if (muxerStarted) {
                    muxer?.stop()
                }
                Unit
            } catch (e: Exception) {
                Log.w(TAG, "muxer stop failed", e)
            }
        }
    }

    private fun drainCodec(codec: MediaCodec?, info: MediaCodec.BufferInfo, isVideo: Boolean): Boolean {
        if (codec == null) return true
        var sawEos = false
        try {
            repeat(8) {
                val index = codec.dequeueOutputBuffer(info, 0)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> return sawEos
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (isVideo) {
                                videoTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                            } else {
                                audioTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                            }
                            maybeStartMuxer()
                        }
                    }
                    index >= 0 -> {
                        val encoded = codec.getOutputBuffer(index)
                        if (encoded != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            synchronized(muxerLock) {
                                if (muxerStarted) {
                                    val track = if (isVideo) videoTrack else audioTrack
                                    if (track >= 0) {
                                        encoded.position(info.offset)
                                        encoded.limit(info.offset + info.size)
                                        muxer?.writeSampleData(track, encoded, info)
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            sawEos = true
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "drain failed", e)
            return true
        }
        return sawEos
    }

    private fun maybeStartMuxer() {
        if (muxerStarted) return
        if (videoTrack >= 0 && audioTrack >= 0) {
            muxer?.start()
            muxerStarted = true
            Log.d(TAG, "muxer started videoTrack=$videoTrack audioTrack=$audioTrack")
        }
    }

    private fun nextVideoPtsNs(): Long {
        val pts = presentationNs()
        val last = lastVideoPtsNs.get()
        val next = if (pts <= last) last + 1_000_000L / VIDEO_FRAME_RATE else pts
        lastVideoPtsNs.set(next)
        return next
    }

    private fun nextAudioPtsUs(): Long {
        val pts = presentationNs() / 1000L
        val last = lastAudioPtsUs.get()
        val next = if (pts <= last) last + 1 else pts
        lastAudioPtsUs.set(next)
        return next
    }

    private fun presentationNs(): Long {
        val base = startTimeNs.get()
        if (base == 0L) return 0L
        return (System.nanoTime() - base).coerceAtLeast(0L)
    }

    private fun cleanup() {
        audioRunning.set(false)
        synchronized(eglLock) {
            val display = recorderEglDisplay
            if (recorderSurface != EGL14.EGL_NO_SURFACE && display != null) {
                try {
                    EGL14.eglDestroySurface(display, recorderSurface)
                } catch (_: Exception) {
                }
            }
            recorderSurface = EGL14.EGL_NO_SURFACE
            recorderEglDisplay = null
        }
        try {
            encoderSurface?.release()
        } catch (_: Exception) {
        }
        encoderSurface = null
        try {
            videoCodec?.stop()
            videoCodec?.release()
        } catch (_: Exception) {
        }
        videoCodec = null
        try {
            audioCodec?.stop()
            audioCodec?.release()
        } catch (_: Exception) {
        }
        audioCodec = null
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        audioThread = null
        drainThread = null
        startTimeNs.set(0)
    }

    private fun recordingsDir(): File? {
        val dir = context.getExternalFilesDir(null) ?: return null
        return File(dir, "Recordings").apply { if (!exists()) mkdirs() }
    }

    private fun createOutputFile(): File? {
        val dir = recordingsDir() ?: return null
        val name = "AR_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        return File(dir, name)
    }

    private fun cleanupStaleRecordings() {
        val dir = recordingsDir() ?: return
        val cutoff = System.currentTimeMillis() - STALE_AFTER_MS
        dir.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val TAG = "ARRecorder"
        private const val VIDEO_BIT_RATE = 10_000_000
        private const val VIDEO_FRAME_RATE = 30
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_CHANNELS = 2
        private const val AUDIO_BIT_RATE = 128000
        private const val MIN_RECORDING_MS = 1000L
        private const val MIN_FREE_BYTES = 1_000_000_000L
        private const val STALE_AFTER_MS = 24L * 60L * 60L * 1000L

        private fun clampMix(value: Int): Short {
            return value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
