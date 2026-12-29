package io.github.yuroyami.kiteplayer.swift

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.CapturedFrame
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.CoverArt
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.FramePosition
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopRounds
import io.github.yuroyami.kiteplayer.MediaFingerprint
import io.github.yuroyami.kiteplayer.MediaInspection
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MeasuredLoudness
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerConfigBuilder
import io.github.yuroyami.kiteplayer.PlayerMemento
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.RecordingOptions
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.StreamRecordingState
import io.github.yuroyami.kiteplayer.StreamRecording
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.SubtitleFile
import io.github.yuroyami.kiteplayer.SubtitleFileFormat
import io.github.yuroyami.kiteplayer.SubtitleLineFilter
import io.github.yuroyami.kiteplayer.SubtitleLineTrack
import io.github.yuroyami.kiteplayer.SubtitleLines
import io.github.yuroyami.kiteplayer.SubtitleChoice
import io.github.yuroyami.kiteplayer.SubtitleProvider
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.SubtitleTiming
import io.github.yuroyami.kiteplayer.TrackChange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.io.ofUrl
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.view.PlayerControlsModel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import platform.Foundation.NSURL

/**
 * A running watch or call that Swift can cancel. Cancelling a call cancels the Kotlin coroutine
 * that runs it, so the player sees the same cancellation a Kotlin caller would cause.
 */
public class KiteTask internal constructor(private val job: Job) {
    public fun cancel() {
        job.cancel()
    }

    public val isActive: Boolean get() = job.isActive
}

/**
 * The calls of the Swift package's `KitePlayer` type, in shapes Swift can call (#393).
 *
 * Every suspend call takes a completion that runs exactly once: with null when the call finished,
 * or with the error. A cancelled call completes with its `CancellationException`. Times cross as
 * seconds in a `Double`, which Swift reads as a `TimeInterval`.
 */
public object KiteSwift {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** A player with the default configuration. */
    public fun createPlayer(): KitePlayer = KitePlayer(PlayerConfig())

    /**
     * The controls model of [player], for controls that an app draws itself. The scope it runs in ends
     * with the model or with the player, whichever comes first.
     */
    public fun controlsModel(player: KitePlayer): PlayerControlsModel {
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        own.launch(Dispatchers.Default) {
            player.awaitClose()
            own.cancel()
        }
        return PlayerControlsModel(player, own)
    }

    /** Moves the volume to [value] over [seconds] (#1759). */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVolume(player: KitePlayer, value: Float, seconds: Double) {
        player.setVolume(value, duration(seconds))
    }

    /** Says how far the viewer has seen the item at [index], or the open one for null, in seconds (#1810). */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setFurthestPosition(player: KitePlayer, position: Double, index: Int?) {
        player.setFurthestPosition(duration(position), index)
    }

    /**
     * Sets the A-B loop in seconds, null for no such end. Swift cannot make the nullable [Duration]
     * that [KitePlayer.setAbLoop] takes, and a plain number passed for one is read wrongly (#1085).
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAbLoop(player: KitePlayer, a: Double?, b: Double?) {
        player.setAbLoop(a?.let(::duration), b?.let(::duration))
    }

    /** Sets an A-B loop in seconds that plays [count] rounds, or without an end for null (#1763). */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAbLoop(
        player: KitePlayer,
        a: Double,
        b: Double?,
        count: Int?,
        pause: Double,
        speedStep: Double,
        endSpeed: Double?,
        pausesAfterLast: Boolean,
    ) {
        player.setAbLoop(duration(a), b?.let(::duration), LoopRounds(count, duration(pause), speedStep, endSpeed, pausesAfterLast))
    }

