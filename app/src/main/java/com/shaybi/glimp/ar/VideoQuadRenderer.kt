package com.shaybi.glimp.ar

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import com.google.ar.core.Pose
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws an ExoPlayer EXTERNAL_OES texture as a plane on an Augmented Image.
 * Local space matches ARCore's image axes: X = width, Z = height, Y = page normal.
 */
class VideoQuadRenderer {
    private var program = 0
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var mvpHandle = 0
    private var texMatrixHandle = 0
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
    private val mvpMatrix = FloatArray(16)
    private var lastWidth = 0f
    private var lastHeight = 0f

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
        texMatrixHandle = GLES30.glGetUniformLocation(program, "u_TexMatrix")
    }

    fun draw(
        viewMatrix: FloatArray,
        projectionMatrix: FloatArray,
        pose: Pose,
        extentX: Float,
        extentZ: Float,
        textureId: Int,
        textureTransform: FloatArray
    ) {
        if (textureId == 0) return
        if (extentX != lastWidth || extentZ != lastHeight) {
            lastWidth = extentX
            lastHeight = extentZ
            val hx = extentX / 2f
            val hz = extentZ / 2f
            val y = 0.001f
            vertices = BackgroundRenderer.allocate(
                floatArrayOf(
                    -hx, y, -hz,
                    hx, y, -hz,
                    -hx, y, hz,
                    hx, y, hz
                )
            )
        }

        pose.toMatrix(modelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, viewMatrix, 0, modelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, mvpMatrix, 0)

        GLES30.glUseProgram(program)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(texMatrixHandle, 1, false, textureTransform, 0)
        GLES30.glVertexAttribPointer(positionHandle, 3, GLES30.GL_FLOAT, false, 0, vertices)
        GLES30.glVertexAttribPointer(texCoordHandle, 2, GLES30.GL_FLOAT, false, 0, texCoords)
        GLES30.glEnableVertexAttribArray(positionHandle)
        GLES30.glEnableVertexAttribArray(texCoordHandle)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(positionHandle)
        GLES30.glDisableVertexAttribArray(texCoordHandle)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    companion object {
        private const val VERTEX = """
            uniform mat4 u_Mvp;
            uniform mat4 u_TexMatrix;
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
              gl_Position = u_Mvp * a_Position;
              vec4 tex = u_TexMatrix * vec4(a_TexCoord, 0.0, 1.0);
              v_TexCoord = tex.xy;
            }
        """
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
              gl_FragColor = texture2D(sTexture, v_TexCoord);
            }
        """

        private fun emptyBuffer(floats: Int): FloatBuffer {
            return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
    }
}
