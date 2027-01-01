package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri
import io.github.yuroyami.kiteplayer.internal.redactUrisIn
import io.github.yuroyami.kiteplayer.internal.typeName
import io.github.yuroyami.kiteplayer.spi.FrameShape
import kotlin.time.Duration.Companion.milliseconds

/** Why a download refused an address, in [PlaybackError.DownloadRefused] (#1874). */
public enum class DownloadRefusal {
    /** A stream that can still grow. Download it once it has ended. */
    LiveStream,

    /** A list of songs or films, such as an M3U or an XSPF file. [KitePlayer.readPlaylist] reads the items to download. */
    ListOfItems,

    /** A Smooth Streaming manifest. The player plays it, and a download does not take it. */
    SmoothStreaming,

    /** The sound alone was asked for, and it is only there inside the picture, or nothing says that the file has no picture (#1886). */
    PictureInside,

    /** An item of several files, which has [MediaItem.parts] (#1686). Download each file as an item of its own. */
    SeveralFiles,
}

/**
 * A failure that stopped playback.
 *
 * The rule that keeps this honest: **an error always stops playback and a warning never does.**
 * There is no third category and no silent degradation. If the engine can continue, it emits a
 * [PlaybackWarning] and continues. A viewer must never lose playback because one subtitle track
 * was malformed, and a developer must never discover a software-decode fallback by noticing the
 * fan.
 */
public sealed class PlaybackError {
    public abstract val message: String
    public open val cause: Throwable? = null

    /**
     * The type and the [message], with every URI cut to its file name. Final, so no subclass prints
     * its fields: a data class would print a signed URL whole, and errors are what apps log.
     */
    final override fun toString(): String = "${typeName(this)}: ${redactUrisIn(message)}"

