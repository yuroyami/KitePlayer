package io.github.yuroyami.kiteplayer.ffmpeg

/** FFmpeg builds a filter graph here, so the decoder converts what the engine does not model (#740). */
internal actual fun platformConvertedLayoutFor(pixelFormatName: String): String? = convertedLayoutFor(pixelFormatName)
