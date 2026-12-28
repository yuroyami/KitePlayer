package io.github.yuroyami.kiteplayer.ffmpeg

/** There is no player on this target, so nobody asks (#1695). */
internal actual suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? = null