    /**
     * The bytes could not be reached at all: no such file, refused connection, permission denied.
     *
     * [reason] says which, on every platform in the same way, so an app can tell a film that is gone from
     * a lost connection (#1802). [httpStatus] is the answer of the server when there was one, and
     * [retryAfter] the time that it asked to wait before another try. All three come from [cause] unless
     * they are given.
     */
    public data class SourceUnavailable(
        val uri: String,
        override val cause: Throwable?,
        val detail: String? = null,
        val reason: SourceFailureReason = cause?.sourceFailure()?.reason ?: SourceFailureReason.Other,
        val httpStatus: Int? = cause?.sourceFailure()?.httpStatus,
        val retryAfterMillis: Long? = cause?.sourceFailure()?.retryAfterMillis,
    ) : PlaybackError() {
        /** The constructor from before [reason], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public constructor(uri: String, cause: Throwable?, detail: String? = null) :
            this(uri, cause, detail, reason = cause?.sourceFailure()?.reason ?: SourceFailureReason.Other)

        /** The time that the server asked to wait before another try, or null when it named none. */
        public val retryAfter: kotlin.time.Duration? get() = retryAfterMillis?.milliseconds

        /** The copy from before [reason], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public fun copy(uri: String = this.uri, cause: Throwable? = this.cause, detail: String? = this.detail): SourceUnavailable =
            copy(uri = uri, cause = cause, detail = detail, reason = reason)

        override val message: String get() = "cannot open ${redactUri(uri)}" + (detail?.let { ": ${redactUrisIn(it)}" } ?: "")
    }

    /**
     * The item's address has a scheme this build has no way to open, such as `srt://` or
     * `rtmps://`, or `rtsp://` on the web, where the player has no sockets of its own. Nothing was
     * sent over any network: the address was refused for its scheme alone.
     *
     * The same address fails the same way every time in this build, which is what separates it
     * from [SourceUnavailable], where the bytes could not be reached this time. [scheme] is the
     * address's scheme in lower case, without its colon, and [detail] may say what would open it.
     * [MediaItem]'s documentation lists the schemes each platform opens.
     */
    public data class SchemeUnsupported(
        val uri: String,
        val scheme: String,
        val detail: String? = null,
    ) : PlaybackError() {
        override val message: String
            get() = "this build cannot open $scheme addresses: ${redactUri(uri)}" + (detail?.let { ". ${redactUrisIn(it)}" } ?: "")
    }

    /**
     * The file at [uri] is an MP4 or MOV file with no index before its media, and its source
     * cannot seek, so the player cannot reach an index at the end and then go back (#1889). A pipe, a stream of
     * bytes and a server that answers no byte ranges are such sources. The file plays from a source that can
     * seek, and from any source once it is written with its index first, as FFmpeg does with
     * `-movflags +faststart`. A file that was cut has no index at all, and only a source that can seek
     * tells that apart.
     */
    public data class SourceNotSeekable(val uri: String) : PlaybackError() {
        override val message: String
            get() = "${redactUri(uri)} has its index after its media, and its source cannot seek to it; " +
                "write the file with its index first, or give the player a source that can seek"
    }

    /**
     * The source stopped answering: a read waited [stalledFor] without a packet or a byte, which is
     * at least `BufferPolicy.stallTimeout`. The engine interrupted the read and ended the session.
     * The same media may play when the network recovers.
     */
    public data class SourceStalled(val uri: String, val stalledFor: kotlin.time.Duration) : PlaybackError() {
        override val message: String get() = "no data from ${redactUri(uri)} for $stalledFor"
    }

    /**
     * The media is a stream under digital rights management that this player cannot play (#624): an
     * HLS, DASH or Smooth Streaming stream that names a protection system. The keys of
     * [MediaItem.drm] unlock HLS and DASH with segments in fragmented MP4, and nothing else (#1514).
     * [system] names the protection when the media states it, such as Widevine, FairPlay, PlayReady
     * or `SAMPLE-AES-CTR`, and is null when it does not. Refused before any of the protected media
     * is decoded, so an application can say that protected content is not supported, or hand the item
     * to a platform player, rather than show noise. A stream that starts clear fails with it after its
     * clear part, at [PlayerSnapshot.protectedFrom] (#1522).
     */
    public data class DrmUnsupported(val uri: String, val system: String? = null) : PlaybackError() {
        override val message: String
            get() = "${redactUri(uri)} is protected" + (system?.let { " by $it" } ?: "") +
                ", and digital rights management is not supported"
    }

    /**
     * The media is protected, and the keys of [MediaItem.drm] do not hold one that it needs. [keyId]
     * names that key as 32 lower-case hexadecimal digits, or is null when it is not known.
     */
    public data class DrmKeyMissing(val uri: String, val keyId: String?) : PlaybackError() {
        override val message: String
            get() = "${redactUri(uri)} is protected, and no key was given for " +
                (keyId?.let { "the key id $it" } ?: "a key id it needs")
    }

    /**
     * The player is offline ([NetworkConfig.offline]) and [resource], a playlist, a manifest, a
     * segment or a key that [uri] needs, is not in [NetworkConfig.downloadStore] (#680). No request
     * was made. Download the item with `KiteDownloads.download`, or play it with the network on.
     * Both addresses are cut to their file names when printed.
     */
    public data class NotDownloaded(val uri: String, val resource: String) : PlaybackError() {
        override val message: String
            get() = "${redactUri(uri)} is not downloaded: ${redactUri(resource)} is not in the download store"
    }

    /**
     * The download store could not keep or read what `KiteDownloads.download` gave it for [uri], as
     * when the disk is full (#1286). The server is not to blame, so another try fails the same way
     * until the storage has room. [cause] is the failure of the storage and [detail] its text. Only
     * a download ends with this error: playback goes on without its store.
     */
    public data class StoreFailed(
        val uri: String,
        override val cause: Throwable?,
        val detail: String? = null,
    ) : PlaybackError() {
        override val message: String get() = "cannot store ${redactUri(uri)}" + (detail?.let { ": ${redactUrisIn(it)}" } ?: "")
    }

    /**
     * `KiteDownloads.download` refused [uri], because what the address holds cannot be downloaded
     * (#1874). [reason] says what it holds, so an app can check it without reading the text. Nothing is
     * wrong with the settings, and the same address is refused again. Only a download ends with this
     * error: the player may well play the address.
     */
    public data class DownloadRefused(val uri: String, val reason: DownloadRefusal) : PlaybackError() {
        override val message: String
            get() = "cannot download ${redactUri(uri)}: " + when (reason) {
                DownloadRefusal.LiveStream -> "it is live, and only a finished stream can be downloaded"
                DownloadRefusal.ListOfItems -> "it is a list of items, so load the list and download each item of it"
                DownloadRefusal.SmoothStreaming -> "it is a Smooth Streaming manifest, and a download takes HLS, DASH and plain files"
                DownloadRefusal.PictureInside -> "only its sound was asked for, and that does not come without the picture"
                DownloadRefusal.SeveralFiles -> "it has several files, so download each of them as an item of its own"
            }
    }

    /**
     * The bytes were reached and are not media the demuxer recognises.
     *
     * [contentType] is set when a web page came in place of the film, and is what the server called it,
     * such as `text/html` (#1802). That is often the page where a hotel network or a service asks the
     * viewer to sign in.
     */
    public data class NotMedia(
        val uri: String,
        val detail: String? = null,
        val contentType: String? = null,
    ) : PlaybackError() {
        /** The constructor from before [contentType], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public constructor(uri: String, detail: String? = null) : this(uri, detail, contentType = null)

        /** The copy from before [contentType], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public fun copy(uri: String = this.uri, detail: String? = this.detail): NotMedia =
            copy(uri = uri, detail = detail, contentType = contentType)

        override val message: String
            get() = "not a recognised media format: ${redactUri(uri)}" + (detail?.let { ": ${redactUrisIn(it)}" } ?: "")
    }

    /** The container was read and holds nothing this build can play. */
    public data class NoPlayableStream(val streams: List<TrackInfo>) : PlaybackError() {
        override val message: String
            get() = "no playable stream among ${streams.size}: " +
                streams.joinToString { "${it.kind}/${it.codec}" }
    }

    /** A decoder opened and then failed in a way that cannot be recovered from. */
    public data class DecoderFailed(
        val codec: String,
        val detail: String,
        override val cause: Throwable? = null,
    ) : PlaybackError() {
        override val message: String get() = "decoder $codec failed: $detail"
    }

    /**
     * A shutdown did not complete inside its deadline, or stopped part way, so part of the pipeline
     * may still be running or still hold resources.
     *
     * A native call that has wedged cannot be killed from inside the process. When teardown exceeds its
     * bound the honest answer is this, not a successful close: the caller learns that the runtime is
     * compromised and that resources may still be held, which is information it can act on. Reporting
     * success and leaking a thread is what leaves an application with a mystery instead. A release
     * step that refuses is a warning, `PlaybackWarning.ResourcesNotReleased`, and the steps after it
     * still run; this is the report for a release that could not go on to them.
     */
    public data class RuntimeCompromised(val detail: String) : PlaybackError() {
        override val message: String get() = "shutdown did not complete: $detail"
    }

    /**
     * The player was asked to exist without something it cannot invent, or against a runtime it cannot
     * use, or an item it was asked to open sets one option twice.
     *
     * [detail] names the case. They are, today:
     *
     * - A missing backend. Kotlin/Native has no classpath service lookup, so there is no such thing as
     *   finding the platform's decoder or its audio device at runtime, and whoever creates the player
     *   passes both in. Saying so as a typed error is the alternative to reflection, and it names what
     *   to pass rather than failing later with a null.
     * - An FFmpeg runtime that does not match the headers the native layer was compiled against.
     *   Nothing about that failure depends on the media: every file fails, the next file will fail
     *   too, and retrying is pointless, which is what separates it from [SourceUnavailable]. The
     *   detail carries both version columns for all six libraries and one actionable sentence.
     * - An item that sets one FFmpeg option through a typed field, such as [MediaItem.formatHint] or
     *   [MediaItem.demux], and through [MediaItem.openOptions] as well. The FFmpeg backend refuses it
     *   at open, and the detail names the option and the field.
     * - An item whose [MediaItem.headers] holds a line break in a name or a value.
     * - A [MediaItem.audioFilter] where FFmpeg runs no filters, as in the async codec modules of the web.
     * - A probe depth smaller than FFmpeg reads at least.
     * - A clip that starts past the end of the media.
     */
    public data class ConfigurationInvalid(val detail: String) : PlaybackError() {
        override val message: String get() = "the player cannot be built as configured: $detail"
    }

    /**
     * The audio output device the player was bound to cannot be opened: it has gone away, or the
     * platform does not let an application choose one. A bound device that disappears during
     * playback fails the player with this error too. [device] is the id the player was given.
     */
    public data class AudioDeviceUnavailable(val device: String, val detail: String) : PlaybackError() {
        override val message: String get() = "the audio output device $device cannot be opened: $detail"
    }

    /**
     * The renderer cannot show the frames the running video decoder makes, so the attach was refused
     * and the renderer attached before stays. [renderer] names the refused one.
     */
    public data class RendererIncompatible(val renderer: String, val frames: FrameShape) : PlaybackError() {
        override val message: String get() = "the renderer $renderer cannot show $frames frames"
    }

    /** The engine hit a state it does not know how to leave. This is always a bug here. */
    public data class Internal(val detail: String, override val cause: Throwable? = null) : PlaybackError() {
        override val message: String get() = "internal error: $detail"
    }
}

/**
 * What a suspending player command throws when playback failed.
 *
 * The value is the whole of the information; this class exists because a suspending function that
 * cannot deliver a result has to throw, and because a caller writing `try` around `open` wants one
 * type to catch. Nothing else in the engine throws it.
 *
 * Cancellation is never converted into one of these. A caller that cancels its own coroutine gets a
 * [kotlin.coroutines.cancellation.CancellationException], because cancellation is not a playback
 * failure and turning it into one breaks every structured-concurrency rule the caller relies on.
 *
 * The `cause` of this exception holds no address. [PlaybackError.cause] is the exception as it was thrown.
 */
public class PlaybackException(public val error: PlaybackError) : Exception(error.message, error.cause?.let(::withoutAddresses))

/**
 * [cause], or a stand-in for it with every address cut to its file name. An HTTP engine quotes the whole
 * address in its message, and a stack trace prints each cause. [PlaybackError.cause] keeps the original.
 */
private fun withoutAddresses(cause: Throwable): Throwable {
    var at: Throwable? = cause
    repeat(MAX_CAUSES) {
        val now = at ?: return cause
        if ("://" in now.toString()) return RedactedCause(redactUrisIn(cause.toString()))
        at = now.cause
    }
    return cause
}

private const val MAX_CAUSES = 16

private class RedactedCause(message: String) : Exception(message)

/**
 * Something went wrong and playback continued.
 *
 * Every warning names a degradation the developer would otherwise have to discover by measurement.
 */
public sealed class PlaybackWarning {
    public abstract val message: String

    /** The type and the [message], with every URI cut to its file name, as for [PlaybackError]. */
    final override fun toString(): String = "${typeName(this)}: ${redactUrisIn(message)}"

    /**
     * The warning as key and value pairs, for a structured log sink.
     *
     * `warning` is always this class's own simple name, so a backend can group by it without
     * parsing a sentence. Subclasses add whatever they carry that is worth querying on: a stream
     * index, a track id, a detail. Anything that is only prose stays in [message].
     */
    public open val fields: Map<String, String>
        get() = mapOf("warning" to (typeName(this) ?: "PlaybackWarning"))

    /**
     * The attached renderer reported an unrecoverable failure through its own event feed. The
     * player detached it, and playback continues without a picture until another is attached.
     */
    public data class RendererFailed(val detail: String) : PlaybackWarning() {
        override val message: String get() = "the renderer failed: $detail"
    }

    /**
     * The attached renderer could not draw a picture or a subtitle image, for the reason in
     * [detail]. It stays attached and gets the next one (#1391). Sent once for each reason of an
     * item; the renderer counts every one in its `failedFrames`.
     */
    public data class FrameNotDrawn(val detail: String) : PlaybackWarning() {
        override val message: String get() = "a picture was not drawn: $detail"
    }

    /**
     * Open options the demuxer never consumed: a typo'd key, or one this protocol does
     * not take. The open succeeded; the option did nothing, and pretending otherwise is how a
     * configuration bug survives for months.
     */
    public data class OptionsUnused(val keys: List<String>) : PlaybackWarning() {
        override val message: String get() = "open options not consumed by the demuxer: $keys"
    }

    /**
     * An interlaced stream plays without deinterlacing, although [PlayerConfig.deinterlace] asked
     * for it, because this build has no deinterlacing filter: the web build has no filters at all.
     */
    public data class DeinterlaceUnavailable(val codec: String, val detail: String) : PlaybackWarning() {
        override val message: String get() = "cannot deinterlace $codec: $detail"
    }

    /** A hardware decoder was unavailable or failed and policy allowed playback to continue in software. */
    public data class HardwareDecodeUnavailable(val codec: String, val reason: String) : PlaybackWarning() {
        override val message: String get() = "hardware decode unavailable for $codec: $reason"
    }

    /**
     * Frames are being dropped to keep up with the clock.
     *
     * Emitted from the stats tick when 5 or more frames were dropped since the previous one, so the
     * rate limit is `PlayerConfig.statsInterval`. [droppedInLastSecond] counts the drops of that whole
     * interval. It is one second by default, which gives the property its name, and two seconds with
     * [PlaybackProfile.Battery] (#1290). The running total is also in `PlaybackStats.droppedFramesLate`
     * for a caller who would rather diff two samples.
     */
    public data class FrameDropping(val droppedInLastSecond: Int) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("dropped" to droppedInLastSecond.toString())

        override val message: String get() = "dropping frames: $droppedInLastSecond since the last statistics"
    }

    /**
     * The audio device restarted, changed or was replaced.
     *
     * Emitted when the sink reports `AudioSinkEvent.DeviceLost` (detail prefixed "device lost: ") or
     * `AudioSinkEvent.DeviceChanged`. **It reports; it does not mean the engine recovered.** Treat
     * it as an observation, not a repair. It is also emitted when a sink asked for another format
     * and no new output could be opened, with the old one still playing. The same holds for a chosen
     * audio track whose format no output opens for. A new output that did open is
     * `PlayerEvent.AudioFormatChanged` and no warning. `AudioSinkEventTest` pins exactly
     * which events reach here and which are dropped.
     */
    public data class AudioDeviceChanged(val detail: String) : PlaybackWarning() {
        override val message: String get() = "audio device changed: $detail"
    }

    /**
     * The audio device ran out of data.
     *
     * Emitted from the stats tick on the RISING EDGE of the player-level underrun total, so a reopen
     * cannot silently re-baseline it, and [totalSoFar] is that whole-player total rather than this
     * session's. The same number is in `PlaybackStats.audioUnderruns`. Note the sink's own
     * `AudioSinkEvent.Underrun` is a different path and surfaces as [AudioDeviceUnderrun].
     */
    public data class AudioUnderrun(val totalSoFar: Long) : PlaybackWarning() {
        override val message: String get() = "audio underrun, $totalSoFar so far"
    }

    /**
     * A server refused an address of the item with [status], 401 or 403, after it opened, as one does
     * when a signed address expires, and the player opened the item again through its resolver or
     * its `io` factory, at the position it had reached (#453). [uri] is the refused address's file
     * name alone, so no token of a signed address shows. The picture holds for that moment. The player does this once until playback
     * has moved on, so a resolver that hands out the refused address again ends in the server's
     * answer as before.
     */
    public data class AddressRenewed(val uri: String, val status: Int) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("uri" to uri, "status" to status.toString())

        override val message: String
            get() = "$uri was refused with $status, so the item was opened again for a fresh address"
    }

