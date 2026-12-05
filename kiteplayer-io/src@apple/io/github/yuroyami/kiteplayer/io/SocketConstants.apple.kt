@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.EAGAIN
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.O_NONBLOCK
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVBUF
import platform.posix.setsockopt

internal actual val socketNonBlockingFlag: Int = O_NONBLOCK
internal actual val socketOptionLevel: Int = SOL_SOCKET
internal actual val socketReceiveBufferOption: Int = SO_RCVBUF
internal actual val socketErrorOption: Int = SO_ERROR
internal actual val errorInProgress: Int = EINPROGRESS
internal actual val errorWouldBlock: Int = EWOULDBLOCK
internal actual val errorTryAgain: Int = EAGAIN
internal actual val errorInterrupted: Int = EINTR

// Apple has no MSG_NOSIGNAL. It turns SIGPIPE off per socket instead.
internal actual val socketSendFlags: Int = 0

internal actual fun preventSigPipe(fd: Int) {
    memScoped {
        val on = alloc<IntVar>()
        on.value = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
    }
}
