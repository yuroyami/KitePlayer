package io.github.yuroyami.kiteplayer.sample.android

import android.app.Presentation
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.service.wallpaper.WallpaperService
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.SoftwareConverter
import io.github.yuroyami.kiteplayer.io.ofAsset
import io.github.yuroyami.kiteplayer.mobile.MobileAndroidPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.output.AndroidSurfaceVideoRenderer
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// The Android examples of docs/without-a-view.md. scripts/check-doc-examples.py compares each marked part with the page.

// example: wallpaper
class FilmWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = FilmEngine()

    private inner class FilmEngine : Engine() {
        private val scope = CoroutineScope(Dispatchers.Main)
        private val player = KitePlayer()
        private var renderer: AndroidSurfaceVideoRenderer? = null

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            holder.setFormat(PixelFormat.RGBX_8888)
            player.setMuted(true)
            player.setLoop(LoopMode.One)
            player.setVideoScale(VideoScale.Fill)
            scope.launch {
                player.open(MediaItem("sync1080p30.mp4", io = MediaIo.ofAsset(assets, "sync1080p30.mp4")))
                if (isVisible) player.play()
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            val buffers = SoftwareConverter.Buffers()
            renderer = AndroidSurfaceVideoRenderer(holder.surface) { frame ->
                SoftwareConverter.toRgba(frame as KiteFFmpegVideoFrame, buffers)
            }.also(player::attachRenderer)
        }

        // Called on every way to the background, so the wallpaper takes no power behind an app.
        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) player.play() else player.pause()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            renderer?.let { gone ->
                player.detachRenderer(gone)
                gone.close()
            }
            renderer = null
        }

        override fun onDestroy() {
            scope.cancel()
            player.close()
            super.onDestroy()
        }
    }
}
// end

// example: second screen
class FilmOnSecondScreen(context: Context, display: Display, private val player: KitePlayer) : Presentation(context, display) {
    private val picture = SurfaceView(context)
    private val renderer = MobileAndroidPlayerViewRendererFactory.create(
        onOverlay = { },
        // The size as it is stored, the turn, and the edges that must not show.
        onVideoGeometry = { size, turn, _ -> picture.post { fit(size.width, size.height, turn) } },
        onScaleMode = { },
    )

    init {
        val screen = FrameLayout(context)
        screen.addView(picture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        setContentView(screen)
        picture.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = renderer.setSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = renderer.setViewport(width, height, 1f)

            // Returns once nothing draws into the Surface any more, as Android asks.
            override fun surfaceDestroyed(holder: SurfaceHolder) = renderer.setSurface(null)
        })
        player.attachRenderer(renderer)
        setOnDismissListener {
            player.detachRenderer(renderer)
            renderer.close()
        }
    }

    /** The decoder fills the whole Surface, so the view gets the shape of the film. */
    private fun fit(width: Int, height: Int, turn: Int) {
        val sideways = turn % 180 != 0
        val shape = if (sideways) height.toFloat() / width else width.toFloat() / height
        val screen = picture.parent as FrameLayout
        val wide = minOf(screen.width, (screen.height * shape).toInt())
        picture.layoutParams = FrameLayout.LayoutParams(wide, (wide / shape).toInt(), Gravity.CENTER)
    }
}

fun showOnSecondScreen(context: Context, player: KitePlayer): FilmOnSecondScreen? {
    val screens = context.getSystemService(DisplayManager::class.java)
    val display = screens.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull() ?: return null
    return FilmOnSecondScreen(context, display, player).also { it.show() }
}
// end

// example: engine texture
/** Make and [update] it on the thread of the engine that has the GL context. [texture] is a `GL_TEXTURE_EXTERNAL_OES`. */
class FilmTexture(texture: Int, private val player: KitePlayer, onSubtitles: (SubtitleOverlay?) -> Unit) : AutoCloseable {
    private val picture = SurfaceTexture(texture)
    private val surface = Surface(picture)
    private val renderer = MobileAndroidPlayerViewRendererFactory.create(
        onOverlay = onSubtitles,
        onVideoGeometry = { size, turn, _ ->
            picture.setDefaultBufferSize(size.width, size.height)
            shape = Triple(size.width, size.height, turn)
        },
        onScaleMode = { },
    )

    /** Width, height and turn of the film, for the rectangle that shows the texture. */
    @Volatile
    var shape: Triple<Int, Int, Int> = Triple(16, 9, 0)
        private set

    init {
        renderer.setSurface(surface)
        player.attachRenderer(renderer)
    }

    /** Once for each frame of the game. [matrix] takes the corners of the rectangle into the texture. */
    fun update(matrix: FloatArray) {
        picture.updateTexImage()
        picture.getTransformMatrix(matrix)
    }

    override fun close() {
        player.detachRenderer(renderer)
        renderer.close()
        surface.release()
        picture.release()
    }
}
// end
