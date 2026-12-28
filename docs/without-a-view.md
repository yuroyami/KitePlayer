# Play without a view

A live wallpaper, a second screen, a game engine or a video editor has a surface of its own and no player view. The
player then draws through a **renderer** that you make and attach:

```kotlin
player.attachRenderer(renderer)
```

| Your surface | Renderer |
|---|---|
| An Android `Surface`, any picture shape and subtitles handled for you | `AndroidSurfaceVideoRenderer(surface, convert)`, decodes in software |
| An Android `Surface` that the phone's video decoder fills | `MobileAndroidPlayerViewRendererFactory.create(...)`, then `setSurface` |
| A `CAMetalLayer` on macOS, iOS or tvOS | `MetalVideoRenderer(layer, kiteFFmpegPictureResolver())` |
| An AWT `Canvas` in a Swing window | `DesktopAwtPlayerViewRendererFactory.create(...)`, then `setCanvas` |
| A canvas of a page | `WebCanvasRendererFactory(canvas).create()` |
| Anything else | A `VideoRenderer` of your own, as in [plain pixels](#plain-pixels-on-a-server) |

These rules hold for all of them:

- **You own the surface.** The renderer never releases it. Detach the renderer, close it, and release the surface last.
- **Attach before you open.** A renderer that is there at `open` can bring its own video decoder. One that comes later
  works too, and the picture then starts at the next place where the decoder can change.
- **When the system takes the surface away**, tell the renderer at once, with `setSurface(null)` or `setCanvas(null)`,
  or detach and close a renderer that is made for one surface. The sound plays on. A new surface shows the picture again.
- **The size of the output** goes to the renderer with `setViewport`. The player lays the subtitles out for it.
- **One player draws into one renderer.** Attaching another one takes the picture from the first.

## An Android live wallpaper

The software renderer keeps the shape of the picture, cuts what hangs over, and draws the subtitles. A wallpaper has
one more duty: nothing may run while an app covers it.

<!-- example: kiteplayer-sample-android/src/io/github/yuroyami/kiteplayer/sample/android/WithoutAView.kt#wallpaper -->
```kotlin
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
```

The manifest needs the service with `android.permission.BIND_WALLPAPER` and a `<wallpaper>` description, as in the
manifest of `kiteplayer-sample-android`.

## An Android second screen

Here the phone's video decoder writes straight into the `Surface`, which saves the battery and shows 4K. It fills the
whole `Surface` and knows no shape, so the app gives the view the shape of the film. The subtitles come to `onOverlay` as
images for a view above the picture.

<!-- example: kiteplayer-sample-android/src/io/github/yuroyami/kiteplayer/sample/android/WithoutAView.kt#second screen -->
```kotlin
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
```

A `KitePlayerView` made with the context of the `Presentation` does all of this by itself. Take the surface only when
something else has to draw there too.

## The texture of a game engine

On Android the decoder fills a texture of the engine through a `SurfaceTexture`. The engine draws it with the external
sampler, `samplerExternalOES`, on whatever shape it likes.

<!-- example: kiteplayer-sample-android/src/io/github/yuroyami/kiteplayer/sample/android/WithoutAView.kt#engine texture -->
```kotlin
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
```

The turn of the picture is already in the texture when the decoder applies it. `shape` tells what is left to do. An
engine on another platform takes [plain pixels](#plain-pixels-on-a-server) and uploads them.

## A Metal layer

<!-- example: kiteplayer-sample/src/MetalLayerFilm.kt#metal layer -->
```kotlin
class FilmLayer(private val player: KitePlayer) : AutoCloseable {
    /** Put it into the tree of your window with `addSublayer`. */
    val layer = CAMetalLayer()
    private val renderer = MetalVideoRenderer(layer, kiteFFmpegPictureResolver())

    init {
        player.attachRenderer(renderer)
    }

    /** Call it when the window changes, in points, with the scale of its screen. */
    fun resize(width: Double, height: Double, scale: Double) {
        layer.contentsScale = scale
        layer.drawableSize = CGSizeMake(width * scale, height * scale)
        renderer.setViewport(width.toInt(), height.toInt(), scale.toFloat())
    }

    override fun close() {
        player.detachRenderer(renderer)
        renderer.close()
    }
}
```

The renderer keeps the shape, turns the picture and draws the subtitles. It also sets the format and the colour space
of the layer, and leaves its place and its size to you.

## A Swing window

<!-- example: kiteplayer-sample-desktop/src/io/github/yuroyami/kiteplayer/sample/desktop/WithoutAView.kt#swing window -->
```kotlin
/** Call it on the event thread, as every call of Swing. */
fun filmWindow(player: KitePlayer): JFrame {
    val canvas = object : Canvas() {
        val renderer = DesktopAwtPlayerViewRendererFactory.create { size, turn -> println("the film is $size, turned by $turn") }

        // The canvas has a surface between these two calls only.
        override fun addNotify() {
            super.addNotify()
            renderer.setCanvas(this)
            player.attachRenderer(renderer)
        }

        override fun removeNotify() {
            player.detachRenderer(renderer)
            renderer.setCanvas(null)
            renderer.close()
            super.removeNotify()
        }
    }
    canvas.background = Color.BLACK
    canvas.preferredSize = Dimension(960, 540)
    return JFrame("Film").apply {
        add(canvas)
        pack()
        isVisible = true
    }
}
```

The picture keeps its shape and has its subtitles. A `Canvas` is a native window, so a Swing component cannot lie on
top of it. `KitePlayerAwtView` is the same canvas with controls.

## Plain pixels on a server

A `VideoRenderer` of your own gets each picture at its time:

<!-- example: kiteplayer-sample-desktop/src/io/github/yuroyami/kiteplayer/sample/desktop/WithoutAView.kt#plain pixels -->
```kotlin
/** Gives each picture as rows of red, green, blue and alpha, with the subtitles drawn on it. */
class PixelRenderer(private val onPicture: (rgba: ByteArray, width: Int, height: Int) -> Unit) : VideoRenderer {
    private val buffers = SoftwareConverter.Buffers()

    @Volatile
    private var subtitles: SubtitleOverlay? = null

    /** The size that the player lays the subtitles out for. */
    @Volatile
    override var outputSize: VideoSize? = null
        private set

    override fun supports(format: PlayerPixelFormat): Boolean = format != PlayerPixelFormat.Opaque
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

    // Called at the time of the picture. The frame belongs to the renderer, which closes it once.
    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean = frame.use {
        val size = frame.size
        outputSize = VideoSize(size.width, size.height)
        val rgba = SoftwareConverter.toRgba(frame as KiteFFmpegVideoFrame, buffers)
        subtitles?.let { draw(it, rgba, size.width, size.height) }
        onPicture(rgba, size.width, size.height)
        true
    }

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        subtitles = overlay
    }

    override fun setViewport(width: Int, height: Int, scale: Float) = Unit
    override fun vsyncIntervalNanos(): Long? = null
    override val events: Flow<RendererEvent> = emptyFlow()
    override fun close() = Unit

    /** The colours of a subtitle image are multiplied by its alpha already. */
    private fun draw(overlay: SubtitleOverlay, rgba: ByteArray, width: Int, height: Int) {
        if (overlay.viewportWidth != width || overlay.viewportHeight != height) return
        for (image in overlay.images) {
            val text = image.bitmap.pixels
            for (y in 0 until image.bitmap.height) for (x in 0 until image.bitmap.width) {
                if (image.x + x !in 0 until width || image.y + y !in 0 until height) continue
                val from = (y * image.bitmap.width + x) * 4
                val to = ((image.y + y) * width + image.x + x) * 4
                val behind = 255 - (text[from + 3].toInt() and 0xFF)
                for (part in 0..2) {
                    val mixed = (text[from + part].toInt() and 0xFF) + (rgba[to + part].toInt() and 0xFF) * behind / 255
                    rgba[to + part] = mixed.coerceAtMost(255).toByte()
                }
            }
        }
    }
}
```

- The array is used again for the next picture. Copy what you keep.
- The pixels are as the file stores them. `frame.rotationDegrees`, `frame.mirrored` and `frame.crop` say how to show them.
- A server has no sound device. A film then plays without sound and warns with `TrackDeselected`.
- The player plays at the speed of a viewer. For a few pictures of a film, `player.thumbnailAt` and `player.captureFrame`
  are faster, and `encode` of `kiteplayer-ffmpeg` writes a JPEG or a PNG.

The [SPI cookbook](spi-cookbook.md) has the full contract of a renderer.
