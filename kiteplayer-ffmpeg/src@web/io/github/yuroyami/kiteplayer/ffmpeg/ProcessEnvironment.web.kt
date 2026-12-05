package io.github.yuroyami.kiteplayer.ffmpeg

// A page has no process environment, and FFmpeg here has no network protocol to read one.
internal actual fun processEnvironment(name: String): String? = null
