package io.github.yuroyami.kiteplayer.output

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Smooth motion's draw in the Compose bridge on Android (#696), in real pixels through a real GLES2
 * driver. The driver compiles [GlState.MIX_FRAGMENT_SHADER], the exact string the bridge runs, and
 * [MixProgram] draws it, as the bridge does.
 */
@RunWith(AndroidJUnit4::class)
class AndroidGlSmoothMotionDeviceTest {

    /** One offscreen GLES2 context of [SIZE] pixels square with two pictures the caller fills. */
    private class Harness : AutoCloseable {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: EGLContext
        private val surface: EGLSurface
        val program: MixProgram
        val shown: Int
        val next: Int

        init {
            check(display !== EGL14.EGL_NO_DISPLAY) { "EGL has no display" }
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_NONE,
                    ),
                    0, configs, 0, 1, count, 0,
                ) && count[0] > 0,
            ) { "no RGBA8 pbuffer config" }
            val config = requireNotNull(configs[0])
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            check(context !== EGL14.EGL_NO_CONTEXT) { "no GLES2 context" }
            surface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE), 0,
            )
            check(surface !== EGL14.EGL_NO_SURFACE) { "no pbuffer" }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }
            GLES20.glDisable(GLES20.GL_DITHER)
            program = MixProgram(link(GlState.MIX_VERTEX_SHADER, GlState.MIX_FRAGMENT_SHADER))
            val textures = IntArray(2).also { GLES20.glGenTextures(2, it, 0) }
            shown = textures[0]
            next = textures[1]
            for (texture in textures) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
                // The bridge reads its pictures at their own size with nearest sampling.
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
        }

        private fun link(vertexSource: String, fragmentSource: String): Int {
            fun compile(type: Int, source: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
                val status = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
                check(status[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
                return shader
            }
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertexSource))
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource))
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { GLES20.glGetProgramInfoLog(program) }
            return program
        }

        /** Fills [texture] with [pixels], RGBA packed as 0xRRGGBBAA, rows bottom-up. */
        fun fill(texture: Int, pixels: IntArray) {
            val bytes = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder())
            pixels.forEach { bytes.putInt(Integer.reverseBytes(it)) }
            bytes.position(0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SIZE, SIZE, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes,
            )
        }

        /** Draws the two pictures at [weight], as the bridge does, and reads the pixels back. */
        fun draw(weight: Float): IntArray {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, SIZE, SIZE)
            program.draw(shown, next, weight)
            val error = GLES20.glGetError()
            check(error == GLES20.GL_NO_ERROR) { "GL error 0x${error.toString(16)} after the mix" }
            val read = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, SIZE, SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, read)
            read.position(0)
            return IntArray(SIZE * SIZE) { Integer.reverseBytes(read.int) }
        }

        override fun close() {
            GLES20.glDeleteProgram(program.program)
            GLES20.glDeleteTextures(2, intArrayOf(shown, next), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
        }
    }

    private fun grey(value: Int): Int = (value shl 24) or (value shl 16) or (value shl 8) or 0xFF

    private fun toLight(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun fromLight(v: Double): Double = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055

    @Test
    fun twoSolidPicturesMixToTheLinearLightResult() {
        Harness().use { harness ->
            harness.fill(harness.shown, IntArray(SIZE * SIZE) { grey(40) })
            harness.fill(harness.next, IntArray(SIZE * SIZE) { grey(200) })
            val weight = 0.3
            val expected = (fromLight(toLight(40 / 255.0) * (1 - weight) + toLight(200 / 255.0) * weight) * 255.0).roundToInt()
            val codeMix = (40 * (1 - weight) + 200 * weight).roundToInt()
            assertTrue(abs(expected - codeMix) > 10, "the pictures do not tell a light mix from a code mix")
            val mixed = harness.draw(weight.toFloat())
            for ((index, pixel) in mixed.withIndex()) {
                for (shift in intArrayOf(24, 16, 8)) {
                    val got = (pixel ushr shift) and 0xFF
                    assertTrue(abs(got - expected) <= 1, "pixel $index reads $got, expected $expected in linear light")
                }
                assertTrue(pixel and 0xFF == 0xFF, "pixel $index is not opaque")
            }
        }
    }

    /**
     * A picture drawn alone is the plain blit's picture, bit for bit. With smooth motion off the
     * bridge draws no picture of its own at all, so its images are the plain blit's by construction.
     */
    @Test
    fun aPictureDrawnAloneIsCopiedBitForBit() {
        Harness().use { harness ->
            val random = java.util.Random(696)
            val picture = IntArray(SIZE * SIZE) { random.nextInt() or 0xFF }
            harness.fill(harness.shown, IntArray(SIZE * SIZE) { grey(0) })
            harness.fill(harness.next, picture)
            assertContentEquals(picture, harness.draw(1f), "the picture drawn alone is not the picture")
        }
    }

    private companion object {
        const val SIZE = 16
    }
}
