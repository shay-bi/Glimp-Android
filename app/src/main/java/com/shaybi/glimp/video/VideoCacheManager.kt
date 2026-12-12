package com.shaybi.glimp.video

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VideoCacheManager private constructor(context: Context) {
    private data class CacheEntry(
        val key: String,
        val fileName: String,
        var byteSize: Long,
        var lastAccess: Long
    )

    private val cacheRoot = File(context.cacheDir, CACHE_DIRECTORY)
    private val indexFile = File(cacheRoot, INDEX_FILE)
    private val executor = Executors.newSingleThreadExecutor()
    private val fileLock = Any()
    private var entries = mutableListOf<CacheEntry>()
    private val pendingKeys = mutableSetOf<String>()
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    init {
        synchronized(fileLock) {
            cacheRoot.mkdirs()
            loadIndex()
            runStartupHygiene()
        }
    }

    fun localFile(forKey: String): File? = synchronized(fileLock) {
        val entry = entries.firstOrNull { it.key == forKey } ?: return null
        val file = File(cacheRoot, entry.fileName)
        if (!file.exists() || file.length() <= 0L || file.length() > MAX_FILE_BYTES) {
            removeEntry(forKey, deleteFile = true)
            return null
        }
        entry.lastAccess = System.currentTimeMillis()
        saveIndex()
        file
    }

    fun isCached(cacheKey: String): Boolean = synchronized(fileLock) {
        entries.any { it.key == cacheKey }
    }

    fun remove(cacheKey: String) {
        synchronized(fileLock) {
            removeEntry(cacheKey, deleteFile = true)
            saveIndex()
        }
    }

    fun scheduleCache(remoteUrl: String, cacheKey: String) {
        executor.execute {
            synchronized(fileLock) {
                if (entries.any { it.key == cacheKey }) return@execute
                if (!pendingKeys.add(cacheKey)) return@execute
            }
            val request = Request.Builder().url(remoteUrl).build()
            try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body ?: return@use
                    val staging = File(cacheRoot, sanitizedFileName(cacheKey) + STAGING_SUFFIX)
                    staging.outputStream().use { out -> body.byteStream().copyTo(out) }
                    commitDownload(staging, cacheKey)
                }
            } catch (e: Exception) {
                Log.w(TAG, "cache download failed")
            } finally {
                synchronized(fileLock) { pendingKeys.remove(cacheKey) }
            }
        }
    }

    private fun commitDownload(staging: File, cacheKey: String) {
        synchronized(fileLock) {
            try {
                val size = staging.length()
                if (size <= 0L || size > MAX_FILE_BYTES) return
                if (entries.any { it.key == cacheKey }) return
                evictIfNeeded(size)
                val dest = File(cacheRoot, sanitizedFileName(cacheKey))
                if (dest.exists()) dest.delete()
                if (!staging.renameTo(dest)) {
                    staging.copyTo(dest, overwrite = true)
                    staging.delete()
                }
                entries.removeAll { it.key == cacheKey }
                entries.add(
                    CacheEntry(
                        key = cacheKey,
                        fileName = dest.name,
                        byteSize = dest.length(),
                        lastAccess = System.currentTimeMillis()
                    )
                )
                saveIndex()
            } finally {
                if (staging.exists()) staging.delete()
            }
        }
    }

    private fun loadIndex() {
        entries = mutableListOf()
        if (!indexFile.exists()) return
        try {
            val array = JSONArray(indexFile.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                entries.add(
                    CacheEntry(
                        key = o.getString("key"),
                        fileName = o.getString("fileName"),
                        byteSize = o.optLong("byteSize"),
                        lastAccess = o.optLong("lastAccess")
                    )
                )
            }
        } catch (_: Exception) {
            entries = mutableListOf()
        }
    }

    private fun saveIndex() {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("key", entry.key)
                    .put("fileName", entry.fileName)
                    .put("byteSize", entry.byteSize)
                    .put("lastAccess", entry.lastAccess)
            )
        }
        indexFile.writeText(array.toString())
    }

    private fun runStartupHygiene() {
        val known = entries.map { it.fileName }.toSet()
        entries = entries.filter { entry ->
            val file = File(cacheRoot, entry.fileName)
            val size = file.length()
            if (file.exists() && size > 0 && size <= MAX_FILE_BYTES) {
                true
            } else {
                if (file.exists()) file.delete()
                false
            }
        }.toMutableList()

        cacheRoot.listFiles()?.forEach { file ->
            if (file.name == INDEX_FILE) return@forEach
            val orphan = file.extension == "mp4" && file.name !in known
            val staging = file.name.endsWith(STAGING_SUFFIX)
            if (orphan || staging) file.delete()
        }
        evictIfNeeded(0)
        saveIndex()
    }

    private fun evictIfNeeded(requiredBytes: Long) {
        var total = entries.sumOf { it.byteSize }
        val limit = MAX_TOTAL_BYTES - requiredBytes
        while (total > limit && entries.isNotEmpty()) {
            val oldest = entries.minBy { it.lastAccess }
            entries.remove(oldest)
            File(cacheRoot, oldest.fileName).delete()
            total = entries.sumOf { it.byteSize }
        }
    }

    private fun removeEntry(cacheKey: String, deleteFile: Boolean) {
        val index = entries.indexOfFirst { it.key == cacheKey }
        if (index < 0) return
        val entry = entries.removeAt(index)
        if (deleteFile) File(cacheRoot, entry.fileName).delete()
    }

    private fun sanitizedFileName(cacheKey: String): String {
        val allowed = cacheKey.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")
        val base = if (allowed.isEmpty() || allowed.length > 120) {
            MessageDigest.getInstance("SHA-256")
                .digest(cacheKey.toByteArray())
                .joinToString("") { "%02x".format(it) }
        } else {
            allowed
        }
        return "$base.mp4"
    }

    companion object {
        private const val TAG = "VideoCache"
        private const val CACHE_DIRECTORY = "videoOverlay"
        private const val INDEX_FILE = "index.json"
        private const val STAGING_SUFFIX = ".staging"
        private const val MAX_TOTAL_BYTES = 300L * 1024L * 1024L
        private const val MAX_FILE_BYTES = 80L * 1024L * 1024L

        @Volatile private var instance: VideoCacheManager? = null

        fun get(context: Context): VideoCacheManager {
            return instance ?: synchronized(this) {
                instance ?: VideoCacheManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