    /**
     * The address [uri] of the item failed with [error], and the player goes on with the next one of [MediaItem.mirrors]
     * (#1743). [uri] is the file name alone, so no token of a signed address shows.
     */
    public data class AddressFailed(val uri: String, val error: PlaybackError) : PlaybackWarning() {
        override val message: String get() = "$uri failed, so another address of the item plays: ${error.message}"

        override val fields: Map<String, String>
            get() = super.fields + mapOf("uri" to uri, "error" to (typeName(error) ?: "PlaybackError"))
    }

    /**
     * The item failed with [error] for the network, and the player waits to open it again, as
     * [NetworkConfig.recovery] asks (#461). Once for each wait; [PlayerSnapshot.reconnecting] is
     * true while it lasts.
     */
    public data class Reconnecting(val error: PlaybackError) : PlaybackWarning() {
        override val message: String get() = "the item failed for the network and will be opened again: ${error.message}"

        override val fields: Map<String, String>
            get() = super.fields + mapOf("error" to (typeName(error) ?: "PlaybackError"))
    }

    /**
     * The item is marked as still being written ([MediaItem.growth]), but nothing gave it a reader:
     * it has no `io` of its own, and no installed provider serves its address, which for a local
     * path is one that serves local files, so it plays as the file stood when it opened (#430).
     * Adding `kiteplayer-io`, or giving the item an `io` factory, cures it. [uri] is the file's name
     * alone.
     */
    public data class GrowthUnavailable(val uri: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("uri" to uri)

        override val message: String
            get() = "$uri is still being written, but nothing installed reads it as it grows, so it plays as it stood at the open"
    }

