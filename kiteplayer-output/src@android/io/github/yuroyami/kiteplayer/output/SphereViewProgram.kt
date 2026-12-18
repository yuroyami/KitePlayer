package io.github.yuroyami.kiteplayer.output

import android.opengl.GLES11Ext
import android.opengl.GLES20
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.SphericalView
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.SphericalLens

/** A 360 degree picture and the viewer's view into it, as the native view's GL pass draws it (#586). */
internal data class ViewSphereLook(val projection: VideoProjection, val view: SphericalView)

/**
 * The view into a 360 degree picture on MediaCodec's external texture (#586): [SphericalLens] for
 * each pixel of the window, as the Metal and web renderers draw it, so every renderer agrees.
 */
internal class SphereViewProgram private constructor(val program: Int) {
    private val position = GLES20.glGetAttribLocation(program, "aPosition")
    private val sampler = GLES20.glGetUniformLocation(program, "uTexture")
    private val texMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
    private val target = GLES20.glGetUniformLocation(program, "uTarget")
    private val lens = GLES20.glGetUniformLocation(program, "uLens")
    private val turn0 = GLES20.glGetUniformLocation(program, "uTurn0")
    private val turn1 = GLES20.glGetUniformLocation(program, "uTurn1")
    private val turn2 = GLES20.glGetUniformLocation(program, "uTurn2")
    private val bounds = GLES20.glGetUniformLocation(program, "uBounds")
    private val source = GLES20.glGetUniformLocation(program, "uSource")
    private val dim = GLES20.glGetUniformLocation(program, "uDim")
    private val rotation = DoubleArray(9)

    /**
     * Draws [look] into a picture of [size], of which [crop] hides the edges, over the whole bound
     * window of [width] by [height] pixels, with every encoded value times [factor].
     */
    @OptIn(KitePlayerInternalApi::class)
    fun draw(
        texture: Int,
        transform: FloatArray,
        look: ViewSphereLook,
        size: VideoSize,
        crop: PictureCrop?,
        width: Int,
        height: Int,
        factor: Float,
    ) {
        val view = SphericalLens(look.projection, look.view, width.toFloat(), height.toFloat())
        view.copyRotationInto(rotation)
        val shown = crop?.takeIf { !it.isEmpty && it.fits(size.width, size.height) }
        val w = size.width.coerceAtLeast(1).toFloat()
        val h = size.height.coerceAtLeast(1).toFloat()
        val left = (shown?.left ?: 0) / w
        val top = (shown?.top ?: 0) / h
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(sampler, 0)
        GLES20.glUniformMatrix4fv(texMatrix, 1, false, transform, 0)
        GLES20.glUniform2f(target, width.toFloat(), height.toFloat())
        GLES20.glUniform4f(lens, view.width / 2f, view.height / 2f, view.scale.toFloat(), if (view.wraps) 1f else 0f)
        GLES20.glUniform3f(turn0, rotation[0].toFloat(), rotation[1].toFloat(), rotation[2].toFloat())
        GLES20.glUniform3f(turn1, rotation[3].toFloat(), rotation[4].toFloat(), rotation[5].toFloat())
        GLES20.glUniform3f(turn2, rotation[6].toFloat(), rotation[7].toFloat(), rotation[8].toFloat())
        GLES20.glUniform4f(
            bounds,
            view.pictureLeft.toFloat(), view.pictureTop.toFloat(), view.pictureWidth.toFloat(), view.pictureHeight.toFloat(),
        )
        GLES20.glUniform4f(
            source,
            left,
            top,
            1f - left - (shown?.right ?: 0) / w,
            1f - top - (shown?.bottom ?: 0) / h,
        )
        GLES20.glUniform1f(dim, factor)
        GLES20.glEnableVertexAttribArray(position)
        GlState.VERTICES.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, GlState.VERTICES)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(position)
    }

    companion object {
        fun create(): SphereViewProgram = SphereViewProgram(linkProgram(VERTEX_SHADER, FRAGMENT_SHADER))

        const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        /**
         * The fragment's pixel centre is counted down from the top of the window, which is where
         * SphericalLens reads `x + 0.5`. A SurfaceTexture's lookup runs from the picture's bottom
         * row, so the picture's row down from the top is turned over before the transform.
         */
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform mat4 uTexMatrix;
            uniform vec2 uTarget;
            uniform vec4 uLens;
            uniform vec3 uTurn0;
            uniform vec3 uTurn1;
            uniform vec3 uTurn2;
            uniform vec4 uBounds;
            uniform vec4 uSource;
            uniform float uDim;
            void main() {
                vec2 coord = vec2(gl_FragCoord.x, uTarget.y - gl_FragCoord.y);
                vec3 ray = vec3(uLens.z * (coord.x - uLens.x), uLens.z * (uLens.y - coord.y), -1.0);
                vec3 d = vec3(dot(uTurn0, ray), dot(uTurn1, ray), dot(uTurn2, ray));
                float across = 0.5 + atan(d.x, -d.z) * 0.15915494309;
                float down = 0.5 - atan(d.y, length(d.xz)) * 0.31830988618;
                if (uLens.w > 0.5) across = fract(across);
                float u = (across - uBounds.x) / uBounds.z;
                float v = (down - uBounds.y) / uBounds.w;
                if (u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec2 st = vec2(uSource.x + u * uSource.z, 1.0 - (uSource.y + v * uSource.w));
                vec2 at = (uTexMatrix * vec4(st, 0.0, 1.0)).xy;
                gl_FragColor = vec4(clamp(texture2D(uTexture, at).rgb * uDim, 0.0, 1.0), 1.0);
            }
        """
    }
}
