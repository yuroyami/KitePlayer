@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.toKString
import platform.posix.FILE
import platform.posix.errno
import platform.posix.fclose
import platform.posix.strerror

internal actual fun createEmptyFile(path: String) {
    // Appending creates a missing file and leaves an existing one as it is: the file may be the one
    // playing, which the sink refuses only when it declares its streams (#471).
    val file = openForAppending(path)
        ?: throw IllegalArgumentException("cannot create the recording at $path: ${strerror(errno)?.toKString()}")
    fclose(file)
}

/** [path] opened for appending, or null when that fails. Windows needs a call of its own (#1307). */
internal expect fun openForAppending(path: String): CPointer<FILE>?
