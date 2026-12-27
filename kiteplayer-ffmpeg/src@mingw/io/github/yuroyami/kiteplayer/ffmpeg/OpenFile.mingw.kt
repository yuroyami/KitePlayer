@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.wcstr
import platform.posix.FILE
import platform.posix._wfopen
import platform.posix._wremove

// fopen reads a path in the code page of the system, which is seldom UTF-8. A folder with a letter
// outside ASCII was not found, and a file name with one made a second file beside the real one (#1307).
internal actual fun openForAppending(path: String): CPointer<FILE>? = _wfopen(path.wcstr, "ab".wcstr)

internal actual fun deleteFile(path: String) {
    _wremove(path.wcstr)
}
