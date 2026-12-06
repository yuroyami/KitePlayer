package io.github.yuroyami.kiteplayer.ffmpeg

/** No filter graph on the web, and the painter converts every layout, so no frame converts here (#740). */
@Suppress("UNUSED_PARAMETER")
internal actual fun platformConvertedLayoutFor(pixelFormatName: String): String? = null
