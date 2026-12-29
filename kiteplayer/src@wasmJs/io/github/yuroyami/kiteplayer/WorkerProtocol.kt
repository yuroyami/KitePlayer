@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.FrameShape
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsString
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/*
 * The messages between the page and a player in a Web Worker (#100), written by hand.
 *
 * Each message is a plain JS object with a type in `t`, because a plain object is what
 * `postMessage` copies fastest and what a person reading the traffic in the browser's tools can
 * read. Each has an encoder and a decoder here, and nothing else in the module builds or reads one.
 *
 * The public types cross as themselves: the encoders read a PlayerSnapshot or a PlaybackWarning
 * and the decoders build one, with no record type in between. Every `when` over PlayerEvent,
 * PlaybackWarning and PlaybackError names each kind and has no `else`, so a kind added to the core
 * stops this build, beside the decoder that needs it too.
 *
 * Times cross in microseconds as JS numbers, which are exact to 285 years, and an infinite one as
 * JS Infinity. A number that may pass 2^53, a shuffle seed or a monotonic clock reading, crosses as
 * a decimal string. A part of a type that cannot cross, such as an error's cause or an item's own
 * reader, is left behind.
 */

/** What the page sends the worker. */
internal sealed interface PageMessage {
    /**
     * The first message. The canvas and the audio port travel beside it, as transferables. Every
     * address is whole, made so on the page; a null [libassUrl] leaves libass to load on the
     * first ASS track, from beside the worker binary. [jspiUrl] and [asyncifyUrl] are the async
     * codec modules, and with both null the worker reads with synchronous requests (#568). [config] is what the worker builds its player
     * on, the fields that hold code left at their defaults (#902).
     */
    data class Init(
        val codecUrl: String,
        val sampleRate: Int,
        val channels: Int,
        val latencySeconds: Double?,
        val libassUrl: String? = null,
        val config: PlayerConfig = PlayerConfig(),
        val jspiUrl: String? = null,
        val asyncifyUrl: String? = null,
    ) : PageMessage

    /** Runs [command] and gets exactly one [WorkerMessage.Reply] with the same [id]. */
    data class Call(val id: Int, val command: Command) : PageMessage

    /** Closes the player and ends the worker, replied to as a call is. */
    data class Close(val id: Int) : PageMessage

    /**
     * The caller of the call [id] was cancelled, so the worker cancels it too, as a cancelled
     * call of the player itself ends (#893): an open then leaves the player Idle. The page no
     * longer waits, and a reply that still comes is ignored.
     */
    data class Cancel(val id: Int) : PageMessage

    /**
     * Applies [control] with no reply. A control the player refuses comes back as
     * [PlaybackWarning.CommandRefused] on the events, named by [Control.member].
     */
    data class Send(val control: Control) : PageMessage
}

/** A player call that waits for the worker. [member] is the `KitePlayer` member it runs, and its key. */
internal sealed class Command(val member: String) {
    data class Open(val item: MediaItem) : Command("open")
    data class OpenQueue(val items: List<MediaItem>, val startIndex: Int) : Command("openQueue")
    data class Seek(val to: Duration, val mode: SeekMode) : Command("seek")
    data object Stop : Command("stop")
    data object SeekToLiveEdge : Command("seekToLiveEdge")
    data object Next : Command("next")
    data object Previous : Command("previous")
    data class AddToQueue(val items: List<MediaItem>, val index: Int?) : Command("addToQueue")
    data class RemoveFromQueue(val index: Int) : Command("removeFromQueue")
    data class MoveInQueue(val from: Int, val to: Int) : Command("moveInQueue")
    data class SetQueueOrder(val order: List<Int>) : Command("setQueueOrder")
    data object ClearQueue : Command("clearQueue")
    data class StepFrame(val direction: StepDirection) : Command("stepFrame")

    /** Run in the worker, which knows the exact position the chapter commands start from. */
    data class SeekToChapter(val index: Int) : Command("seekToChapter")
    data object NextChapter : Command("nextChapter")
    data object PreviousChapter : Command("previousChapter")
    data class SelectTrack(val kind: TrackKind, val track: TrackId?) : Command("selectTrack")
    data class SelectSecondarySubtitle(val track: TrackId?) : Command("selectSecondarySubtitle")
    data class SelectVariant(val index: Int?) : Command("selectVariant")
    data class SelectAngle(val index: Int) : Command("selectAngle")
    data class SelectProgram(val number: Int?) : Command("selectProgram")
    data class SelectEdition(val index: Int) : Command("selectEdition")
    data class AddExternalSubtitle(val source: SubtitleSource) : Command("addExternalSubtitle")
    data class AddExternalAudio(val source: AudioSource) : Command("addExternalAudio")
    data class ReloadExternalSubtitle(val track: TrackId, val encoding: String?) : Command("reloadExternalSubtitle")
    data object DiagnosticsDump : Command("diagnosticsDump")
    data object SupportBundle : Command("supportBundle")
    data object WarningHistory : Command("warningHistory")
    data object Summary : Command("summary")

    /** Run in the worker, which reads the network without an async codec module on the page (#907). */
    data class ReadPlaylist(val uri: String, val headers: Map<String, String>) : Command("readPlaylist")
    data class SeekToSubtitleLine(val offset: Int) : Command("seekToSubtitleLine")
    data class StepSubtitleDelay(val offset: Int) : Command("stepSubtitleDelay")
    data class SetItemDetails(val title: String?, val artist: String?, val album: String?) : Command("setItemDetails")
    data class SetItemChapters(val chapters: List<Chapter>, val keepsFileChapters: Boolean) : Command("setItemChapters")
    data class SetItemCover(val cover: CoverSource?) : Command("setItemCover")

    /** Takes a memento, answered with [Answer.Memento] (#902). */
    data object Memento : Command("memento")

    /**
     * Restores a memento: its settings as the text of `PlayerMemento.asProperties`, and its queue as
     * [items], which keep what that text leaves out, such as external subtitles (#902).
     */
    data class Restore(val properties: Map<String, String>, val items: List<MediaItem>) : Command("restore")
}

/**
 * A player call that does not wait. [member] is the `KitePlayer` member it runs, its key, and the
 * member a refusal names.
 */
internal sealed class Control(val member: String) {
    data object Play : Control("play")
    data class Pause(val reason: PauseReason = PauseReason.App) : Control("pause")

    /** The renderer's call rather than the player's: the canvas belongs to the worker. */
    data class SetViewport(val width: Int, val height: Int, val scale: Float) : Control("setViewport")

    /**
     * The page's audio output latency now, in seconds, or null when the browser gives no figure.
     * The page's call rather than the player's: the device belongs to the page, and its latency
     * moves when the sound moves to other headphones (#901).
     */
    data class SetOutputLatency(val seconds: Double?) : Control("setOutputLatency")
    data class RequestSeek(val to: Duration, val mode: SeekMode) : Control("requestSeek")
    data class SetSpeed(val value: Double) : Control("setSpeed")
    data class SetPreservePitch(val value: Boolean) : Control("setPreservePitch")
    data class SetKeyframeChoice(val choice: KeyframeChoice) : Control("setKeyframeChoice")
    data class SetVolume(val value: Float, val over: Duration = Duration.ZERO) : Control("setVolume")
    data class SetDuckLevel(val level: Float) : Control("setDuckLevel")
    data class SetBalance(val value: Float) : Control("setBalance")
    data class SetStereoMode(val mode: StereoMode) : Control("setStereoMode")
    data class SetNightMode(val on: Boolean) : Control("setNightMode")
    data class SetDialogueLevel(val db: Float) : Control("setDialogueLevel")
    data class SetReplayGain(val mode: ReplayGainMode, val preampDb: Float, val fallbackDb: Float) : Control("setReplayGain")
    data class SetBinauralDownmix(val enabled: Boolean) : Control("setBinauralDownmix")
    data class SetLoudnessTarget(val lufs: Float?) : Control("setLoudnessTarget")
    data class SetVocalRemoval(val strength: Float) : Control("setVocalRemoval")
    data class SetCrossfeed(val strength: Float, val onlyOnHeadphones: Boolean) : Control("setCrossfeed")
    data class SetAudioPurpose(val purpose: AudioPurpose) : Control("setAudioPurpose")
    data class SetOutputMode(val mode: AudioOutputMode, val passthrough: PassthroughConfig) : Control("setOutputMode")
    data class SetPitch(val semitones: Double) : Control("setPitch")
    data class SetKeptTracks(val tracks: KeptTracks?) : Control("setKeptTracks")
    data class SetPauseAtItemEnd(val on: Boolean) : Control("setPauseAtItemEnd")
    data object ReportViewerAct : Control("reportViewerAct")
    data class SetSkipSilence(val on: Boolean) : Control("setSkipSilence")
    data class SetMuted(val value: Boolean) : Control("setMuted")
    data class SetVideoEnabled(val enabled: Boolean) : Control("setVideoEnabled")
    data class SetLoop(val mode: LoopMode, val rounds: LoopRounds? = null) : Control("setLoop")
    data class SetShuffle(val enabled: Boolean, val seed: Long?) : Control("setShuffle")
    data class SetAbLoop(val a: Duration?, val b: Duration?, val rounds: LoopRounds? = null) : Control("setAbLoop")
    data class SetVideoScale(val mode: VideoScale) : Control("setVideoScale")
    data class SetVideoAdjustments(val value: VideoAdjustments) : Control("setVideoAdjustments")
    data class SetRenderQuality(val value: RenderQuality) : Control("setRenderQuality")
    data class SetVideoTransform(val value: VideoTransform) : Control("setVideoTransform")
    data class SetCutsBlackBars(val on: Boolean) : Control("setCutsBlackBars")
    data class SetPictureCrop(val value: PictureCrop?) : Control("setPictureCrop")
    data class SetSphericalView(val value: SphericalView) : Control("setSphericalView")
    data class SetStereo3dMode(val mode: Stereo3dMode) : Control("setStereo3dMode")
    data class SetHdrPolicy(val value: HdrPolicy) : Control("setHdrPolicy")
    data class SetVariantLimits(val maxBitrate: Long?, val maxVideoHeight: Int?) : Control("setVariantLimits")
    data class SetFlashGuard(val value: FlashGuard) : Control("setFlashGuard")
    data class SetSubtitleStretch(val value: Double, val secondary: Boolean) : Control("setSubtitleStretch")

    data class SetSubtitleDelay(val value: Duration) : Control("setSubtitleDelay")
    data class SetSubtitleScale(val value: Float) : Control("setSubtitleScale")
    data class SetSubtitleStyle(val value: SubtitleStyleOverride?) : Control("setSubtitleStyle")
    data class SetSubtitlePosition(val value: Float) : Control("setSubtitlePosition")
    data class SetForcedPicturesOnly(val value: Boolean) : Control("setForcedPicturesOnly")
    data class SetSubtitleSafeArea(val value: SubtitleSafeArea) : Control("setSubtitleSafeArea")
    data class SetAudioDelay(val value: Duration) : Control("setAudioDelay")
    data class SetAudioDelays(val delays: Map<String, Duration>?) : Control("setAudioDelays")
    data class SetSleepTimer(val timer: SleepTimer?, val fade: Duration) : Control("setSleepTimer")
    data class SetEqualizer(val settings: EqualizerSettings) : Control("setEqualizer")
    data class SetFurthestPosition(val position: Duration, val queueIndex: Int?) : Control("setFurthestPosition")
    data class SetMarkers(val markers: List<Marker>) : Control("setMarkers")
}

/** What a [Command] returns, for the commands that return something. */
internal sealed interface Answer {
    data class Change(val change: TrackChange) : Answer
    data class Track(val id: TrackId) : Answer
    data class Text(val text: String) : Answer
    data class Warnings(val warnings: List<TimedWarning>) : Answer

    data class Summary(val summary: PlaybackSummary?) : Answer

    /** A time a call answers, as the subtitle line and delay calls do. */
    data class Time(val value: Duration) : Answer

    /** The items a playlist names. */
    data class Items(val items: List<MediaItem>) : Answer

    /** A memento, as the text of `PlayerMemento.asProperties` and its queue as [items] (#902). */
    data class Memento(val properties: Map<String, String>, val items: List<MediaItem>) : Answer
}

/**
 * Why a [Command] failed, as the kind of exception `KitePlayer` throws for it, so the page throws
 * the same kind.
 */
internal sealed interface Failure {
    data class Playback(val error: PlaybackError) : Failure
    data class Argument(val message: String) : Failure
    data class State(val message: String) : Failure
    data class Unsupported(val message: String) : Failure

    /** The exception the page throws. */
    fun toException(): Exception = when (this) {
        is Playback -> PlaybackException(error)
        is Argument -> IllegalArgumentException(message)
        is State -> IllegalStateException(message)
        is Unsupported -> UnsupportedOperationException(message)
    }

    companion object {
        /**
         * The failure [thrown] stands for. A cancellation is a state failure: it is the worker's
         * own coroutine that was cancelled, so sending it as one would cancel the page's caller for
         * nothing. It is checked first because it is an [IllegalStateException] too. Anything else
         * is [PlaybackError.Internal] with its message.
         */
        fun of(thrown: Throwable): Failure {
            val message = thrown.message ?: thrown.toString()
            return when (thrown) {
                is PlaybackException -> Playback(thrown.error)
                is CancellationException -> State(message)
                is IllegalArgumentException -> Argument(message)
                is IllegalStateException -> State(message)
                is UnsupportedOperationException -> Unsupported(message)
                else -> Playback(PlaybackError.Internal(message))
            }
        }
    }
}

/**
 * The version of this protocol (#905). The page half comes from Maven and the worker half is a
 * file an app copies from a release zip, so the two can be of different releases, and a call one
 * of them cannot read went unanswered for ever. Raise it with every change to a message, a
 * command, a control or a field that the other half must read.
 */
internal const val WORKER_PROTOCOL: Int = 76

/** What the worker sends the page. */
internal sealed interface WorkerMessage {
    /** The worker's code is running and listening, and speaks [protocol]: null from a worker made before it said. */
    data class Hello(val protocol: Int?) : WorkerMessage

    /** The codec module loaded and the player exists. */
    data object Ready : WorkerMessage

    data class InitFailed(val message: String) : WorkerMessage

    /** The one answer to the call [id]: done when [failure] is null, with [answer] for a call that returns one. */
    data class Reply(val id: Int, val failure: Failure? = null, val answer: Answer? = null) : WorkerMessage

    data class State(val snapshot: PlayerSnapshot) : WorkerMessage
    data class Progressed(val progress: Progress) : WorkerMessage
    data class Stats(val stats: PlaybackStats) : WorkerMessage
    data class Event(val event: PlayerEvent) : WorkerMessage

    /** The current item's own cover, once for each item, or null when it has none (#1337). */
    data class Cover(val cover: CoverArt?) : WorkerMessage

    /** The worker's sink asks the page to resume its audio device, or to suspend it. */
    data class Audio(val resume: Boolean) : WorkerMessage
}

/**
 * Why [item] cannot cross to the worker, or null when it can. A reader of its own is code, and code
 * does not cross between threads; everything else of an item does.
 */
internal fun crossingRefusal(item: MediaItem): PlaybackException? = refusal(
    "an item",
    listOfNotNull(
        "a reader of its own".takeIf { item.io != null },
        "another address with a reader of its own".takeIf { item.mirrors.any { it.io != null } },
        "an external subtitle with a reader of its own".takeIf { item.externalSubtitles.any { it.io != null } },
        "an external audio input with a reader of its own".takeIf { item.externalAudio.any { it.io != null } },
        "a part with a reader of its own".takeIf { item.parts.any { it.io != null } },
        "a linked file with a reader of its own".takeIf { item.linkedFiles.any { it.io != null } },
        "a thumbnail file with a reader of its own".takeIf { item.thumbnails?.io != null },
        "a cover with a reader of its own".takeIf { item.cover?.io != null },
        "an interstitial whose asset has a reader of its own".takeIf {
            item.interstitials.any { asked -> asked.assets.any { crossingRefusal(it) != null } }
        },
    ),
)

/** Why [source] cannot cross to the worker, or null when it can. */
internal fun crossingRefusal(source: SubtitleSource): PlaybackException? =
    refusal("a subtitle", listOfNotNull("a reader of its own".takeIf { source.io != null }))

/** Why [source] cannot cross to the worker, or null when it can. */
internal fun crossingRefusal(source: CoverSource): PlaybackException? =
    refusal("a cover", listOfNotNull("a reader of its own".takeIf { source.io != null }))

/** Why [source] cannot cross to the worker, or null when it can. */
internal fun crossingRefusal(source: AudioSource): PlaybackException? =
    refusal("an audio file", listOfNotNull("a reader of its own".takeIf { source.io != null }))

/**
 * Why [config] cannot cross to the worker, or null when it can (#902). A field that holds code
 * cannot cross between threads, so each one that is set is named; every other field crosses.
 */
internal fun crossingRefusal(config: PlayerConfig): PlaybackException? {
    val set = listOfNotNull(
        "backends.backend".takeIf { config.backends.backend != null },
        "backends.output".takeIf { config.backends.output != null },
        "network.ioResolver".takeIf { config.network.ioResolver != null },
        "network.segmentStore".takeIf { config.network.segmentStore != null },
        "network.downloadStore".takeIf { config.network.downloadStore != null },
        "network.recovery.status".takeIf { config.network.recovery?.status != null },
        "queue.shuffleRule".takeIf { config.queue.shuffleRule !in CROSSING_SHUFFLE_RULES },
        "itemResolver".takeIf { config.itemResolver != null },
        "variantPolicy".takeIf { config.variantPolicy != null },
        "watchHistory".takeIf { config.watchHistory != null },
        "audio.resampler".takeIf { config.audio.resampler != null },
    )
    if (set.isEmpty()) return null
    return PlaybackException(
        PlaybackError.ConfigurationInvalid(
            "the config of a worker player cannot set ${set.joinToString(", ")}, because code cannot cross " +
                "to the worker; leave them at their defaults",
        ),
    )
}

/** The shuffle rules that both sides have, by the name each crosses under. */
private val CROSSING_SHUFFLE_RULES = setOf(ShuffleRule.Chance, ShuffleRule.SpreadArtists)

private fun refusal(what: String, parts: List<String>): PlaybackException? {
    if (parts.isEmpty()) return null
    return PlaybackException(
        PlaybackError.ConfigurationInvalid(
            "$what for the worker player cannot have ${parts.joinToString(" or ")}, because a reader " +
                "cannot cross to the worker; give it an address instead",
        ),
    )
}

// ---- Encoding --------------------------------------------------------------------------------

internal fun PageMessage.encode(): JsAny = record {
    when (val message = this@encode) {
        is PageMessage.Init -> {
            kind("init")
            put("codecUrl", message.codecUrl)
            put("sampleRate", message.sampleRate)
            put("channels", message.channels)
            put("latency", message.latencySeconds)
            put("libassUrl", message.libassUrl)
            put("config", encodeConfig(message.config))
            put("jspiUrl", message.jspiUrl)
            put("asyncifyUrl", message.asyncifyUrl)
        }
        is PageMessage.Call -> {
            kind("call")
            put("id", message.id)
            put("command", encodeCommand(message.command))
        }
        is PageMessage.Close -> {
            kind("close")
            put("id", message.id)
        }
        is PageMessage.Cancel -> {
            kind("cancel")
            put("id", message.id)
        }
        is PageMessage.Send -> {
            kind("send")
            put("control", encodeControl(message.control))
        }
    }
}

internal fun WorkerMessage.encode(): JsAny = record {
    when (val message = this@encode) {
        is WorkerMessage.Hello -> {
            kind("hello")
            put("protocol", message.protocol)
        }
        WorkerMessage.Ready -> kind("ready")
        is WorkerMessage.InitFailed -> {
            kind("initFailed")
            put("message", message.message)
        }
        is WorkerMessage.Reply -> {
            kind("reply")
            put("id", message.id)
            put("failure", message.failure?.let(::encodeFailure))
            put("answer", message.answer?.let(::encodeAnswer))
        }
        is WorkerMessage.State -> {
            kind("state")
            put("snapshot", encodeSnapshot(message.snapshot))
        }
        is WorkerMessage.Progressed -> {
            kind("progress")
            put("progress", encodeProgress(message.progress))
        }
        is WorkerMessage.Stats -> {
            kind("stats")
            put("stats", encodeStats(message.stats))
        }
        is WorkerMessage.Event -> {
            kind("event")
            put("event", encodeEvent(message.event))
        }
        is WorkerMessage.Cover -> {
            kind("cover")
            message.cover?.let { cover ->
                put("bytes", latin1(cover.bytes))
                put("mimeType", cover.mimeType)
            }
        }
        is WorkerMessage.Audio -> {
            kind("audio")
            put("resume", message.resume)
        }
    }
}