    /**
     * The reader lost its connection to the source at byte [position] and is connecting again,
     * for the [attempt]-th time in one read. [detail] says what failed. Playback waits meanwhile,
     * and it fails only when the reader gives up or `BufferPolicy.stallTimeout` passes.
     */
    public data class SourceReconnecting(val position: Long, val attempt: Int, val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("position" to position.toString(), "attempt" to attempt.toString())

        override val message: String
            // The detail may quote a signed URL, from this library or from the HTTP engine (#241).
            get() = "the connection to the source dropped at byte $position; reconnecting, attempt $attempt: " +
                redactUrisIn(detail)
    }

    /** An [AudioTap] threw. It was detached so the sound could carry on, and [detail] is what it threw. */
    public data class AudioTapFailed(val detail: String) : PlaybackWarning() {
        override val message: String get() = "an audio tap failed and was detached: $detail"
    }

    /** An [AudioEffect] threw or broke its rules. It was taken out so the sound could carry on, and [detail] says why. */
    public data class AudioEffectFailed(val detail: String) : PlaybackWarning() {
        override val message: String get() = "an audio effect failed and was taken out: $detail"
    }

    /**
     * The DEVICE reported that it ran dry, through the sink's own event feed.
     *
     * A different path from [AudioUnderrun]: that one is the engine's ring arithmetic on its
     * stats tick, this one is the platform speaking for itself. Warned
     * once per session, because a stuttering device would otherwise bury every other warning a caller
     * is listening for.
     */
    public data class AudioDeviceUnderrun(val detail: String) : PlaybackWarning() {
        override val message: String get() = "the audio device reported an underrun: $detail"
    }

    /**
     * The device never reported its buffer empty at the end of the media, so the drain was bounded out.
     *
     * What that means in practice is a device that went away while it still held sound: unplugged,
     * taken by another application, or a session interrupted. Playback is over either way, and the last
     * fraction of a second may not have been heard. Polling a lost device for ever instead is how a
     * player ends up never finishing a file.
     */
    public data class AudioDrainIncomplete(val detail: String) : PlaybackWarning() {
        override val message: String get() = "the audio drain did not complete: $detail"
    }

    /**
     * The sink cannot report its latency usefully, so the audio clock is counted rather than
     * measured and synchronisation is approximate. Emitted once per sink.
     */
    public data class AudioLatencyUnreliable(val detail: String) : PlaybackWarning() {
        override val message: String get() = "audio latency is not measurable: $detail"
    }

    /**
     * The audio output refused [requested] (#1008), so the player plays PCM, as
     * [PlayerSnapshot.audioOutput] says. Emitted once per player.
     */
    public data class AudioOutputModeRefused(val requested: AudioOutputMode, val detail: String) : PlaybackWarning() {
        override val message: String get() = "the audio output refused $requested and plays PCM: $detail"
    }

    /**
     * The decoder started producing a different audio format part way through the same stream.
     *
     * The player handles it: the conversion stage is keyed on what the decoder produces, so it is
     * rebuilt on the buffer that changed and the device keeps the format it agreed to. The device
     * is NOT reopened, which is deliberate. Reopening would gap the sound, and there is nothing to
     * gain from it while the conversion is exact. A track that the caller chooses is no such change:
     * the output opens in its format, and nothing is warned about.
     *
     * It is a warning because it is otherwise invisible. A stream that switches from 48 kHz to
     * 44.1 kHz sounds the same and quietly adds a resampler for the rest of the file, and the only
     * way anyone found out was by noticing it in a profile. Concatenated files and some broadcast
     * captures do this.
     *
     * Once per change, not once per buffer.
     */
    public data class AudioSourceFormatChanged(
        val fromSampleRate: Int,
        val fromChannels: Int,
        val toSampleRate: Int,
        val toChannels: Int,
    ) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf(
                "from" to "${fromSampleRate}Hz/${fromChannels}ch",
                "to" to "${toSampleRate}Hz/${toChannels}ch",
            )

