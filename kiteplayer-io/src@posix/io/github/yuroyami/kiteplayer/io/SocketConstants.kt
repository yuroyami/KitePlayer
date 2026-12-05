package io.github.yuroyami.kiteplayer.io

// The socket constants whose values differ between Apple and Linux, so the shared POSIX code
// cannot name them itself.

internal expect val socketNonBlockingFlag: Int
internal expect val socketOptionLevel: Int
internal expect val socketReceiveBufferOption: Int
internal expect val socketErrorOption: Int
internal expect val errorInProgress: Int
internal expect val errorWouldBlock: Int
internal expect val errorTryAgain: Int
internal expect val errorInterrupted: Int

/** The flags of every `send` and `sendto`. */
internal expect val socketSendFlags: Int

/** Stops a write to a peer that has gone from raising SIGPIPE, where the system does that per socket. */
internal expect fun preventSigPipe(fd: Int)