    /** Sends each value of [flow] to [onEach], on a background thread, until the task is cancelled. */
    public fun <T> watch(flow: Flow<T>, onEach: (T) -> Unit): KiteTask =
        KiteTask(scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { onEach(it) } })

    /** [Duration] as seconds, for Swift. */
    public fun seconds(duration: Duration): Double = duration.inWholeNanoseconds / 1e9

    /** A nullable [Duration], which Swift sees as an opaque object, as seconds, or null. */
    public fun secondsOrNull(value: Any?): Double? = (value as? Duration)?.let(::seconds)

    /** The buffered ranges of [progress] in seconds: a start and its end, then the next start. */
    public fun bufferedRanges(progress: Progress): List<Double> =
        progress.bufferedRanges.flatMap { listOf(seconds(it.start), seconds(it.endInclusive)) }

    /** Seconds as a [Duration], for Swift. */
    public fun duration(seconds: Double): Duration = (seconds * 1e9).toLong().nanoseconds

    public fun open(player: KitePlayer, media: MediaItem, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.open(media) }

    public fun openUri(player: KitePlayer, uri: String, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.open(MediaItem(uri)) }

    /**
     * Opens a file URL. The URL of a document picker carries a security scope, which is then held for as
     * long as the player reads the file. Any other file is opened by its path.
     */
    public fun openFile(player: KitePlayer, url: NSURL, done: (Throwable?) -> Unit): KiteTask = call(done) {
        val picked = url.startAccessingSecurityScopedResource()
        if (picked) url.stopAccessingSecurityScopedResource()
        player.open(if (picked) MediaItem.from(MediaIo.ofUrl(url), url.lastPathComponent ?: "file") else MediaItem(url.path.orEmpty()))
    }

    public fun seek(player: KitePlayer, seconds: Double, mode: SeekMode, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seek(duration(seconds), mode) }

    public fun stop(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.stop() }

    public fun seekToLiveEdge(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seekToLiveEdge() }

    public fun seekToTimeOfDay(player: KitePlayer, epochMillis: Long, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seekToTimeOfDay(epochMillis) }

    public fun seekToChapter(player: KitePlayer, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seekToChapter(index) }

    public fun nextChapter(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.nextChapter() }

    public fun previousChapter(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.previousChapter() }

    public fun reloadExternalSubtitle(player: KitePlayer, track: Int, encoding: String?, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.reloadExternalSubtitle(TrackId(track), encoding) }

    public fun selectAngle(player: KitePlayer, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectAngle(index) }

    public fun selectVariant(player: KitePlayer, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectVariant(index) }

    public fun selectVariantAutomatically(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectVariant(null) }

    public fun selectProgram(player: KitePlayer, number: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectProgram(number) }

    public fun selectProgramAutomatically(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectProgram(null) }

    public fun selectEdition(player: KitePlayer, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.selectEdition(index) }

    public fun openQueue(player: KitePlayer, items: List<MediaItem>, startIndex: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.openQueue(items, startIndex) }

    public fun openPlaylist(player: KitePlayer, uri: String, startIndex: Int, headers: Map<String, String>, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.openPlaylist(uri, startIndex, headers) }

    public fun next(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.next() }

    public fun previous(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.previous() }

    public fun previousOrRestart(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.previousOrRestart() }

    public fun addToQueue(player: KitePlayer, items: List<MediaItem>, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.addToQueue(items) }

    public fun insertInQueue(player: KitePlayer, items: List<MediaItem>, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.addToQueue(items, index) }

    public fun removeFromQueue(player: KitePlayer, index: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.removeFromQueue(index) }

    public fun moveInQueue(player: KitePlayer, from: Int, to: Int, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.moveInQueue(from, to) }

    public fun setQueueOrder(player: KitePlayer, order: List<Int>, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.setQueueOrder(order) }

    public fun clearQueue(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.clearQueue() }

    public fun stepFrame(player: KitePlayer, direction: StepDirection, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.stepFrame(direction) }

    /** `KitePlayer.recordStream`, with its times in seconds since 1970 and its lengths in seconds (#1537). */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun recordStream(
        player: KitePlayer, media: MediaItem, path: String, start: Double?, end: Double?, partSeconds: Double?, partBytes: Long?,
    ): StreamRecording {
        fun at(seconds: Double) = kotlin.time.Instant.fromEpochMilliseconds((seconds * 1000).toLong())
        val options = RecordingOptions(start?.let(::at), end?.let(::at), partSeconds?.let(::duration), partBytes)
        return player.recordStream(media, path, options)
    }

    public fun stopStream(recording: StreamRecording, done: (StreamRecordingState?, Throwable?) -> Unit): KiteTask =
        callFor(done) { recording.stop() }

    public fun startRecording(player: KitePlayer, path: String, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.startRecording(path) }

    public fun stopRecording(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.stopRecording() }

    public fun setItemDetails(player: KitePlayer, title: String?, artist: String?, album: String?, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.setItemDetails(title, artist, album) }

    public fun setItemChapters(player: KitePlayer, chapters: List<Chapter>, keepsFileChapters: Boolean, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.setItemChapters(chapters, keepsFileChapters) }

    public fun setItemCover(player: KitePlayer, cover: CoverSource?, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.setItemCover(cover) }

    public fun restore(player: KitePlayer, memento: PlayerMemento, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.restore(memento) }

    public fun selectTrack(player: KitePlayer, kind: TrackKind, track: Int, done: (TrackChange?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.selectTrack(kind, TrackId(track)) }

    public fun deselectTrack(player: KitePlayer, kind: TrackKind, done: (TrackChange?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.selectTrack(kind, null) }

    public fun selectSecondarySubtitle(player: KitePlayer, track: Int, done: (TrackChange?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.selectSecondarySubtitle(TrackId(track)) }

    public fun deselectSecondarySubtitle(player: KitePlayer, done: (TrackChange?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.selectSecondarySubtitle(null) }

    public fun addExternalSubtitle(player: KitePlayer, source: SubtitleSource, done: (Int?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.addExternalSubtitle(source).value }

    public fun addExternalAudio(player: KitePlayer, source: AudioSource, done: (Int?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.addExternalAudio(source).value }

    /** [change] sets fields on a builder that holds the configuration in use. */
    public fun reconfigure(player: KitePlayer, change: (PlayerConfigBuilder) -> Unit, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.reconfigure { change(this) } }

    public fun setAudioOutputDevice(player: KitePlayer, id: String?, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.setAudioOutputDevice(id) }

    public fun addSubtitleTrack(player: KitePlayer, title: String, language: String?, select: Boolean, done: (SubtitleLineTrack?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.addSubtitleTrack(title, language, select) }

    /** Has [filter] answer, through the function it gets last, the lines to show for each line (#1638). Null takes it away. */
    public fun setSubtitleLineFilter(
        player: KitePlayer,
        filter: ((TrackInfo, SubtitleCue.Text, (List<SubtitleCue.Text>) -> Unit) -> Unit)?,
    ) {
        player.setSubtitleLineFilter(
            filter?.let { asked ->
                SubtitleLineFilter { track, line ->
                    val answer = CompletableDeferred<List<SubtitleCue.Text>>()
                    asked(track, line) { val _ = answer.complete(it) }
                    answer.await()
                }
            },
        )
    }

    /** A line for [SubtitleLineTrack.add], from [start] to [end] in seconds of the item (#1637). */
    public fun subtitleLine(text: String, start: Double, end: Double, voice: String?): SubtitleCue.Text =
        SubtitleCue.Text(text, duration(start), duration(end), voice = voice)

    /**
     * Calls [onEach] with the lines known of [track] and with each longer list, then [onEnd] once: with
     * null when the item ended, or with the reason there is no such list (#1636).
     */
    public fun subtitleLines(player: KitePlayer, track: Int, onEach: (SubtitleLines) -> Unit, onEnd: (Throwable?) -> Unit): KiteTask =
        call(onEnd) { player.subtitleLines(TrackId(track)).collect { onEach(it) } }

    public fun readSubtitleLines(player: KitePlayer, track: Int, done: (SubtitleLines?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.readSubtitleLines(TrackId(track)) }

    /** The subtitle track [track] of [media], or of the open item when that is null, as a file (#1635). */
    public fun exportSubtitles(
        player: KitePlayer,
        media: MediaItem?,
        track: Int,
        format: SubtitleFileFormat?,
        timing: SubtitleTiming,
        done: (SubtitleFile?, Throwable?) -> Unit,
    ): KiteTask = callFor(done) {
        if (media == null) player.exportSubtitles(TrackId(track), format, timing) else player.exportSubtitles(media, TrackId(track), format, timing)
    }

    public fun seekToSubtitleLine(player: KitePlayer, offset: Int, done: (Double?, Throwable?) -> Unit): KiteTask =
        callFor(done) { seconds(player.seekToSubtitleLine(offset)) }

    public fun stepSubtitleDelay(player: KitePlayer, offset: Int, done: (Double?, Throwable?) -> Unit): KiteTask =
        callFor(done) { seconds(player.stepSubtitleDelay(offset)) }

    public fun readPlaylist(player: KitePlayer, uri: String, headers: Map<String, String>, done: (List<MediaItem>?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.readPlaylist(uri, headers) }

    public fun framePosition(player: KitePlayer, done: (FramePosition?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.framePosition() }

    public fun seekToFrame(player: KitePlayer, number: Long, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seekToFrame(number) }

    public fun seekToTimecode(player: KitePlayer, timecode: String, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seekToTimecode(timecode) }

    public fun captureFrame(player: KitePlayer, withSubtitles: Boolean, done: (CapturedFrame?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.captureFrame(withSubtitles) }

    public fun captureView(player: KitePlayer, width: Int, height: Int, withSubtitles: Boolean, done: (CapturedFrame?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.captureView(width, height, withSubtitles) }

    public fun inspect(player: KitePlayer, media: MediaItem, cover: Boolean, exactDuration: Boolean, done: (MediaInspection?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.inspect(media, cover, exactDuration) }

    /** Null for [media] is the open item. Null in both places means that it has no fingerprint. */
    public fun fingerprint(player: KitePlayer, media: MediaItem?, done: (MediaFingerprint?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.fingerprint(media) }

    /** -1 for [season] and [episode] leaves them to the file name. */
    public fun findSubtitles(player: KitePlayer, provider: SubtitleProvider, languages: List<String>, season: Int, episode: Int, done: (List<SubtitleChoice>?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.findSubtitles(provider, languages, season.takeIf { it >= 0 }, episode.takeIf { it >= 0 }) }

    /** Null in both places means that the item is silent. */
    public fun measureLoudness(player: KitePlayer, media: MediaItem, done: (MeasuredLoudness?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.measureLoudness(media) }

    public fun skipInterstitial(player: KitePlayer, done: (Boolean?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.skipInterstitial() }

    /** A moment with no picture completes with nothing and no error. */
    public fun thumbnailAt(player: KitePlayer, seconds: Double, done: (StreamThumbnail?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.thumbnailAt(duration(seconds)) }

    /** A chapter with no picture completes with nothing and no error. */
    public fun chapterPictureAt(player: KitePlayer, seconds: Double, done: (CoverArt?, Throwable?) -> Unit): KiteTask =
        callFor(done) { player.chapterPictureAt(duration(seconds)) }

    public fun closeAndAwait(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.closeAndAwait() }

    private fun call(done: (Throwable?) -> Unit, block: suspend () -> Unit): KiteTask =
        callFor<Unit>({ _, failure -> done(failure) }) { block() }

    private fun <T> callFor(done: (T?, Throwable?) -> Unit, block: suspend () -> T): KiteTask {
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                block()
            } catch (failure: Throwable) {
                done(null, failure)
                // A cancelled call ends here; the completion above already said so.
                return@launch
            }
            done(result, null)
        }
        return KiteTask(job)
    }
}