        override val message: String
            get() = "the decoder changed audio format mid-stream, from ${fromSampleRate}Hz " +
                "${fromChannels}ch to ${toSampleRate}Hz ${toChannels}ch; converting, device unchanged"
    }

    /**
     * HDR was rolled off to standard dynamic range so this display can show it. Once per open.
     *
     * Not a defect and not a fallback: PQ and HLG carry more range than an SDR panel can present,
     * so a player either tone maps or shows a flat, dull picture. This says which happened, because
     * a viewer comparing two devices deserves to know the picture was CHANGED for one of them.
     *
     * **Emitted where tone mapping ENGAGES, never from the stream's metadata.** That distinction is
     * the whole point of the type: a path that hands HDR straight to a display which can show it
     * (the Android MediaCodec interop tier today, HDR passthrough when it lands) must stay SILENT,
     * and metadata-based emission cannot tell those apart. It arrives as
     * [io.github.yuroyami.kiteplayer.spi.RendererEvent.ToneMapEngaged] from the renderer that did it.
     */
    public data class HdrToneMapped(val transfer: String, val streamIndex: Int) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("transfer" to transfer, "stream" to streamIndex.toString())

        override val message: String
            get() = "HDR ($transfer) tone mapped to standard dynamic range for this display on " +
                "stream $streamIndex"
    }

    /**
     * The colour of this stream is APPROXIMATED, and it is shown anyway. Emitted once per stream.
     *
     * Two cases today. Both need the transfer function inside the conversion loop, which is the
     * colour-managed pipeline this engine does not have, so neither is fixable by rolling off a curve:
     *
     * - BT.2020 constant luminance encodes luma AFTER the transfer function rather than before it, so
     *   the non-constant luminance matrix every conversion path here runs is the wrong inverse for it
     *   and chroma-heavy areas shift.
     * - ICtCp is not a YCbCr matrix at all. Its inverse runs the PQ curve between two matrices, so
     *   every conversion path here uses the BT.709 matrix instead and the colours shift.
     *
     * Metadata-based on purpose, unlike [HdrToneMapped]: the approximation is a property of the
     * conversion the engine WILL do, it is known at open, and it is true of every path that
     * converts at all.
     *
     * The FFmpeg backend has a third case. It converts grey video deeper than 8 bits, such as 16-bit
     * grey, to 8-bit RGBA, because the engine does not model that layout. It says so at the first
     * such frame.
     *
     * A renderer can also report a limit of its own conversion, through
     * [io.github.yuroyami.kiteplayer.spi.RendererEvent.ColorApproximated], which arrives when the
     * first frame it cannot draw exactly is drawn.
     */
    public data class ColorApproximated(val detail: String) : PlaybackWarning() {
        override val message: String get() = "colour approximated: $detail"
    }

    /**
     * The player never emits this warning, because every built-in display path tone maps HDR. Handle
     * [HdrToneMapped] and [ColorApproximated] instead. A caller that takes raw frames and converts
     * them itself gets them without tone mapping. The type stays so that code that names it compiles.
     */
    @Deprecated(
        "The engine tone maps HDR. Handle HdrToneMapped and ColorApproximated instead.",
        ReplaceWith("ColorApproximated(detail)"),
    )
    public data class TonemappingUnavailable(val detail: String) : PlaybackWarning() {
        override val message: String get() = "no tone mapping: $detail"
    }

    /**
     * The source's channel layout could not be identified well enough to mix by speaker, so the
     * layout was guessed from the channel count or the channels were passed through in source order.
     * Emitted once per audio format.
     */
    public data class ChannelLayoutUnknown(val channels: Int, val detail: String) : PlaybackWarning() {
        override val message: String get() = "unknown channel layout for $channels channels: $detail"
    }

    /**
     * A crop the container states for stream [streamIndex] leaves nothing of its pictures, or has a
     * negative count, so the pictures are shown whole (#497). Emitted once each time the stream is
     * opened. See
     * [PictureCrop].
     */
    public data class CropIgnored(val streamIndex: Int, val detail: String) : PlaybackWarning() {
        override val message: String get() = "crop ignored on stream $streamIndex: $detail"
    }

    /** Timestamps in the stream are broken and the engine is compensating. */
    public data class BadTimestamps(val detail: String) : PlaybackWarning() {
        override val message: String get() = "compensating for bad timestamps: $detail"
    }

    /** A non-essential track failed and was deselected. */
    public data class TrackDeselected(val track: TrackId, val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("track" to track.toString(), "detail" to detail)

        override val message: String get() = "deselected $track: $detail"
    }

    /**
     * The container declared one thing about a stream and its decoder produced another.
     *
     * Not an error: the file plays, and the decoded value is the one in force. It is told because
     * this disagreement is what a viewer meets as a wrong-sized picture, or as an audio device
     * opened for a rate nothing feeds. One warning per disagreeing field, once per open.
     */
    public data class ContainerDeclarationDiverged(
        val streamIndex: Int,
        val field: String,
        val declared: String,
        val decoded: String,
    ) : PlaybackWarning() {
        // `this.field` is spelled out because inside an accessor the bare name `field` is
        // Kotlin's backing-field keyword. Written bare, the compiler reads this property as having
        // a backing field it never initialises, and reports that against a DIFFERENT property.
        override val message: String
            get() = "stream $streamIndex: the container declared ${this.field} $declared, " +
                "the decoder produced $decoded"
    }

    /**
     * An external subtitle could not be read or parsed, so it was skipped.
     *
     * The open never fails over a subtitle: a film that plays without its captions beats a film
     * that does not play. This says which file and why, in a shape an application can act on.
     */
    public data class SubtitleSourceUnreadable(
        val uri: String,
        val reason: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the external subtitle ${redactUri(uri)} was skipped: ${redactUrisIn(reason)}"
    }

    /**
     * The external audio input at [uri] could not be opened, or holds no audio track, so the item
     * plays without its tracks (#392). See [AudioSource].
     */
    public data class AudioSourceUnreadable(
        val uri: String,
        val reason: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the external audio ${redactUri(uri)} was left out: ${redactUrisIn(reason)}"
    }

    /**
     * A part of the ordered edition that plays could not be played, so the timeline leaves it out
     * and closes up around it (#501): no file holds the segment [segmentUid] it names, or its link
     * leads back to a segment already on the way, or nests deeper than four links. [chapter] is the
     * part's chapter name, or null when it has none, and [detail] says which it was. Told once for
     * each segment at each open. See [MediaItem.linkedFiles].
     */
    public data class EditionPartLeftOut(
        val segmentUid: String,
        val chapter: String?,
        val detail: String,
    ) : PlaybackWarning() {
        override val message: String
            get() = "a part of the edition${chapter?.let { " ($it)" }.orEmpty()} was left out: segment $segmentUid, $detail"

        override val fields: Map<String, String>
            get() = super.fields + ("segmentUid" to segmentUid)
    }

    /**
     * The picture controls of [KitePlayer.setVideoAdjustments] are set, and the attached [renderer]
     * does not draw them, or draws all but the gamma (#610, #1424). Told once for each renderer while
     * a control that it does not draw is other than the neutral one. The snapshot still reports what was set.
     */
    public data class PictureControlsUnavailable(val renderer: String) : PlaybackWarning() {
        override val message: String
            get() = "picture controls are set that the renderer $renderer does not draw"
    }

    /**
     * The flash guard is on, and the attached renderer cannot dim the pictures of this stream (#1402).
     * [detail] says why. Android's native view sends it for an HDR stream that the device's decoder
     * cannot tone map. Told once for each reason of an item. The video plays, with no guard, so an
     * application whose viewer needs one should say so or stop.
     */
    public data class FlashGuardUnavailable(val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("detail" to detail)

        override val message: String get() = "flashing video is not dimmed: $detail"
    }

    /**
     * A render quality other than the neutral one is set with [KitePlayer.setRenderQuality], and
     * the attached [renderer] has no shader to apply any of it, so the picture shows as decoded
     * (#769). Also told when [RenderQuality.smoothMotion] is on and the renderer cannot mix frames
     * (#696). Told once for each renderer while the quality is other than the neutral one. The
     * snapshot still reports what was set.
     */
    public data class RenderQualityUnavailable(val renderer: String) : PlaybackWarning() {
        override val message: String
            get() = "a render quality is set, and the renderer $renderer does not apply all of it"
    }

    /**
     * The video that plays is a 360 degree video, and the attached renderer shows its whole
     * picture flat, because it cannot draw a view into a sphere or into this [kind] of projection
     * (#460). [detail] says which. Told once for each item and renderer. See
     * [KitePlayer.setSphericalView].
     */
    public data class ProjectionUnavailable(
        val kind: ProjectionKind,
        val detail: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the 360 degree video is drawn flat: $detail"
    }

    /**
     * The player cannot show a stereo 3D video as [mode] asks, and shows its primary eye instead
     * (#697). [detail] says why, for example that the attached renderer draws no anaglyph. Told
     * once for each item and renderer. See [KitePlayer.setStereo3dMode].
     */
    public data class Stereo3dModeUnavailable(
        val mode: Stereo3dMode,
        val detail: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the stereo 3D video is shown as one eye: $detail"
    }

    /**
     * The item's WebVTT thumbnail file at [uri] could not be read or held no picture, so the seek
     * bar has none of its pictures (#433). The item plays on, and the stream's own pictures, when
     * it has any, stand in.
     */
    public data class ThumbnailsUnreadable(
        val uri: String,
        val reason: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the thumbnail file ${redactUri(uri)} was skipped: ${redactUrisIn(reason)}"
    }

    /**
     * The chapter list at [uri], or the picture there that a chapter names, could not be read (#1730). For a picture inside an
     * MP3 file it is the address of the file. The item plays on: without the list the file's own chapters show, and without the
     * picture the chapter has none. See [MediaItem.chaptersUri] and [KitePlayer.chapterPictureAt].
     */
    public data class ChaptersUnreadable(
        val uri: String,
        val reason: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the chapters or the chapter picture at ${redactUri(uri)} were skipped: ${redactUrisIn(reason)}"
    }

    /**
     * The picture that the app gave the item, at [uri], could not be read or is no picture (#1681). The
     * item plays on, and the picture that showed before stays, such as the file's own. See
     * [MediaItem.cover].
     */
    public data class CoverUnreadable(
        val uri: String,
        val reason: String,
    ) : PlaybackWarning() {
        override val message: String get() = "the cover ${redactUri(uri)} was skipped: ${redactUrisIn(reason)}"
    }

    /**
     * An external subtitle file whose encoding had to be guessed, or could not be decoded properly.
     *
     * A byte-order mark or a file that validates as UTF-8 is a fact and says nothing. This fires
     * when neither held: the text was read with [charset] on the balance of evidence, and it may be
     * wrong. [detected] names a multi-byte East Asian encoding that the file appears to be in and
     * that could not be read: the backend's parser has no table for it, or no table read the
     * bytes. That is a different answer from "no idea" and worth telling apart.
     *
     * The track still loads. Imperfect subtitles beat absent ones, and an application that shows
     * this can offer the viewer an override rather than leaving them with mojibake and no reason:
     * [KitePlayer.reloadExternalSubtitle] reads the file again in the encoding the viewer picks from
     * [SubtitleSource.ENCODINGS], whose names are every name [charset] and [detected] can carry.
     * A file read in an encoding the application named, as [SubtitleSource.encoding] or
     * [SubtitleConfig.fallbackEncoding], raises none.
     */
    public data class SubtitleCharsetGuessed(
        val uri: String,
        val charset: String,
        val detected: String? = null,
    ) : PlaybackWarning() {
        override val message: String get() = if (detected != null) {
            "${redactUri(uri)} looks like $detected, which could not be decoded; read as $charset instead"
        } else {
            "${redactUri(uri)} declares no encoding and is not UTF-8; read as $charset, which may be wrong"
        }
    }

    /**
     * An ASS track met an installed typesetting engine that could not start, so the Kotlin
     * dialogue tier draws it instead: styles and positions, no animated typesetting.
     *
     * The usual cause is a desktop JVM whose jar carries no native library for its operating
     * system, or a native library that failed to load. Once per session; the track still plays.
     */
    public data class TypesetterUnavailable(val provider: String, val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("provider" to provider, "detail" to detail)

        override val message: String get() = "subtitle typesetter $provider unavailable, using the built-in styling: $detail"
    }

    /**
     * Some subtitles were not drawn, or none were. [detail] says why: the cues on screen went past a
     * limit of [io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer], or the rasterizer or the
     * renderer failed. Playback continues, and the next change of the subtitles draws again. Once
     * per opened item for a limit, and once per player for a failure.
     */
    public data class SubtitlesNotDrawn(val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("detail" to detail)

        override val message: String get() = "subtitles not drawn: $detail"
    }

    /**
     * The configured `AudioConfig.resampler` could not make a resampler, so the engine converts
     * the sample rate with its own windowed sinc instead. The usual cause is a factory with no
     * implementation on this platform: `KiteFFmpegResampler` has none on the web. Once per
     * player; the audio plays.
     */
    public data class ResamplerUnavailable(val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("detail" to detail)

        override val message: String get() = "audio resampler unavailable, using the built-in one: $detail"
    }

    /**
     * The [SegmentStore] of this player failed, so the item reads its segments from the network
     * and keeps none (#547). [detail] says what failed. Once for each open; the media plays.
     */
    public data class SegmentStoreFailed(val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("detail" to detail)

        override val message: String get() = "the segment store failed, reading from the network: $detail"
    }

    /**
     * A control the engine could not honour, named so a fire-and-forget caller still finds out
     * The suspending form of the same member throws instead; this
     * warning is how the refusal reaches [KitePlayer.events] and the warning history when the
     * caller never awaited a reply: a refused loop repeat on an unseekable source, a speed or
     * pitch-law change such a source cannot anchor, a renderer swap whose scheduler never
     * quiesced, or a `BufferPolicy.stallTimeout` that passed on a source that cannot interrupt its
     * read, once a session (#814).
     */
    public data class CommandRefused(val member: String, val detail: String) : PlaybackWarning() {
        override val message: String get() = "$member refused: $detail"
    }

    /**
     * Open completed before the initial fill reached readiness: the source is slow, so playback
     * will begin in Buffering instead of with a ready pipeline. Opened is still truthful about
     * the session existing; this says the pipeline behind it is not yet primed.
     */
    public data class StartupIncomplete(val detail: String) : PlaybackWarning() {
        override val message: String get() = "opened before the pipeline was primed: $detail"
    }

    /**
     * Tearing a session down did not release everything cleanly.
     *
     * Teardown closes every part on its own, so that one failure cannot strand the parts after it, and
     * this names the decoder or the device that refused. The session is gone either way, so it is a
     * warning and not a failure. A next open that behaves oddly may owe it to what stayed open.
     */
    public data class ResourcesNotReleased(val detail: String) : PlaybackWarning() {
        override val message: String get() = "the session did not release cleanly: $detail"
    }

    /**
     * The item asked to start somewhere the open could not take it: an unseekable source, or a
     * position past the end. Playback starts where the container does instead, and this says so
     * rather than leaving the caller to notice the position report.
     */
    public data class StartPositionIgnored(val requested: kotlin.time.Duration, val detail: String) : PlaybackWarning() {
        override val message: String get() = "the start position $requested was ignored: $detail"
    }

    /**
     * The file is interleaved so badly that one stream had to be truncated to keep the other
     * playing.
     */
    public data class PathologicalInterleaving(val starvedTrack: TrackId, val droppedPackets: Int) : PlaybackWarning() {
        override val message: String
            get() = "badly interleaved file: dropped $droppedPackets packets to keep $starvedTrack fed"
    }

    /**
     * The renderer lost its surface. Audio continues and video frames are discarded.
     *
     * Emitted when an attached renderer reports `RendererEvent.SurfaceLost`. A renderer that merely
     * refuses a frame does not raise this: a refusal costs that frame, is counted in
     * `PlaybackStats.refusedFrames`, and playback carries on.
     */
    public data class NoRenderSurface(val detail: String) : PlaybackWarning() {
        override val message: String get() = "no render surface: $detail"
    }

    /**
     * A recording ended without [KitePlayer.stopRecording], [KitePlayer.stop] or
     * [KitePlayer.close], or its file could not be finished. The file at [path] keeps what was
     * recorded until then. For a recording to a [RecordingSink], [path] is the sink's name.
     *
     * [reason] names the cause: a seek, a move to another queue item, a video track switch, or a
     * write that failed. A seek always ends a recording, because a file with a jump in it is not a
     * recording.
     */
    public data class RecordingStopped(val path: String, val reason: String) : PlaybackWarning() {
        override val message: String get() = "the recording to $path stopped: $reason"
    }

    /**
     * The recording to [path] runs without one track of the media, because a Matroska file cannot
     * hold its format: the teletext or the captions of a broadcast, for example (#1843). [kind] and
     * [language] say which track it is and [codec] names the format. Said once for each such track, as
     * the recording starts. A data track that the player never shows, such as a camera's timecode, is
     * left out without a warning.
     */
    public data class RecordingTrackLeftOut(
        val path: String,
        val kind: TrackKind,
        val language: String?,
        val codec: String,
    ) : PlaybackWarning() {
        override val message: String
            get() = "the recording to $path has no ${language?.let { "$it " }.orEmpty()}${kind.name.lowercase()} track in $codec, which Matroska cannot hold"
    }

    /**
     * The media is damaged a little after [at], a time of the media, and playback goes on past the
     * damage: a read past a broken place of the file (#1137), or a packet that a decoder skipped or
     * repaired (#1335). Said once for each open item, however many damaged places it has. The joint
     * of two segments, as at an advertisement or a change of quality, is no damage.
     */
    public data class SourceDamaged(val at: kotlin.time.Duration) : PlaybackWarning() {
        override val message: String get() = "the file is damaged at about $at; playback goes on past it"
    }

    /**
     * The queue item at [index] did not follow the one before it without a gap. The device
     * stopped at the end of that item, and this one opened from scratch, as it does with
     * [QueueConfig.gapless] off. [reason] names what stopped the gapless handoff.
     *
     * Under a repeat of the current item, what did not follow is the item's next pass (#467).
     * [index] is then the current item's own queue position, or -1 outside queue playback, which
     * no next queue item can have, and the old path seeks back to the item's start.
     */
    public data class GaplessFallback(val index: Int, val reason: String) : PlaybackWarning() {
        override val message: String
            get() = if (index < 0) {
                "the repeat of the item played without the gapless handoff: $reason"
            } else {
                "queue item $index played without the gapless handoff: $reason"
            }
    }

    /**
     * The queue item at [index] could not be opened, with [error], and the queue moved past it,
     * because [QueueConfig.onItemFailure] is [QueueItemFailure.Skip] (#487).
     */
    public data class QueueItemSkipped(val index: Int, val uri: String, val error: PlaybackError) : PlaybackWarning() {
        override val message: String get() = "queue item $index, ${redactUri(uri)}, could not be opened and was skipped: ${error.message}"

        override val fields: Map<String, String>
            get() = super.fields + mapOf("index" to index.toString(), "error" to (typeName(error) ?: "PlaybackError"))
    }

    /**
     * A stream run of [uri], the stretch of the stream in another codec that starts at [at] on the
     * item's timeline, could not be played, with [error], and playback went on after it (#706). The
     * player tells it once for each run at each open.
     */
    public data class StreamRunSkipped(val uri: String, val at: kotlin.time.Duration, val error: PlaybackError) : PlaybackWarning() {
        override val message: String
            get() = "the stretch of ${redactUri(uri)} from $at could not be played and was left out: ${error.message}"

        override val fields: Map<String, String>
            get() = super.fields + mapOf("at" to at.inWholeMilliseconds.toString(), "error" to (typeName(error) ?: "PlaybackError"))
    }

    /**
     * An address that an HLS or DASH stream names could not be read: a segment, the key of a segment,
     * or a playlist or manifest that a live stream reloads. [detail] says what failed. The demuxer skips a segment
     * it cannot read, so the picture and the sound jump past it. A stream that ends while its last
     * addresses fail ends with [PlaybackError.SourceUnavailable] instead of as complete.
     */
    public data class SegmentSkipped(val uri: String, val detail: String) : PlaybackWarning() {
        override val message: String get() = "${redactUri(uri)} could not be read and was skipped: ${redactUrisIn(detail)}"
    }

    /**
     * An HLS stream marks the segment at [uri] as missing in every quality, with `EXT-X-GAP`, as after an
     * encoder that failed for some seconds. Nothing asks for the segment. The last picture stays and the
     * sound is silent for as long as the segment is, and the position goes on. This is a gap in the
     * stream itself. A segment that should be there and cannot be read gives [SegmentSkipped].
     */
    public data class StreamGap(val uri: String) : PlaybackWarning() {
        override val message: String get() = "the stream says that it does not have ${redactUri(uri)}, so there is no picture and no sound for that long"
    }

    /**
     * A track of a stream is not in the list, because its playlist at [uri] could not be loaded (#1829):
     * a sound or a subtitle in [language], as the stream names it, or null when it names none. [detail]
     * says what failed. The rest of the stream plays on.
     */
    public data class TrackUnavailable(val kind: TrackKind, val language: String?, val uri: String, val detail: String) : PlaybackWarning() {
        override val message: String
            get() = "the ${kind.name.lowercase()} track${language?.let { " in $it" }.orEmpty()} is left out: " +
                "${redactUri(uri)} could not be loaded: ${redactUrisIn(detail)}"
    }

    /**
     * The playlist at [uri] of a live stream was there before and the server no longer has it, as while an
     * encoder starts again (#1892). [detail] says what the server answered. The player asks for it again
     * until `BufferPolicy.stallTimeout` is nearly over, and what was read plays on. After that the
     * stream ends with [PlaybackError.SourceUnavailable].
     */
    public data class PlaylistMissing(val uri: String, val detail: String) : PlaybackWarning() {
        override val message: String get() = "the live playlist ${redactUri(uri)} is missing, and is asked for again: ${redactUrisIn(detail)}"
    }

    /**
     * The live playlist at [uri] started again from a lower number, as an encoder does after a crash or an
     * update (#1890). The stream goes on near the live edge of the new playlist after a short break. No
     * segment between the two playlists is played.
     */
    public data class LiveStreamRestarted(val uri: String) : PlaybackWarning() {
        override val message: String get() = "the live stream at ${redactUri(uri)} started again, and goes on near its new live edge"
    }

    /**
     * Playback follows no external clock right now: none is set although the sync mode is
     * [SyncMode.ExternalMaster], or the clock has given no moving answer for 2 s. Playback goes on
     * at its own pace on its audio clock. Sent once, and armed again when answers move again.
     */
    public data class ExternalClockSilent(val detail: String) : PlaybackWarning() {
        override val message: String get() = "playback follows no external clock: $detail"
    }

    /**
     * The player stepped an HLS stream down from the variant at [from] to the one at [to], with a
     * lower bitrate or one that is easier to decode. Playback waited too long for data, the link read less
     * media per second than playback uses, or the device lost many pictures while the data was there
     * (#1791). [detail] says which, with the wait, the measured rate or the count. The warning
     * comes once the step has applied: the stream moved to the lower variant in place, or it opened
     * again on it at the current position.
     */
    public data class VariantLowered(val from: Int, val to: Int, val detail: String) : PlaybackWarning() {
        override val message: String get() = "stepped down from variant $from to variant $to: $detail"
    }

    /**
     * The variant at [index] of a stream could not be opened, for [error], and playback goes on with
     * the variant before it. The player's own steps leave that one out for a minute, and a
     * `KitePlayer.selectVariant` that asked for it throws. [index] is null when the choice was left
     * to the source.
     */
    public data class VariantUnavailable(val index: Int?, val error: PlaybackError) : PlaybackWarning() {
        override val message: String get() = "variant ${index ?: "of the source's choice"} could not be opened: ${error.message}"
    }

    /**
     * [NetworkConfig.proxy] is set and the player runs in a browser, which owns every connection
     * and applies its own proxy settings (#703). The player changes nothing and plays as it would
     * with no proxy. [detail] says why. Told once for each player.
     */
    public data class ProxyIgnored(val detail: String) : PlaybackWarning() {
        override val fields: Map<String, String>
            get() = super.fields + mapOf("detail" to detail)

        override val message: String get() = "the proxy setting is not applied: $detail"
    }
}
