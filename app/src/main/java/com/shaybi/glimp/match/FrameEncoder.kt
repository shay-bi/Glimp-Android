package com.shaybi.glimp.match

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Turns an ARCore camera [Image] (YUV_420_888) into the JPEG `/match` expects:
 * upright as the user sees it, about 1000 px on the long edge, quality about 0.8.
 */
object FrameEncoder {
    const val MAX_LONG_EDGE = 1000
    const val JPEG_QUALITY = 80

    fun jpeg(image: Image, rotationDegrees: Int): ByteArray? {
        val nv21 = yuv420888ToNv21(image) ?: return null
        return jpegFromNv21(nv21, image.width, image.height, rotationDegrees)
    }

    fun jpegFromNv21(nv21: ByteArray, width: Int, height: Int, rotationDegrees: Int): ByteArray? {
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val jpegBytes = ByteArrayOutputStream()
        if (!yuv.compressToJpeg(Rect(0, 0, width, height), 95, jpegBytes)) return null
        val source = BitmapFactory.decodeByteArray(jpegBytes.toByteArray(), 0, jpegBytes.size()) ?: return null
        try {
            val longEdge = max(source.width, source.height).toFloat()
            val scale = if (longEdge > MAX_LONG_EDGE) MAX_LONG_EDGE / longEdge else 1f
            val matrix = Matrix().apply {
                if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
                if (scale != 1f) postScale(scale, scale)
            }
            val transformed = if (matrix.isIdentity) {
                source
            } else {
                Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            }
            try {
                val out = ByteArrayOutputStream()
                if (!transformed.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return null
                return out.toByteArray()
            } finally {
                if (transformed !== source) transformed.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    fun yuv420888ToNv21(image: Image): ByteArray? {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        yBuffer.rewind()
        uBuffer.rewind()
        vBuffer.rewind()

        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var outputOffset = 0
        for (row in 0 until height) {
            var inputOffset = row * yRowStride
            if (yPixelStride == 1) {
                yBuffer.position(inputOffset)
                yBuffer.get(nv21, outputOffset, width)
                outputOffset += width
            } else {
                for (col in 0 until width) {
                    nv21[outputOffset++] = yBuffer.get(inputOffset)
                    inputOffset += yPixelStride
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uPixelStride = uPlane.pixelStride

        for (row in 0 until chromaHeight) {
            var vRowStart = row * vRowStride
            var uRowStart = row * uRowStride
            for (col in 0 until chromaWidth) {
                nv21[outputOffset++] = vBuffer.get(vRowStart)
                nv21[outputOffset++] = uBuffer.get(uRowStart)
                vRowStart += vPixelStride
                uRowStart += uPixelStride
            }
        }
        return nv21
    }
}