private fun encodeCommand(command: Command): JsAny = record {
    kind(command.member)
    when (command) {
        is Command.Open -> put("item", encodeItem(command.item))
        is Command.OpenQueue -> {
            put("items", command.items.encodeEach(::encodeItem))
            put("startIndex", command.startIndex)
        }
        is Command.Seek -> {
            put("to", command.to)
            put("mode", command.mode)
        }
        is Command.ReadPlaylist -> {
            put("uri", command.uri)
            put("headers", command.headers.toJsObject())
        }
        is Command.SeekToSubtitleLine -> put("offset", command.offset)
        is Command.StepSubtitleDelay -> put("offset", command.offset)
        is Command.SetItemDetails -> {
            put("title", command.title)
            put("artist", command.artist)
            put("album", command.album)
        }
        is Command.SetItemChapters -> {
            put("chapters", command.chapters.encodeEach(::encodeChapter))
            put("keepsFileChapters", command.keepsFileChapters)
        }
        is Command.SetItemCover -> put("cover", command.cover?.let(::encodeCoverSource))
        is Command.Restore -> {
            put("properties", command.properties.toJsObject())
            put("items", command.items.encodeEach(::encodeItem))
        }
        is Command.AddToQueue -> {
            put("items", command.items.encodeEach(::encodeItem))
            put("index", command.index)
        }
        is Command.RemoveFromQueue -> put("index", command.index)
        is Command.MoveInQueue -> {
            put("from", command.from)
            put("to", command.to)
        }
        is Command.SetQueueOrder -> put("order", numbers(command.order.map(Int::toDouble)))
        is Command.StepFrame -> put("direction", command.direction)
        is Command.SeekToChapter -> put("index", command.index)
        is Command.SelectTrack -> {
            put("kind", command.kind)
            put("track", command.track?.value)
        }
        is Command.SelectSecondarySubtitle -> put("track", command.track?.value)
        is Command.SelectVariant -> put("index", command.index)
        is Command.SelectAngle -> put("index", command.index)
        is Command.SelectProgram -> put("number", command.number)
        is Command.SelectEdition -> put("index", command.index)
        is Command.AddExternalSubtitle -> put("source", encodeSubtitle(command.source))
        is Command.AddExternalAudio -> put("source", encodeAudio(command.source))
        is Command.ReloadExternalSubtitle -> {
            put("track", command.track.value)
            put("encoding", command.encoding)
        }
        Command.Stop, Command.SeekToLiveEdge, Command.Next, Command.Previous, Command.ClearQueue, Command.NextChapter,
        Command.PreviousChapter, Command.DiagnosticsDump, Command.SupportBundle, Command.WarningHistory, Command.Summary, Command.Memento,
        -> Unit
    }
}

private fun encodeControl(control: Control): JsAny = record {
    kind(control.member)
    when (control) {
        Control.Play, Control.ReportViewerAct -> Unit
        is Control.Pause -> put("value", control.reason)
        is Control.SetViewport -> {
            put("width", control.width)
            put("height", control.height)
            put("scale", control.scale)
        }
        is Control.SetOutputLatency -> put("seconds", control.seconds)
        is Control.RequestSeek -> {
            put("to", control.to)
            put("mode", control.mode)
        }
        is Control.SetSpeed -> put("value", control.value)
        is Control.SetPreservePitch -> put("value", control.value)
        is Control.SetKeyframeChoice -> put("choice", control.choice)
        is Control.SetVolume -> {
            put("value", control.value)
            put("over", control.over)
        }
        is Control.SetDuckLevel -> put("value", control.level)
        is Control.SetBalance -> put("value", control.value)
        is Control.SetStereoMode -> put("value", control.mode)
        is Control.SetNightMode -> put("value", control.on)
        is Control.SetDialogueLevel -> put("value", control.db)
        is Control.SetReplayGain -> {
            put("value", control.mode)
            put("preampDb", control.preampDb)
            put("fallbackDb", control.fallbackDb)
        }
        is Control.SetBinauralDownmix -> put("value", control.enabled)
        is Control.SetVocalRemoval -> put("value", control.strength)
        is Control.SetCrossfeed -> {
            put("value", control.strength)
            put("onlyOnHeadphones", control.onlyOnHeadphones)
        }
        is Control.SetLoudnessTarget -> put("value", control.lufs)
        is Control.SetAudioPurpose -> put("value", control.purpose)
        is Control.SetOutputMode -> {
            put("value", control.mode)
            put("passthrough", encodePassthrough(control.passthrough))
        }
        is Control.SetPitch -> put("value", control.semitones)
        is Control.SetKeptTracks -> control.tracks?.let { put("value", encodeKeptTracks(it)) }
        is Control.SetPauseAtItemEnd -> put("value", control.on)
        is Control.SetSkipSilence -> put("value", control.on)
        is Control.SetMuted -> put("value", control.value)
        is Control.SetVideoEnabled -> put("value", control.enabled)
        is Control.SetLoop -> {
            put("value", control.mode)
            put("rounds", control.rounds?.let(::encodeLoopRounds))
        }
        is Control.SetShuffle -> {
            put("value", control.enabled)
            putExact("seed", control.seed)
        }
        is Control.SetAbLoop -> {
            put("a", control.a)
            put("b", control.b)
            put("rounds", control.rounds?.let(::encodeLoopRounds))
        }
        is Control.SetVideoScale -> put("value", control.mode)
        is Control.SetVideoAdjustments -> put("value", encodeAdjustments(control.value))
        is Control.SetRenderQuality -> put("value", encodeRenderQuality(control.value))
        is Control.SetVideoTransform -> put("value", encodeTransform(control.value))
        is Control.SetCutsBlackBars -> put("value", control.on)
        is Control.SetPictureCrop -> control.value?.let { put("value", encodeCrop(it)) }
        is Control.SetSphericalView -> put("value", encodeView(control.value))
        is Control.SetStereo3dMode -> put("value", control.mode)
        is Control.SetHdrPolicy -> put("value", control.value)
        is Control.SetVariantLimits -> {
            put("maxBitrate", control.maxBitrate)
            put("maxVideoHeight", control.maxVideoHeight)
        }
        is Control.SetFlashGuard -> put("value", control.value)
        is Control.SetSubtitleDelay -> put("value", control.value)
        is Control.SetSubtitleStretch -> {
            put("value", control.value)
            put("secondary", control.secondary)
        }
        is Control.SetSubtitleScale -> put("value", control.value)
        is Control.SetSubtitleStyle -> put("value", control.value?.let(::encodeStyle))
        is Control.SetSubtitlePosition -> put("value", control.value)
        is Control.SetForcedPicturesOnly -> put("value", control.value)
        is Control.SetSubtitleSafeArea -> put("value", encodeSafeArea(control.value))
        is Control.SetAudioDelay -> put("value", control.value)
        is Control.SetAudioDelays -> put("value", control.delays?.let(::encodeDelays))
        is Control.SetSleepTimer -> {
            put("value", control.timer?.let(::encodeSleepTimer))
            put("fade", control.fade)
        }
        is Control.SetEqualizer -> put("value", encodeEqualizer(control.settings))
        is Control.SetFurthestPosition -> {
            put("position", control.position)
            put("queueIndex", control.queueIndex)
        }
        is Control.SetMarkers -> put("value", control.markers.encodeEach(::encodeMarker))
    }
}

private fun encodeAnswer(answer: Answer): JsAny = record {
    when (answer) {
        is Answer.Change -> {
            kind("change")
            put("change", encodeTrackChange(answer.change))
        }
        is Answer.Track -> {
            kind("track")
            put("id", answer.id.value)
        }
        is Answer.Text -> {
            kind("text")
            put("text", answer.text)
        }
        is Answer.Warnings -> {
            kind("warnings")
            put("warnings", answer.warnings.encodeEach(::encodeTimedWarning))
        }
        is Answer.Summary -> {
            kind("summary")
            put("summary", answer.summary?.let(::encodeSummary))
        }
        is Answer.Time -> {
            kind("time")
            put("value", answer.value)
        }
        is Answer.Items -> {
            kind("items")
            put("items", answer.items.encodeEach(::encodeItem))
        }
        is Answer.Memento -> {
            kind("memento")
            put("properties", answer.properties.toJsObject())
            put("items", answer.items.encodeEach(::encodeItem))
        }
    }
}

private fun encodeFailure(failure: Failure): JsAny = record {
    when (failure) {
        is Failure.Playback -> {
            kind("playback")
            put("error", encodeError(failure.error))
        }
        is Failure.Argument -> {
            kind("argument")
            put("message", failure.message)
        }
        is Failure.State -> {
            kind("state")
            put("message", failure.message)
        }
        is Failure.Unsupported -> {
            kind("unsupported")
            put("message", failure.message)
        }
    }
}

private fun encodeTrackChange(change: TrackChange): JsAny = record {
    when (change) {
        is TrackChange.Applied -> {
            kind("Applied")
            put("kind", change.kind)
            put("track", change.track?.value)
        }
        is TrackChange.Superseded -> {
            kind("Superseded")
            put("kind", change.kind)
            put("track", change.by?.value)
        }
        is TrackChange.Discarded -> {
            kind("Discarded")
            put("reason", change.reason)
        }
    }
}

@OptIn(KitePlayerLowLevelApi::class)
private fun encodeItem(item: MediaItem): JsAny = record {
    put("uri", item.uri)
    put("headers", item.headers.toJsObject())
    put("subtitles", item.externalSubtitles.encodeEach(::encodeSubtitle))
    put("videoFilter", item.videoFilter)
    put("start", item.startPosition)
    put("formatHint", item.formatHint)
    put("openOptions", item.openOptions.toJsObject())
    put("demux", encodeDemux(item.demux))
    put("title", item.title)
    put("artist", item.artist)
    put("album", item.album)
    put("id", item.id)
    if (item.extras.isNotEmpty()) put("extras", item.extras.toJsObject())
    put("audioFilter", item.audioFilter)
    put("audioContent", item.audioContent.name)
    item.clip?.let { clip ->
        put("clipStart", clip.start)
        put("clipEnd", clip.end)
    }
    item.growth?.let { growth -> put("growthEndsAfter", growth.endsAfter) }
    item.thumbnails?.let { put("thumbnails", it.uri) }
    put("chapters", item.chapters.encodeEach(::encodeChapter))
    put("keepsFileChapters", item.keepsFileChapters)
    put("chaptersUri", item.chaptersUri)
    put("parts", item.parts.encodeEach { part ->
        record {
            put("uri", part.uri)
            part.clip?.let { clip ->
                put("clipStart", clip.start)
                put("clipEnd", clip.end)
            }
            put("title", part.title)
        }
    })
    put("stillDuration", item.stillDuration)
    put("viewerSeeking", item.viewerRules.seeking.name)
    put("viewerFasterSpeed", item.viewerRules.fasterSpeed)
    put("cover", item.cover?.let(::encodeCoverSource))
    if (item.runsIntoNext) put("runsIntoNext", true)
    item.replayGainDb?.let { put("replayGainDb", it) }
    put("loudness", item.loudness?.let(::encodeLoudness))
    item.isLive?.let { put("isLive", it) }
    put("mirrors", item.mirrors.encodeEach { mirror ->
        record {
            put("uri", mirror.uri)
            if (mirror.headers.isNotEmpty()) put("headers", mirror.headers.toJsObject())
            put("formatHint", mirror.formatHint)
            if (mirror.openOptions.isNotEmpty()) put("options", mirror.openOptions.toJsObject())
        }
    })
    item.drm?.let { drm -> put("drm", record { put("keys", drm.keys.toJsObject()) }) }
    put("audio", item.externalAudio.encodeEach(::encodeAudio))
    put("linked", item.linkedFiles.encodeEach { file -> record { put("uri", file.uri) } })
    put("interstitials", item.interstitials.encodeEach(::encodeBreak))
    put("thumbnailsFromVideo", item.thumbnailsFromVideo?.toString())
}

/** An interstitial of the application (#1296). Its place can be the end, which is no number of microseconds. */
private fun encodeBreak(asked: Interstitial): JsAny = record {
    if (asked.at == Duration.INFINITE) put("atEnd", true) else put("at", asked.at)
    put("assets", asked.assets.encodeEach(::encodeItem))
    put("skippable", asked.skippable)
    put("once", asked.once)
    put("resumeOffset", asked.resumeOffset)
    put("playoutLimit", asked.playoutLimit)
    put("skipAfter", asked.skipAfter)
    put("assetSkipAfter", asked.assetSkipAfter.encodeEach { after -> record { if (after == Duration.INFINITE) put("never", true) else put("after", after) } })
    put("links", asked.links.encodeEach { link -> record { put("link", link) } })
}

private fun encodeCoverSource(source: CoverSource): JsAny = record {
    put("uri", source.uri)
    put("preferFile", source.preferFile)
}

private fun encodeAudio(source: AudioSource): JsAny = record {
    put("uri", source.uri)
    put("title", source.title)
    put("language", source.language)
}

private fun encodeSubtitle(source: SubtitleSource): JsAny = record {
    put("uri", source.uri)
    put("title", source.title)
    put("language", source.language)
    put("selectImmediately", source.selectImmediately)
    put("delay", source.timing.delay)
    put("stretch", source.timing.stretch)
    put("encoding", source.encoding)
}

private fun encodeDemux(demux: DemuxPolicy): JsAny = record {
    put(
        "probe",
        record {
            when (val probe = demux.probe) {
                ProbeDepth.Default -> kind("Default")
                ProbeDepth.Fast -> kind("Fast")
                ProbeDepth.Thorough -> kind("Thorough")
                is ProbeDepth.Custom -> {
                    kind("Custom")
                    put("bytes", probe.bytes)
                    put("duration", probe.duration)
                }
            }
        },
    )
    put("corruptPackets", demux.corruptPackets)
    put("generateTimestamps", demux.generateTimestamps)
    put("lowLatency", demux.lowLatency)
    put("skipInitialBytes", demux.skipInitialBytes)
    put("maxBitrate", demux.maxBitrate)
    put("maxVideoHeight", demux.maxVideoHeight)
    put("variant", demux.variant)
    put("liveStart", demux.liveStart)
    put("program", demux.program)
    put("edition", demux.edition)
    put("streamRun", demux.streamRun)
    put("tagEncoding", demux.tagEncoding)
    if (!demux.orderedEditions) put("orderedEditions", false)
    // The page's own choice of variant, which went missing here and left the worker on its canvas's fit (#599).
    put(
        "fit",
        demux.fit?.let { fit ->
            record {
                put("drawnWidth", fit.drawnWidth)
                put("drawnHeight", fit.drawnHeight)
                if (fit.showsHdr) put("showsHdr", true)
            }
        },
    )
}

private fun encodeSnapshot(snapshot: PlayerSnapshot): JsAny = record {
    put("status", snapshot.status)
    put("media", snapshot.media?.let(::encodeItem))
    put("duration", snapshot.duration)
    put("seekable", snapshot.seekable)
    put("videoSize", snapshot.videoSize?.let(::encodeVideoSize))
    put("tracks", encodeTracks(snapshot.tracks))
    put("chapters", snapshot.chapters.encodeEach(::encodeChapter))
    put("editions", snapshot.editions.encodeEach(::encodeEdition))
    put("edition", snapshot.edition)
    put("markers", snapshot.markers.encodeEach(::encodeMarker))
    put("metadata", snapshot.metadata.toJsObject())
    put("speed", snapshot.speed)
    put("volume", snapshot.volume)
    put("muted", snapshot.muted)
    put("loop", snapshot.loop)
    put("videoScale", snapshot.videoScale)
    put("videoAdjustments", encodeAdjustments(snapshot.videoAdjustments))
    put("renderQuality", encodeRenderQuality(snapshot.renderQuality))
    put("videoTransform", encodeTransform(snapshot.videoTransform))
    put("sphericalView", encodeView(snapshot.sphericalView))
    put("subtitleDelay", snapshot.subtitleDelay)
    put("subtitleStretch", snapshot.subtitleStretch)
    put("secondarySubtitleStretch", snapshot.secondarySubtitleStretch)
    put("container", snapshot.container)
    put("sizeBytes", snapshot.sizeBytes)
    put("subtitleScale", snapshot.subtitleScale)
    put("subtitleStyle", snapshot.subtitleStyle?.let(::encodeStyle))
    put("subtitlePosition", snapshot.subtitlePosition)
    put("forcedPicturesOnly", snapshot.forcedPicturesOnly)
    put("subtitleTypesetter", snapshot.subtitleTypesetter)
    put("audioDelay", snapshot.audioDelay)
    put("audioDelays", snapshot.audioDelays?.let(::encodeDelays))
    put("asksViewer", snapshot.asksViewer)
    put("cutsBlackBars", snapshot.cutsBlackBars)
    snapshot.pictureCrop?.let { put("pictureCrop", encodeCrop(it)) }
    snapshot.cutEdges?.let { put("cutEdges", encodeCrop(it)) }
    snapshot.mirrorInUse?.let { put("mirrorInUse", it) }
    snapshot.audioRoute?.let { route ->
        put("audioRoute", record {
            put("id", route.id)
            put("name", route.name)
            put("kind", route.kind.name)
        })
    }
    put("abLoopA", snapshot.abLoopA)
    put("abLoopB", snapshot.abLoopB)
    put("preservePitch", snapshot.preservePitch)
    put("error", snapshot.error?.let(::encodeError))
    put("generation", snapshot.generation.value)
    put("queue", snapshot.queue.encodeEach(::encodeItem))
    put("queueIndex", snapshot.queueIndex)
    put("audioSessionId", snapshot.audioSessionId)
    put("replayGainDb", snapshot.appliedReplayGainDb)
    put("balance", snapshot.balance)
    put("stereoMode", snapshot.stereoMode)
    put("nightMode", snapshot.nightMode)
    put("dialogueLevelDb", snapshot.dialogueLevelDb)
    put("dialogueSource", snapshot.dialogueSource.name)
    put("pitchSemitones", snapshot.pitchSemitones)
    put("skipSilence", snapshot.skipSilence)
    put("videoEnabled", snapshot.videoEnabled)
    put("sleepTimer", snapshot.sleepTimer?.let(::encodeSleepTimer))
    put("equalizer", encodeEqualizer(snapshot.equalizer))
    put("shuffle", snapshot.shuffle)
    put("queueOrder", numbers(snapshot.queueOrder.map(Int::toDouble)))
    put("playRequested", snapshot.playRequested)
    put("preloadedIndex", snapshot.preloadedIndex)
    put("hdrPolicy", snapshot.hdrPolicy)
    put("flashGuard", snapshot.flashGuard)
    put("videoDynamicRange", snapshot.videoDynamicRange)
    put("failedQueueItems", numbers(snapshot.failedQueueItems.sorted().map(Int::toDouble)))
    put("durationIsEstimate", snapshot.durationIsEstimate)
    put("lyrics", snapshot.lyrics)
    put("reconnecting", snapshot.reconnecting)
    put("shownAspect", snapshot.shownAspect)
    put("protectedFrom", snapshot.protectedFrom)
    put("pauseAtItemEnd", snapshot.pauseAtItemEnd)
    snapshot.keptTracks?.let { put("keptTracks", encodeKeptTracks(it)) }
    put("stoppedAtMarker", snapshot.stoppedAtMarker?.let(::encodeMarker))
    put("loopRounds", snapshot.loopRounds?.let(::encodeLoopRounds))
    put("loopRound", snapshot.loopRound)
    put("pauseReason", snapshot.pauseReason)
    put("resumesByItself", snapshot.resumesByItself)
    if (snapshot.sessionData.isNotEmpty()) put("sessionData", snapshot.sessionData.encodeEach(::encodeSessionData))
    snapshot.audioOutput?.let { out ->
        put("audioOutput", record {
            put("mode", out.mode)
            put("channels", out.channels)
            put("sampleRate", out.sampleRate)
            put("codec", out.codec)
            put("spatialized", out.spatialized)
        })
    }
    put("stereo3dMode", snapshot.stereo3dMode)
    put("audioSettings", encodeAudioSettings(snapshot.audioSettings))
}

private fun encodeVideoSize(size: VideoSize): JsAny = record {
    put("width", size.width)
    put("height", size.height)
    put("parNum", size.pixelAspectNumerator)
    put("parDen", size.pixelAspectDenominator)
}

private fun encodeTracks(tracks: Tracks): JsAny = record {
    put("all", tracks.all.encodeEach(::encodeTrack))
    put("video", tracks.selectedVideo?.value)
    put("audio", tracks.selectedAudio?.value)
    put("subtitle", tracks.selectedSubtitle?.value)
    put("secondarySubtitle", tracks.selectedSecondarySubtitle?.value)
    put("variants", tracks.variants.encodeEach(::encodeVariant))
    put("variant", tracks.selectedVariant)
    put("angles", tracks.streamAngles.encodeEach(::encodeAngle))
    put("programs", tracks.programs.encodeEach(::encodeProgram))
    put("program", tracks.selectedProgram)
    tracks.thumbnails?.let { set ->
        put("thumbnails", record {
            put("width", set.width)
            put("height", set.height)
            put("interval", set.interval)
        })
    }
}

