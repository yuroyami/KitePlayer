@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.accept
import platform.posix.getsockname
import platform.posix.sockaddr
import platform.posix.socklen_tVar

// These two calls are declared differently on Apple, Linux and Android, so each of them has a copy of this file.
// Android has two copies, because socklen_t is signed on its 32-bit target and unsigned on the others.
internal actual fun boundAddress(fd: Int): ByteArray? = memScoped {
    val bound = ByteArray(128)
    val length = alloc<socklen_tVar>()
    length.value = bound.size.convert()
    val named = bound.usePinned { getsockname(fd, it.addressOf(0).reinterpret<sockaddr>(), length.ptr) }
    bound.takeIf { named == 0 }
}

internal actual fun acceptFrom(fd: Int): Int = accept(fd, null, null)
