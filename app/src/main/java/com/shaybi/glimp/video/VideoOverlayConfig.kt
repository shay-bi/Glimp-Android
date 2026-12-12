package com.shaybi.glimp.video

import android.content.Context
import java.io.File

data class VideoOverlayConfig(
    val url: String,
    val cacheKey: String,
    val autoPlay: Boolean = false,
    val loop: Boolean = true,
    val muted: Boolean = false
) {
    fun resolvedPlaybackFile(context: Context): File? {
        return VideoCacheManager.get(context).localFile(cacheKey)
    }

    fun resolvedPlaybackUri(context: Context): String {
        return resolvedPlaybackFile(context)?.toURI()?.toString() ?: url
    }
}
