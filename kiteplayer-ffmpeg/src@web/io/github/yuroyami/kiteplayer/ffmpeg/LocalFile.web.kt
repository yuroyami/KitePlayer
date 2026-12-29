package io.github.yuroyami.kiteplayer.ffmpeg

// A page has no files of its own.
internal actual fun localFileFacts(path: String): LocalFileFacts? = null

internal actual fun openPlainFile(path: String): PlainFile? = null
