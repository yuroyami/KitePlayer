package io.github.yuroyami.kiteplayer.nfs

import kotlin.time.Duration

/** The server answered a request with a status other than success. */
internal class NfsStatusException(val status: Int, val step: String) :
    Exception("the server answered the $step with ${statusName(status)}")

/** The server refused the call itself, before running it: its credentials, its program or its version. */
internal class NfsRefusedException(message: String, val authStatus: Int = 0) : Exception(message)

/** The server sent something this reader cannot read. */
internal class NfsProtocolException(message: String) : Exception(message)

/** The server did not answer in time. */
internal class NfsTimeoutException(timeout: Duration) : Exception("the server did not answer within $timeout")

internal object NfsStatus {
    const val OK: Int = 0
    const val PERM: Int = 1
    const val NOENT: Int = 2
    const val IO: Int = 5
    const val NXIO: Int = 6
    const val ACCES: Int = 13
    const val NOTDIR: Int = 20
    const val ISDIR: Int = 21
    const val NAMETOOLONG: Int = 63
    const val STALE: Int = 70
    const val BADHANDLE: Int = 10001
    const val BAD_COOKIE: Int = 10003
    const val NOTSUPP: Int = 10004
    const val SERVERFAULT: Int = 10006
    const val JUKEBOX: Int = 10008
}

internal fun statusName(status: Int): String = when (status) {
    NfsStatus.PERM -> "not permitted (1)"
    NfsStatus.NOENT -> "no such file (2)"
    NfsStatus.IO -> "an input or output error (5)"
    NfsStatus.NXIO -> "no such device (6)"
    NfsStatus.ACCES -> "access denied (13)"
    NfsStatus.NOTDIR -> "not a folder (20)"
    NfsStatus.ISDIR -> "a folder (21)"
    NfsStatus.NAMETOOLONG -> "a name too long (63)"
    NfsStatus.STALE -> "a stale file handle (70)"
    NfsStatus.BADHANDLE -> "a bad file handle (10001)"
    NfsStatus.BAD_COOKIE -> "a folder that changed while it was read (10003)"
    NfsStatus.NOTSUPP -> "not supported (10004)"
    NfsStatus.SERVERFAULT -> "a server fault (10006)"
    NfsStatus.JUKEBOX -> "try again later (10008)"
    else -> "status $status"
}