private fun encodeTrack(track: TrackInfo): JsAny = record {
    put("id", track.id.value)
    put("kind", track.kind)
    put("codec", track.codec)
    put("language", track.language)
    put("title", track.title)
    put("isDefault", track.isDefault)
    put("isForced", track.isForced)
    put("isAccessibility", track.isAccessibility)
    put("bitrate", track.bitrate)
    put("videoSize", track.videoSize?.let(::encodeVideoSize))
    put("frameRate", track.frameRate)
    put("sampleRate", track.sampleRate)
    put("channels", track.channels)
    put("isCoverArt", track.isCoverArt)
    put("metadata", track.metadata.toJsObject())
    put("dolbyVision", track.dolbyVision?.let(::encodeDolbyVision))
    put("projection", track.projection?.let(::encodeProjection))
    put("rotationDegrees", track.rotationDegrees)
    put("mirrored", track.mirrored)
    put("stereo3d", track.stereo3d?.let(::encodeStereo3d))
    put("isCommentary", track.isCommentary)
    put("isHearingImpaired", track.isHearingImpaired)
    put("isVisualImpaired", track.isVisualImpaired)
    put("isKaraoke", track.isKaraoke)
    put("dynamicRange", track.dynamicRange?.name)
    put("bitDepth", track.bitDepth)
    put("channelLayout", track.channelLayout)
    put("objectAudio", track.objectAudio?.name)
    put("codecProfileName", track.codecProfileName)
}

private fun encodeStereo3d(value: Stereo3dLayout): JsAny = record {
    put("arrangement", value.arrangement)
    put("inverted", value.inverted)
    put("primaryEye", value.primaryEye)
}

private fun encodeProjection(value: VideoProjection): JsAny = record {
    put("kind", encodeProjectionKind(value.kind))
    put("yaw", value.yaw)
    put("pitch", value.pitch)
    put("roll", value.roll)
}

private fun encodeProjectionKind(shape: ProjectionKind): JsAny = record {
    when (shape) {
        ProjectionKind.Equirectangular -> kind("Equirectangular")
        is ProjectionKind.EquirectangularTile -> {
            kind("EquirectangularTile")
            put("left", shape.left)
            put("top", shape.top)
            put("right", shape.right)
            put("bottom", shape.bottom)
        }
        is ProjectionKind.Cubemap -> {
            kind("Cubemap")
            put("padding", shape.padding)
        }
        is ProjectionKind.Other -> {
            kind("Other")
            put("name", shape.name)
        }
    }
}

private fun encodeDolbyVision(info: DolbyVisionInfo): JsAny = record {
    put("profile", info.profile)
    put("level", info.level)
    put("baseLayerCompatibility", info.baseLayerCompatibility)
    put("hasEnhancementLayer", info.hasEnhancementLayer)
}

private fun encodeVariant(variant: StreamVariant): JsAny = record {
    put("index", variant.index)
    put("bitrate", variant.bitrate)
    put("width", variant.width)
    put("height", variant.height)
    put("frameRate", variant.frameRate)
    put("codecs", variant.codecs)
    if (variant.hdr) put("hdr", true)
    put("supplementalCodecs", variant.supplementalCodecs)
    put("score", variant.score)
    put("videoLayout", variant.videoLayout)
    put("angle", variant.angle)
}

private fun encodeAngle(angle: CameraAngle): JsAny = record {
    put("index", angle.index)
    put("name", angle.name)
    put("language", angle.language)
    put("roles", strings(angle.roles))
}

private fun encodeProgram(program: MediaProgram): JsAny = record {
    put("number", program.number)
    put("tracks", numbers(program.tracks.map { it.value.toDouble() }))
    put("name", program.name)
    put("provider", program.provider)
    put("metadata", program.metadata.toJsObject())
}

private fun encodeKeptTracks(kept: KeptTracks): JsAny = record {
    kept.audio?.let { put("audio", encodeKeptTrack(it)) }
    kept.subtitle?.let { put("subtitle", encodeKeptTrack(it)) }
    put("subtitlesOff", kept.subtitlesOff)
}

private fun encodeKeptTrack(track: KeptTrack): JsAny = record {
    put("language", track.language)
    put("commentary", track.isCommentary)
    put("accessibility", track.isAccessibility)
    put("forced", track.isForced)
}

private fun encodeSessionData(data: HlsSessionData): JsAny = record {
    put("id", data.id)
    put("value", data.value)
    put("language", data.language)
    put("uri", data.uri)
    put("format", data.format)
}

private fun encodeChapter(chapter: Chapter): JsAny = record {
    put("index", chapter.index)
    put("start", chapter.start)
    put("end", chapter.end)
    put("title", chapter.title)
    put("skipType", chapter.skipType)
    put("imageUri", chapter.imageUri)
    put("link", chapter.link)
}

private fun encodeEdition(edition: MediaEdition): JsAny = record {
    put("index", edition.index)
    put("title", edition.title)
    // An edition's UID is any 64-bit number, which a JavaScript number does not hold exactly.
    put("uid", edition.uid?.toString())
    put("isDefault", edition.isDefault)
    put("isHidden", edition.isHidden)
    put("isOrdered", edition.isOrdered)
    put("duration", edition.duration)
}

private fun encodeLoopRounds(rounds: LoopRounds): JsAny = record {
    put("count", rounds.count)
    put("pause", rounds.pause)
    put("speedStep", rounds.speedStep)
    put("endSpeed", rounds.endSpeed)
    put("pausesAfterLast", rounds.pausesAfterLast)
}

private fun encodeMarker(marker: Marker): JsAny = record {
    put("position", marker.position)
    put("id", marker.id)
    put("stops", marker.stops)
    put("resumeAfter", marker.resumeAfter)
    put("showsOnSeekBar", marker.showsOnSeekBar)
}

private fun encodeSummary(summary: PlaybackSummary): JsAny = record {
    put("itemId", summary.itemId)
    put("queueIndex", summary.queueIndex)
    put("end", summary.end)
    put("error", summary.error)
    put("errorReason", summary.errorReason)
    put("openedAhead", summary.openedAhead)
    put("timeToFirstPicture", summary.timeToFirstPicture)
    put("starting", summary.starting)
    put("playing", summary.playing)
    put("paused", summary.paused)
    put("loading", summary.loading)
    put("stops", summary.stops)
    put("seeking", summary.seeking)
    put("seeks", summary.seeks)
    put("adBreaks", summary.adBreaks)
    put(
        "qualities",
        summary.qualities.encodeEach { quality ->
            record {
                put("width", quality.width)
                put("height", quality.height)
                put("bitrate", quality.bitrate)
                put("playing", quality.playing)
            }
        },
    )
    put("droppedPictures", summary.droppedPictures)
    put("bytes", summary.bytes)
}

/** An interstitial asset that plays (#1010), with what asked for it: a date range or an [Interstitial]. */
private fun encodeInterstitial(playback: InterstitialPlayback): JsAny = record {
    playback.dateRange?.let { put("dateRange", encodeTimedEvent(it)) }
    playback.interstitial?.let { put("interstitial", encodeBreak(it)) }
    put("assetUri", playback.assetUri)
    put("assetIndex", playback.assetIndex)
    put("assetCount", playback.assetCount)
    put("duration", playback.duration)
    put("position", playback.position)
    put("skippable", playback.skippable)
    put("skippableFrom", playback.skippableFrom)
    put("link", playback.link)
}

/** A timed event of the stream (#702), its bytes as Latin-1 text. */
private fun encodeTimedEvent(event: TimedEvent): JsAny = record {
    put("position", event.position)
    put("duration", event.duration)
    when (event) {
        is HlsDateRange -> {
            kind("HlsDateRange")
            put("id", event.id)
            put("className", event.className)
            put("startDate", event.startDateMillis.toString())
            put("plannedDuration", event.plannedDuration)
            put("endOnNext", event.endOnNext)
            put("attributes", event.attributes.toJsObject())
        }
        is DashEvent -> {
            kind("DashEvent")
            put("schemeIdUri", event.schemeIdUri)
            put("value", event.value)
            put("id", event.id)
            put("messageData", latin1(event.messageData))
            put("inband", event.inband)
        }
        is Scte35Splice -> {
            kind("Scte35Splice")
            put("commandType", event.commandType)
            put("section", latin1(event.section))
        }
        is PeriodStart -> {
            kind("PeriodStart")
            put("id", event.id)
            put("start", event.start)
        }
        is TimedMetadata -> {
            kind("TimedMetadata")
            put("id3", latin1(event.id3))
        }
    }
}

private fun encodeAdjustments(value: VideoAdjustments): JsAny = record {
    put("brightness", value.brightness)
    put("contrast", value.contrast)
    put("saturation", value.saturation)
    put("hue", value.hueDegrees)
    put("gamma", value.gamma)
    if (!value.colors.isIdentity) put("colors", value.colors.values.joinToString(","))
}

private fun encodeRenderQuality(value: RenderQuality): JsAny = record {
    put("dither", value.dither)
    put("deband", value.deband)
    put("debandThreshold", value.debandThreshold)
    put("debandRange", value.debandRange)
    put("debandGrain", value.debandGrain)
    put("scaler", value.scaler)
    put("linearLight", value.linearLight)
    put("animationUpscaler", value.animationUpscaler)
    put("smoothMotion", value.smoothMotion)
}

private fun encodeCrop(value: PictureCrop): JsAny = record {
    put("top", value.top)
    put("bottom", value.bottom)
    put("left", value.left)
    put("right", value.right)
}

private fun decodeCrop(o: JsAny) = PictureCrop(
    top = o.int("top") ?: 0, bottom = o.int("bottom") ?: 0, left = o.int("left") ?: 0, right = o.int("right") ?: 0,
)

private fun encodeTransform(value: VideoTransform): JsAny = record {
    put("aspect", value.aspectOverride)
    put("zoom", value.zoom)
    put("panX", value.panX)
    put("panY", value.panY)
    put("rotation", value.rotationDegrees)
    put("mirrorHorizontal", value.mirrorHorizontal)
    put("mirrorVertical", value.mirrorVertical)
}

private fun encodeView(value: SphericalView): JsAny = record {
    put("yaw", value.yaw)
    put("pitch", value.pitch)
    put("roll", value.roll)
    put("fieldOfView", value.fieldOfView)
    put("projected", value.projected)
}

private fun encodeStyle(value: SubtitleStyleOverride): JsAny = record {
    put("fontFamily", value.fontFamily)
    put("fontSizePx", value.fontSizePx)
    put("primaryColor", value.primaryColor)
    put("outlineColor", value.outlineColor)
    put("outlineWidthPx", value.outlineWidthPx)
    put("shadowColor", value.shadowColor)
    put("shadowOffsetPx", value.shadowOffsetPx)
    put("backgroundColor", value.backgroundColor)
    put("backgroundPaddingPx", value.backgroundPaddingPx)
    put("bold", value.bold)
    put("italic", value.italic)
}

private fun encodeSafeArea(value: SubtitleSafeArea): JsAny = record {
    put("left", value.left)
    put("top", value.top)
    put("right", value.right)
    put("bottom", value.bottom)
}

private fun encodeSleepTimer(timer: SleepTimer): JsAny = record {
    when (timer) {
        is SleepTimer.After -> {
            kind("After")
            put("duration", timer.duration)
        }
        is SleepTimer.At -> {
            kind("At")
            put("position", timer.position)
        }
        SleepTimer.EndOfItem -> kind("EndOfItem")
    }
}

private fun encodeEqualizer(value: EqualizerSettings): JsAny = record {
    put("gainsDb", numbers(value.gainsDb.map(Float::toDouble)))
    put("preampDb", value.preampDb)
    put("filters", value.filters.encodeEach(::encodeEqualizerFilter))
}

private fun encodeEqualizerFilter(value: EqualizerFilter): JsAny = record {
    put("kind", value.kind)
    put("frequencyHz", value.frequencyHz)
    put("gainDb", value.gainDb)
    put("q", value.q)
}

/** Every field of [config] that is a plain value (#902). [crossingRefusal] refuses the rest before it gets here. */
@OptIn(KitePlayerLowLevelApi::class)
private fun encodeConfig(config: PlayerConfig): JsAny = record {
    put("renderQuality", encodeRenderQuality(config.renderQuality))
    put("syncMode", config.syncMode)
    put(
        "hardwareDecode",
        record {
            when (val policy = config.hardwareDecode) {
                HwdecPolicy.Auto -> kind("Auto")
                HwdecPolicy.Off -> kind("Off")
                HwdecPolicy.Require -> kind("Require")
                is HwdecPolicy.Prefer -> {
                    kind("Prefer")
                    put("order", strings(policy.order.map { it.name }))
                }
            }
        },
    )
    put("frameDrop", config.frameDrop)
    put("buffer", encodeBuffer(config.buffer))
    put("audio", encodeAudioConfig(config.audio))
    put("subtitles", encodeSubtitleConfig(config.subtitles))
    put("progressInterval", config.progressInterval)
    put("statsInterval", config.statsInterval)
    put("frameEvents", config.frameEvents)
    put("network", encodeNetwork(config.network))
    put("videoEnabled", config.videoEnabled)
    put("deinterlace", config.deinterlace)
    put("queue", encodeQueueConfig(config.queue))
    put("hdrPolicy", config.hdrPolicy)
    put("externalClockMaxTrim", config.externalClock.maxTrim)
    put("keyframeChoice", config.keyframeChoice)
    put("flashGuard", config.flashGuard)
    put("interstitials", config.interstitials)
    put("interstitialWait", config.interstitialWait)
    put("stillDuration", config.stillDuration)
    put("resumeRewind", config.resumeRewind.encodeEach { step -> record { put("after", step.after); put("back", step.back) } })
    config.viewerCheck?.let { check ->
        put("viewerCheck", record {
            put("after", check.after)
            put("items", check.items)
            put("wait", check.wait)
            put("atItemEnd", check.atItemEnd)
        })
    }
    config.meteredLimits?.let { limits ->
        put("meteredLimits", record {
            put("maxBitrate", limits.maxBitrate)
            put("maxVideoHeight", limits.maxVideoHeight)
            put("readAhead", limits.readAhead)
            put("preloadNext", limits.preloadNext)
        })
    }
    config.videoCodecOrder?.let { put("videoCodecOrder", strings(it)) }
    put("savesMemory", config.savesMemory)
    put("startsByNetwork", config.startQuality != null)
    config.startQuality?.let { start ->
        put("startQuality", record {
            put("cautious", start.cautiousBitsPerSecond)
            put("free", start.freeBitsPerSecond)
            put("metered", start.meteredBitsPerSecond)
        })
    }
    put("maxBitrate", config.maxBitrate)
    put("maxVideoHeight", config.maxVideoHeight)
    put("lowDelayDecode", config.decoderTuning.lowDelayDecode)
    put("decoderOptions", config.decoderTuning.options.toJsObject())
}

private fun encodeBuffer(value: BufferPolicy): JsAny = record {
    put("readyDuration", value.readyDuration)
    put("readyPackets", value.readyPackets)
    put("softTarget", value.softTarget)
    put("totalBytes", value.totalBytes)
    put("totalDuration", value.totalDuration)
    put("videoFrameQueue", value.videoFrameQueue)
    put("stallTimeout", value.stallTimeout)
    put("liveDelay", value.liveDelay)
    put("decoderTimeout", value.decoderTimeout)
}

private fun encodeAudioConfig(value: AudioConfig): JsAny = record {
    put("preferredLanguages", strings(value.preferredLanguages))
    put("preservePitch", value.preservePitch)
    put("downmixNormalize", value.downmix.normalize)
    put("downmixIncludeLfe", value.downmix.includeLfe)
    put("volumeCeiling", value.volumeCeiling)
    put("equalizer", encodeEqualizer(value.equalizer))
    put("replayGain", value.replayGain)
    put("replayGainPreampDb", value.replayGainPreampDb)
    put("replayGainFallbackDb", value.replayGainFallbackDb)
    put("upmix", value.upmix)
    put("matchOutputChannels", value.matchOutputChannels)
    put("outputMode", value.outputMode)
    put("binauralDownmix", value.binauralDownmix)
    put("passthrough", encodePassthrough(value.passthrough))
    put("purpose", value.purpose)
    put("fadePause", value.fades.pause)
    put("fadePlay", value.fades.play)
    put("fadeSeek", value.fades.seek)
    put("dolbyCompression", value.dolbyCompression)
}

private fun encodePassthrough(value: PassthroughConfig): JsAny = record {
    put("encodings", strings(value.encodings.map { it.name }))
    put("dtsCoreFallback", value.dtsCoreFallback)
}

private fun encodeAudioSettings(value: AudioSettings): JsAny = record {
    put("replayGain", value.replayGain)
    put("replayGainPreampDb", value.replayGainPreampDb)
    put("replayGainFallbackDb", value.replayGainFallbackDb)
    put("binauralDownmix", value.binauralDownmix)
    put("outputMode", value.outputMode)
    put("passthrough", encodePassthrough(value.passthrough))
    put("outputDeviceId", value.outputDeviceId)
    put("purpose", value.purpose)
    put("crossfeed", value.crossfeed)
    put("crossfeedOnlyOnHeadphones", value.crossfeedOnlyOnHeadphones)
    put("vocalRemoval", value.vocalRemoval)
    put("loudnessTargetLufs", value.loudnessTargetLufs)
}

private fun encodeLoudness(value: MeasuredLoudness): JsAny = record {
    put("lufs", value.lufs)
    put("peak", value.peak)
}

private fun decodeLoudness(o: JsAny): MeasuredLoudness =
    MeasuredLoudness(o.float("lufs") ?: missing("lufs"), o.float("peak") ?: missing("peak"))

private fun encodeSubtitleConfig(value: SubtitleConfig): JsAny = record {
    put("preferredLanguages", strings(value.preferredLanguages))
    put("autoSelectForced", value.autoSelectForced)
    put("autoSelect", value.autoSelect)
    put("delay", value.delay)
    put("fontScale", value.fontScale)
    put("style", value.style?.let(::encodeStyle))
    put("typesetting", value.typesetting)
    // Each font's bytes as one Latin-1 string, one character a byte, rather than one call a byte.
    put(
        "fonts",
        value.fonts.encodeEach { font ->
            record {
                put("name", font.name)
                put("data", latin1(font.data))
            }
        },
    )
    put("hearingImpairedNotes", value.hearingImpairedNotes)
    put("fallbackEncoding", value.fallbackEncoding)
    put("withMatchingAudio", value.withMatchingAudio)
    put("forcedPicturesOnly", value.forcedPicturesOnly)
    put("forcedPicturesWhenOff", value.forcedPicturesWhenOff)
    put("assColorMatching", value.assColorMatching)
    value.reduceMotion?.let { put("reduceMotion", it) }
    put("secondaryLanguages", strings(value.secondaryLanguages))
    put("secondaryPlacement", value.secondaryPlacement)
}

private fun encodeNetwork(value: NetworkConfig): JsAny = record {
    put("ioCacheEnabled", value.ioCache.enabled)
    put("ioCacheReadChunkBytes", value.ioCache.readChunkBytes)
    put("ioCacheBackWindowBytes", value.ioCache.backWindowBytes)
    put("ioCacheForwardWindowBytes", value.ioCache.forwardWindowBytes)
    put("ioCacheWholeFileBytes", value.ioCache.wholeFileBytes)
    put("autoResolve", value.autoResolve)
    put("recovery", value.recovery?.let { recovery -> record { put("maxWait", recovery.maxWait) } })
    put(
        "proxy",
        value.proxy?.let { proxy ->
            record {
                put("address", proxy.address)
                put("username", proxy.username)
                put("password", proxy.password)
            }
        },
    )
    put("offline", value.offline)
    put("retryOpenFor", value.retryOpenFor)
    put(
        "cmcd",
        value.cmcd?.let { cmcd ->
            record {
                put("contentId", cmcd.contentId)
                put("itemIdIsContentId", cmcd.itemIdIsContentId)
                put("sessionId", cmcd.sessionId)
                put("placement", cmcd.placement)
                put("keys", strings(cmcd.keys.map { it.name }))
            }
        },
    )
}

private fun encodeQueueConfig(value: QueueConfig): JsAny = record {
    put("preloadNext", value.preloadNext)
    put("gapless", value.gapless)
    put("reshuffleEachLap", value.reshuffleEachLap)
    put("onItemFailure", value.onItemFailure)
    put("crossfade", value.crossfade)
    put("shuffleRule", value.shuffleRule.toString())
    put("keepTrackChoice", value.keepTrackChoice)
    put("gaplessAcrossFormats", value.gaplessAcrossFormats)
}

private fun latin1(bytes: ByteArray): String = buildString(bytes.size) { bytes.forEach { append((it.toInt() and 0xFF).toChar()) } }

private fun encodeProgress(progress: Progress): JsAny = record {
    put("position", progress.position)
    put("bufferedAhead", progress.bufferedAhead)
    put(
        "bufferedRanges",
        progress.bufferedRanges.encodeEach { range ->
            record {
                put("start", range.start)
                put("end", range.endInclusive)
            }
        },
    )
    // Unix time in milliseconds, well inside the 2^53 a number holds exactly (#444).
    put("timeOfDay", progress.timeOfDayMillis)
    put("firstTimeOfDay", progress.firstTimeOfDayMillis)
    put("lastTimeOfDay", progress.lastTimeOfDayMillis)
    put("sleepTimeLeft", progress.sleepTimeLeft)
    put("furthest", progress.furthest)
    // The window of a live stream that a seek reaches (#677).
    put(
        "liveWindow",
        progress.liveWindow?.let { window ->
            record {
                put("start", window.start)
                put("edge", window.edge)
            }
        },
    )
}

