@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.AudioPurpose
import io.github.yuroyami.kiteplayer.AudioEffect
import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.EqualizerSettings
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HdrPolicy
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.LoopRounds
import io.github.yuroyami.kiteplayer.Marker
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PassthroughConfig
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.ReplayGainMode
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.SphericalView
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.StereoMode
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackChange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select

/** What happened to one seek request. */
internal sealed interface SeekResult {
    /** The seek ran and this is where it landed. */
    data class Applied(val landedAt: Pts) : SeekResult

    /** A later request absorbed this one before it ran. Not a failure: the position moved anyway. */
    data class Superseded(val by: Generation) : SeekResult

    /**
     * The seek did not land. Most often it was aborted before mutating anything, because its
     * precondition could not be established: a worker did not reach a quiescent boundary within the
     * deadline. Flushing decoders and clearing queues under a live worker is the memory-safety fault
     * the audit named, so the transaction refuses instead of proceeding on best effort. A source that
     * gives nothing after the move is refused too, with the position at the target (#1128).
     */
    data class Rejected(val reason: String) : SeekResult
}

/**
 * A setting whose newest value is all that applies, so a newer one of its kind takes an older one's
 * place while both wait in the mailbox (#483). Only a setting with a plain Unit reply, whose handler
 * sets a value and reads nothing a command of another kind changes, and whose value no command of
 * another kind reads or writes, is one: the newest value applies at the first call's place, so a
 * command sent between two calls would see the later value (#789). The subtitle delay, which
 * SubtitleLine steps, and the loop mode, which QueueNext reads, are therefore not.
 */
internal interface LatestValueSetting

/** A command that asks something or brings news, and changes nothing of what plays. */
internal interface LeavesPlaybackAlone

/** The [item] that is open, as it was opened, and its [source], or null while something else plays in its place (#1590). */
internal class OpenItem(val item: MediaItem, val source: io.github.yuroyami.kiteplayer.spi.PlayerMediaSource?)

/**
 * Every message the actor accepts.
 *
 * Ordinary awaited commands carry one reply each, fire-and-forget commands omit or discard theirs, and
 * the sole Close command carries the terminal result shared by every close route.
 */
internal sealed class CoreCommand(val name: String, private val deferred: CompletableDeferred<*>) {

    fun fail(cause: Throwable) {
        deferred.completeExceptionally(cause)
    }

    /** True while this command holds a place in the bound on waiting requests (#483). */
    var counted: Boolean = false

    /** The settings of this kind that this one replaced while they waited, oldest first (#483). */
    private var replaced: ArrayList<CoreCommand>? = null

    /** Takes [older]'s place, and with it the calls [older] had replaced. Under the mailbox's lock. */
    fun takeOver(older: CoreCommand) {
        val inherited = older.replaced
        older.replaced = null
        val list = replaced
        if (list == null) {
            // A new command takes the older one's list itself, in constant time. Copying it at
            // every replacement made a fast run of setting calls cost the square of its length,
            // under the mailbox lock (#791).
            replaced = (inherited ?: ArrayList()).also { it += older }
        } else {
            inherited?.let(list::addAll)
            list += older
        }
    }

    /**
     * Answers every setting this one replaced when this one is answered, and the same way (#483):
     * this value is what they set, so they applied, or failed, then. One handler for them all, so a
     * long run of replaced calls is answered in a loop and not a chain.
     */
    @Suppress("UNCHECKED_CAST")
    fun answerReplacedWithThis() {
        val list = replaced ?: return
        replaced = null
        deferred.invokeOnCompletion { cause ->
            for (older in list) {
                if (cause == null) (older.deferred as CompletableDeferred<Unit>).complete(Unit) else older.deferred.completeExceptionally(cause)
            }
        }
    }

    /** Applies the newest waiting value of the latest-value setting [kind] (#483). */
    class ApplyLatest(val kind: kotlin.reflect.KClass<out CoreCommand>) : CoreCommand("applyLatest", CompletableDeferred<Unit>())

