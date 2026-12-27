@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.CPointer
import platform.posix.FILE
import platform.posix.fopen

internal actual fun openForAppending(path: String): CPointer<FILE>? = fopen(path, "ab")

internal actual fun deleteFile(path: String) {
    platform.posix.remove(path)
}