private fun encodeStats(stats: PlaybackStats): JsAny = record {
    put("decodedVideoFrames", stats.decodedVideoFrames)
    put("submittedFrames", stats.submittedFrames)
    put("headlessFrames", stats.headlessFrames)
    put("droppedFramesLate", stats.droppedFramesLate)
    put("refusedFrames", stats.refusedFrames)
    put("droppedFramesDecode", stats.droppedFramesDecode)
    put("repeatedFrames", stats.repeatedFrames)
    put("audioUnderruns", stats.audioUnderruns)
    put("audioLimitedFrames", stats.audioLimitedFrames)
    put("rebuffers", stats.rebuffers)
    put("droppedEvents", stats.droppedEvents)
    put("avDrift", stats.avDrift)
    put("videoDecodeFps", stats.videoDecodeFps)
    put("videoQueueDepth", stats.videoQueueDepth)
    put("audioQueueDepth", stats.audioQueueDepth)
    put("audioLatency", stats.audioLatency)
    put("audioLatencyQuality", stats.audioLatencyQuality)
    when (val hardware = stats.hardwareDecode) {
        HwdecStatus.Software -> put("hardwareDecode", "Software")
        is HwdecStatus.HardwareZeroCopy -> {
            put("hardwareDecode", "HardwareZeroCopy")
            put("hardwareKind", hardware.kind)
        }
        is HwdecStatus.HardwareWithDownload -> {
            put("hardwareDecode", "HardwareWithDownload")
            put("hardwareKind", hardware.kind)
        }
    }
    put("ioBytesTotal", stats.ioBytesTotal)
    put("ioBytesPerSecond", stats.ioBytesPerSecond)
    put("decodeTimeP50", stats.decodeTimeP50)
    put("decodeTimeP95", stats.decodeTimeP95)
    put("presentLatenessP95", stats.presentLatenessP95)
    put("containerBitrate", stats.containerBitrate)
    put("syncMode", stats.syncMode)
    put("masterClock", stats.masterClock)
    put("lostFrames", stats.lostFrames)
    put("damagedVideoInputs", stats.damagedVideoInputs)
    put("damagedAudioInputs", stats.damagedAudioInputs)
    stats.transport?.let { transport ->
        put("transport", record {
            put("receivedPackets", transport.receivedPackets)
            put("retransmittedPackets", transport.retransmittedPackets)
            put("lostPackets", transport.lostPackets)
            put("recoveredPackets", transport.recoveredPackets)
            put("skippedPackets", transport.skippedPackets)
            put("roundTrip", transport.roundTrip)
            put("latency", transport.latency)
        })
    }
}

private fun encodeTimedWarning(timed: TimedWarning): JsAny = record {
    putExact("atNanos", timed.atNanos)
    put("warning", encodeWarning(timed.warning))
}

private fun encodeEvent(event: PlayerEvent): JsAny = record {
    when (event) {
        is PlayerEvent.Opened -> {
            kind("Opened")
            put("media", encodeItem(event.media))
            put("tracks", encodeTracks(event.tracks))
        }
        is PlayerEvent.SeekCompleted -> {
            kind("SeekCompleted")
            put("generation", event.generation.value)
            put("landedAt", event.landedAt)
        }
        is PlayerEvent.VideoSizeChanged -> {
            kind("VideoSizeChanged")
            put("size", encodeVideoSize(event.size))
        }
        is PlayerEvent.AudioFormatChanged -> {
            kind("AudioFormatChanged")
            put("sampleRate", event.sampleRate)
            put("channels", event.channels)
        }
        is PlayerEvent.FirstFrameRendered -> {
            kind("FirstFrameRendered")
            put("latency", event.latency)
        }
        // Sent when the page sets frameEvents and a renderer reports its frames, which no web output does yet.
        is PlayerEvent.FramePresented -> {
            kind("FramePresented")
            put("pts", event.pts.micros)
            putExact("atNanos", event.atNanos)
            put("latency", event.latency)
            put("exact", event.exact)
            put("latencyKnown", event.latencyKnown)
        }
        // No web output reports it; coded so the list stays complete. The mark is an exact long.
        is PlayerEvent.AudioOutputBecameNoisy -> {
            kind("AudioOutputBecameNoisy")
            putExact("transportMark", event.transportMark)
        }
        PlayerEvent.Ended -> kind("Ended")
        is PlayerEvent.Warning -> {
            kind("Warning")
            put("warning", encodeWarning(event.warning))
        }
        is PlayerEvent.Failed -> {
            kind("Failed")
            put("error", encodeError(event.error))
        }
        is PlayerEvent.ChapterChanged -> {
            kind("ChapterChanged")
            put("chapter", event.chapter?.let(::encodeChapter))
        }
        is PlayerEvent.MarkerReached -> {
            kind("MarkerReached")
            put("marker", encodeMarker(event.marker))
        }
        is PlayerEvent.TimedEventReached -> {
            kind("TimedEventReached")
            put("event", encodeTimedEvent(event.event))
        }
        is PlayerEvent.InterstitialStarted -> {
            kind("InterstitialStarted")
            put("playback", encodeInterstitial(event.playback))
        }
        is PlayerEvent.InterstitialProgressed -> {
            kind("InterstitialProgressed")
            put("playback", encodeInterstitial(event.playback))
            put("percent", event.percent)
        }
        is PlayerEvent.InterstitialEnded -> {
            kind("InterstitialEnded")
            put("playback", encodeInterstitial(event.playback))
            put("reason", event.reason)
        }
        is PlayerEvent.TracksAdded -> {
            kind("TracksAdded")
            put("tracks", event.tracks.encodeEach(::encodeTrack))
        }
        is PlayerEvent.TrackChosenByPlayer -> {
            kind("TrackChosenByPlayer")
            put("kind", event.kind)
            put("track", event.track?.value)
        }
        is PlayerEvent.ItemFinished -> {
            kind("ItemFinished")
            put("summary", encodeSummary(event.summary))
        }
        is PlayerEvent.LoudnessMeasured -> {
            kind("LoudnessMeasured")
            put("media", encodeItem(event.media))
            put("loudness", encodeLoudness(event.loudness))
        }
    }
}

/** The error without its cause, which is a Throwable and does not cross. */
private fun encodeError(error: PlaybackError): JsAny = record {
    when (error) {
        is PlaybackError.SourceUnavailable -> {
            kind("SourceUnavailable")
            put("uri", error.uri)
            put("detail", error.detail)
            put("reason", error.reason)
            put("status", error.httpStatus)
            put("retryAfter", error.retryAfter)
        }
        is PlaybackError.SchemeUnsupported -> {
            kind("SchemeUnsupported")
            put("uri", error.uri)
            put("scheme", error.scheme)
            put("detail", error.detail)
        }
        is PlaybackError.SourceStalled -> {
            kind("SourceStalled")
            put("uri", error.uri)
            put("stalledFor", error.stalledFor)
        }
        is PlaybackError.SourceNotSeekable -> {
            kind("SourceNotSeekable")
            put("uri", error.uri)
        }
        is PlaybackError.NotMedia -> {
            kind("NotMedia")
            put("uri", error.uri)
            put("detail", error.detail)
            put("type", error.contentType)
        }
        is PlaybackError.DrmUnsupported -> {
            kind("DrmUnsupported")
            put("uri", error.uri)
            put("system", error.system)
        }
        is PlaybackError.DrmKeyMissing -> {
            kind("DrmKeyMissing")
            put("uri", error.uri)
            put("keyId", error.keyId)
        }
        is PlaybackError.DownloadRefused -> {
            kind("DownloadRefused")
            put("uri", error.uri)
            put("reason", error.reason.name)
        }
        is PlaybackError.StoreFailed -> {
            kind("StoreFailed")
            put("uri", error.uri)
            put("detail", error.detail)
        }
        is PlaybackError.NotDownloaded -> {
            kind("NotDownloaded")
            put("uri", error.uri)
            put("resource", error.resource)
        }
        is PlaybackError.NoPlayableStream -> {
            kind("NoPlayableStream")
            put("streams", error.streams.encodeEach(::encodeTrack))
        }
        is PlaybackError.DecoderFailed -> {
            kind("DecoderFailed")
            put("codec", error.codec)
            put("detail", error.detail)
        }
        is PlaybackError.RuntimeCompromised -> {
            kind("RuntimeCompromised")
            put("detail", error.detail)
        }
        is PlaybackError.ConfigurationInvalid -> {
            kind("ConfigurationInvalid")
            put("detail", error.detail)
        }
        is PlaybackError.AudioDeviceUnavailable -> {
            kind("AudioDeviceUnavailable")
            put("device", error.device)
            put("detail", error.detail)
        }
        is PlaybackError.RendererIncompatible -> {
            kind("RendererIncompatible")
            put("renderer", error.renderer)
            put("frames", encodeFrameShape(error.frames))
        }
        is PlaybackError.Internal -> {
            kind("Internal")
            put("detail", error.detail)
        }
    }
}

private fun encodeFrameShape(shape: FrameShape): JsAny = record {
    when (shape) {
        is FrameShape.Memory -> kind("Memory")
        is FrameShape.Surface -> {
            kind("Surface")
            put("surface", shape.kind)
        }
    }
    put("pixelFormat", shape.pixelFormat)
}

