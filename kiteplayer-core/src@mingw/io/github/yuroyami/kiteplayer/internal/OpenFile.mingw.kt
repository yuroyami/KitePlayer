@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.wcstr
import platform.posix.FILE
import platform.posix._wfopen

// fopen reads a path in the code page of the system, which is seldom UTF-8. A folder with a letter
// outside ASCII was not found, and a file name with one made a second file beside the real one (#1307).
internal actual fun openForReading(path: String): CPointer<FILE>? = _wfopen(path.wcstr, "rb".wcstr)
