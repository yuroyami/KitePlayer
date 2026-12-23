package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.ExperimentalForeignApi
import platform.windows.GetVersion

/** The low byte is the major version, the next one the minor, and the high half the build. */
@OptIn(ExperimentalForeignApi::class)
internal actual fun nativeSystemVersion(): String {
    val packed = GetVersion().toInt()
    return "${packed and 0xFF}.${packed ushr 8 and 0xFF}.${packed ushr 16}"
}