    class Open(
        val media: MediaItem,
        val reply: CompletableDeferred<Unit>,
        /** Where the item starts in place of its own start position, for a restored player (#1133). */
        val startAt: Duration? = null,
    ) : CoreCommand("open", reply)

    class OpenQueue(
        items: List<MediaItem>,
        val startIndex: Int,
        val reply: CompletableDeferred<Unit>,
        /** As [Open.startAt], for the item the queue starts with. */
        val startAt: Duration? = null,
        /** The restore this open belongs to, or null for a call of the app (#1851). */
        val restore: Long? = null,
    ) : CoreCommand("openQueue", reply) {
        /** A copy taken as the command is made, so the caller's list is its own again at once (#409). */
        val items: List<MediaItem> = items.toList()
    }

    class QueueNext(val reply: CompletableDeferred<Unit>) : CoreCommand("queueNext", reply)
    class QueuePrevious(val reply: CompletableDeferred<Unit>) : CoreCommand("queuePrevious", reply)

    class EditQueue(val edit: QueueEdit, val reply: CompletableDeferred<Unit>) :
        CoreCommand(edit.name, reply)

    class SetShuffle(
        val enabled: Boolean,
        val seed: Long?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setShuffle", reply)

    /** [strict] refuses an order that does not fit the queue, where a restored one falls back to a draw. */
    class RestoreQueueOrder(val order: List<Int>, val strict: Boolean, val reply: CompletableDeferred<Unit>) :
        CoreCommand(if (strict) "setQueueOrder" else "restoreQueueOrder", reply)

    /** The furthest places seen, by the place of the item in the queue, or by -1 for the item that is open (#1810). */
    class SetFurthest(val places: Map<Int, kotlin.time.Duration>, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setFurthestPosition", reply)

    class SetMarkers(val markers: List<Marker>, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setMarkers", reply)

    class StepFrame(
        val direction: StepDirection,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("stepFrame", reply)

    /** The rest of a step back that found no earlier picture in its part of the edition (#1248). */
    class StepIntoPartBefore(
        val itemUs: Long,
        val onScreenUs: Long,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("stepFrame", reply)

    class CaptureFrame(
        val reply: CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>,
    ) : CoreCommand("captureFrame", reply)

    /**
     * Withdraws one abandoned [CaptureFrame] arm.
     *
     * Fire and forget, and identity-matched: a capture whose caller went away must clear its own
     * request and leave a newer one that already replaced it armed.
     */
    class WithdrawCapture(
        val request: CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>,
    ) : CoreCommand("withdrawCapture", CompletableDeferred(Unit))
    class StartRecording(
        val path: String,
        val reply: CompletableDeferred<Unit>,
        val start: (io.github.yuroyami.kiteplayer.spi.RecordingCapable) -> Unit,
    ) : CoreCommand("startRecording", reply)
    class StopRecording(val reply: CompletableDeferred<Unit>) : CoreCommand("stopRecording", reply)
    class Play(val reply: CompletableDeferred<Unit>) : CoreCommand("play", reply)
    class Pause(
        val reply: CompletableDeferred<Unit>,
        val reason: PauseReason = PauseReason.App,
        /** The one who paused plays again by itself later (#1758). */
        val resumes: Boolean = false,
    ) : CoreCommand("pause", reply)
    class Seek(val request: SeekRequest, val reply: CompletableDeferred<SeekResult>, val maskWrite: Long = 0) : CoreCommand("seek", reply)

    /** A seek to the live edge of the open item's live window (#677). */
    class SeekToLiveEdge(val reply: CompletableDeferred<SeekResult>) : CoreCommand("seekToLiveEdge", reply)
    /**
     * Stops whatever is open, or, with an [owner], only the session the request that [owner] names
     * built. A cancelled open posts the second kind, so a cancel that arrives late cannot stop a
     * newer item that another call opened in between (#410).
     */
    class Stop(val reply: CompletableDeferred<Unit>, val owner: Any? = null, val restore: Long? = null) : CoreCommand("stop", reply)
    class Close(val reply: CompletableDeferred<Unit>) : CoreCommand("close", reply)
    class SetSpeed(val value: Double, val reply: CompletableDeferred<Unit>, val byViewer: Boolean = false) :
        CoreCommand("setSpeed", reply), LatestValueSetting
    class SetVolume(val value: Float, val reply: CompletableDeferred<Unit>, val over: kotlin.time.Duration = kotlin.time.Duration.ZERO) :
        CoreCommand("setVolume", reply), LatestValueSetting
    class SetBalance(val value: Float, val reply: CompletableDeferred<Unit>) : CoreCommand("setBalance", reply), LatestValueSetting
    class SetStereoMode(val mode: StereoMode, val reply: CompletableDeferred<Unit>) : CoreCommand("setStereoMode", reply), LatestValueSetting
    class SetNightMode(val on: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setNightMode", reply), LatestValueSetting
    class SetReplayGain(val mode: ReplayGainMode, val preampDb: Float, val fallbackDb: Float, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setReplayGain", reply), LatestValueSetting
    class SetLoudnessTarget(val lufs: Float?, val reply: CompletableDeferred<Unit>) : CoreCommand("setLoudnessTarget", reply), LatestValueSetting
    class SetBinauralDownmix(val enabled: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setBinauralDownmix", reply), LatestValueSetting
    class SetVocalRemoval(val strength: Float, val reply: CompletableDeferred<Unit>) : CoreCommand("setVocalRemoval", reply), LatestValueSetting

    class SetCrossfeed(val strength: Float, val onlyOnHeadphones: Boolean, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setCrossfeed", reply), LatestValueSetting
    class SetAudioOutputDevice(val id: String?, val reply: CompletableDeferred<Unit>) : CoreCommand("setAudioOutputDevice", reply)
    class SetOutputMode(val mode: AudioOutputMode, val passthrough: PassthroughConfig, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setOutputMode", reply), LatestValueSetting
    class SetAudioPurpose(val purpose: AudioPurpose, val reply: CompletableDeferred<Unit>) : CoreCommand("setAudioPurpose", reply), LatestValueSetting
    class SetDialogueLevel(val db: Float, val reply: CompletableDeferred<Unit>) : CoreCommand("setDialogueLevel", reply), LatestValueSetting
    class SetPitch(val semitones: Double, val reply: CompletableDeferred<Unit>) : CoreCommand("setPitch", reply), LatestValueSetting
    /** The item was left at [atMillis], in milliseconds since 1970, by the player whose memento is restored (#1809). */
    class RestoreStoppedAt(val atMillis: Long, val reply: CompletableDeferred<Unit>) : CoreCommand("restoreStoppedAt", reply)

    class SetKeptTracks(val tracks: io.github.yuroyami.kiteplayer.KeptTracks?, val reply: CompletableDeferred<Unit>) : CoreCommand("setKeptTracks", reply)

    class SetPauseAtItemEnd(val on: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setPauseAtItemEnd", reply)

    class SetSkipSilence(val on: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setSkipSilence", reply), LatestValueSetting
    class SetItemDetails(
        val title: String?,
        val artist: String?,
        val album: String?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setItemDetails", reply)
    class SetItemChapters(
        val chapters: List<io.github.yuroyami.kiteplayer.Chapter>,
        val keepsFile: Boolean,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setItemChapters", reply)
    class SetItemCover(val cover: io.github.yuroyami.kiteplayer.CoverSource?, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setItemCover", reply)
    class SetVideoEnabled(val value: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setVideoEnabled", reply), LatestValueSetting
    class SetEqualizer(val settings: EqualizerSettings, val reply: CompletableDeferred<Unit>) : CoreCommand("setEqualizer", reply), LatestValueSetting
    class SetSleepTimer(
        val timer: SleepTimer?,
        val fade: Duration,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setSleepTimer", reply)
    class SetMuted(val value: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setMuted", reply), LatestValueSetting
    class SetDuckLevel(val level: Float, val reply: CompletableDeferred<Unit>) : CoreCommand("setDuckLevel", reply), LatestValueSetting
    class SetLoop(val mode: LoopMode, val reply: CompletableDeferred<Unit>, val rounds: LoopRounds? = null) : CoreCommand("setLoop", reply)
    class SetAbLoop(val a: Duration?, val b: Duration?, val reply: CompletableDeferred<Unit>, val rounds: LoopRounds? = null) : CoreCommand("setAbLoop", reply)
    class SetPreservePitch(val value: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setPreservePitch", reply), LatestValueSetting
    class SetVideoScale(val mode: VideoScale, val reply: CompletableDeferred<Unit>) : CoreCommand("setVideoScale", reply), LatestValueSetting
    class RedrawPicture(val reply: CompletableDeferred<Unit>) : CoreCommand("redrawPicture", reply)

    /** The renderer took an overlay, which a subtitle setting may have asked to be seen at once (#463). */
    class OverlayReached : CoreCommand("overlayReached", CompletableDeferred(Unit)), LeavesPlaybackAlone
    class SetRenderQuality(val value: io.github.yuroyami.kiteplayer.RenderQuality, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setRenderQuality", reply)
    class SetHdrPolicy(val value: io.github.yuroyami.kiteplayer.HdrPolicy, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setHdrPolicy", reply)
    class SetFlashGuard(val value: io.github.yuroyami.kiteplayer.FlashGuard, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setFlashGuard", reply)
    class SetExternalClock(val value: io.github.yuroyami.kiteplayer.ExternalClock?, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setExternalClock", reply)
    class ReportDynamicRange(val value: io.github.yuroyami.kiteplayer.VideoDynamicRange, val reply: CompletableDeferred<Unit>) :
        CoreCommand("reportDynamicRange", reply)
    class SetVideoAdjustments(val value: VideoAdjustments, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setVideoAdjustments", reply)
    class SetVideoTransform(val value: VideoTransform, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setVideoTransform", reply)
    class SetCutsBlackBars(val on: Boolean, val reply: CompletableDeferred<Unit>) : CoreCommand("setCutsBlackBars", reply)
    class SetPictureCrop(val value: io.github.yuroyami.kiteplayer.PictureCrop?, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setPictureCrop", reply)
    class SetSphericalView(val value: SphericalView, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setSphericalView", reply), LatestValueSetting
    class SetStereo3dMode(val value: io.github.yuroyami.kiteplayer.Stereo3dMode, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setStereo3dMode", reply)
    class SetSubtitleStretch(val value: Double, val secondary: Boolean, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setSubtitleStretch", reply)

    class SetSubtitleDelay(val value: Duration, val reply: CompletableDeferred<Unit>) : CoreCommand("setSubtitleDelay", reply)

    /**
     * The subtitle line [offset] lines from now (#491), or the one that starts nearest to now for null: where it starts in the item's time, or with
     * [moveDelay] the subtitle delay that starts it now, which is then set.
     */
    class SubtitleLine(val offset: Int?, val moveDelay: Boolean, val reply: CompletableDeferred<Long>) :
        CoreCommand(if (moveDelay) "stepSubtitleDelay" else "seekToSubtitleLine", reply)
    class SetSubtitleScale(val value: Float, val reply: CompletableDeferred<Unit>) : CoreCommand("setSubtitleScale", reply), LatestValueSetting
    class SetSubtitleStyle(
        val value: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setSubtitleStyle", reply)
    class SetSubtitleLineFilter(
        val value: io.github.yuroyami.kiteplayer.SubtitleLineFilter?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setSubtitleLineFilter", reply)
    class SetSystemCaptionLook(
        val value: io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setSystemCaptionLook", reply)
    class SetSubtitlePosition(val value: Float, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setSubtitlePosition", reply)
    class SetForcedPicturesOnly(val value: Boolean, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setForcedPicturesOnly", reply)
    class SetSubtitleSafeArea(
        val value: io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("setSubtitleSafeArea", reply)
    class SetControlsInset(val bottom: Float, val reply: CompletableDeferred<Unit>) :
        CoreCommand("setControlsInset", reply), LatestValueSetting
    class SetAudioDelays(val value: Map<String, Duration>?, val reply: CompletableDeferred<Unit>) : CoreCommand("setAudioDelays", reply)
    class SetAudioDelay(val value: Duration, val reply: CompletableDeferred<Unit>) : CoreCommand("setAudioDelay", reply), LatestValueSetting
    class AddExternalSubtitle(val source: SubtitleSource, val select: Boolean, val reply: CompletableDeferred<TrackId>) :
        CoreCommand("addExternalSubtitle", reply)
    class ReloadExternalSubtitle(val track: TrackId, val encoding: String?, val reply: CompletableDeferred<Unit>) :
        CoreCommand("reloadExternalSubtitle", reply)

    class AddExternalAudio(val source: io.github.yuroyami.kiteplayer.AudioSource, val reply: CompletableDeferred<TrackId>) :
        CoreCommand("addExternalAudio", reply)

    /** An [AddExternalAudio]'s file has opened, or not, and [adopt] goes on with it on the actor (#1297). */
    class ExternalAudioOpened(val adopt: suspend () -> Unit) :
        CoreCommand("addExternalAudio", CompletableDeferred(Unit))

    /**
     * The answer of an [AddExternalSubtitle]'s or a [ReloadExternalSubtitle]'s read, back on the
     * actor, where [adopt] adds the track or swaps in its new reading (#412, #515). Posted by the
     * read's own task, never by a caller, so its reply is a completed placeholder; the caller's reply
     * is the one the read carries.
     */
    class ExternalSubtitleRead(val adopt: suspend () -> Unit) :
        CoreCommand("addExternalSubtitle", CompletableDeferred(Unit))

    /** A call of [name] that is answered with what [answer] gives on the actor. */
    class Ask<T>(name: String, private val reply: CompletableDeferred<T>, private val answer: suspend () -> T) :
        CoreCommand(name, reply), LeavesPlaybackAlone {
        suspend fun run() {
            try {
                reply.complete(answer())
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                reply.completeExceptionally(cancellation)
                throw cancellation
            } catch (failure: Exception) {
                reply.completeExceptionally(failure)
            }
        }
    }

    /** A call of [name] that [act] runs on the actor and answers through [reply] itself, at once or later. */
    class Act(name: String, private val reply: CompletableDeferred<*>, private val act: suspend () -> Unit) : CoreCommand(name, reply) {
        suspend fun run() {
            // The caller left before its turn came.
            if (reply.isCompleted) return
            try {
                act()
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                reply.completeExceptionally(cancellation)
                throw cancellation
            } catch (failure: Exception) {
                reply.completeExceptionally(failure)
            }
        }
    }

    /** The item's thumbnail file was read off the actor (#433); [adopt] runs on the actor. */
    class ThumbnailsRead(val adopt: suspend () -> Unit) :
        CoreCommand("thumbnailsRead", CompletableDeferred(Unit)), LeavesPlaybackAlone

    /** The item's chapter list or the chapters of its tag were read off the actor (#1730); [adopt] runs on the actor. */
    class ChaptersRead(val adopt: suspend () -> Unit) :
        CoreCommand("chaptersRead", CompletableDeferred(Unit)), LeavesPlaybackAlone

    /** The app's picture of the item was read off the actor (#1681); [adopt] runs on the actor. */
    class CoverRead(val adopt: suspend () -> Unit) :
        CoreCommand("coverRead", CompletableDeferred(Unit)), LeavesPlaybackAlone

    /** The source answered a variant change it was asked to make in place (#464); [adopt] runs on the actor. */
    class VariantMoved(val adopt: suspend () -> Unit) :
        CoreCommand("variantMoved", CompletableDeferred(Unit))

    /** Asks the actor for the item that is open and its source, or null (#1590). */
    class OpenItemQuery(val reply: CompletableDeferred<OpenItem?>) : CoreCommand("loadSessionData", reply), LeavesPlaybackAlone

    /** Asks the actor where the seek bar pictures of the item that plays come from (#433). */
    class ThumbnailQuery(val reply: CompletableDeferred<ThumbnailTarget?>) :
        CoreCommand("thumbnailQuery", reply), LeavesPlaybackAlone

    /**
     * The demux lane saw the source's streams or programmes change after the open (#509). Sent by
     * the lane, never by a caller, so its reply is a completed placeholder; [adopt] runs on the actor.
     */
    class StreamsChanged(val adopt: suspend () -> Unit) :
        CoreCommand("streamsChanged", CompletableDeferred(Unit))

    class SelectSecondarySubtitle(
        val track: TrackId?,
        val reply: CompletableDeferred<TrackChange>,
    ) : CoreCommand("selectSecondarySubtitle", reply)

    class SelectTrack(
        val kind: TrackKind,
        val track: TrackId?,
        val reply: CompletableDeferred<TrackChange>,
    ) : CoreCommand("selectTrack", reply)

    class SelectVariant(
        val index: Int?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("selectVariant", reply)

    /** Shows another camera of a stream (#1592). A camera of a file is a [SelectTrack]. */
    class SelectAngle(
        val index: Int,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("selectAngle", reply)

    class SelectProgram(
        val number: Int?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("selectProgram", reply)

    class Reconfigure(
        val change: io.github.yuroyami.kiteplayer.PlayerConfigBuilder.() -> Unit,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("reconfigure", reply)

    class SelectEdition(
        val index: Int,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("selectEdition", reply)

    class AttachRenderer(
        val renderer: VideoRenderer,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("attachRenderer", reply)

    class DetachRenderer(
        val expected: VideoRenderer?,
        val reply: CompletableDeferred<Unit>,
    ) : CoreCommand("detachRenderer", reply)

    class AttachAudioTap(val tap: AudioTap, val reply: CompletableDeferred<Unit>) : CoreCommand("attachAudioTap", reply)

    class DetachAudioTap(val tap: AudioTap, val reply: CompletableDeferred<Unit>) : CoreCommand("detachAudioTap", reply)

    class AttachAudioEffect(val attached: AttachedEffect, val reply: CompletableDeferred<Unit>) : CoreCommand("attachAudioEffect", reply)

    class DetachAudioEffect(val effect: AudioEffect, val reply: CompletableDeferred<Unit>) : CoreCommand("detachAudioEffect", reply)

    /** Fire and forget by contract, so its reply is complete before it is sent. */
    class SeekLater(val request: SeekRequest, val maskWrite: Long = 0) : CoreCommand("seekLater", CompletableDeferred(Unit))
    class SkipInterstitial(val reply: CompletableDeferred<Boolean>) : CoreCommand("skipInterstitial", reply)
}

/**
 * One edit to the open queue.
 *
 * They travel as a single command so that the items and the cursor into them can only be read
 * together: a snapshot taken between the two halves of an edit would name the wrong item.
 */
internal sealed interface QueueEdit {
    /** The public call this edit came from, used in refusals and diagnostics. */
    val name: String

    data class Add(val items: List<MediaItem>, val index: Int?) : QueueEdit {
        override val name: String get() = "addToQueue"
    }

    data class Remove(val index: Int) : QueueEdit {
        override val name: String get() = "removeFromQueue"
    }

    data class Move(val from: Int, val to: Int) : QueueEdit {
        override val name: String get() = "moveInQueue"
    }

    data object Clear : QueueEdit {
        override val name: String get() = "clearQueue"
    }
}
