package com.shaybi.glimp.video

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Passthrough ExoPlayer audio processor that copies PCM into a ring buffer
 * so recordings can include the overlay soundtrack.
 */
class OverlayAudioTap : BaseAudioProcessor() {
    private val lock = Any()
    private val ring = ByteArray(CAPACITY)
    private var head = 0
    private var tail = 0
    private var size = 0

    @Volatile var sampleRate: Int = 44100
        private set
    @Volatile var channelCount: Int = 2
        private set
    @Volatile var encoding: Int = C.ENCODING_PCM_16BIT
        private set

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        copyToRing(inputBuffer.asReadOnlyBuffer())
        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    fun readPcm16Stereo44100(dst: ShortArray, frames: Int): Int {
        val srcRate = sampleRate
        val srcChannels = channelCount.coerceAtLeast(1)
        val srcEncoding = encoding
        val neededSrcFrames = if (srcRate == 44100) frames else (frames.toLong() * srcRate / 44100L).toInt().coerceAtLeast(1)
        val srcSamples = neededSrcFrames * srcChannels
        val bytesPerSample = if (srcEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val byteCount = srcSamples * bytesPerSample
        val raw = ByteArray(byteCount)
        val got = synchronized(lock) { readBytes(raw, byteCount) }
        if (got <= 0) {
            dst.fill(0, 0, frames * 2)
            return 0
        }
        val srcShorts = ShortArray(got / bytesPerSample)
        val buffer = ByteBuffer.wrap(raw, 0, got).order(ByteOrder.LITTLE_ENDIAN)
        if (srcEncoding == C.ENCODING_PCM_FLOAT) {
            var i = 0
            while (buffer.remaining() >= 4 && i < srcShorts.size) {
                val f = buffer.float.coerceIn(-1f, 1f)
                srcShorts[i++] = (f * Short.MAX_VALUE).toInt().toShort()
            }
        } else {
            var i = 0
            while (buffer.remaining() >= 2 && i < srcShorts.size) {
                srcShorts[i++] = buffer.short
            }
        }
        val srcFrames = (srcShorts.size / srcChannels).coerceAtLeast(1)
        for (frame in 0 until frames) {
            val srcFrame = if (srcRate == 44100) {
                min(frame, srcFrames - 1)
            } else {
                min((frame.toLong() * srcRate / 44100L).toInt(), srcFrames - 1)
            }
            val base = srcFrame * srcChannels
            val left = srcShorts[base]
            val right = if (srcChannels > 1) srcShorts[base + 1] else left
            dst[frame * 2] = left
            dst[frame * 2 + 1] = right
        }
        return frames
    }

    fun clear() {
        synchronized(lock) {
            head = 0
            tail = 0
            size = 0
        }
    }

    private fun copyToRing(buffer: ByteBuffer) {
        val remaining = buffer.remaining()
        if (remaining <= 0) return
        val bytes = ByteArray(remaining)
        buffer.get(bytes)
        synchronized(lock) {
            var offset = 0
            var left = bytes.size
            if (left >= CAPACITY) {
                offset = left - CAPACITY
                left = CAPACITY
                head = 0
                tail = 0
                size = 0
            }
            while (left > 0) {
                if (size == CAPACITY) {
                    head = (head + 1) % CAPACITY
                    size--
                }
                val copy = min(left, CAPACITY - tail)
                System.arraycopy(bytes, offset, ring, tail, copy)
                tail = (tail + copy) % CAPACITY
                size += copy
                offset += copy
                left -= copy
            }
        }
    }

    private fun readBytes(dst: ByteArray, length: Int): Int {
        val toRead = min(length, size)
        if (toRead <= 0) return 0
        var copied = 0
        while (copied < toRead) {
            val copy = min(toRead - copied, CAPACITY - head)
            System.arraycopy(ring, head, dst, copied, copy)
            head = (head + copy) % CAPACITY
            copied += copy
        }
        size -= toRead
        return toRead
    }

    companion object {
        private const val CAPACITY = 44100 * 2 * 2 * 2
    }
}
