package com.shaybi.glimp.match

import android.util.Log
import com.google.firebase.appcheck.FirebaseAppCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class MatchResult(
    val glimpTargetId: String,
    val sessionId: String?,
    val widthMeters: Double,
    val trackingImageUrl: String,
    val videoUrl: String,
    val inliers: Int?,
    val corners: List<List<Double>>?
)

sealed class MatchOutcome {
    data class Match(val result: MatchResult) : MatchOutcome()
    data object NoMatch : MatchOutcome()
}

sealed class MatchError : Exception() {
    data object BadImage : MatchError()
    data object AppCheck : MatchError()
    data object TooLarge : MatchError()
    data class RateLimited(val retryAfterSeconds: Double?) : MatchError()
    data class Unavailable(val retryAfterSeconds: Double?) : MatchError()
    data class UnexpectedStatus(val code: Int) : MatchError()
    data object InvalidResponse : MatchError()
    data class Network(val error: Throwable) : MatchError() {
        override val message: String? get() = error.message
        override val cause: Throwable get() = error
    }
}

class MatchClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val endpoint: String = MatchConfig.MATCH_URL
) {
    suspend fun match(jpeg: ByteArray): MatchOutcome = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "photo",
                "frame.jpg",
                jpeg.toRequestBody(JPEG)
            )
            .build()

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .post(body)

        appCheckToken()?.let { token ->
            requestBuilder.addHeader("X-Firebase-AppCheck", token)
        }

        val response = try {
            client.newCall(requestBuilder.build()).execute()
        } catch (e: IOException) {
            throw MatchError.Network(e)
        }

        response.use { http ->
            when (http.code) {
                200 -> parseSuccess(http.body?.string())
                404 -> MatchOutcome.NoMatch
                400 -> throw MatchError.BadImage
                401 -> throw MatchError.AppCheck
                413 -> throw MatchError.TooLarge
                429 -> throw MatchError.RateLimited(retryAfter(http.header("Retry-After")))
                503 -> throw MatchError.Unavailable(retryAfter(http.header("Retry-After")))
                else -> throw MatchError.UnexpectedStatus(http.code)
            }
        }
    }

    private fun parseSuccess(raw: String?): MatchOutcome {
        if (raw.isNullOrBlank()) throw MatchError.InvalidResponse
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw MatchError.InvalidResponse
        }
        if (root.isNull("match")) return MatchOutcome.NoMatch
        val match = root.optJSONObject("match") ?: throw MatchError.InvalidResponse
        val targetId = match.optString("glimpTargetId").ifBlank { throw MatchError.InvalidResponse }
        val width = match.optDouble("widthMeters", Double.NaN)
        if (width.isNaN() || width <= 0.0) throw MatchError.InvalidResponse
        val tracking = match.optString("trackingImageUrl").ifBlank { throw MatchError.InvalidResponse }
        val video = match.optString("videoUrl").ifBlank { throw MatchError.InvalidResponse }
        val sessionId = match.optString("sessionId").ifBlank { null }
        val inliers = if (match.has("inliers")) match.optInt("inliers") else null
        val corners = match.optJSONArray("corners")?.let { array ->
            (0 until array.length()).map { i ->
                val pair = array.optJSONArray(i) ?: return@let null
                listOf(pair.optDouble(0), pair.optDouble(1))
            }
        }
        return MatchOutcome.Match(
            MatchResult(
                glimpTargetId = targetId,
                sessionId = sessionId,
                widthMeters = width,
                trackingImageUrl = tracking,
                videoUrl = video,
                inliers = inliers,
                corners = corners
            )
        )
    }

    private fun retryAfter(value: String?): Double? = value?.trim()?.toDoubleOrNull()

    /**
     * Missing or failed tokens still POST so scanning works until the server enforces App Check.
     */
    private suspend fun appCheckToken(): String? {
        return try {
            FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
        } catch (e: Exception) {
            Log.w(TAG, "App Check token unavailable")
            null
        }
    }

    companion object {
        private const val TAG = "MatchClient"
        private val JPEG = "image/jpeg".toMediaType()
    }
}
