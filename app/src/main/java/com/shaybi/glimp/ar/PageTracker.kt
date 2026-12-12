package com.shaybi.glimp.ar

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.ar.core.AugmentedImage
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.shaybi.glimp.match.MatchResult
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

interface PageTrackerListener {
    fun onReferenceImagesUpdated()
    fun onStartTracking(targetId: String)
    fun onLoseTracking(targetId: String)
    fun onCouldNotPrepare(targetId: String)
}

class PageTracker {
    private data class Page(val lastUsed: Long)

    var listener: PageTrackerListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // pages is main-thread only; trackedIds is written on the GL thread and read on main.
    private val pages = linkedMapOf<String, Page>()
    private val preparingIds = mutableSetOf<String>()
    private val trackedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingBitmaps = linkedMapOf<String, Pair<Bitmap, Float>>()

    @Volatile var activeTargetId: String? = null
        private set

    fun hasReferenceImage(targetId: String) = pages.containsKey(targetId)
    fun isTracking(targetId: String) = trackedIds.contains(targetId)

    fun prepare(match: MatchResult) {
        val targetId = match.glimpTargetId
        if (pages.containsKey(targetId)) {
            pages[targetId] = Page(System.currentTimeMillis())
            return
        }
        synchronized(preparingIds) {
            if (!preparingIds.add(targetId)) return
        }

        val request = Request.Builder().url(match.trackingImageUrl).build()
        val widthMeters = match.widthMeters.toFloat()
        http.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.e(TAG, "tracking image download failed id=$targetId")
                finishPreparing(targetId, null, 0f)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use { httpResponse ->
                    if (!httpResponse.isSuccessful) {
                        Log.e(TAG, "tracking image download failed id=$targetId status=${httpResponse.code}")
                        finishPreparing(targetId, null, 0f)
                        return
                    }
                    val bytes = httpResponse.body?.bytes()
                    val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (bitmap == null) {
                        finishPreparing(targetId, null, 0f)
                    } else {
                        finishPreparing(targetId, bitmap, widthMeters)
                    }
                }
            }
        })
    }

    private fun finishPreparing(targetId: String, bitmap: Bitmap?, widthMeters: Float) {
        synchronized(preparingIds) { preparingIds.remove(targetId) }
        if (bitmap == null) {
            mainHandler.post { listener?.onCouldNotPrepare(targetId) }
            return
        }
        synchronized(pendingBitmaps) {
            pendingBitmaps[targetId] = bitmap to widthMeters
        }
        mainHandler.post {
            pages[targetId] = Page(System.currentTimeMillis())
            while (pages.size > MAX_REFERENCE_IMAGES) {
                val oldest = pages.entries.firstOrNull { it.key != activeTargetId }?.key ?: break
                pages.remove(oldest)
            }
            listener?.onReferenceImagesUpdated()
        }
    }

    fun applyPendingImages(database: AugmentedImageDatabase): Boolean {
        val toAdd: List<Triple<String, Bitmap, Float>>
        synchronized(pendingBitmaps) {
            if (pendingBitmaps.isEmpty()) return false
            toAdd = pendingBitmaps.map { Triple(it.key, it.value.first, it.value.second) }
            pendingBitmaps.clear()
        }
        var added = false
        for ((name, bitmap, width) in toAdd) {
            try {
                val converted = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                    bitmap
                } else {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
                database.addImage(name, converted, width)
                added = true
                if (converted !== bitmap) converted.recycle()
            } catch (e: Exception) {
                Log.e(TAG, "addImage failed id=$name", e)
                mainHandler.post {
                    pages.remove(name)
                    listener?.onCouldNotPrepare(name)
                }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
        return added
    }

    fun update(session: Session) {
        val currentlyTracked = mutableSetOf<String>()
        for (image in session.getAllTrackables(AugmentedImage::class.java)) {
            val targetId = image.name ?: continue
            val tracking = image.trackingState == TrackingState.TRACKING &&
                image.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING
            if (tracking) {
                currentlyTracked.add(targetId)
                if (trackedIds.add(targetId)) {
                    mainHandler.post {
                        if (pages.containsKey(targetId)) pages[targetId] = Page(System.currentTimeMillis())
                        listener?.onStartTracking(targetId)
                    }
                }
            }
        }
        val lost = trackedIds - currentlyTracked
        trackedIds.removeAll(lost)
        for (targetId in lost) {
            mainHandler.post { listener?.onLoseTracking(targetId) }
        }
    }

    fun setActiveTarget(targetId: String?) {
        activeTargetId = targetId
    }

    fun trackedImage(session: Session, targetId: String): AugmentedImage? {
        val images = session.getAllTrackables(AugmentedImage::class.java)
        return images.firstOrNull { image ->
            image.name == targetId &&
                image.trackingState == TrackingState.TRACKING &&
                image.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING
        } ?: images.firstOrNull { image ->
            image.name == targetId && image.trackingState == TrackingState.TRACKING
        }
    }

    companion object {
        private const val TAG = "PageTracker"
        private const val MAX_REFERENCE_IMAGES = 25
    }
}
