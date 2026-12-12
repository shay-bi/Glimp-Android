package com.shaybi.glimp.match

import android.media.Image
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Camera
import com.google.ar.core.Pose
import com.google.ar.core.TrackingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sqrt

enum class ScanStatus {
    Idle,
    Scanning,
    WaitingForServer,
    BackingOff,
    Matched
}

interface ScanControllerListener {
    fun onMatch(result: MatchResult)
    fun onStatus(status: ScanStatus)
}

class ScanController(
    private val client: MatchClient = MatchClient(),
    private val scope: CoroutineScope
) {
    private object Pacing {
        const val GAP_AFTER_RESPONSE = 0.5
        const val BACKOFF = 2.0
        const val APP_CHECK_BACKOFF = 10.0
        const val BURST_CAPACITY = 10.0
        const val REFILL_PER_SECOND = 0.45
        const val MAX_ANGULAR_SPEED = 0.6f
        const val MAX_LINEAR_SPEED = 0.25f
    }

    var listener: ScanControllerListener? = null

    @Volatile var isRunning = false
        private set

    @Volatile var isRequestInFlight = false
        private set
    private var generation = 0
    private var nextAllowedTime = 0.0
    private var tokens = Pacing.BURST_CAPACITY
    private var lastRefillTime = uptime()
    private var lastPose: Pose? = null
    private var lastPoseTime = 0.0

    var status: ScanStatus = ScanStatus.Idle
        private set(value) {
            if (field == value) return
            field = value
            notifyStatus(value)
        }

    fun start() {
        if (isRunning) return
        isRunning = true
        generation += 1
        status = ScanStatus.Scanning
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        generation += 1
        status = ScanStatus.Idle
    }

    /**
     * Called on the GL thread. [image] is closed by the caller after this returns;
     * this method copies bytes synchronously then encodes off-thread.
     */
    fun process(image: Image, rotationDegrees: Int, camera: Camera) {
        val moving = isMovingFast(camera)
        if (!isRunning || isRequestInFlight) return
        val now = uptime()
        if (now < nextAllowedTime) return
        refillTokens(now)
        if (tokens < 1.0 || moving) return

        val jpegSource = FrameEncoder.yuv420888ToNv21(image) ?: return
        val width = image.width
        val height = image.height

        tokens -= 1
        isRequestInFlight = true
        val requestGeneration = generation
        // Launch the request before touching UI. Status callbacks used to run on the
        // GL thread and crash the scan loop, leaving isRequestInFlight stuck true.
        scope.launch(Dispatchers.Default) {
            val jpeg = FrameEncoder.jpegFromNv21(jpegSource, width, height, rotationDegrees)
            val started = uptime()
            val result = runCatching {
                if (jpeg == null) throw MatchError.BadImage
                client.match(jpeg)
            }
            val latency = uptime() - started
            launch(Dispatchers.Main) {
                handle(result, requestGeneration, latency, jpeg?.size ?: 0)
            }
        }
        status = ScanStatus.WaitingForServer
        Log.i(TAG, "sent frame ${width}x${height} rot=$rotationDegrees")
    }

    private fun notifyStatus(value: ScanStatus) {
        val listener = listener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onStatus(value)
        } else {
            scope.launch { listener.onStatus(value) }
        }
    }

    private fun handle(
        result: Result<MatchOutcome>,
        requestGeneration: Int,
        latency: Double,
        jpegBytes: Int
    ) {
        isRequestInFlight = false
        if (!isRunning || requestGeneration != generation) return
        val now = uptime()
        val latencyMs = (latency * 1000).toInt()

        result.fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is MatchOutcome.Match -> {
                        val match = outcome.result
                        Log.i(TAG, "match id=${match.glimpTargetId} inliers=${match.inliers} latency=${latencyMs}ms bytes=$jpegBytes")
                        isRunning = false
                        generation += 1
                        status = ScanStatus.Matched
                        listener?.onMatch(match)
                    }
                    MatchOutcome.NoMatch -> {
                        Log.d(TAG, "no match latency=${latencyMs}ms bytes=$jpegBytes")
                        nextAllowedTime = now + Pacing.GAP_AFTER_RESPONSE
                        status = ScanStatus.Scanning
                    }
                }
            },
            onFailure = { error ->
                val matchError = error as? MatchError ?: MatchError.Network(error)
                val delay = when (matchError) {
                    is MatchError.RateLimited -> {
                        tokens = 0.0
                        maxOf(Pacing.BACKOFF, matchError.retryAfterSeconds ?: 0.0).also {
                            Log.e(TAG, "rate limited, backing off ${it}s")
                        }
                    }
                    is MatchError.Unavailable -> {
                        maxOf(Pacing.BACKOFF, matchError.retryAfterSeconds ?: 0.0).also {
                            Log.e(TAG, "server unavailable, backing off ${it}s")
                        }
                    }
                    is MatchError.AppCheck -> {
                        Log.e(TAG, "rejected by App Check")
                        Pacing.APP_CHECK_BACKOFF
                    }
                    is MatchError.BadImage -> {
                        Log.e(TAG, "server rejected the encoded frame (bytes=$jpegBytes)")
                        Pacing.GAP_AFTER_RESPONSE
                    }
                    is MatchError.TooLarge -> {
                        Log.e(TAG, "frame too large (bytes=$jpegBytes)")
                        Pacing.GAP_AFTER_RESPONSE
                    }
                    is MatchError.UnexpectedStatus -> {
                        Log.e(TAG, "unexpected status ${matchError.code}")
                        Pacing.BACKOFF
                    }
                    is MatchError.InvalidResponse -> {
                        Log.e(TAG, "unreadable response")
                        Pacing.BACKOFF
                    }
                    is MatchError.Network -> {
                        Log.e(TAG, "network error: ${matchError.message}")
                        Pacing.BACKOFF
                    }
                }
                nextAllowedTime = now + delay
                status = ScanStatus.BackingOff
            }
        )
    }

    private fun refillTokens(now: Double) {
        val elapsed = now - lastRefillTime
        lastRefillTime = now
        tokens = min(Pacing.BURST_CAPACITY, tokens + elapsed * Pacing.REFILL_PER_SECOND)
    }

    private fun isMovingFast(camera: Camera): Boolean {
        val pose = camera.pose
        val timestamp = uptime()
        val previous = lastPose
        val previousTime = lastPoseTime
        lastPose = pose
        lastPoseTime = timestamp

        if (camera.trackingState != TrackingState.TRACKING || previous == null) return false
        val dt = (timestamp - previousTime).toFloat()
        if (dt <= 0f) return false

        val dx = pose.tx() - previous.tx()
        val dy = pose.ty() - previous.ty()
        val dz = pose.tz() - previous.tz()
        val linear = sqrt(dx * dx + dy * dy + dz * dz) / dt

        val dot = (pose.qx() * previous.qx() + pose.qy() * previous.qy() +
            pose.qz() * previous.qz() + pose.qw() * previous.qw()).coerceIn(-1f, 1f)
        var angle = 2f * acos(abs(dot))
        if (angle > Math.PI) angle = (2.0 * Math.PI - angle).toFloat()
        val angular = angle / dt

        return angular > Pacing.MAX_ANGULAR_SPEED || linear > Pacing.MAX_LINEAR_SPEED
    }

    private fun uptime() = SystemClock.elapsedRealtimeNanos() / 1_000_000_000.0

    companion object {
        private const val TAG = "ScanController"
    }
}
