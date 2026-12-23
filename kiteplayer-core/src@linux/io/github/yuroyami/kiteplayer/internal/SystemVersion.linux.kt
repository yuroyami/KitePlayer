package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.uname
import platform.posix.utsname

@OptIn(ExperimentalForeignApi::class)
internal actual fun nativeSystemVersion(): String = memScoped {
    val names = alloc<utsname>()
    if (uname(names.ptr) == 0) names.release.toKString() else "unknown"
}
