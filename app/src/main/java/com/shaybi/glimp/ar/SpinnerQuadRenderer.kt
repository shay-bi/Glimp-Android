package com.shaybi.glimp.ar

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import com.google.ar.core.Pose
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class SpinnerQuadRenderer {
    private var program = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var mvpHandle = 0
    private var opacityHandle = 0
    private var texHandle = 0
    private var textureId = 0
    private var vertices: FloatBuffer = emptyBuffer(12)
    private val texCoords: FloatBuffer = BackgroundRenderer.allocate(
        floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )
    )
    private val modelMatrix = FloatArray(16)
    private val rotated = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private var spinStartNs = 0L

    fun createOnGlThread() {
        val vertex = BackgroundRenderer.loadShader(GLES30.GL_VERTEX_SHADER, VERTEX)
        val fragment = BackgroundRenderer.loadShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT)
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)
        positionHandle = GLES30.glGetAttribLocation(program, "a_Position")
        texCoordHandle = GLES30.glGetAttribLocation(program, "a_TexCoord")
        mvpHandle = GLES30.glGetUniformLocation(program, "u_Mvp")
        opacityHandle = GLES30.glGetUniformLocation(program, "u_Opacity")
        texHandle = GLES30.glGetUniformLocation(program, "u_Texture")
        textureId = uploadBitmap(makeSpinnerBitmap())
    }

    fun resetSpin() {
        spinStartNs = 0L
    }

    fun draw(
        viewMatrix: FloatArray,
        projectionMatrix: FloatArray,
        pose: Pose,
        extentX: Float,
        extentZ: Float
    ) {
        if (textureId == 0) return
        val side = minOf(extentX, extentZ) * SIZE_FRACTION
        val h = side / 2f
        val y = LIFT
        vertices = BackgroundRenderer.allocate(
            floatArrayOf(
                -h, y, -h,
                h, y, -h,
                -h, y, h,
                h, y, h
            )
        )

        if (spinStartNs == 0L) spinStartNs = System.nanoTime()
        val elapsed = (System.nanoTime() - spinStartNs) / 1_000_000_000.0
        val angleDeg = ((elapsed / SPIN_SECONDS_PER_TURN) * 360.0).toFloat()

        pose.toMatrix(modelMatrix, 0)
        Matrix.setRotateM(rotated, 0, angleDeg, 0f, 1f, 0f)
        val posed = FloatArray(16)
        Matrix.multiplyMM(posed, 0, modelMatrix, 0, rotated, 0)
        Matrix.multiplyMM(mvpMatrix, 0, viewMatrix, 0, posed, 0)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, mvpMatrix, 0)

        GLES30.glUseProgram(program)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
        GLES30.glUniform1i(texHandle, 0)
        GLES30.glUniform1f(opacityHandle, OPACITY)
        GLES30.glVertexAttribPointer(positionHandle, 3, GLES30.GL_FLOAT, false, 0, vertices)
        GLES30.glVertexAttribPointer(texCoordHandle, 2, GLES30.GL_FLOAT, false, 0, texCoords)
        GLES30.glEnableVertexAttribArray(positionHandle)
        GLES30.glEnableVertexAttribArray(texCoordHandle)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(positionHandle)
        GLES30.glDisableVertexAttribArray(texCoordHandle)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun uploadBitmap(bitmap: Bitmap): Int {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        val id = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        return id
    }

    companion object {
        private const val OPACITY = 1f
        private const val SIZE_FRACTION = 0.2f
        private const val LIFT = 0.002f
        private const val SPIN_SECONDS_PER_TURN = 0.9
        private const val VERTEX = """
            uniform mat4 u_Mvp;
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
              gl_Position = u_Mvp * a_Position;
              v_TexCoord = a_TexCoord;
            }
        """
        private const val FRAGMENT = """
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform sampler2D u_Texture;
            uniform float u_Opacity;
            void main() {
              vec4 color = texture2D(u_Texture, v_TexCoord);
              gl_FragColor = vec4(color.rgb, color.a * u_Opacity);
            }
        """

        private fun emptyBuffer(floats: Int): FloatBuffer {
            return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        }

        fun makeSpinnerBitmap(): Bitmap {
            val canvasSize = 512
            val bmp = Bitmap.createBitmap(canvasSize, canvasSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = canvasSize * 0.11f
                strokeCap = Paint.Cap.ROUND
            }
            val radius = (canvasSize - paint.strokeWidth) / 2f - canvasSize * 0.08f
            val cx = canvasSize / 2f
            val cy = canvasSize / 2f
            paint.color = Color.argb(56, 255, 255, 255)
            canvas.drawCircle(cx, cy, radius, paint)
            paint.color = Color.WHITE
            val oval = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(oval, -90f, 270f, false, paint)
            return bmp
        }
    }
}
