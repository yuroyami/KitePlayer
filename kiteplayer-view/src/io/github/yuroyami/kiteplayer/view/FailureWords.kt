@file:OptIn(KitePlayerInternalApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/*
 * What a viewer reads when an item fails (#1729), from the tables of docs/errors.md. Each choice has no
 * else on purpose, so a new kind of error does not compile without a sentence of its own.
 */

/** One short sentence for [error] in English, with no address and no technical text in it. */
internal fun failureText(error: PlaybackError): String = when (error) {
    is PlaybackError.SourceUnavailable -> sourceText(error)
    is PlaybackError.SourceStalled -> "The connection is too slow or was lost"
    is PlaybackError.SchemeUnsupported -> "This kind of link does not play here"
    is PlaybackError.SourceNotSeekable -> "This file cannot be played from here"
    is PlaybackError.NotMedia -> "This is not a video or a sound file"
    is PlaybackError.NoPlayableStream -> "This format does not play here"
    is PlaybackError.DrmUnsupported -> "This is protected and does not play here"
    is PlaybackError.DrmKeyMissing -> "This is protected and cannot be unlocked here"
    is PlaybackError.StoreFailed -> "There is no room to save this"
    is PlaybackError.DownloadRefused -> "This cannot be saved for later"
    is PlaybackError.NotDownloaded -> "Go online or download this first"
    is PlaybackError.DecoderFailed -> "This could not be played further"
    is PlaybackError.AudioDeviceUnavailable -> "The chosen speaker is not available"
    is PlaybackError.RuntimeCompromised -> "Please restart the app"
    is PlaybackError.RendererIncompatible,
    is PlaybackError.ConfigurationInvalid,
    is PlaybackError.Internal,
    -> "This cannot be played"
}

private fun sourceText(error: PlaybackError.SourceUnavailable): String = when (error.reason) {
    SourceFailureReason.NotFound -> "This is not there any more"
    SourceFailureReason.NotAllowed -> when (error.httpStatus) {
        // The server knows the viewer, or does not ask, and says no.
        402, 403, 451 -> "You are not allowed to play this"
        else -> "Please sign in again"
    }
    SourceFailureReason.ServerBusy -> "The service is busy"
    SourceFailureReason.NoNetwork -> "You are offline"
    SourceFailureReason.UnknownHost -> "The service cannot be found"
    SourceFailureReason.NoAnswer -> "The service does not answer"
    SourceFailureReason.CertificateNotTrusted -> "There is no secure connection to the service"
    SourceFailureReason.NoFileAccess -> "The app may not read this file"
    SourceFailureReason.PageNotAllowed, SourceFailureReason.InsecureAddress -> "This cannot play on this page"
    SourceFailureReason.Other -> "This cannot be reached"
}

/** Whether opening the same item again can end better, so the controls offer it. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun retryHelps(error: PlaybackError): Boolean = when (error) {
    is PlaybackError.SourceUnavailable -> when (error.reason) {
        SourceFailureReason.NotFound, SourceFailureReason.CertificateNotTrusted,
        SourceFailureReason.PageNotAllowed, SourceFailureReason.InsecureAddress,
        -> false
        SourceFailureReason.NotAllowed,
        SourceFailureReason.ServerBusy,
        SourceFailureReason.NoNetwork,
        SourceFailureReason.UnknownHost,
        SourceFailureReason.NoAnswer,
        SourceFailureReason.NoFileAccess,
        SourceFailureReason.Other,
        -> true
    }
    // A web page in place of the film is often the login of a hotel network.
    is PlaybackError.NotMedia -> error.contentType != null
    is PlaybackError.SourceStalled,
    is PlaybackError.DrmKeyMissing,
    is PlaybackError.StoreFailed,
    is PlaybackError.NotDownloaded,
    is PlaybackError.DecoderFailed,
    is PlaybackError.AudioDeviceUnavailable,
    is PlaybackError.Internal,
    -> true
    is PlaybackError.SchemeUnsupported,
    is PlaybackError.SourceNotSeekable,
    is PlaybackError.NoPlayableStream,
    is PlaybackError.DrmUnsupported,
    is PlaybackError.DownloadRefused,
    is PlaybackError.RendererIncompatible,
    is PlaybackError.ConfigurationInvalid,
    is PlaybackError.RuntimeCompromised,
    -> false
}
