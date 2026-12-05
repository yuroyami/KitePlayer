package io.github.yuroyami.kiteplayer.io

import platform.posix.EAGAIN
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.MSG_NOSIGNAL
import platform.posix.O_NONBLOCK
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_RCVBUF

internal actual val socketNonBlockingFlag: Int = O_NONBLOCK
internal actual val socketOptionLevel: Int = SOL_SOCKET
internal actual val socketReceiveBufferOption: Int = SO_RCVBUF
internal actual val socketErrorOption: Int = SO_ERROR
internal actual val errorInProgress: Int = EINPROGRESS
internal actual val errorWouldBlock: Int = EWOULDBLOCK
internal actual val errorTryAgain: Int = EAGAIN
internal actual val errorInterrupted: Int = EINTR

// Linux turns SIGPIPE off per call.
internal actual val socketSendFlags: Int = MSG_NOSIGNAL

internal actual fun preventSigPipe(fd: Int) = Unit
