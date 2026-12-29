package io.github.yuroyami.kiteplayer.output

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.VideoFlashGuard
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The texture coordinates of the four corners of the whole-window quad, bottom left, bottom right,
 * top left and top right, in the order of `GlState.VERTICES`, that show a picture mirrored left to
 * right when [mirrored] and then turned [rotationDegrees] clockwise (#562). The coordinates run
 * from the bottom left of the picture, as a SurfaceTexture's lookup does, so the identity is
 * `0,0 1,0 0,1 1,1`. A turn that is not a quarter turn counts as none.
 */
internal fun windowTexCoords(rotationDegrees: Int, mirrored: Boolean): FloatArray {
    val turn = normalizedGpuQuarterTurn(rotationDegrees)
    val corners = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    val out = FloatArray(8)
    for (corner in 0 until 4) {
        val x = corners[corner * 2]
        val y = corners[corner * 2 + 1]
        // Where the window's corner looks in the picture once the turn is taken back.
        var s: Float
        val t: Float
        when (turn) {
            90 -> { s = 1f - y; t = x }
            180 -> { s = 1f - x; t = 1f - y }
            270 -> { s = y; t = 1f - x }
            else -> { s = x; t = y }
        }
        // The mirror came first, so it is taken back last.
        if (mirrored) s = 1f - s
        out[corner * 2] = s
        out[corner * 2 + 1] = t
    }
    return out
}

/**
 * The GL route of the native view (#562): MediaCodec writes each picture into a texture of this
 * pass, which draws it into the view's own Surface as an EGL window, dimmed while it flashes, at
 * the time the engine aimed it at through `eglPresentationTimeANDROID`.
 *
 * The decoder writes into [codecTarget], whose Surface is this pass's SurfaceTexture. The view's
 * Surface reaches the pass through [viewTarget], which calls [switchTo] from Android's main
 * thread whenever the view's Surface changes. That call never waits on this pass's thread: it
 * takes the lock of [handover], which the pass holds only from making the window current to swapping it,
 * and for one second at most. Destroying the EGL window there lets go of the Surface before
 * `surfaceDestroyed` returns.
 *
 * The picture fills the window, turned and mirrored as [orientation] says, because the view sizes
 * its Surface for the turned picture and hides a container crop itself, as it does for the direct
 * path.
 */
@OptIn(KitePlayerLowLevelApi::class)
internal class ViewGlWindow(
    private val viewTarget: MediaCodecSurfaceTarget,
    /** The flash guard's mode, read at each picture. */
    private val flashGuardOn: () -> Boolean,
    /** A frame's turn and mirror, with the viewer's folded in (#428). */
    private val orientation: (rotationDegrees: Int, mirrored: Boolean) -> Pair<Int, Boolean>,
    /** Called for each picture the window showed, false for one it could not. */
    private val onDrawn: (shown: Boolean) -> Unit,
    /** The view into a 360 degree picture while one is projected, or null to draw flat (#586). */
    private val sphere: () -> ViewSphereLook? = { null },
    /** The part of the stored picture its container shows, which the view into the sphere reads. */
    private val pictureCrop: io.github.yuroyami.kiteplayer.PictureCrop? = null,
) : AutoCloseable, MediaCodecSurfaceTarget.Switcher {
    private val thread = HandlerThread("kiteplayer-view-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val frameConfigurations = FrameConfigurationBook()
    private val ready = CountDownLatch(1)
    private val startup = AtomicReference<Result<Gl>>()
    private val closed = AtomicBoolean(false)

    /** Set when the history of the flash guard must start afresh: a clear, or a mode change. */
    private val guardForgets = AtomicBoolean(false)

    /** The view's Surface. Held from making the window current to its swap, and by [switchTo]. */
    private val handover = SurfaceHandover(SWITCH_TIMEOUT_MILLIS, letGo = ::destroyWindow)

    /** The EGL window on the view's Surface, made at the next draw. Under [handover]. */
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE

    private val gl: Gl
        get() {
            check(ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "the view's GL pass did not start" }
            return requireNotNull(startup.get()).getOrThrow()
        }

    /** Where the decoder of this route writes. Its Surface is this pass's SurfaceTexture. */
    val codecTarget: MediaCodecSurfaceTarget

    init {
        handler.post {
            startup.set(runCatching { Gl.create() })
            ready.countDown()
        }
        val started = try {
            gl
        } catch (failure: Throwable) {
            thread.quitSafely()
            throw failure
        }
        codecTarget = MediaCodecSurfaceTarget(initialSurface = started.decoderSurface)
        started.surfaceTexture.setOnFrameAvailableListener({ drawLatest() }, handler)
        // Takes the view's Surface now, and every change of it from here on.
        viewTarget.bind(this)
    }

    /** Registers the picture MediaCodec is about to release with [timestampNanos]. */
    fun prepareFrame(
        timestampNanos: Long,
        size: VideoSize,
        rotationDegrees: Int,
        mirrored: Boolean,
        generation: Generation,
    ) {
        check(
            frameConfigurations.register(
                timestampNanos,
                FrameConfiguration(size, rotationDegrees, mirrored = mirrored, generation = generation),
            ),
        ) { "the view's GL pass stopped accepting frames" }
    }

    fun cancelFrame(timestampNanos: Long) {
        frameConfigurations.cancel(timestampNanos)
    }

    /** Starts the flash guard's history afresh, as a change of its mode does. */
    fun forgetFlashes() {
        guardForgets.set(true)
    }

    /**
     * Takes the picture off (#530): the pictures on their way are dropped when they arrive and the
     * window shows black. Returns at once.
     */
    fun clear() {
        if (closed.get()) return
        frameConfigurations.discardPending()
        guardForgets.set(true)
        handler.post { runCatching { drawBlack() }.onFailure(::logFailure) }
    }

    /** The last picture drawn, which [redraw] draws again. This pass's thread only. */
    private var lastDrawn: FrameConfiguration? = null

    /**
     * Draws the last picture again, as after a change of the view into a 360 degree picture, so a
     * paused player turns too (#586). Returns at once.
     */
    fun redraw() {
        if (closed.get()) return
        handler.post {
            val configuration = lastDrawn ?: return@post
            val state = startup.get()?.getOrNull() ?: return@post
            runCatching { handover.draw { surface -> drawInto(state, surface, configuration, System.nanoTime()) } }.onFailure(::logFailure)
        }
    }

    /** The last picture drawn, small, without the view's turn and crop (#1668). */
    suspend fun sample(columns: Int, rows: Int): ByteArray? = handler.answer {
        val size = lastDrawn?.size
        val state = startup.get()?.getOrNull()
        if (closed.get() || size == null || state == null) return@answer null
        val small = GlSmallPicture(columns, rows)
        try {
            val rgba = small.read { state.drawPlain(size) }
            glCheck("read the picture small")
            topRowFirst(rgba, columns, rows)
        } finally {
            small.close()
        }
    }

    /** Main thread, under [viewTarget]'s fence. Never waits on this pass's thread. */
    override fun switchTo(snapshot: MediaCodecSurfaceTarget.Snapshot) {
        val next = snapshot.surface?.takeIf { snapshot.isDisplayable }
        if (handover.switchTo(next)) return
        // A draw is stuck in the driver. The next one lets go of the old window and takes the new Surface.
        KiteLog.log(LOG_TAG, "a draw still held the view's Surface $SWITCH_TIMEOUT_MILLIS ms after it changed")
        redraw()
    }

    /** Under [handover]. The context is never current on the window outside that lock. */
    private fun destroyWindow() {
        if (window === EGL14.EGL_NO_SURFACE) return
        val state = startup.get()?.getOrNull() ?: return
        EGL14.eglDestroySurface(state.display, window)
        window = EGL14.EGL_NO_SURFACE
    }

    /** This pass's thread. Draws the picture the SurfaceTexture latched. */
    private fun drawLatest() {
        if (closed.get()) return
        val state = gl
        try {
            state.surfaceTexture.updateTexImage()
        } catch (failure: Exception) {
            logFailure(failure)
            return
        }
        val timestamp = state.surfaceTexture.timestamp
        val matched = frameConfigurations.takeExact(timestamp) ?: return
        repeat(matched.skippedFrames.toInt().coerceAtLeast(0)) { onDrawn(false) }
        val configuration = matched.configuration
        if (configuration.discarded) {
            onDrawn(false)
            return
        }
        state.surfaceTexture.getTransformMatrix(state.transform)
        lastDrawn = configuration
        val shown = try {
            handover.draw { surface -> drawInto(state, surface, configuration, timestamp) }
        } catch (failure: Exception) {
            logFailure(failure)
            false
        }
        onDrawn(shown)
    }

    /** Under [handover]: makes the window on [surface], draws the latched picture into it, and swaps. */
    private fun drawInto(state: Gl, surface: Surface?, configuration: FrameConfiguration, timestamp: Long): Boolean {
        val target = currentWindow(state, surface) ?: return false
        try {
            eglCheck(EGL14.eglMakeCurrent(state.display, target, target, state.context), "make the view's window current")
            val factor = flashFactor(state, configuration.size)
            val width = IntArray(1)
            val height = IntArray(1)
            EGL14.eglQuerySurface(state.display, target, EGL14.EGL_WIDTH, width, 0)
            EGL14.eglQuerySurface(state.display, target, EGL14.EGL_HEIGHT, height, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, width[0].coerceAtLeast(1), height[0].coerceAtLeast(1))
            val look = sphere()
            if (look != null) {
                state.sphere.draw(state.texture, state.transform, look, configuration.size, pictureCrop, width[0], height[0], factor)
            } else {
                val (turn, mirror) = orientation(configuration.rotationDegrees, configuration.mirrored)
                val adjust = dimGlAdjust(null, factor)
                // The window has the picture's turn in it and the picture has not.
                val (across, down) = if (turn % 180 == 0) width[0] to height[0] else height[0] to width[0]
                val small = drawsSmall(configuration.size.width, configuration.size.height, across, down)
                if (small) {
                    state.halfSizes.draw(
                        state.blit, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.texture, state.transform,
                        configuration.size.width, configuration.size.height,
                        state.plainBlit, state.texCoords(turn, mirror), 0, width[0], height[0], adjust,
                        ditherStep = 0f, debandThreshold = 0f, debandRange = 0f, debandGrain = 0f, debandSeed = 0f,
                        linearLight = false, inside = 0f,
                    )
                } else state.blit.draw(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.texture, state.transform,
                    state.texCoords(turn, mirror),
                    configuration.size.width, configuration.size.height,
                    adjust = adjust,
                    ditherStep = 0f, debandThreshold = 0f, debandRange = 0f, debandGrain = 0f, debandSeed = 0f,
                    bicubic = false, linearLight = false,
                )
            }
            glCheck("draw the picture into the view's window")
            // The compositor shows it at the refresh the engine aimed it at (#738).
            EGLExt.eglPresentationTimeANDROID(state.display, target, timestamp)
            eglCheck(EGL14.eglSwapBuffers(state.display, target), "swap the view's window")
            return true
        } finally {
            EGL14.eglMakeCurrent(state.display, state.pbuffer, state.pbuffer, state.context)
        }
    }

    /** Under [handover]: the window on the view's Surface, made now if it is not yet. */
    private fun currentWindow(state: Gl, viewSurface: Surface?): EGLSurface? {
        if (window !== EGL14.EGL_NO_SURFACE) return window
        val surface = viewSurface?.takeIf { it.isValid } ?: return null
        val made = EGL14.eglCreateWindowSurface(state.display, state.config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (made === EGL14.EGL_NO_SURFACE) {
            KiteLog.log(LOG_TAG, "EGL could not take the view's Surface: 0x${EGL14.eglGetError().toString(16)}")
            return null
        }
        window = made
        return made
    }

    /** The flash guard's factor for the latched picture, measured before it is drawn. */
    private fun flashFactor(state: Gl, size: VideoSize): Float {
        val on = flashGuardOn()
        val forget = guardForgets.getAndSet(false)
        if (on != state.guarding || forget) state.guard.reset()
        state.guarding = on
        if (!on) return 1f
        val cells = state.meter.measure { state.drawPlain(size) }
        glCheck("measure the picture for the flash guard")
        return state.guard.factorFor(cells, System.nanoTime())
    }

    private fun drawBlack() {
        if (closed.get()) return
        val state = gl
        handover.draw { surface ->
            val target = currentWindow(state, surface) ?: return@draw
            try {
                eglCheck(EGL14.eglMakeCurrent(state.display, target, target, state.context), "make the view's window current")
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                eglCheck(EGL14.eglSwapBuffers(state.display, target), "swap the view's window")
            } finally {
                EGL14.eglMakeCurrent(state.display, state.pbuffer, state.pbuffer, state.context)
            }
        }
    }

    /**
     * Lets go of the view's Surface and stops the pass. Call it after the decoder that writes into
     * [codecTarget] is closed. Waits for this pass's thread, so never from Android's main thread.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        viewTarget.unbind(this)
        frameConfigurations.close()
        val finished = CountDownLatch(1)
        val posted = handler.post {
            try {
                handover.draw { destroyWindow() }
                startup.get()?.getOrNull()?.release()
            } catch (failure: Throwable) {
                logFailure(failure)
            } finally {
                finished.countDown()
            }
        }
        if (posted) finished.await(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
        thread.join(CLOSE_TIMEOUT_MILLIS)
    }

    private fun logFailure(failure: Throwable) {
        KiteLog.log(LOG_TAG, "the view's GL pass failed: ${failure.stackTraceToString()}")
    }

    /** The pass's EGL and GL objects. Its thread only, apart from the display and the config. */
    private class Gl(
        val display: EGLDisplay,
        val config: EGLConfig,
        val context: EGLContext,
        val pbuffer: EGLSurface,
        val texture: Int,
        val surfaceTexture: SurfaceTexture,
        val decoderSurface: Surface,
        val blit: BlitProgram,
    ) {
        val transform = FloatArray(16)
        val guard = VideoFlashGuard()
        /** Draws the latched picture over the bound framebuffer as it is stored, with no controls. */
        fun drawPlain(size: VideoSize) {
            blit.draw(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture, transform, GlState.TEX_COORDS,
                size.width, size.height,
                adjust = null, ditherStep = 0f, debandThreshold = 0f, debandRange = 0f, debandGrain = 0f,
                debandSeed = 0f, bicubic = false, linearLight = false,
            )
        }

        val meter = GlFlashMeter()
        private val sphereProgram = lazy { SphereViewProgram.create() }
        val sphere: SphereViewProgram by sphereProgram
        val sphereMade: Boolean get() = sphereProgram.isInitialized()
        val halfSizes = HalfSizesGl()
        private val plainProgram = lazy { BlitProgram(linkProgram(GlState.VERTEX_SHADER, GlState.PLAIN_FRAGMENT_SHADER)) }
        val plainBlit: BlitProgram by plainProgram
        var guarding = false
        private val coords = HashMap<Int, ByteBuffer>()

        fun texCoords(turn: Int, mirrored: Boolean): ByteBuffer =
            coords.getOrPut(turn * 2 + if (mirrored) 1 else 0) {
                floatBuffer(*windowTexCoords(turn, mirrored))
            }

        fun release() {
            runCatching { meter.close() }
            runCatching { halfSizes.close() }
            runCatching { if (plainProgram.isInitialized()) GLES20.glDeleteProgram(plainBlit.program) }
            runCatching { GLES20.glDeleteProgram(blit.program) }
            runCatching { if (sphereMade) GLES20.glDeleteProgram(sphere.program) }
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(texture), 0) }
            runCatching { decoderSurface.release() }
            runCatching { surfaceTexture.release() }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
            // Android counts initialisations, so this ends only this pass's own.
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
        }

        companion object {
            fun create(): Gl {
                val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display !== EGL14.EGL_NO_DISPLAY) { "EGL has no display" }
                val version = IntArray(2)
                eglCheck(EGL14.eglInitialize(display, version, 0, version, 1), "initialize")
                var context = EGL14.EGL_NO_CONTEXT
                var pbuffer = EGL14.EGL_NO_SURFACE
                try {
                    val configs = arrayOfNulls<EGLConfig>(1)
                    val count = IntArray(1)
                    eglCheck(
                        EGL14.eglChooseConfig(
                            display,
                            intArrayOf(
                                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
                                EGL14.EGL_RED_SIZE, 8,
                                EGL14.EGL_GREEN_SIZE, 8,
                                EGL14.EGL_BLUE_SIZE, 8,
                                EGL14.EGL_NONE,
                            ),
                            0, configs, 0, configs.size, count, 0,
                        ) && count[0] > 0,
                        "choose config",
                    )
                    val config = requireNotNull(configs[0])
                    context = EGL14.eglCreateContext(
                        display, config, EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
                    )
                    check(context !== EGL14.EGL_NO_CONTEXT) { "EGL could not create a GLES2 context" }
                    pbuffer = EGL14.eglCreatePbufferSurface(
                        display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
                    )
                    check(pbuffer !== EGL14.EGL_NO_SURFACE) { "EGL could not create a pbuffer" }
                    eglCheck(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context), "make the context current")
                    // One ordered pattern in the picture at most, ours; see GlState.create.
                    GLES20.glDisable(GLES20.GL_DITHER)
                    val texture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
                    check(texture != 0) { "GLES could not create an external texture" }
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    glCheck("configure the external texture")
                    val surfaceTexture = SurfaceTexture(texture)
                    val blit = BlitProgram(linkProgram(GlState.VERTEX_SHADER, GlState.FRAGMENT_SHADER))
                    return Gl(display, config, context, pbuffer, texture, surfaceTexture, Surface(surfaceTexture), blit)
                } catch (failure: Throwable) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (pbuffer !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                    if (context !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                    EGL14.eglReleaseThread()
                    throw failure
                }
            }
        }
    }

    private companion object {
        const val LOG_TAG = "KiteViewGl"
        const val START_TIMEOUT_SECONDS = 5L
        const val CLOSE_TIMEOUT_MILLIS = 5_000L

        /** A draw holds the window for a few milliseconds, so only a stuck one outlasts this. */
        const val SWITCH_TIMEOUT_MILLIS = 1_000L
    }
}