@Suppress("DEPRECATION")
private fun encodeWarning(warning: PlaybackWarning): JsAny = record {
    when (warning) {
        is PlaybackWarning.RendererFailed -> {
            kind("RendererFailed")
            put("detail", warning.detail)
        }
        is PlaybackWarning.FrameNotDrawn -> {
            kind("FrameNotDrawn")
            put("detail", warning.detail)
        }
        is PlaybackWarning.OptionsUnused -> {
            kind("OptionsUnused")
            put("keys", strings(warning.keys))
        }
        is PlaybackWarning.DeinterlaceUnavailable -> {
            kind("DeinterlaceUnavailable")
            put("codec", warning.codec)
            put("detail", warning.detail)
        }
        is PlaybackWarning.HardwareDecodeUnavailable -> {
            kind("HardwareDecodeUnavailable")
            put("codec", warning.codec)
            put("reason", warning.reason)
        }
        is PlaybackWarning.FrameDropping -> {
            kind("FrameDropping")
            put("dropped", warning.droppedInLastSecond)
        }
        is PlaybackWarning.AudioDeviceChanged -> {
            kind("AudioDeviceChanged")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioUnderrun -> {
            kind("AudioUnderrun")
            put("total", warning.totalSoFar)
        }
        is PlaybackWarning.AddressRenewed -> {
            kind("AddressRenewed")
            put("uri", warning.uri)
            put("status", warning.status)
        }
        is PlaybackWarning.GrowthUnavailable -> {
            kind("GrowthUnavailable")
            put("uri", warning.uri)
        }
        is PlaybackWarning.SourceReconnecting -> {
            kind("SourceReconnecting")
            put("position", warning.position)
            put("attempt", warning.attempt)
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioEffectFailed -> {
            kind("AudioEffectFailed")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioTapFailed -> {
            kind("AudioTapFailed")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioDeviceUnderrun -> {
            kind("AudioDeviceUnderrun")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioDrainIncomplete -> {
            kind("AudioDrainIncomplete")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioLatencyUnreliable -> {
            kind("AudioLatencyUnreliable")
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioOutputModeRefused -> {
            kind("AudioOutputModeRefused")
            put("requested", warning.requested)
            put("detail", warning.detail)
        }
        is PlaybackWarning.AudioSourceFormatChanged -> {
            kind("AudioSourceFormatChanged")
            put("fromSampleRate", warning.fromSampleRate)
            put("fromChannels", warning.fromChannels)
            put("toSampleRate", warning.toSampleRate)
            put("toChannels", warning.toChannels)
        }
        is PlaybackWarning.HdrToneMapped -> {
            kind("HdrToneMapped")
            put("transfer", warning.transfer)
            put("stream", warning.streamIndex)
        }
        is PlaybackWarning.ColorApproximated -> {
            kind("ColorApproximated")
            put("detail", warning.detail)
        }
        is PlaybackWarning.CropIgnored -> {
            kind("CropIgnored")
            put("stream", warning.streamIndex)
            put("detail", warning.detail)
        }
        is PlaybackWarning.TonemappingUnavailable -> {
            kind("TonemappingUnavailable")
            put("detail", warning.detail)
        }
        is PlaybackWarning.ChannelLayoutUnknown -> {
            kind("ChannelLayoutUnknown")
            put("channels", warning.channels)
            put("detail", warning.detail)
        }
        is PlaybackWarning.BadTimestamps -> {
            kind("BadTimestamps")
            put("detail", warning.detail)
        }
        is PlaybackWarning.TrackDeselected -> {
            kind("TrackDeselected")
            put("track", warning.track.value)
            put("detail", warning.detail)
        }
        is PlaybackWarning.ContainerDeclarationDiverged -> {
            kind("ContainerDeclarationDiverged")
            put("stream", warning.streamIndex)
            put("field", warning.field)
            put("declared", warning.declared)
            put("decoded", warning.decoded)
        }
        is PlaybackWarning.SubtitleSourceUnreadable -> {
            kind("SubtitleSourceUnreadable")
            put("uri", warning.uri)
            put("reason", warning.reason)
        }
        is PlaybackWarning.ChaptersUnreadable -> {
            kind("ChaptersUnreadable")
            put("uri", warning.uri)
            put("reason", warning.reason)
        }
        is PlaybackWarning.CoverUnreadable -> {
            kind("CoverUnreadable")
            put("uri", warning.uri)
            put("reason", warning.reason)
        }
        is PlaybackWarning.ThumbnailsUnreadable -> {
            kind("ThumbnailsUnreadable")
            put("uri", warning.uri)
            put("reason", warning.reason)
        }
        is PlaybackWarning.AudioSourceUnreadable -> {
            kind("AudioSourceUnreadable")
            put("uri", warning.uri)
            put("reason", warning.reason)
        }
        is PlaybackWarning.EditionPartLeftOut -> {
            kind("EditionPartLeftOut")
            put("segmentUid", warning.segmentUid)
            put("chapter", warning.chapter)
            put("detail", warning.detail)
        }
        is PlaybackWarning.PictureControlsUnavailable -> {
            kind("PictureControlsUnavailable")
            put("renderer", warning.renderer)
        }
        is PlaybackWarning.RenderQualityUnavailable -> {
            kind("RenderQualityUnavailable")
            put("renderer", warning.renderer)
        }
        is PlaybackWarning.Stereo3dModeUnavailable -> {
            kind("Stereo3dModeUnavailable")
            put("mode", warning.mode)
            put("detail", warning.detail)
        }
        is PlaybackWarning.ProjectionUnavailable -> {
            kind("ProjectionUnavailable")
            put("kind", encodeProjectionKind(warning.kind))
            put("detail", warning.detail)
        }
        is PlaybackWarning.SubtitleCharsetGuessed -> {
            kind("SubtitleCharsetGuessed")
            put("uri", warning.uri)
            put("charset", warning.charset)
            put("detected", warning.detected)
        }
        is PlaybackWarning.TypesetterUnavailable -> {
            kind("TypesetterUnavailable")
            put("provider", warning.provider)
            put("detail", warning.detail)
        }
        is PlaybackWarning.SubtitlesNotDrawn -> {
            kind("SubtitlesNotDrawn")
            put("detail", warning.detail)
        }
        is PlaybackWarning.FlashGuardUnavailable -> {
            kind("FlashGuardUnavailable")
            put("detail", warning.detail)
        }
        is PlaybackWarning.ResamplerUnavailable -> {
            kind("ResamplerUnavailable")
            put("detail", warning.detail)
        }
        is PlaybackWarning.SegmentStoreFailed -> {
            kind("SegmentStoreFailed")
            put("detail", warning.detail)
        }
        is PlaybackWarning.ProxyIgnored -> {
            kind("ProxyIgnored")
            put("detail", warning.detail)
        }
        is PlaybackWarning.CommandRefused -> {
            kind("CommandRefused")
            put("member", warning.member)
            put("detail", warning.detail)
        }
        is PlaybackWarning.StartupIncomplete -> {
            kind("StartupIncomplete")
            put("detail", warning.detail)
        }
        is PlaybackWarning.ResourcesNotReleased -> {
            kind("ResourcesNotReleased")
            put("detail", warning.detail)
        }
        is PlaybackWarning.StartPositionIgnored -> {
            kind("StartPositionIgnored")
            put("requested", warning.requested)
            put("detail", warning.detail)
        }
        is PlaybackWarning.PathologicalInterleaving -> {
            kind("PathologicalInterleaving")
            put("track", warning.starvedTrack.value)
            put("dropped", warning.droppedPackets)
        }
        is PlaybackWarning.NoRenderSurface -> {
            kind("NoRenderSurface")
            put("detail", warning.detail)
        }
        is PlaybackWarning.RecordingStopped -> {
            kind("RecordingStopped")
            put("path", warning.path)
            put("reason", warning.reason)
        }
        is PlaybackWarning.RecordingTrackLeftOut -> {
            kind("RecordingTrackLeftOut")
            put("path", warning.path)
            put("trackKind", warning.kind)
            put("language", warning.language)
            put("codec", warning.codec)
        }
        is PlaybackWarning.SourceDamaged -> {
            kind("SourceDamaged")
            put("at", warning.at)
        }
        is PlaybackWarning.GaplessFallback -> {
            kind("GaplessFallback")
            put("index", warning.index)
            put("reason", warning.reason)
        }
        is PlaybackWarning.SegmentSkipped -> {
            kind("SegmentSkipped")
            put("uri", warning.uri)
            put("detail", warning.detail)
        }
        is PlaybackWarning.StreamGap -> {
            kind("StreamGap")
            put("uri", warning.uri)
        }
        is PlaybackWarning.TrackUnavailable -> {
            kind("TrackUnavailable")
            put("trackKind", warning.kind.name)
            put("language", warning.language)
            put("uri", warning.uri)
            put("detail", warning.detail)
        }
        is PlaybackWarning.LiveStreamRestarted -> {
            kind("LiveStreamRestarted")
            put("uri", warning.uri)
        }
        is PlaybackWarning.PlaylistMissing -> {
            kind("PlaylistMissing")
            put("uri", warning.uri)
            put("detail", warning.detail)
        }
        is PlaybackWarning.ExternalClockSilent -> {
            kind("ExternalClockSilent")
            put("detail", warning.detail)
        }
        is PlaybackWarning.VariantLowered -> {
            kind("VariantLowered")
            put("from", warning.from)
            put("to", warning.to)
            put("detail", warning.detail)
        }
        is PlaybackWarning.VariantUnavailable -> {
            kind("VariantUnavailable")
            warning.index?.let { put("index", it) }
            put("error", encodeError(warning.error))
        }
        is PlaybackWarning.Reconnecting -> {
            kind("Reconnecting")
            put("error", encodeError(warning.error))
        }
        is PlaybackWarning.AddressFailed -> {
            kind("AddressFailed")
            put("uri", warning.uri)
            put("error", encodeError(warning.error))
        }
        is PlaybackWarning.QueueItemSkipped -> {
            kind("QueueItemSkipped")
            put("index", warning.index)
            put("uri", warning.uri)
            put("error", encodeError(warning.error))
        }
        is PlaybackWarning.StreamRunSkipped -> {
            kind("StreamRunSkipped")
            put("uri", warning.uri)
            put("at", warning.at)
            put("error", encodeError(warning.error))
        }
    }
}

/** This map as a plain JS object of strings. */
internal fun Map<String, String>.toJsObject(): JsAny = jsObject().also { o -> forEach { (key, value) -> o.put(key, value) } }

// ---- Decoding --------------------------------------------------------------------------------

/**
 * The message in [data], or null for anything that is not one: the worker ignores what it does not
 * know. A message whose values a type refuses in its `init` is not one either.
 */
internal fun decodePageMessage(data: JsAny?): PageMessage? = runCatching {
    val o = data ?: return null
    when (o.str("t")) {
        "init" -> PageMessage.Init(
            codecUrl = o.str("codecUrl") ?: missing("codecUrl"),
            sampleRate = o.int("sampleRate") ?: missing("sampleRate"),
            channels = o.int("channels") ?: missing("channels"),
            latencySeconds = o.num("latency"),
            libassUrl = o.str("libassUrl"),
            config = o.child("config")?.let(::decodeConfig) ?: PlayerConfig(),
            jspiUrl = o.str("jspiUrl"),
            asyncifyUrl = o.str("asyncifyUrl"),
        )
        "call" -> PageMessage.Call(
            o.int("id") ?: missing("id"),
            decodeCommand(o.child("command") ?: missing("command")) ?: return null,
        )
        "close" -> PageMessage.Close(o.int("id") ?: missing("id"))
        "cancel" -> PageMessage.Cancel(o.int("id") ?: missing("id"))
        "send" -> PageMessage.Send(decodeControl(o.child("control") ?: missing("control")) ?: return null)
        else -> null
    }
}.getOrNull()

/**
 * A call in [data] that [decodePageMessage] could not read, as its id and the member it names, or
 * null when [data] is not a call. The worker answers it with a failure rather than not at all (#905).
 */
internal fun unreadableCall(data: JsAny?): Pair<Int, String?>? = runCatching {
    val o = data ?: return null
    if (o.str("t") != "call") return null
    val id = o.int("id") ?: return null
    id to o.child("command")?.str("t")
}.getOrNull()

/** The member a control in [data] names, when [data] is a control [decodePageMessage] could not read, or null. */
internal fun unreadableControl(data: JsAny?): String? = runCatching {
    val o = data ?: return null
    if (o.str("t") != "send") return null
    o.child("control")?.str("t") ?: "an unnamed control"
}.getOrNull()

/**
 * The refusal of a worker whose [hello] names another protocol than this page's, or null when the
 * two match (#905).
 */
internal fun helloRefusal(hello: WorkerMessage.Hello): PlaybackException? {
    if (hello.protocol == WORKER_PROTOCOL) return null
    val theirs = hello.protocol?.let { "protocol $it" } ?: "a protocol older than the version check"
    return PlaybackException(
        PlaybackError.ConfigurationInvalid(
            "the worker file is from another KitePlayer release: it speaks $theirs and this page speaks " +
                "protocol $WORKER_PROTOCOL. Serve the kiteplayer-web-worker.mjs of the release the page is built with.",
        ),
    )
}

/**
 * The message in [data], or null for anything that is not one: the page ignores what it does not
 * know. A reply is the exception: a reply with an id is always one, because the call waiting on it
 * must end. A failure or an answer that cannot be read makes it a failed reply.
 */
internal fun decodeWorkerMessage(data: JsAny?): WorkerMessage? = runCatching {
    val o = data ?: return null
    when (o.str("t")) {
        "hello" -> WorkerMessage.Hello(o.int("protocol"))
        "ready" -> WorkerMessage.Ready
        "initFailed" -> WorkerMessage.InitFailed(o.str("message").orEmpty())
        "reply" -> decodeReply(o)
        "state" -> WorkerMessage.State(decodeSnapshot(o.child("snapshot") ?: missing("snapshot")))
        "progress" -> WorkerMessage.Progressed(decodeProgress(o.child("progress") ?: missing("progress")))
        "stats" -> WorkerMessage.Stats(decodeStats(o.child("stats") ?: missing("stats")))
        "event" -> WorkerMessage.Event(decodeEvent(o.child("event") ?: missing("event")) ?: return null)
        "cover" -> WorkerMessage.Cover(o.str("bytes")?.let { CoverArt(bytesOf(it), o.str("mimeType")) })
        "audio" -> WorkerMessage.Audio(o.flag("resume"))
        else -> null
    }
}.getOrNull()

private fun decodeReply(o: JsAny): WorkerMessage.Reply {
    val id = o.int("id") ?: missing("id")
    return runCatching {
        WorkerMessage.Reply(
            id = id,
            failure = o.child("failure")?.let(::decodeFailure),
            answer = o.child("answer")?.let(::decodeAnswer),
        )
    }.getOrElse { unreadable ->
        WorkerMessage.Reply(
            id,
            Failure.Playback(PlaybackError.Internal("the worker's reply could not be read: ${unreadable.message}")),
        )
    }
}

private fun decodeCommand(o: JsAny): Command? = when (o.str("t")) {
    "open" -> Command.Open(decodeItem(o.child("item") ?: missing("item")))
    "openQueue" -> Command.OpenQueue(o.list("items", ::decodeItem) ?: missing("items"), o.int("startIndex") ?: missing("startIndex"))
    "seek" -> Command.Seek(o.micros("to") ?: missing("to"), o.enum<SeekMode>("mode") ?: missing("mode"))
    "readPlaylist" -> Command.ReadPlaylist(o.str("uri") ?: missing("uri"), o.map("headers"))
    "seekToSubtitleLine" -> Command.SeekToSubtitleLine(o.int("offset") ?: missing("offset"))
    "stepSubtitleDelay" -> Command.StepSubtitleDelay(o.int("offset") ?: missing("offset"))
    "setItemDetails" -> Command.SetItemDetails(o.str("title"), o.str("artist"), o.str("album"))
    "setItemChapters" -> Command.SetItemChapters(o.list("chapters", ::decodeChapter).orEmpty(), o.flag("keepsFileChapters"))
    "setItemCover" -> Command.SetItemCover(o.child("cover")?.let(::decodeCoverSource))
    "stop" -> Command.Stop
    "seekToLiveEdge" -> Command.SeekToLiveEdge
    "memento" -> Command.Memento
    "restore" -> Command.Restore(o.map("properties"), o.list("items", ::decodeItem) ?: missing("items"))
    "next" -> Command.Next
    "previous" -> Command.Previous
    "addToQueue" -> Command.AddToQueue(o.list("items", ::decodeItem) ?: missing("items"), o.int("index"))
    "removeFromQueue" -> Command.RemoveFromQueue(o.int("index") ?: missing("index"))
    "moveInQueue" -> Command.MoveInQueue(o.int("from") ?: missing("from"), o.int("to") ?: missing("to"))
    "setQueueOrder" -> Command.SetQueueOrder(o.numbers("order")?.map(Double::toInt) ?: missing("order"))
    "clearQueue" -> Command.ClearQueue
    "stepFrame" -> Command.StepFrame(o.enum<StepDirection>("direction") ?: missing("direction"))
    "seekToChapter" -> Command.SeekToChapter(o.int("index") ?: missing("index"))
    "nextChapter" -> Command.NextChapter
    "previousChapter" -> Command.PreviousChapter
    "selectTrack" -> Command.SelectTrack(o.enum<TrackKind>("kind") ?: missing("kind"), o.int("track")?.let(::TrackId))
    "selectSecondarySubtitle" -> Command.SelectSecondarySubtitle(o.int("track")?.let(::TrackId))
    "selectVariant" -> Command.SelectVariant(o.int("index"))
    "selectAngle" -> Command.SelectAngle(o.int("index") ?: missing("index"))
    "selectProgram" -> Command.SelectProgram(o.int("number"))
    "selectEdition" -> Command.SelectEdition(o.int("index") ?: missing("index"))
    "addExternalSubtitle" -> Command.AddExternalSubtitle(decodeSubtitle(o.child("source") ?: missing("source")))
    "addExternalAudio" -> Command.AddExternalAudio(decodeAudio(o.child("source") ?: missing("source")))
    "reloadExternalSubtitle" -> Command.ReloadExternalSubtitle(TrackId(o.int("track") ?: missing("track")), o.str("encoding"))
    "diagnosticsDump" -> Command.DiagnosticsDump
    "supportBundle" -> Command.SupportBundle
    "warningHistory" -> Command.WarningHistory
    "summary" -> Command.Summary
    else -> null
}

private fun decodeControl(o: JsAny): Control? = when (o.str("t")) {
    "play" -> Control.Play
    "pause" -> Control.Pause(o.enum<PauseReason>("value") ?: PauseReason.App)
    "setViewport" -> Control.SetViewport(
        o.int("width") ?: missing("width"),
        o.int("height") ?: missing("height"),
        o.float("scale") ?: missing("scale"),
    )
    "setOutputLatency" -> Control.SetOutputLatency(o.num("seconds"))
    "requestSeek" -> Control.RequestSeek(o.micros("to") ?: missing("to"), o.enum<SeekMode>("mode") ?: missing("mode"))
    "setSpeed" -> Control.SetSpeed(o.num("value") ?: missing("value"))
    "setPreservePitch" -> Control.SetPreservePitch(o.flag("value"))
    "setKeyframeChoice" -> Control.SetKeyframeChoice(o.enum<KeyframeChoice>("choice") ?: missing("choice"))
    "setVolume" -> Control.SetVolume(o.float("value") ?: missing("value"), o.micros("over") ?: Duration.ZERO)
    "setDuckLevel" -> Control.SetDuckLevel(o.float("value") ?: missing("value"))
    "setBalance" -> Control.SetBalance(o.float("value") ?: missing("value"))
    "setStereoMode" -> Control.SetStereoMode(o.enum<StereoMode>("value") ?: missing("value"))
    "setNightMode" -> Control.SetNightMode(o.bool("value") ?: missing("value"))
    "setDialogueLevel" -> Control.SetDialogueLevel(o.float("value") ?: missing("value"))
    "setReplayGain" -> Control.SetReplayGain(
        o.enum<ReplayGainMode>("value") ?: missing("value"),
        o.float("preampDb") ?: missing("preampDb"),
        o.float("fallbackDb") ?: missing("fallbackDb"),
    )
    "setBinauralDownmix" -> Control.SetBinauralDownmix(o.bool("value") ?: missing("value"))
    "setLoudnessTarget" -> Control.SetLoudnessTarget(o.float("value"))
    "setVocalRemoval" -> Control.SetVocalRemoval(o.float("value") ?: missing("value"))
    "setCrossfeed" -> Control.SetCrossfeed(o.float("value") ?: missing("value"), o.flag("onlyOnHeadphones"))
    "setAudioPurpose" -> Control.SetAudioPurpose(o.enum<AudioPurpose>("value") ?: missing("value"))
    "setOutputMode" -> Control.SetOutputMode(
        o.enum<AudioOutputMode>("value") ?: missing("value"),
        decodePassthrough(o.child("passthrough") ?: missing("passthrough")),
    )
    "setPitch" -> Control.SetPitch(o.num("value") ?: missing("value"))
    "setKeptTracks" -> Control.SetKeptTracks(o.child("value")?.let(::decodeKeptTracks))
    "reportViewerAct" -> Control.ReportViewerAct
    "setPauseAtItemEnd" -> Control.SetPauseAtItemEnd(o.bool("value") ?: missing("value"))
    "setSkipSilence" -> Control.SetSkipSilence(o.bool("value") ?: missing("value"))
    "setMuted" -> Control.SetMuted(o.flag("value"))
    "setVideoEnabled" -> Control.SetVideoEnabled(o.flag("value"))
    "setLoop" -> Control.SetLoop(o.enum<LoopMode>("value") ?: missing("value"), o.child("rounds")?.let(::decodeLoopRounds))
    "setShuffle" -> Control.SetShuffle(o.flag("value"), o.exact("seed"))
    "setAbLoop" -> Control.SetAbLoop(o.micros("a"), o.micros("b"), o.child("rounds")?.let(::decodeLoopRounds))
    "setVideoScale" -> Control.SetVideoScale(o.enum<VideoScale>("value") ?: missing("value"))
    "setVideoAdjustments" -> Control.SetVideoAdjustments(decodeAdjustments(o.child("value") ?: missing("value")))
    "setRenderQuality" -> Control.SetRenderQuality(decodeRenderQuality(o.child("value") ?: missing("value")))
    "setVideoTransform" -> Control.SetVideoTransform(decodeTransform(o.child("value") ?: missing("value")))
    "setCutsBlackBars" -> Control.SetCutsBlackBars(o.bool("value") ?: missing("value"))
    "setPictureCrop" -> Control.SetPictureCrop(o.child("value")?.let(::decodeCrop))
    "setSphericalView" -> Control.SetSphericalView(decodeView(o.child("value") ?: missing("value")))
    "setStereo3dMode" -> Control.SetStereo3dMode(o.enum<Stereo3dMode>("value") ?: missing("value"))
    "setHdrPolicy" -> Control.SetHdrPolicy(o.enum<HdrPolicy>("value") ?: missing("value"))
    "setVariantLimits" -> Control.SetVariantLimits(o.long("maxBitrate"), o.int("maxVideoHeight"))
    "setFlashGuard" -> Control.SetFlashGuard(o.enum<FlashGuard>("value") ?: missing("value"))
    "setSubtitleStretch" -> Control.SetSubtitleStretch(o.num("value") ?: missing("value"), o.flag("secondary"))
    "setSubtitleDelay" -> Control.SetSubtitleDelay(o.micros("value") ?: missing("value"))
    "setSubtitleScale" -> Control.SetSubtitleScale(o.float("value") ?: missing("value"))
    "setSubtitleStyle" -> Control.SetSubtitleStyle(o.child("value")?.let(::decodeStyle))
    "setSubtitlePosition" -> Control.SetSubtitlePosition(o.float("value") ?: missing("value"))
    "setForcedPicturesOnly" -> Control.SetForcedPicturesOnly(o.bool("value") ?: missing("value"))
    "setSubtitleSafeArea" -> Control.SetSubtitleSafeArea(decodeSafeArea(o.child("value") ?: missing("value")))
    "setAudioDelays" -> Control.SetAudioDelays(decodeDelays(o, "value"))
    "setAudioDelay" -> Control.SetAudioDelay(o.micros("value") ?: missing("value"))
    "setSleepTimer" -> Control.SetSleepTimer(o.child("value")?.let(::decodeSleepTimer), o.micros("fade") ?: missing("fade"))
    "setEqualizer" -> Control.SetEqualizer(decodeEqualizer(o.child("value") ?: missing("value")))
    "setFurthestPosition" -> Control.SetFurthestPosition(o.micros("position") ?: missing("position"), o.int("queueIndex"))
    "setMarkers" -> Control.SetMarkers(o.list("value", ::decodeMarker) ?: missing("value"))
    else -> null
}

private fun decodeAnswer(o: JsAny): Answer = when (o.str("t")) {
    "change" -> Answer.Change(decodeTrackChange(o.child("change") ?: missing("change")))
    "track" -> Answer.Track(TrackId(o.int("id") ?: missing("id")))
    "text" -> Answer.Text(o.str("text") ?: missing("text"))
    "warnings" -> Answer.Warnings(o.list("warnings", ::decodeTimedWarning) ?: missing("warnings"))
    "summary" -> Answer.Summary(o.child("summary")?.let(::decodeSummary))
    "time" -> Answer.Time(o.micros("value") ?: missing("value"))
    "items" -> Answer.Items(o.list("items", ::decodeItem) ?: missing("items"))
    "memento" -> Answer.Memento(o.map("properties"), o.list("items", ::decodeItem) ?: missing("items"))
    else -> missing("answer kind")
}

private fun decodeFailure(o: JsAny): Failure = when (o.str("t")) {
    "playback" -> Failure.Playback(decodeError(o.child("error") ?: missing("error")) ?: missing("error kind"))
    "argument" -> Failure.Argument(o.str("message").orEmpty())
    "state" -> Failure.State(o.str("message").orEmpty())
    "unsupported" -> Failure.Unsupported(o.str("message").orEmpty())
    else -> missing("failure kind")
}

private fun decodeTrackChange(o: JsAny): TrackChange = when (o.str("t")) {
    "Applied" -> TrackChange.Applied(o.enum<TrackKind>("kind") ?: missing("kind"), o.int("track")?.let(::TrackId))
    "Superseded" -> TrackChange.Superseded(o.enum<TrackKind>("kind") ?: missing("kind"), o.int("track")?.let(::TrackId))
    "Discarded" -> TrackChange.Discarded(o.str("reason").orEmpty())
    else -> missing("track change kind")
}

@OptIn(KitePlayerLowLevelApi::class)
/** [item] as the worker reads it, without what cannot cross, such as the part of a time below a microsecond (#1321). */
internal fun asItCrosses(item: MediaItem): MediaItem = decodeItem(encodeItem(item))

private fun decodeItem(o: JsAny): MediaItem = MediaItem(
    uri = o.str("uri") ?: missing("uri"),
    headers = o.map("headers"),
    externalSubtitles = o.list("subtitles", ::decodeSubtitle).orEmpty(),
    videoFilter = o.str("videoFilter"),
    startPosition = o.micros("start"),
    formatHint = o.str("formatHint"),
    openOptions = o.map("openOptions"),
    demux = o.child("demux")?.let(::decodeDemux) ?: DemuxPolicy(),
    title = o.str("title"),
    artist = o.str("artist"),
    album = o.str("album"),
    id = o.str("id"),
    extras = o.map("extras"),
    audioFilter = o.str("audioFilter"),
    audioContent = o.enum<AudioContent>("audioContent") ?: AudioContent.Automatic,
    clip = o.micros("clipStart")?.let { start -> MediaClip(start, o.micros("clipEnd")) },
    growth = o.micros("growthEndsAfter")?.let(::FileGrowth),
    thumbnails = o.str("thumbnails")?.let { ThumbnailSource(it) },
    chapters = o.list("chapters", ::decodeChapter).orEmpty(),
    keepsFileChapters = o.flag("keepsFileChapters"),
    chaptersUri = o.str("chaptersUri"),
    parts = o.list("parts") { part ->
        MediaPart(part.str("uri") ?: missing("uri"), part.micros("clipStart")?.let { MediaClip(it, part.micros("clipEnd")) }, part.str("title"))
    }.orEmpty(),
    stillDuration = o.micros("stillDuration"),
    viewerRules = ViewerRules(o.enum<ViewerSeeking>("viewerSeeking") ?: ViewerSeeking.Anywhere, o.bool("viewerFasterSpeed") ?: true),
    cover = o.child("cover")?.let(::decodeCoverSource),
    runsIntoNext = o.flag("runsIntoNext"),
    replayGainDb = o.float("replayGainDb"),
    loudness = o.child("loudness")?.let(::decodeLoudness),
    mirrors = o.list("mirrors") { MediaMirror(it.str("uri") ?: missing("uri"), it.map("headers"), it.str("formatHint"), it.map("options")) }.orEmpty(),
    isLive = o.bool("isLive"),
    drm = o.child("drm")?.let { DrmConfig(keys = it.map("keys")) },
    externalAudio = o.list("audio", ::decodeAudio).orEmpty(),
    linkedFiles = o.list("linked") { LinkedFile(it.str("uri") ?: missing("uri")) }.orEmpty(),
    interstitials = o.list("interstitials", ::decodeBreak).orEmpty(),
    thumbnailsFromVideo = o.str("thumbnailsFromVideo")?.toBooleanStrict(),
)

private fun decodeBreak(o: JsAny): Interstitial = Interstitial(
    at = if (o.flag("atEnd")) Duration.INFINITE else o.micros("at") ?: missing("at"),
    assets = o.list("assets", ::decodeItem).orEmpty(),
    skippable = o.flag("skippable"),
    once = o.flag("once"),
    resumeOffset = o.micros("resumeOffset"),
    playoutLimit = o.micros("playoutLimit"),
    skipAfter = o.micros("skipAfter") ?: missing("skipAfter"),
    assetSkipAfter = o.list("assetSkipAfter") { if (it.flag("never")) Duration.INFINITE else it.micros("after") ?: missing("after") }.orEmpty(),
    links = o.list("links") { it.str("link").orEmpty() }.orEmpty().map { it.ifEmpty { null } },
)

private fun decodeCoverSource(o: JsAny): CoverSource =
    CoverSource(uri = o.str("uri") ?: missing("uri"), preferFile = o.flag("preferFile"))

private fun decodeAudio(o: JsAny): AudioSource = AudioSource(
    uri = o.str("uri") ?: missing("uri"),
    title = o.str("title"),
    language = o.str("language"),
)

private fun decodeSubtitle(o: JsAny): SubtitleSource = SubtitleSource(
    uri = o.str("uri") ?: missing("uri"),
    title = o.str("title"),
    language = o.str("language"),
    selectImmediately = o.flag("selectImmediately"),
    timing = SubtitleTiming(o.micros("delay") ?: Duration.ZERO, o.num("stretch") ?: 1.0),
    encoding = o.str("encoding"),
)

private fun decodeDemux(o: JsAny): DemuxPolicy = DemuxPolicy(
    probe = o.child("probe")?.let(::decodeProbe) ?: ProbeDepth.Default,
    corruptPackets = o.enum<CorruptPackets>("corruptPackets") ?: CorruptPackets.Keep,
    generateTimestamps = o.flag("generateTimestamps"),
    lowLatency = o.flag("lowLatency"),
    skipInitialBytes = o.long("skipInitialBytes") ?: 0L,
    maxBitrate = o.long("maxBitrate"),
    maxVideoHeight = o.int("maxVideoHeight"),
    variant = o.int("variant"),
    program = o.int("program"),
    edition = o.int("edition"),
    orderedEditions = o.bool("orderedEditions") ?: true,
    streamRun = o.str("streamRun"),
    tagEncoding = o.str("tagEncoding"),
    liveStart = o.micros("liveStart"),
    fit = o.child("fit")?.let { fit ->
        VariantFit(drawnWidth = fit.int("drawnWidth"), drawnHeight = fit.int("drawnHeight"), showsHdr = fit.flag("showsHdr"))
    },
)

private fun decodeProbe(o: JsAny): ProbeDepth = when (o.str("t")) {
    "Default" -> ProbeDepth.Default
    "Fast" -> ProbeDepth.Fast
    "Thorough" -> ProbeDepth.Thorough
    "Custom" -> ProbeDepth.Custom(o.long("bytes") ?: missing("bytes"), o.micros("duration") ?: missing("duration"))
    else -> missing("probe kind")
}

private fun decodeSnapshot(o: JsAny): PlayerSnapshot {
    val default = PlayerSnapshot()
    return PlayerSnapshot(
        status = o.enum<PlaybackStatus>("status") ?: missing("status"),
        media = o.child("media")?.let(::decodeItem),
        duration = o.micros("duration"),
        seekable = o.flag("seekable"),
        videoSize = o.child("videoSize")?.let(::decodeVideoSize),
        tracks = o.child("tracks")?.let(::decodeTracks) ?: default.tracks,
        chapters = o.list("chapters", ::decodeChapter) ?: default.chapters,
        editions = o.list("editions", ::decodeEdition) ?: default.editions,
        edition = o.int("edition"),
        markers = o.list("markers", ::decodeMarker) ?: default.markers,
        metadata = o.map("metadata"),
        speed = o.num("speed") ?: default.speed,
        volume = o.float("volume") ?: default.volume,
        muted = o.flag("muted"),
        loop = o.enum<LoopMode>("loop") ?: default.loop,
        videoScale = o.enum<VideoScale>("videoScale") ?: default.videoScale,
        videoAdjustments = o.child("videoAdjustments")?.let(::decodeAdjustments) ?: default.videoAdjustments,
        renderQuality = o.child("renderQuality")?.let(::decodeRenderQuality) ?: default.renderQuality,
        videoTransform = o.child("videoTransform")?.let(::decodeTransform) ?: default.videoTransform,
        sphericalView = o.child("sphericalView")?.let(::decodeView) ?: default.sphericalView,
        subtitleDelay = o.micros("subtitleDelay") ?: default.subtitleDelay,
        subtitleStretch = o.num("subtitleStretch") ?: default.subtitleStretch,
        secondarySubtitleStretch = o.num("secondarySubtitleStretch") ?: default.secondarySubtitleStretch,
        subtitleScale = o.float("subtitleScale") ?: default.subtitleScale,
        subtitleStyle = o.child("subtitleStyle")?.let(::decodeStyle),
        subtitlePosition = o.float("subtitlePosition") ?: default.subtitlePosition,
        forcedPicturesOnly = o.bool("forcedPicturesOnly") ?: default.forcedPicturesOnly,
        subtitleTypesetter = o.str("subtitleTypesetter"),
        audioDelay = o.micros("audioDelay") ?: default.audioDelay,
        audioDelays = decodeDelays(o, "audioDelays"),
        asksViewer = o.flag("asksViewer"),
        mirrorInUse = o.int("mirrorInUse"),
        cutsBlackBars = o.flag("cutsBlackBars"),
        pictureCrop = o.child("pictureCrop")?.let(::decodeCrop),
        cutEdges = o.child("cutEdges")?.let(::decodeCrop),
        audioRoute = o.child("audioRoute")?.let { route ->
            AudioRoute(
                route.str("id") ?: missing("id"),
                route.str("name") ?: missing("name"),
                route.enum<AudioRouteKind>("kind") ?: AudioRouteKind.Other,
            )
        },
        abLoopA = o.micros("abLoopA"),
        abLoopB = o.micros("abLoopB"),
        preservePitch = o.bool("preservePitch") ?: default.preservePitch,
        error = o.child("error")?.let(::decodeError),
        generation = o.long("generation")?.let(::Generation) ?: default.generation,
        queue = o.list("queue", ::decodeItem) ?: default.queue,
        queueIndex = o.int("queueIndex") ?: default.queueIndex,
        audioSessionId = o.int("audioSessionId"),
        appliedReplayGainDb = o.float("replayGainDb"),
        balance = o.float("balance") ?: default.balance,
        stereoMode = o.enum<StereoMode>("stereoMode") ?: default.stereoMode,
        nightMode = o.flag("nightMode"),
        dialogueLevelDb = o.float("dialogueLevelDb") ?: default.dialogueLevelDb,
        dialogueSource = o.enum<DialogueSource>("dialogueSource") ?: default.dialogueSource,
        pitchSemitones = o.num("pitchSemitones") ?: default.pitchSemitones,
        skipSilence = o.flag("skipSilence"),
        videoEnabled = o.bool("videoEnabled") ?: default.videoEnabled,
        sleepTimer = o.child("sleepTimer")?.let(::decodeSleepTimer),
        equalizer = o.child("equalizer")?.let(::decodeEqualizer) ?: default.equalizer,
        shuffle = o.flag("shuffle"),
        queueOrder = o.numbers("queueOrder")?.map(Double::toInt) ?: default.queueOrder,
        playRequested = o.flag("playRequested"),
        preloadedIndex = o.int("preloadedIndex"),
        hdrPolicy = o.enum<HdrPolicy>("hdrPolicy") ?: default.hdrPolicy,
        flashGuard = o.enum<FlashGuard>("flashGuard") ?: default.flashGuard,
        videoDynamicRange = o.enum<VideoDynamicRange>("videoDynamicRange") ?: default.videoDynamicRange,
        failedQueueItems = o.numbers("failedQueueItems")?.map(Double::toInt)?.toSet() ?: default.failedQueueItems,
        durationIsEstimate = o.flag("durationIsEstimate"),
        lyrics = o.str("lyrics"),
        reconnecting = o.flag("reconnecting"),
        shownAspect = o.float("shownAspect"),
        protectedFrom = o.micros("protectedFrom"),
        pauseAtItemEnd = o.flag("pauseAtItemEnd"),
        keptTracks = o.child("keptTracks")?.let(::decodeKeptTracks),
        stoppedAtMarker = o.child("stoppedAtMarker")?.let(::decodeMarker),
        loopRounds = o.child("loopRounds")?.let(::decodeLoopRounds),
        loopRound = o.int("loopRound"),
        pauseReason = o.enum<PauseReason>("pauseReason"),
        container = o.enum<MediaContainer>("container"),
        sizeBytes = o.long("sizeBytes"),
        resumesByItself = o.flag("resumesByItself"),
        sessionData = o.list("sessionData", ::decodeSessionData).orEmpty(),
        audioOutput = o.child("audioOutput")?.let { out ->
            AudioOutputState(
                out.enum<AudioOutputMode>("mode") ?: missing("mode"),
                out.int("channels") ?: missing("channels"),
                out.int("sampleRate") ?: missing("sampleRate"),
                out.str("codec"),
                out.flag("spatialized"),
            )
        },
        stereo3dMode = o.enum<Stereo3dMode>("stereo3dMode") ?: default.stereo3dMode,
        audioSettings = o.child("audioSettings")?.let(::decodeAudioSettings) ?: default.audioSettings,
    )
}

private fun decodeVideoSize(o: JsAny): VideoSize = VideoSize(
    width = o.int("width") ?: missing("width"),
    height = o.int("height") ?: missing("height"),
    pixelAspectNumerator = o.int("parNum") ?: 1,
    pixelAspectDenominator = o.int("parDen") ?: 1,
)

private fun decodeTracks(o: JsAny): Tracks = Tracks(
    all = o.list("all", ::decodeTrack).orEmpty(),
    selectedVideo = o.int("video")?.let(::TrackId),
    selectedAudio = o.int("audio")?.let(::TrackId),
    selectedSubtitle = o.int("subtitle")?.let(::TrackId),
    selectedSecondarySubtitle = o.int("secondarySubtitle")?.let(::TrackId),
    variants = o.list("variants", ::decodeVariant).orEmpty(),
    selectedVariant = o.int("variant"),
    streamAngles = o.list("angles", ::decodeAngle).orEmpty(),
    programs = o.list("programs", ::decodeProgram).orEmpty(),
    selectedProgram = o.int("program"),
    thumbnails = o.child("thumbnails")?.let { set -> ThumbnailSet(set.int("width"), set.int("height"), set.micros("interval")) },
)

private fun decodeTrack(o: JsAny): TrackInfo = TrackInfo(
    id = TrackId(o.int("id") ?: missing("id")),
    kind = o.enum<TrackKind>("kind") ?: missing("kind"),
    codec = o.str("codec") ?: missing("codec"),
    language = o.str("language"),
    title = o.str("title"),
    isDefault = o.flag("isDefault"),
    isForced = o.flag("isForced"),
    isAccessibility = o.flag("isAccessibility"),
    bitrate = o.long("bitrate"),
    videoSize = o.child("videoSize")?.let(::decodeVideoSize),
    frameRate = o.num("frameRate"),
    sampleRate = o.int("sampleRate"),
    channels = o.int("channels"),
    isCoverArt = o.flag("isCoverArt"),
    metadata = o.map("metadata"),
    dolbyVision = o.child("dolbyVision")?.let(::decodeDolbyVision),
    projection = o.child("projection")?.let(::decodeProjection),
    rotationDegrees = o.int("rotationDegrees") ?: 0,
    mirrored = o.flag("mirrored"),
    stereo3d = o.child("stereo3d")?.let(::decodeStereo3d),
    isCommentary = o.flag("isCommentary"),
    isHearingImpaired = o.flag("isHearingImpaired"),
    isVisualImpaired = o.flag("isVisualImpaired"),
    isKaraoke = o.flag("isKaraoke"),
    dynamicRange = o.enum<TrackDynamicRange>("dynamicRange"),
    bitDepth = o.int("bitDepth"),
    channelLayout = o.str("channelLayout"),
    objectAudio = o.enum<ObjectAudio>("objectAudio"),
    codecProfileName = o.str("codecProfileName"),
)

/** An arrangement this side does not know reads as one it draws as stored. */
private fun decodeStereo3d(o: JsAny): Stereo3dLayout = Stereo3dLayout(
    arrangement = o.enum<Stereo3dArrangement>("arrangement") ?: Stereo3dArrangement.Other,
    inverted = o.flag("inverted"),
    primaryEye = o.enum<StereoEye>("primaryEye"),
)

private fun decodeProjection(o: JsAny): VideoProjection = VideoProjection(
    kind = o.child("kind")?.let(::decodeProjectionKind) ?: missing("kind"),
    yaw = o.num("yaw") ?: 0.0,
    pitch = o.num("pitch") ?: 0.0,
    roll = o.num("roll") ?: 0.0,
)

/** A shape this side does not know reads as one it names and draws flat. */
private fun decodeProjectionKind(o: JsAny): ProjectionKind = when (val shape = o.str("t")) {
    "Equirectangular" -> ProjectionKind.Equirectangular
    "EquirectangularTile" -> ProjectionKind.EquirectangularTile(
        left = o.num("left") ?: 0.0,
        top = o.num("top") ?: 0.0,
        right = o.num("right") ?: 0.0,
        bottom = o.num("bottom") ?: 0.0,
    )
    "Cubemap" -> ProjectionKind.Cubemap(o.int("padding") ?: 0)
    else -> ProjectionKind.Other(o.str("name") ?: shape ?: missing("t"))
}

private fun decodeDolbyVision(o: JsAny): DolbyVisionInfo = DolbyVisionInfo(
    profile = o.int("profile") ?: missing("profile"),
    level = o.int("level") ?: missing("level"),
    baseLayerCompatibility = o.int("baseLayerCompatibility") ?: missing("baseLayerCompatibility"),
    hasEnhancementLayer = o.flag("hasEnhancementLayer"),
)

private fun decodeVariant(o: JsAny): StreamVariant = StreamVariant(
    index = o.int("index") ?: missing("index"),
    bitrate = o.long("bitrate") ?: missing("bitrate"),
    width = o.int("width"),
    height = o.int("height"),
    frameRate = o.num("frameRate"),
    codecs = o.str("codecs"),
    hdr = o.flag("hdr"),
    supplementalCodecs = o.str("supplementalCodecs"),
    score = o.num("score"),
    videoLayout = o.str("videoLayout"),
    angle = o.int("angle"),
)

private fun decodeAngle(o: JsAny): CameraAngle = CameraAngle(
    index = o.int("index") ?: missing("index"),
    name = o.str("name"),
    language = o.str("language"),
    roles = o.strings("roles").orEmpty(),
)

private fun decodeProgram(o: JsAny): MediaProgram = MediaProgram(
    number = o.int("number") ?: missing("number"),
    tracks = o.numbers("tracks").orEmpty().map { TrackId(it.toInt()) },
    name = o.str("name"),
    provider = o.str("provider"),
    metadata = o.map("metadata"),
)

private fun decodeKeptTracks(o: JsAny): KeptTracks = KeptTracks(
    audio = o.child("audio")?.let(::decodeKeptTrack),
    subtitle = o.child("subtitle")?.let(::decodeKeptTrack),
    subtitlesOff = o.flag("subtitlesOff"),
)

private fun decodeKeptTrack(o: JsAny): KeptTrack =
    KeptTrack(o.str("language"), o.flag("commentary"), o.flag("accessibility"), o.flag("forced"))

private fun decodeSessionData(o: JsAny): HlsSessionData =
    HlsSessionData(o.str("id") ?: missing("id"), o.str("value"), o.str("language"), o.str("uri"), o.str("format"))

private fun decodeChapter(o: JsAny): Chapter = Chapter(
    index = o.int("index") ?: missing("index"),
    start = o.micros("start") ?: missing("start"),
    end = o.micros("end"),
    title = o.str("title"),
    skipType = o.enum<ChapterSkipType>("skipType"),
    imageUri = o.str("imageUri"),
    link = o.str("link"),
)

private fun decodeEdition(o: JsAny): MediaEdition = MediaEdition(
    index = o.int("index") ?: missing("index"),
    title = o.str("title"),
    uid = o.str("uid")?.toLongOrNull(),
    isDefault = o.flag("isDefault"),
    isHidden = o.flag("isHidden"),
    isOrdered = o.flag("isOrdered"),
    duration = o.micros("duration"),
)

private fun decodeLoopRounds(o: JsAny): LoopRounds = LoopRounds(
    count = o.int("count"),
    pause = o.micros("pause") ?: Duration.ZERO,
    speedStep = o.num("speedStep") ?: 0.0,
    endSpeed = o.num("endSpeed"),
    pausesAfterLast = o.flag("pausesAfterLast"),
)

private fun decodeMarker(o: JsAny): Marker = Marker(
    o.micros("position") ?: missing("position"),
    o.str("id") ?: missing("id"),
    stops = o.flag("stops"),
    resumeAfter = o.micros("resumeAfter"),
    showsOnSeekBar = o.flag("showsOnSeekBar"),
)

private fun decodeSummary(o: JsAny): PlaybackSummary = PlaybackSummary(
    itemId = o.str("itemId"),
    queueIndex = o.int("queueIndex") ?: missing("queueIndex"),
    end = o.enum<SummaryEnd>("end"),
    error = o.str("error"),
    errorReason = o.enum<SourceFailureReason>("errorReason"),
    openedAhead = o.flag("openedAhead"),
    timeToFirstPicture = o.micros("timeToFirstPicture"),
    starting = o.micros("starting") ?: missing("starting"),
    playing = o.micros("playing") ?: missing("playing"),
    paused = o.micros("paused") ?: missing("paused"),
    loading = o.micros("loading") ?: missing("loading"),
    stops = o.int("stops") ?: missing("stops"),
    seeking = o.micros("seeking") ?: missing("seeking"),
    seeks = o.int("seeks") ?: missing("seeks"),
    adBreaks = o.micros("adBreaks") ?: missing("adBreaks"),
    qualities = o.list("qualities") { quality ->
        QualityTime(quality.int("width"), quality.int("height"), quality.long("bitrate"), quality.micros("playing") ?: missing("playing"))
    } ?: missing("qualities"),
    droppedPictures = o.long("droppedPictures") ?: missing("droppedPictures"),
    bytes = o.long("bytes") ?: missing("bytes"),
)

private fun decodeInterstitial(o: JsAny): InterstitialPlayback = InterstitialPlayback(
    dateRange = o.child("dateRange")?.let(::decodeTimedEvent) as? HlsDateRange,
    assetUri = o.str("assetUri") ?: missing("assetUri"),
    assetIndex = o.int("assetIndex") ?: missing("assetIndex"),
    assetCount = o.int("assetCount") ?: missing("assetCount"),
    duration = o.micros("duration"),
    position = o.micros("position") ?: missing("position"),
    skippable = o.flag("skippable"),
    interstitial = o.child("interstitial")?.let(::decodeBreak),
    skippableFrom = o.micros("skippableFrom"),
    link = o.str("link"),
)

/** The timed event in [o], or null for a kind this side does not know. */
private fun decodeTimedEvent(o: JsAny): TimedEvent? {
    val position = o.micros("position") ?: missing("position")
    val duration = o.micros("duration")
    return when (o.str("t")) {
        "HlsDateRange" -> HlsDateRange(
            position = position,
            id = o.str("id") ?: missing("id"),
            className = o.str("className"),
            startDateMillis = o.exact("startDate") ?: missing("startDate"),
            duration = duration,
            plannedDuration = o.micros("plannedDuration"),
            endOnNext = o.flag("endOnNext"),
            attributes = o.map("attributes"),
        )
        "DashEvent" -> DashEvent(
            position = position,
            duration = duration,
            schemeIdUri = o.str("schemeIdUri") ?: missing("schemeIdUri"),
            value = o.str("value"),
            id = o.str("id"),
            messageData = bytesOf(o.str("messageData") ?: ""),
            inband = o.flag("inband"),
        )
        "Scte35Splice" -> Scte35Splice(
            position = position,
            duration = duration,
            commandType = o.int("commandType") ?: missing("commandType"),
            section = bytesOf(o.str("section") ?: ""),
        )
        "PeriodStart" -> PeriodStart(position, o.str("id"), o.micros("start") ?: missing("start"), duration)
        "TimedMetadata" -> TimedMetadata(position, duration, bytesOf(o.str("id3") ?: ""))
        else -> null
    }
}

private fun decodeAdjustments(o: JsAny): VideoAdjustments = VideoAdjustments(
    brightness = o.float("brightness") ?: 0f,
    contrast = o.float("contrast") ?: 1f,
    saturation = o.float("saturation") ?: 1f,
    hueDegrees = o.float("hue") ?: 0f,
    gamma = o.float("gamma") ?: 1f,
    colors = o.str("colors")?.let { VideoColorMatrix(it.split(",").map(String::toFloat)) } ?: VideoColorMatrix.Identity,
)

private fun decodeRenderQuality(o: JsAny): RenderQuality {
    val default = RenderQuality.Off
    return RenderQuality(
        dither = o.flag("dither"),
        deband = o.flag("deband"),
        debandThreshold = o.float("debandThreshold") ?: default.debandThreshold,
        debandRange = o.float("debandRange") ?: default.debandRange,
        debandGrain = o.float("debandGrain") ?: default.debandGrain,
        scaler = o.enum<VideoScaler>("scaler") ?: default.scaler,
        linearLight = o.flag("linearLight"),
        animationUpscaler = o.enum<AnimationUpscaler>("animationUpscaler") ?: default.animationUpscaler,
        smoothMotion = o.flag("smoothMotion"),
    )
}

private fun decodeTransform(o: JsAny): VideoTransform = VideoTransform(
    aspectOverride = o.float("aspect"),
    zoom = o.float("zoom") ?: 1f,
    panX = o.float("panX") ?: 0f,
    panY = o.float("panY") ?: 0f,
    rotationDegrees = o.int("rotation") ?: 0,
    mirrorHorizontal = o.flag("mirrorHorizontal"),
    mirrorVertical = o.flag("mirrorVertical"),
)

private fun decodeView(o: JsAny): SphericalView = SphericalView(
    yaw = o.float("yaw") ?: 0f,
    pitch = o.float("pitch") ?: 0f,
    roll = o.float("roll") ?: 0f,
    fieldOfView = o.float("fieldOfView") ?: 80f,
    projected = o.bool("projected") ?: true,
)

private fun decodeStyle(o: JsAny): SubtitleStyleOverride = SubtitleStyleOverride(
    fontFamily = o.str("fontFamily"),
    fontSizePx = o.float("fontSizePx"),
    primaryColor = o.int("primaryColor"),
    outlineColor = o.int("outlineColor"),
    outlineWidthPx = o.float("outlineWidthPx"),
    shadowColor = o.int("shadowColor"),
    shadowOffsetPx = o.float("shadowOffsetPx"),
    backgroundColor = o.int("backgroundColor"),
    backgroundPaddingPx = o.float("backgroundPaddingPx") ?: SubtitleStyleOverride().backgroundPaddingPx,
    bold = o.bool("bold"),
    italic = o.bool("italic"),
)

private fun decodeSafeArea(o: JsAny): SubtitleSafeArea = SubtitleSafeArea(
    left = o.float("left") ?: 0f,
    top = o.float("top") ?: 0f,
    right = o.float("right") ?: 0f,
    bottom = o.float("bottom") ?: 0f,
)

private fun decodeSleepTimer(o: JsAny): SleepTimer = when (o.str("t")) {
    "After" -> SleepTimer.After(o.micros("duration") ?: missing("duration"))
    "At" -> SleepTimer.At(o.micros("position") ?: missing("position"))
    "EndOfItem" -> SleepTimer.EndOfItem
    else -> missing("sleep timer kind")
}

private fun decodeEqualizer(o: JsAny): EqualizerSettings = EqualizerSettings(
    gainsDb = o.numbers("gainsDb")?.map(Double::toFloat) ?: missing("gainsDb"),
    preampDb = o.float("preampDb") ?: 0f,
    filters = o.list("filters", ::decodeEqualizerFilter).orEmpty(),
)

private fun decodeEqualizerFilter(o: JsAny): EqualizerFilter = EqualizerFilter(
    o.enum<EqualizerFilterKind>("kind") ?: missing("kind"),
    o.float("frequencyHz") ?: missing("frequencyHz"),
    o.float("gainDb") ?: 0f,
    o.float("q") ?: EqualizerFilter.DEFAULT_Q,
)

/** What [encodeConfig] wrote. A field that is absent reads as its default. */
private fun decodeConfig(o: JsAny): PlayerConfig {
    val default = PlayerConfig()
    return PlayerConfig(
        renderQuality = o.child("renderQuality")?.let(::decodeRenderQuality) ?: default.renderQuality,
        syncMode = o.enum<SyncMode>("syncMode") ?: default.syncMode,
        hardwareDecode = o.child("hardwareDecode")?.let { policy ->
            when (policy.str("t")) {
                "Auto" -> HwdecPolicy.Auto
                "Off" -> HwdecPolicy.Off
                "Require" -> HwdecPolicy.Require
                "Prefer" -> HwdecPolicy.Prefer(
                    policy.strings("order").orEmpty().map { name ->
                        enumValues<HwdecKind>().firstOrNull { it.name == name } ?: missing("hardwareDecode.order")
                    },
                )
                else -> missing("hardwareDecode")
            }
        } ?: default.hardwareDecode,
        frameDrop = o.enum<FrameDropPolicy>("frameDrop") ?: default.frameDrop,
        buffer = o.child("buffer")?.let(::decodeBuffer) ?: default.buffer,
        audio = o.child("audio")?.let(::decodeAudioConfig) ?: default.audio,
        subtitles = o.child("subtitles")?.let(::decodeSubtitleConfig) ?: default.subtitles,
        progressInterval = o.micros("progressInterval") ?: default.progressInterval,
        statsInterval = o.micros("statsInterval") ?: default.statsInterval,
        frameEvents = o.bool("frameEvents") ?: default.frameEvents,
        network = o.child("network")?.let(::decodeNetwork) ?: default.network,
        videoEnabled = o.bool("videoEnabled") ?: default.videoEnabled,
        deinterlace = o.enum<DeinterlacePolicy>("deinterlace") ?: default.deinterlace,
        queue = o.child("queue")?.let(::decodeQueueConfig) ?: default.queue,
        hdrPolicy = o.enum<HdrPolicy>("hdrPolicy") ?: default.hdrPolicy,
        externalClock = o.num("externalClockMaxTrim")?.let(::ExternalClockPolicy) ?: default.externalClock,
        keyframeChoice = o.enum<KeyframeChoice>("keyframeChoice") ?: default.keyframeChoice,
        flashGuard = o.enum<FlashGuard>("flashGuard") ?: default.flashGuard,
        interstitials = o.bool("interstitials") ?: default.interstitials,
        interstitialWait = o.micros("interstitialWait") ?: default.interstitialWait,
        stillDuration = o.micros("stillDuration") ?: default.stillDuration,
        resumeRewind = o.list("resumeRewind") { ResumeRewind(it.micros("after") ?: missing("after"), it.micros("back") ?: missing("back")) } ?: default.resumeRewind,
        viewerCheck = o.child("viewerCheck")?.let {
            ViewerCheck(it.micros("after"), it.int("items"), it.micros("wait") ?: missing("wait"), it.flag("atItemEnd"))
        },
        meteredLimits = o.child("meteredLimits")?.let {
            MeteredLimits(it.long("maxBitrate"), it.int("maxVideoHeight"), it.micros("readAhead"), it.flag("preloadNext"))
        },
        videoCodecOrder = o.strings("videoCodecOrder"),
        savesMemory = o.flag("savesMemory"),
        startQuality = when {
            o.bool("startsByNetwork") == false -> null
            else -> o.child("startQuality")?.let { StartQuality(it.long("cautious") ?: missing("cautious"), it.long("free"), it.long("metered")) } ?: default.startQuality
        },
        maxBitrate = o.long("maxBitrate"),
        maxVideoHeight = o.int("maxVideoHeight"),
        decoderTuning = DecoderTuning(
            lowDelayDecode = o.bool("lowDelayDecode") ?: false,
            options = o.map("decoderOptions"),
        ),
    )
}

private fun decodeBuffer(o: JsAny): BufferPolicy {
    val default = BufferPolicy()
    return BufferPolicy(
        readyDuration = o.micros("readyDuration") ?: default.readyDuration,
        readyPackets = o.int("readyPackets") ?: default.readyPackets,
        softTarget = o.micros("softTarget") ?: default.softTarget,
        totalBytes = o.long("totalBytes") ?: default.totalBytes,
        totalDuration = o.micros("totalDuration") ?: default.totalDuration,
        videoFrameQueue = o.int("videoFrameQueue") ?: default.videoFrameQueue,
        stallTimeout = o.micros("stallTimeout") ?: default.stallTimeout,
        liveDelay = o.micros("liveDelay"),
        decoderTimeout = o.micros("decoderTimeout") ?: default.decoderTimeout,
    )
}

private fun decodeAudioConfig(o: JsAny): AudioConfig {
    val default = AudioConfig()
    return AudioConfig(
        preferredLanguages = o.strings("preferredLanguages") ?: default.preferredLanguages,
        preservePitch = o.bool("preservePitch") ?: default.preservePitch,
        downmix = DownmixConfig(
            normalize = o.bool("downmixNormalize") ?: default.downmix.normalize,
            includeLfe = o.bool("downmixIncludeLfe") ?: default.downmix.includeLfe,
        ),
        volumeCeiling = o.float("volumeCeiling") ?: default.volumeCeiling,
        equalizer = o.child("equalizer")?.let(::decodeEqualizer) ?: default.equalizer,
        replayGain = o.enum<ReplayGainMode>("replayGain") ?: default.replayGain,
        replayGainPreampDb = o.float("replayGainPreampDb") ?: default.replayGainPreampDb,
        replayGainFallbackDb = o.float("replayGainFallbackDb") ?: default.replayGainFallbackDb,
        upmix = o.enum<UpmixMode>("upmix") ?: default.upmix,
        matchOutputChannels = o.bool("matchOutputChannels") ?: default.matchOutputChannels,
        outputMode = o.enum<AudioOutputMode>("outputMode") ?: default.outputMode,
        binauralDownmix = o.bool("binauralDownmix") ?: default.binauralDownmix,
        passthrough = o.child("passthrough")?.let(::decodePassthrough) ?: default.passthrough,
        purpose = o.enum<AudioPurpose>("purpose") ?: default.purpose,
        fades = AudioFades(
            o.micros("fadePause") ?: Duration.ZERO, o.micros("fadePlay") ?: Duration.ZERO, o.micros("fadeSeek") ?: Duration.ZERO,
        ),
        dolbyCompression = o.float("dolbyCompression") ?: default.dolbyCompression,
    )
}

private fun decodePassthrough(o: JsAny): PassthroughConfig = PassthroughConfig(
    encodings = o.strings("encodings")?.map { name ->
        enumValues<AudioEncoding>().firstOrNull { it.name == name } ?: missing("passthrough.encodings")
    }?.toSet() ?: PassthroughConfig.Everything.encodings,
    dtsCoreFallback = o.bool("dtsCoreFallback") ?: PassthroughConfig.Everything.dtsCoreFallback,
)

private fun decodeAudioSettings(o: JsAny): AudioSettings {
    val default = AudioSettings()
    return AudioSettings(
        replayGain = o.enum<ReplayGainMode>("replayGain") ?: default.replayGain,
        replayGainPreampDb = o.float("replayGainPreampDb") ?: default.replayGainPreampDb,
        replayGainFallbackDb = o.float("replayGainFallbackDb") ?: default.replayGainFallbackDb,
        binauralDownmix = o.flag("binauralDownmix"),
        outputMode = o.enum<AudioOutputMode>("outputMode") ?: default.outputMode,
        passthrough = o.child("passthrough")?.let(::decodePassthrough) ?: default.passthrough,
        outputDeviceId = o.str("outputDeviceId"),
        purpose = o.enum<AudioPurpose>("purpose") ?: default.purpose,
        crossfeed = o.float("crossfeed") ?: default.crossfeed,
        crossfeedOnlyOnHeadphones = o.flag("crossfeedOnlyOnHeadphones"),
        vocalRemoval = o.float("vocalRemoval") ?: default.vocalRemoval,
        loudnessTargetLufs = o.float("loudnessTargetLufs"),
    )
}

private fun decodeSubtitleConfig(o: JsAny): SubtitleConfig {
    val default = SubtitleConfig()
    return SubtitleConfig(
        preferredLanguages = o.strings("preferredLanguages") ?: default.preferredLanguages,
        autoSelectForced = o.bool("autoSelectForced") ?: default.autoSelectForced,
        autoSelect = o.bool("autoSelect") ?: default.autoSelect,
        delay = o.micros("delay") ?: default.delay,
        fontScale = o.float("fontScale") ?: default.fontScale,
        style = o.child("style")?.let(::decodeStyle),
        typesetting = o.bool("typesetting") ?: default.typesetting,
        fonts = o.list("fonts") { font ->
            SubtitleFont(font.str("name") ?: missing("font name"), bytesOf(font.str("data") ?: missing("font data")))
        } ?: default.fonts,
        hearingImpairedNotes = o.enum<HearingImpairedNotes>("hearingImpairedNotes") ?: default.hearingImpairedNotes,
        fallbackEncoding = o.str("fallbackEncoding"),
        withMatchingAudio = o.enum<MatchingAudioSubtitles>("withMatchingAudio") ?: default.withMatchingAudio,
        forcedPicturesOnly = o.bool("forcedPicturesOnly") ?: default.forcedPicturesOnly,
        forcedPicturesWhenOff = o.bool("forcedPicturesWhenOff") ?: default.forcedPicturesWhenOff,
        assColorMatching = o.bool("assColorMatching") ?: default.assColorMatching,
        reduceMotion = o.bool("reduceMotion"),
        secondaryLanguages = o.strings("secondaryLanguages") ?: default.secondaryLanguages,
        secondaryPlacement = o.enum<SecondarySubtitlePlacement>("secondaryPlacement") ?: default.secondaryPlacement,
    )
}

private fun decodeNetwork(o: JsAny): NetworkConfig {
    val default = NetworkConfig()
    return NetworkConfig(
        ioCache = IoCachePolicy(
            enabled = o.bool("ioCacheEnabled") ?: default.ioCache.enabled,
            readChunkBytes = o.int("ioCacheReadChunkBytes") ?: default.ioCache.readChunkBytes,
            backWindowBytes = o.long("ioCacheBackWindowBytes") ?: default.ioCache.backWindowBytes,
            forwardWindowBytes = o.long("ioCacheForwardWindowBytes") ?: default.ioCache.forwardWindowBytes,
            wholeFileBytes = o.long("ioCacheWholeFileBytes") ?: default.ioCache.wholeFileBytes,
        ),
        autoResolve = o.bool("autoResolve") ?: default.autoResolve,
        recovery = o.child("recovery")?.let { recovery ->
            NetworkRecovery(maxWait = recovery.micros("maxWait") ?: NetworkRecovery().maxWait)
        },
        proxy = o.child("proxy")?.let { proxy ->
            NetworkProxy(proxy.str("address") ?: missing("proxy address"), proxy.str("username"), proxy.str("password"))
        },
        offline = o.bool("offline") ?: default.offline,
        retryOpenFor = o.micros("retryOpenFor") ?: default.retryOpenFor,
        cmcd = o.child("cmcd")?.let { cmcd ->
            CmcdConfig(
                contentId = cmcd.str("contentId"),
                itemIdIsContentId = cmcd.flag("itemIdIsContentId"),
                sessionId = cmcd.str("sessionId"),
                placement = cmcd.enum<CmcdPlacement>("placement") ?: missing("cmcd placement"),
                keys = cmcd.strings("keys").orEmpty().mapNotNull { name -> CmcdKey.entries.firstOrNull { it.name == name } }.toSet(),
            )
        },
    )
}

private fun decodeQueueConfig(o: JsAny): QueueConfig {
    val default = QueueConfig()
    return QueueConfig(
        preloadNext = o.micros("preloadNext") ?: default.preloadNext,
        gapless = o.bool("gapless") ?: default.gapless,
        reshuffleEachLap = o.bool("reshuffleEachLap") ?: default.reshuffleEachLap,
        onItemFailure = o.enum<QueueItemFailure>("onItemFailure") ?: default.onItemFailure,
        crossfade = o.micros("crossfade") ?: default.crossfade,
        shuffleRule = o.str("shuffleRule").let { name -> CROSSING_SHUFFLE_RULES.firstOrNull { it.toString() == name } } ?: default.shuffleRule,
        keepTrackChoice = o.bool("keepTrackChoice") ?: default.keepTrackChoice,
        gaplessAcrossFormats = o.bool("gaplessAcrossFormats") ?: default.gaplessAcrossFormats,
    )
}

private fun bytesOf(latin1: String): ByteArray = ByteArray(latin1.length) { latin1[it].code.toByte() }

private fun decodeProgress(o: JsAny): Progress = Progress(
    position = o.micros("position") ?: missing("position"),
    bufferedAhead = o.micros("bufferedAhead") ?: Duration.ZERO,
    bufferedRanges = o.list("bufferedRanges") { range ->
        (range.micros("start") ?: missing("start"))..(range.micros("end") ?: missing("end"))
    }.orEmpty(),
    timeOfDayMillis = o.long("timeOfDay"),
    firstTimeOfDayMillis = o.long("firstTimeOfDay"),
    lastTimeOfDayMillis = o.long("lastTimeOfDay"),
    liveWindow = o.child("liveWindow")?.let { window ->
        LiveWindow(window.micros("start") ?: missing("start"), window.micros("edge") ?: missing("edge"))
    },
    sleepTimeLeft = o.micros("sleepTimeLeft"),
    furthest = o.micros("furthest") ?: Duration.ZERO,
)

private fun decodeStats(o: JsAny): PlaybackStats {
    val default = PlaybackStats()
    val kind = o.enum<HwdecKind>("hardwareKind")
    return PlaybackStats(
        decodedVideoFrames = o.long("decodedVideoFrames") ?: 0L,
        submittedFrames = o.long("submittedFrames") ?: 0L,
        headlessFrames = o.long("headlessFrames") ?: 0L,
        droppedFramesLate = o.long("droppedFramesLate") ?: 0L,
        refusedFrames = o.long("refusedFrames") ?: 0L,
        droppedFramesDecode = o.long("droppedFramesDecode") ?: 0L,
        repeatedFrames = o.long("repeatedFrames") ?: 0L,
        audioUnderruns = o.long("audioUnderruns") ?: 0L,
        audioLimitedFrames = o.long("audioLimitedFrames") ?: 0L,
        rebuffers = o.long("rebuffers") ?: 0L,
        droppedEvents = o.long("droppedEvents") ?: 0L,
        avDrift = o.micros("avDrift") ?: Duration.ZERO,
        videoDecodeFps = o.num("videoDecodeFps") ?: 0.0,
        videoQueueDepth = o.micros("videoQueueDepth") ?: Duration.ZERO,
        audioQueueDepth = o.micros("audioQueueDepth") ?: Duration.ZERO,
        audioLatency = o.micros("audioLatency") ?: Duration.ZERO,
        audioLatencyQuality = o.enum<LatencyQuality>("audioLatencyQuality") ?: default.audioLatencyQuality,
        hardwareDecode = when (o.str("hardwareDecode")) {
            "HardwareZeroCopy" -> HwdecStatus.HardwareZeroCopy(kind ?: missing("hardwareKind"))
            "HardwareWithDownload" -> HwdecStatus.HardwareWithDownload(kind ?: missing("hardwareKind"))
            else -> HwdecStatus.Software
        },
        ioBytesTotal = o.long("ioBytesTotal") ?: 0L,
        ioBytesPerSecond = o.long("ioBytesPerSecond") ?: 0L,
        decodeTimeP50 = o.micros("decodeTimeP50") ?: Duration.ZERO,
        decodeTimeP95 = o.micros("decodeTimeP95") ?: Duration.ZERO,
        presentLatenessP95 = o.micros("presentLatenessP95") ?: Duration.ZERO,
        containerBitrate = o.long("containerBitrate"),
        syncMode = o.enum<SyncMode>("syncMode") ?: default.syncMode,
        masterClock = o.enum<MasterClock>("masterClock") ?: default.masterClock,
        lostFrames = o.long("lostFrames"),
        damagedVideoInputs = o.long("damagedVideoInputs") ?: default.damagedVideoInputs,
        damagedAudioInputs = o.long("damagedAudioInputs") ?: default.damagedAudioInputs,
        transport = o.child("transport")?.let { transport ->
            TransportStats(
                receivedPackets = transport.long("receivedPackets") ?: 0L,
                retransmittedPackets = transport.long("retransmittedPackets") ?: 0L,
                lostPackets = transport.long("lostPackets") ?: 0L,
                recoveredPackets = transport.long("recoveredPackets") ?: 0L,
                skippedPackets = transport.long("skippedPackets") ?: 0L,
                roundTrip = transport.micros("roundTrip") ?: Duration.ZERO,
                latency = transport.micros("latency") ?: Duration.ZERO,
            )
        },
    )
}

private fun decodeTimedWarning(o: JsAny): TimedWarning = TimedWarning(
    atNanos = o.exact("atNanos") ?: missing("atNanos"),
    warning = decodeWarning(o.child("warning") ?: missing("warning")) ?: missing("warning kind"),
)

/** The event in [o], or null for a kind this side does not know. */
private fun decodeEvent(o: JsAny): PlayerEvent? = when (o.str("t")) {
    "Opened" -> PlayerEvent.Opened(decodeItem(o.child("media") ?: missing("media")), decodeTracks(o.child("tracks") ?: missing("tracks")))
    "SeekCompleted" -> PlayerEvent.SeekCompleted(
        Generation(o.long("generation") ?: missing("generation")),
        o.micros("landedAt") ?: missing("landedAt"),
    )
    "VideoSizeChanged" -> PlayerEvent.VideoSizeChanged(decodeVideoSize(o.child("size") ?: missing("size")))
    "AudioFormatChanged" -> PlayerEvent.AudioFormatChanged(o.int("sampleRate") ?: missing("sampleRate"), o.int("channels") ?: missing("channels"))
    "FirstFrameRendered" -> PlayerEvent.FirstFrameRendered(o.micros("latency") ?: missing("latency"))
    "FramePresented" -> PlayerEvent.FramePresented(
        pts = Pts(o.long("pts") ?: missing("pts")),
        atNanos = o.exact("atNanos") ?: missing("atNanos"),
        latency = o.micros("latency") ?: missing("latency"),
        exact = o.flag("exact"),
        latencyKnown = o.bool("latencyKnown") ?: true,
    )
    "AudioOutputBecameNoisy" -> PlayerEvent.AudioOutputBecameNoisy(o.exact("transportMark") ?: missing("transportMark"))
    "Ended" -> PlayerEvent.Ended
    "Warning" -> PlayerEvent.Warning(decodeWarning(o.child("warning") ?: missing("warning")) ?: return null)
    "Failed" -> PlayerEvent.Failed(decodeError(o.child("error") ?: missing("error")) ?: return null)
    "ChapterChanged" -> PlayerEvent.ChapterChanged(o.child("chapter")?.let(::decodeChapter))
    "MarkerReached" -> PlayerEvent.MarkerReached(decodeMarker(o.child("marker") ?: missing("marker")))
    "TimedEventReached" -> PlayerEvent.TimedEventReached(decodeTimedEvent(o.child("event") ?: missing("event")) ?: return null)
    "InterstitialStarted" -> PlayerEvent.InterstitialStarted(decodeInterstitial(o.child("playback") ?: missing("playback")))
    "InterstitialProgressed" -> PlayerEvent.InterstitialProgressed(
        decodeInterstitial(o.child("playback") ?: missing("playback")),
        o.int("percent") ?: missing("percent"),
    )
    "InterstitialEnded" -> PlayerEvent.InterstitialEnded(
        decodeInterstitial(o.child("playback") ?: missing("playback")),
        o.enum<InterstitialEnd>("reason") ?: missing("reason"),
    )
    "TracksAdded" -> PlayerEvent.TracksAdded(o.list("tracks", ::decodeTrack) ?: missing("tracks"))
    "LoudnessMeasured" -> PlayerEvent.LoudnessMeasured(
        decodeItem(o.child("media") ?: missing("media")),
        decodeLoudness(o.child("loudness") ?: missing("loudness")),
    )
    "ItemFinished" -> PlayerEvent.ItemFinished(decodeSummary(o.child("summary") ?: missing("summary")))
    "TrackChosenByPlayer" -> PlayerEvent.TrackChosenByPlayer(o.enum<TrackKind>("kind") ?: missing("kind"), o.int("track")?.let(::TrackId))
    else -> null
}

/** The error in [o], or null for a kind this side does not know. */
private fun decodeError(o: JsAny): PlaybackError? = when (o.str("t")) {
    "SourceUnavailable" -> PlaybackError.SourceUnavailable(
        o.str("uri") ?: missing("uri"), null, o.str("detail"),
        o.enum<SourceFailureReason>("reason") ?: SourceFailureReason.Other, o.int("status"), o.micros("retryAfter")?.inWholeMilliseconds,
    )
    "SchemeUnsupported" -> PlaybackError.SchemeUnsupported(
        o.str("uri") ?: missing("uri"),
        o.str("scheme") ?: missing("scheme"),
        o.str("detail"),
    )
    "SourceStalled" -> PlaybackError.SourceStalled(o.str("uri") ?: missing("uri"), o.micros("stalledFor") ?: missing("stalledFor"))
    "SourceNotSeekable" -> PlaybackError.SourceNotSeekable(o.str("uri") ?: missing("uri"))
    "NotMedia" -> PlaybackError.NotMedia(o.str("uri") ?: missing("uri"), o.str("detail"), o.str("type"))
    "DrmUnsupported" -> PlaybackError.DrmUnsupported(o.str("uri") ?: missing("uri"), o.str("system"))
    "DrmKeyMissing" -> PlaybackError.DrmKeyMissing(o.str("uri") ?: missing("uri"), o.str("keyId"))
    "StoreFailed" -> PlaybackError.StoreFailed(o.str("uri") ?: missing("uri"), null, o.str("detail"))
    "DownloadRefused" -> PlaybackError.DownloadRefused(o.str("uri") ?: missing("uri"), o.enum<DownloadRefusal>("reason") ?: missing("reason"))
    "NotDownloaded" -> PlaybackError.NotDownloaded(o.str("uri") ?: missing("uri"), o.str("resource") ?: missing("resource"))
    "NoPlayableStream" -> PlaybackError.NoPlayableStream(o.list("streams", ::decodeTrack).orEmpty())
    "DecoderFailed" -> PlaybackError.DecoderFailed(o.str("codec") ?: missing("codec"), o.str("detail").orEmpty())
    "RuntimeCompromised" -> PlaybackError.RuntimeCompromised(o.str("detail").orEmpty())
    "ConfigurationInvalid" -> PlaybackError.ConfigurationInvalid(o.str("detail").orEmpty())
    "AudioDeviceUnavailable" -> PlaybackError.AudioDeviceUnavailable(o.str("device") ?: missing("device"), o.str("detail").orEmpty())
    "RendererIncompatible" -> PlaybackError.RendererIncompatible(
        o.str("renderer") ?: missing("renderer"),
        decodeFrameShape(o.child("frames") ?: missing("frames")),
    )
    "Internal" -> PlaybackError.Internal(o.str("detail").orEmpty())
    else -> null
}

private fun decodeFrameShape(o: JsAny): FrameShape {
    val format = o.enum<PlayerPixelFormat>("pixelFormat") ?: missing("pixelFormat")
    return when (o.str("t")) {
        "Memory" -> FrameShape.Memory(format)
        "Surface" -> FrameShape.Surface(o.enum<HwSurfaceKind>("surface") ?: missing("surface"), format)
        else -> missing("frame shape kind")
    }
}

/** The warning in [o], or null for a kind this side does not know. */
@Suppress("DEPRECATION")
private fun decodeWarning(o: JsAny): PlaybackWarning? {
    val detail = o.str("detail").orEmpty()
    return when (o.str("t")) {
        "RendererFailed" -> PlaybackWarning.RendererFailed(detail)
        "FrameNotDrawn" -> PlaybackWarning.FrameNotDrawn(detail)
        "OptionsUnused" -> PlaybackWarning.OptionsUnused(o.strings("keys").orEmpty())
        "DeinterlaceUnavailable" -> PlaybackWarning.DeinterlaceUnavailable(o.str("codec").orEmpty(), detail)
        "HardwareDecodeUnavailable" -> PlaybackWarning.HardwareDecodeUnavailable(o.str("codec").orEmpty(), o.str("reason").orEmpty())
        "FrameDropping" -> PlaybackWarning.FrameDropping(o.int("dropped") ?: missing("dropped"))
        "AudioDeviceChanged" -> PlaybackWarning.AudioDeviceChanged(detail)
        "AudioUnderrun" -> PlaybackWarning.AudioUnderrun(o.long("total") ?: missing("total"))
        "AddressRenewed" -> PlaybackWarning.AddressRenewed(o.str("uri") ?: missing("uri"), o.int("status") ?: missing("status"))
        "GrowthUnavailable" -> PlaybackWarning.GrowthUnavailable(o.str("uri") ?: missing("uri"))
        "SourceReconnecting" -> PlaybackWarning.SourceReconnecting(
            o.long("position") ?: missing("position"),
            o.int("attempt") ?: missing("attempt"),
            detail,
        )
        "AudioEffectFailed" -> PlaybackWarning.AudioEffectFailed(detail)
        "AudioTapFailed" -> PlaybackWarning.AudioTapFailed(detail)
        "AudioDeviceUnderrun" -> PlaybackWarning.AudioDeviceUnderrun(detail)
        "AudioDrainIncomplete" -> PlaybackWarning.AudioDrainIncomplete(detail)
        "AudioLatencyUnreliable" -> PlaybackWarning.AudioLatencyUnreliable(detail)
        "AudioOutputModeRefused" -> PlaybackWarning.AudioOutputModeRefused(
            o.enum<AudioOutputMode>("requested") ?: missing("requested"),
            detail,
        )
        "AudioSourceFormatChanged" -> PlaybackWarning.AudioSourceFormatChanged(
            o.int("fromSampleRate") ?: missing("fromSampleRate"),
            o.int("fromChannels") ?: missing("fromChannels"),
            o.int("toSampleRate") ?: missing("toSampleRate"),
            o.int("toChannels") ?: missing("toChannels"),
        )
        "HdrToneMapped" -> PlaybackWarning.HdrToneMapped(o.str("transfer").orEmpty(), o.int("stream") ?: missing("stream"))
        "ColorApproximated" -> PlaybackWarning.ColorApproximated(detail)
        "CropIgnored" -> PlaybackWarning.CropIgnored(o.int("stream") ?: missing("stream"), detail)
        "TonemappingUnavailable" -> PlaybackWarning.TonemappingUnavailable(detail)
        "ChannelLayoutUnknown" -> PlaybackWarning.ChannelLayoutUnknown(o.int("channels") ?: missing("channels"), detail)
        "BadTimestamps" -> PlaybackWarning.BadTimestamps(detail)
        "TrackDeselected" -> PlaybackWarning.TrackDeselected(TrackId(o.int("track") ?: missing("track")), detail)
        "ContainerDeclarationDiverged" -> PlaybackWarning.ContainerDeclarationDiverged(
            o.int("stream") ?: missing("stream"),
            o.str("field").orEmpty(),
            o.str("declared").orEmpty(),
            o.str("decoded").orEmpty(),
        )
        "SubtitleSourceUnreadable" -> PlaybackWarning.SubtitleSourceUnreadable(o.str("uri").orEmpty(), o.str("reason").orEmpty())
        "ChaptersUnreadable" -> PlaybackWarning.ChaptersUnreadable(o.str("uri").orEmpty(), o.str("reason").orEmpty())
        "CoverUnreadable" -> PlaybackWarning.CoverUnreadable(o.str("uri").orEmpty(), o.str("reason").orEmpty())
        "ThumbnailsUnreadable" -> PlaybackWarning.ThumbnailsUnreadable(o.str("uri").orEmpty(), o.str("reason").orEmpty())
        "AudioSourceUnreadable" -> PlaybackWarning.AudioSourceUnreadable(o.str("uri").orEmpty(), o.str("reason").orEmpty())
        "EditionPartLeftOut" -> PlaybackWarning.EditionPartLeftOut(o.str("segmentUid").orEmpty(), o.str("chapter"), o.str("detail").orEmpty())
        "PictureControlsUnavailable" -> PlaybackWarning.PictureControlsUnavailable(o.str("renderer") ?: missing("renderer"))
        "RenderQualityUnavailable" -> PlaybackWarning.RenderQualityUnavailable(o.str("renderer") ?: missing("renderer"))
        "Stereo3dModeUnavailable" -> PlaybackWarning.Stereo3dModeUnavailable(
            o.enum<Stereo3dMode>("mode") ?: missing("mode"),
            detail,
        )
        "ProjectionUnavailable" -> PlaybackWarning.ProjectionUnavailable(
            o.child("kind")?.let(::decodeProjectionKind) ?: missing("kind"),
            detail,
        )
        "SubtitleCharsetGuessed" -> PlaybackWarning.SubtitleCharsetGuessed(
            o.str("uri").orEmpty(),
            o.str("charset").orEmpty(),
            o.str("detected"),
        )
        "TypesetterUnavailable" -> PlaybackWarning.TypesetterUnavailable(o.str("provider").orEmpty(), detail)
        "SubtitlesNotDrawn" -> PlaybackWarning.SubtitlesNotDrawn(detail)
        "FlashGuardUnavailable" -> PlaybackWarning.FlashGuardUnavailable(detail)
        "ResamplerUnavailable" -> PlaybackWarning.ResamplerUnavailable(detail)
        "SegmentStoreFailed" -> PlaybackWarning.SegmentStoreFailed(detail)
        "ProxyIgnored" -> PlaybackWarning.ProxyIgnored(detail)
        "CommandRefused" -> PlaybackWarning.CommandRefused(o.str("member").orEmpty(), detail)
        "StartupIncomplete" -> PlaybackWarning.StartupIncomplete(detail)
        "ResourcesNotReleased" -> PlaybackWarning.ResourcesNotReleased(detail)
        "StartPositionIgnored" -> PlaybackWarning.StartPositionIgnored(o.micros("requested") ?: missing("requested"), detail)
        "PathologicalInterleaving" -> PlaybackWarning.PathologicalInterleaving(
            TrackId(o.int("track") ?: missing("track")),
            o.int("dropped") ?: missing("dropped"),
        )
        "NoRenderSurface" -> PlaybackWarning.NoRenderSurface(detail)
        "RecordingStopped" -> PlaybackWarning.RecordingStopped(o.str("path").orEmpty(), o.str("reason").orEmpty())
        "RecordingTrackLeftOut" -> PlaybackWarning.RecordingTrackLeftOut(
            o.str("path").orEmpty(), o.enum<TrackKind>("trackKind") ?: missing("trackKind"), o.str("language"), o.str("codec").orEmpty(),
        )
        "GaplessFallback" -> PlaybackWarning.GaplessFallback(o.int("index") ?: missing("index"), o.str("reason").orEmpty())
        "SegmentSkipped" -> PlaybackWarning.SegmentSkipped(o.str("uri").orEmpty(), detail)
        "StreamGap" -> PlaybackWarning.StreamGap(o.str("uri").orEmpty())
        "TrackUnavailable" ->
            PlaybackWarning.TrackUnavailable(o.enum<TrackKind>("trackKind") ?: missing("trackKind"), o.str("language"), o.str("uri").orEmpty(), detail)
        "LiveStreamRestarted" -> PlaybackWarning.LiveStreamRestarted(o.str("uri").orEmpty())
        "PlaylistMissing" -> PlaybackWarning.PlaylistMissing(o.str("uri").orEmpty(), detail)
        "ExternalClockSilent" -> PlaybackWarning.ExternalClockSilent(detail)
        "VariantLowered" -> PlaybackWarning.VariantLowered(o.int("from") ?: missing("from"), o.int("to") ?: missing("to"), detail)
        "VariantUnavailable" -> PlaybackWarning.VariantUnavailable(o.int("index"), o.child("error")?.let(::decodeError) ?: missing("error"))
        "SourceDamaged" -> PlaybackWarning.SourceDamaged(o.micros("at") ?: Duration.ZERO)
        "Reconnecting" -> PlaybackWarning.Reconnecting(o.child("error")?.let(::decodeError) ?: missing("error"))
        "AddressFailed" -> PlaybackWarning.AddressFailed(o.str("uri").orEmpty(), o.child("error")?.let(::decodeError) ?: missing("error"))
        "QueueItemSkipped" -> PlaybackWarning.QueueItemSkipped(
            o.int("index") ?: missing("index"),
            o.str("uri").orEmpty(),
            o.child("error")?.let(::decodeError) ?: missing("error"),
        )
        "StreamRunSkipped" -> PlaybackWarning.StreamRunSkipped(
            o.str("uri").orEmpty(),
            o.micros("at") ?: missing("at"),
            o.child("error")?.let(::decodeError) ?: missing("error"),
        )
        else -> null
    }
}

/** Thrown inside a decoder for a field that is absent or unreadable, and caught where the message is. */
private fun missing(field: String): Nothing = throw IllegalArgumentException("the message has no readable $field")

// ---- The JS object helpers -------------------------------------------------------------------

private inline fun record(build: JsAny.() -> Unit): JsAny = jsObject().apply(build)

private fun JsAny.kind(value: String) = put("t", value)

// Each writer skips a null, so an absent field reads back as null.

private fun JsAny.put(key: String, value: String?) {
    if (value != null) jsSet(this, key, value.toJsString())
}

private fun JsAny.put(key: String, value: Boolean?) {
    if (value != null) jsSetBoolean(this, key, value)
}

private fun JsAny.put(key: String, value: Int?) {
    if (value != null) jsSetNumber(this, key, value.toDouble())
}

/** Exact to 2^53. A value that may pass that crosses through [putExact]. */
private fun JsAny.put(key: String, value: Long?) {
    if (value != null) jsSetNumber(this, key, value.toDouble())
}

private fun JsAny.put(key: String, value: Float?) {
    if (value != null) jsSetNumber(this, key, value.toDouble())
}

private fun JsAny.put(key: String, value: Double?) {
    if (value != null) jsSetNumber(this, key, value)
}

/** In microseconds, and an infinite one as JS Infinity, which a microsecond count would turn finite. */
private fun JsAny.put(key: String, value: Duration?) {
    if (value == null) return
    val micros = when {
        value == Duration.INFINITE -> Double.POSITIVE_INFINITY
        value == -Duration.INFINITE -> Double.NEGATIVE_INFINITY
        else -> value.inWholeMicroseconds.toDouble()
    }
    jsSetNumber(this, key, micros)
}

private fun JsAny.put(key: String, value: Enum<*>?) {
    if (value != null) put(key, value.name)
}

private fun JsAny.put(key: String, value: JsAny?) {
    if (value != null) jsSet(this, key, value)
}

/** A number that may pass 2^53, as a decimal string. */
private fun JsAny.putExact(key: String, value: Long?) {
    if (value != null) put(key, value.toString())
}

private fun JsAny.str(key: String): String? = jsGetString(this, key)

private fun JsAny.num(key: String): Double? = jsGetNumber(this, key).takeUnless { it.isNaN() }

private fun JsAny.int(key: String): Int? = num(key)?.toInt()

private fun JsAny.long(key: String): Long? = num(key)?.toLong()

private fun JsAny.float(key: String): Float? = num(key)?.toFloat()

private fun JsAny.micros(key: String): Duration? = num(key)?.let { micros ->
    when (micros) {
        Double.POSITIVE_INFINITY -> Duration.INFINITE
        Double.NEGATIVE_INFINITY -> -Duration.INFINITE
        else -> micros.toLong().microseconds
    }
}

/** True only for a field that is `true`: what a writer that skipped `false` would also read back. */
private fun JsAny.flag(key: String): Boolean = jsGetBoolean(this, key)

/** The boolean in [key], or null when there is none: for a field whose null means something. */
private fun JsAny.bool(key: String): Boolean? = when (jsGetBooleanState(this, key)) {
    1 -> true
    0 -> false
    else -> null
}

private fun JsAny.exact(key: String): Long? = str(key)?.toLongOrNull()

private fun JsAny.child(key: String): JsAny? = jsGetAny(this, key)

private inline fun <reified E : Enum<E>> JsAny.enum(key: String): E? {
    val name = str(key) ?: return null
    return enumValues<E>().firstOrNull { it.name == name }
}

/** Sound delays by output, in microseconds. */
private fun encodeDelays(delays: Map<String, Duration>): JsAny = delays.mapValues { it.value.inWholeMicroseconds.toString() }.toJsObject()

private fun decodeDelays(o: JsAny, key: String): Map<String, Duration>? =
    if (o.child(key) == null) null else o.map(key).mapValues { it.value.toLong().microseconds }

private fun JsAny.map(key: String): Map<String, String> {
    val o = child(key) ?: return emptyMap()
    val keys = jsKeys(o)
    val out = LinkedHashMap<String, String>()
    for (i in 0 until keys.length) {
        val name = keys[i]?.toString() ?: continue
        o.str(name)?.let { out[name] = it }
    }
    return out
}

/** The array in [key] with each element decoded, or null when there is no array there. */
private fun <T> JsAny.list(key: String, decode: (JsAny) -> T): List<T>? {
    val array = child(key) ?: return null
    val size = jsLength(array).takeIf { it >= 0 } ?: return null
    return List(size) { i -> decode(jsAt(array, i) ?: missing("$key[$i]")) }
}

private fun JsAny.numbers(key: String): List<Double>? {
    val array = child(key) ?: return null
    val size = jsLength(array).takeIf { it >= 0 } ?: return null
    return List(size) { i -> jsNumberAt(array, i).takeUnless { it.isNaN() } ?: missing("$key[$i]") }
}

private fun JsAny.strings(key: String): List<String>? {
    val array = child(key) ?: return null
    val size = jsLength(array).takeIf { it >= 0 } ?: return null
    return List(size) { i -> jsStringAt(array, i) ?: missing("$key[$i]") }
}

private fun <T> List<T>.encodeEach(encode: (T) -> JsAny): JsAny = jsArray().also { array -> forEach { jsPush(array, encode(it)) } }

private fun numbers(values: List<Double>): JsAny = jsArray().also { array -> values.forEach { jsPushNumber(array, it) } }

private fun strings(values: List<String>): JsAny = jsArray().also { array -> values.forEach { jsPush(array, it.toJsString()) } }

@JsFun("() => ({})")
internal external fun jsObject(): JsAny

/** The field [key] of [o], or null when it is absent: how the transferables beside a message are read. */
@JsFun("(o, k) => (o && o[k] !== undefined && o[k] !== null) ? o[k] : null")
internal external fun jsField(o: JsAny, key: String): JsAny?

@JsFun("(o, k, v) => { o[k] = v; }")
private external fun jsSet(o: JsAny, key: String, value: JsAny)

@JsFun("(o, k, v) => { o[k] = v; }")
private external fun jsSetNumber(o: JsAny, key: String, value: Double)

@JsFun("(o, k, v) => { o[k] = v; }")
private external fun jsSetBoolean(o: JsAny, key: String, value: Boolean)

@JsFun("(o, k) => (typeof o[k] === 'number') ? o[k] : NaN")
private external fun jsGetNumber(o: JsAny, key: String): Double

@JsFun("(o, k) => (typeof o[k] === 'string') ? o[k] : null")
private external fun jsGetString(o: JsAny, key: String): String?

@JsFun("(o, k) => o[k] === true")
private external fun jsGetBoolean(o: JsAny, key: String): Boolean

/** 1 for true, 0 for false, -1 for anything else. */
@JsFun("(o, k) => (o[k] === true) ? 1 : ((o[k] === false) ? 0 : -1)")
private external fun jsGetBooleanState(o: JsAny, key: String): Int

@JsFun("(o, k) => (o[k] === undefined || o[k] === null) ? null : o[k]")
private external fun jsGetAny(o: JsAny, key: String): JsAny?

@JsFun("(o) => Object.keys(o)")
private external fun jsKeys(o: JsAny): JsArray<JsString>

@JsFun("() => []")
private external fun jsArray(): JsAny

@JsFun("(a, v) => { a.push(v); }")
private external fun jsPush(array: JsAny, value: JsAny)

@JsFun("(a, v) => { a.push(v); }")
private external fun jsPushNumber(array: JsAny, value: Double)

/** The length of [array], or -1 when it is not an array. */
@JsFun("(a) => Array.isArray(a) ? a.length : -1")
private external fun jsLength(array: JsAny): Int

@JsFun("(a, i) => (a[i] === undefined || a[i] === null) ? null : a[i]")
private external fun jsAt(array: JsAny, index: Int): JsAny?

@JsFun("(a, i) => (typeof a[i] === 'number') ? a[i] : NaN")
private external fun jsNumberAt(array: JsAny, index: Int): Double

@JsFun("(a, i) => (typeof a[i] === 'string') ? a[i] : null")
private external fun jsStringAt(array: JsAny, index: Int): String?
