package io.github.yuroyami.kiteplayer.ffmpeg

internal actual fun processEnvironment(name: String): String? = System.getenv(name)
