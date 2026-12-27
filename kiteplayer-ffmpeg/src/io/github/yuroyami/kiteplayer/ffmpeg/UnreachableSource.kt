package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegError
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason

/**
 * This failure as the error of an item at [uri] that FFmpeg reads itself, a file or a stream of a camera,
 * with the reason that FFmpeg gives, or null when it gives none (#1802).
 */
internal fun FFmpegException.asUnreachable(uri: String): PlaybackException? {
    val answer = (error as? FFmpegError.HttpStatus)?.status
    val reason = when (val error = error) {
        is FFmpegError.FileNotFound -> SourceFailureReason.NotFound
        is FFmpegError.PermissionDenied -> SourceFailureReason.NoFileAccess
        is FFmpegError.ConnectionRefused, is FFmpegError.ConnectionReset -> SourceFailureReason.NoAnswer
        is FFmpegError.HttpStatus -> answer?.let(SourceFailureReason::ofHttpStatus)
            ?: if (error.isServerError) SourceFailureReason.ServerBusy else SourceFailureReason.Other
        // FFmpeg names a host that nobody knows only in its log.
        is FFmpegError.Io -> if (logged.any { "resolve hostname" in it.message }) SourceFailureReason.UnknownHost else return null
        is FFmpegError.AvError -> when {
            "Network is unreachable" in error.message || "Network is down" in error.message -> SourceFailureReason.NoNetwork
            "No route to host" in error.message || "Host is" in error.message -> SourceFailureReason.NoAnswer
            else -> return null
        }
        else -> return null
    }
    return PlaybackException(PlaybackError.SourceUnavailable(uri, this, message, reason, answer))
}

/** The error of an item at [uri] that answered with a web page, which the server called [contentType] (#1802). */
internal fun webPageInPlaceOf(uri: String, contentType: String?): PlaybackException {
    val type = contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() } ?: "text/html"
    return PlaybackException(PlaybackError.NotMedia(uri, "a web page ($type) came in place of the media", type))
}
