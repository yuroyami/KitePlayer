// A C long has 32 bits on some platforms of this folder, so it is read as a Long.
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.toKString
import platform.posix.FILE
import platform.posix.SEEK_END
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.strerror

internal actual fun createEmptyFile(path: String): Boolean {
    // Appending creates a missing file and leaves an existing one as it is: the file may be the one
    // playing, which the sink refuses only when it declares its streams (#471).
    val file = openForAppending(path)
        ?: throw IllegalArgumentException("cannot create the recording at $path: ${strerror(errno)?.toKString()}")
    fseek(file, 0, SEEK_END)
    val wasEmpty = ftell(file).toLong() == 0L
    fclose(file)
    return wasEmpty
}

/** [path] opened for appending, or null when that fails. Windows needs a call of its own (#1307). */
internal expect fun openForAppending(path: String): CPointer<FILE>?
