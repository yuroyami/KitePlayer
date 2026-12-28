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
internal fun failureText(error: PlaybackError): String = ENGLISH_WORDS.getValue(failureKey(error))

private val ENGLISH_WORDS by lazy { wordTable("en") }

/** The key of the sentence for [error] in the tables of the words. */
internal fun failureKey(error: PlaybackError): String = when (error) {
    is PlaybackError.SourceUnavailable -> sourceKey(error)
    is PlaybackError.SourceStalled -> "failedStalled"
    is PlaybackError.SchemeUnsupported -> "failedLink"
    is PlaybackError.SourceNotSeekable -> "failedNotSeekable"
    is PlaybackError.NotMedia -> "failedNotMedia"
    is PlaybackError.NoPlayableStream -> "failedFormat"
    is PlaybackError.DrmUnsupported -> "failedProtected"
    is PlaybackError.DrmKeyMissing -> "failedLocked"
    is PlaybackError.StoreFailed -> "failedNoRoom"
    is PlaybackError.DownloadRefused -> "failedNotSaved"
    is PlaybackError.NotDownloaded -> "failedNotDownloaded"
    is PlaybackError.DecoderFailed -> "failedDecoder"
    is PlaybackError.AudioDeviceUnavailable -> "failedSpeaker"
    is PlaybackError.RuntimeCompromised -> "failedRestart"
    is PlaybackError.RendererIncompatible,
    is PlaybackError.ConfigurationInvalid,
    is PlaybackError.Internal,
    -> "failedOther"
}

private fun sourceKey(error: PlaybackError.SourceUnavailable): String = when (error.reason) {
    SourceFailureReason.NotFound -> "failedGone"
    SourceFailureReason.NotAllowed -> when (error.httpStatus) {
        // The server knows the viewer, or does not ask, and says no.
        402, 403, 451 -> "failedNotAllowed"
        else -> "failedSignIn"
    }
    SourceFailureReason.ServerBusy -> "failedBusy"
    SourceFailureReason.NoNetwork -> "failedOffline"
    SourceFailureReason.UnknownHost -> "failedUnknownHost"
    SourceFailureReason.NoAnswer -> "failedNoAnswer"
    SourceFailureReason.CertificateNotTrusted -> "failedNotSecure"
    SourceFailureReason.NoFileAccess -> "failedNoFileAccess"
    SourceFailureReason.PageNotAllowed, SourceFailureReason.InsecureAddress -> "failedPage"
    SourceFailureReason.Other -> "failedNotReached"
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
