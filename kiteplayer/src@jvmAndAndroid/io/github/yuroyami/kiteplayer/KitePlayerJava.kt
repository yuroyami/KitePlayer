package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.function.BiFunction
import java.util.function.Consumer
import java.util.function.Function
import java.util.function.Supplier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A [KitePlayer] for a Java app, on the JVM and Android (#394).
 *
 * The player speaks in coroutines and flows, and a Java app can call neither. This adds what Java
 * lacks, beside the Kotlin API rather than instead of it:
 *
 * - [addListener] and [removeListener], for the state, the progress, the events, the warnings,
 *   the subtitle lines, the cover art and the stats, called on an [Executor] the app names. An Android app passes its main executor.
 * - A [CompletableFuture] version of every call that suspends, named with `Async`. Cancelling the
 *   future cancels the call, as cancelling the coroutine does in Kotlin.
 * - Millisecond versions of the calls that take or give a [kotlin.time.Duration], which Java cannot
 *   call by name.
 *
 * Everything else is on [player], whose other calls Java can make directly: `play()`, `pause()`,
 * `setVolume(float)` and the rest. The data the player publishes has Java names for the values a
 * player screen reads: [Progress.positionMillis], [PlayerSnapshot.durationMillis],
 * [PlayerEvent.SeekCompleted.landedAtMillis] and [Tracks.selectedTrack]. Tracks are named by their
 * [TrackInfo] here, because Java cannot read or make a [TrackId].
 *
 * ```java
 * KitePlayerJava player;
 * try {
 *     player = KitePlayerJava.create();
 * } catch (PlaybackException noPlayerHere) {
 *     showProblem(noPlayerHere.getMessage());
 *     return;
 * }
 * player.addListener(listener, ContextCompat.getMainExecutor(context));
 * player.openAsync(new MediaItemBuilder("https://example.com/movie.mp4").build())
 *       .thenRun(() -> player.getPlayer().play())
 *       .exceptionally(failure -> {
 *           showProblem(failure.getCause().getMessage()); // the cause is the PlaybackException
 *           return null;
 *       });
 * ```
 *
 * This holds no state of the player's own. Every listener call comes from collecting the player's
 * flows, and every future from launching its suspending call, so a future completes exactly once,
 * with the answer the call gives.
 */
public class KitePlayerJava(
    /** The player itself, for every call that Java can make on it directly. */
    public val player: KitePlayer,
) : AutoCloseable {

    private val root = SupervisorJob()
    private val calls = CoroutineScope(root + Dispatchers.Default)
    private val registrations = ConcurrentHashMap<KitePlayerListener, Job>()
    private val taps = ConcurrentHashMap<AudioBlockTap, AudioTap>()

    // ---- Listeners ------------------------------------------------------------------------------

    /**
     * Calls [listener] on [executor] with what [KitePlayerListener] names,
     * until [removeListener]. Adding a listener that is already added does nothing.
     *
     * Each event that happens after this returns reaches the listener, and none from before it,
     * because the player replays no event. Pass a serial executor, such as Android's main
     * executor, for the calls of one method to arrive in order.
     *
     * The events are taken from the player at once and queued for [executor], so a listener whose
     * executor is busy delays only itself, never the player or another listener. An exception a
     * method throws is not caught: it reaches the executor's thread, and that listener gets
     * nothing more.
     */
    public fun addListener(listener: KitePlayerListener, executor: Executor) {
        val registration = Job(root)
        if (registrations.putIfAbsent(listener, registration) != null) {
            registration.cancel()
            return
        }
        registration.invokeOnCompletion { registrations.remove(listener, registration) }
        // Subscribed before this returns, so no event after it can be missed. The lossless feed, and
        // not `events`, whose shared buffer drops an event for every collector once any one of them
        // falls behind, so a slow Kotlin collector elsewhere in the app cannot cost this listener
        // one (#414). This side only ever queues.
        val events = Channel<PlayerEvent>(Channel.UNLIMITED)
        CoroutineScope(registration + Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
            player.losslessEvents.collect { events.trySend(it) }
        }
        val deliver = CoroutineScope(registration + executor.asCoroutineDispatcher())
        deliver.launch { player.state.collect { listener.onState(it) } }
        deliver.launch { player.progress.collect { listener.onProgress(it) } }
        if (listener.overrides("onSubtitleCues", List::class.java)) deliver.launch { player.subtitleCues.collect { listener.onSubtitleCues(it) } }
        if (listener.overrides("onCoverArt", CoverArt::class.java)) deliver.launch { player.coverArt.collect { listener.onCoverArt(it) } }
        if (listener.overrides("onStats", PlaybackStats::class.java)) deliver.launch { player.stats.collect { listener.onStats(it) } }
        deliver.launch {
            for (event in events) {
                if (event is PlayerEvent.Warning) listener.onWarning(event.warning) else listener.onEvent(event)
            }
        }
    }

    /**
     * Stops calling [listener]. Calls already handed to its executor are dropped; one that has
     * already begun on another thread may still finish.
     */
    public fun removeListener(listener: KitePlayerListener) {
        registrations.remove(listener)?.cancel()
    }

    // ---- Times of day ---------------------------------------------------------------------------

    /** `KitePlayer.timeOfDayAt` for [positionMillis]: milliseconds since 1970 UTC, or null (#444). */
    public fun timeOfDayAtMillis(positionMillis: Long): Long? = player.timeOfDayAt(positionMillis.milliseconds)

    /** `KitePlayer.positionAtTimeOfDay` in milliseconds, or null where the stream states no time (#444). */
    public fun positionAtTimeOfDayMillis(epochMillis: Long): Long? = player.positionAtTimeOfDay(epochMillis)?.inWholeMilliseconds

    /** `KitePlayer.setVolume`: moves the volume to [value] over [overMillis] milliseconds (#1759). */
    public fun setVolumeMillis(value: Float, overMillis: Long): Unit = player.setVolume(value, overMillis.milliseconds)

    // ---- Futures --------------------------------------------------------------------------------

    /** `KitePlayer.open`. Completes once [media] is open and paused on its first frame. */
    public fun openAsync(media: MediaItem): CompletableFuture<Void?> = launchCall { player.open(media) }

    /** `KitePlayer.seek` to [positionMillis] with [mode]. Completes once the player has landed there. */
    @JvmOverloads
    public fun seekAsync(positionMillis: Long, mode: SeekMode = SeekMode.Precise): CompletableFuture<Void?> =
        launchCall { player.seek(positionMillis.milliseconds, mode) }

    /** `KitePlayer.seekToTimeOfDay`: the moment broadcast at [epochMillis], milliseconds since 1970 UTC (#444). */
    @JvmOverloads
    public fun seekToTimeOfDayAsync(epochMillis: Long, mode: SeekMode = SeekMode.Precise): CompletableFuture<Void?> =
        launchCall { player.seekToTimeOfDay(epochMillis, mode) }

    /** `KitePlayer.seekToLiveEdge`: back to the live edge of a live stream's window (#677). */
    public fun seekToLiveEdgeAsync(): CompletableFuture<Void?> = launchCall { player.seekToLiveEdge() }

    /** `KitePlayer.skipInterstitial`: ends the interstitial asset that plays now, true when it did (#1010). */
    public fun skipInterstitialAsync(): CompletableFuture<Boolean> = calls.future { player.skipInterstitial() }

    /** `KitePlayer.stop`. */
    public fun stopAsync(): CompletableFuture<Void?> = launchCall { player.stop() }

    /** `KitePlayer.closeAndAwait`. Completes once the player has closed and released everything. */
    public fun closeAsync(): CompletableFuture<Void?> = launchCall { player.closeAndAwait() }

    /** `KitePlayer.awaitClose`. Completes once the player is asked to close, by anyone. */
    public fun awaitCloseAsync(): CompletableFuture<Void?> = launchCall { player.awaitClose() }

    /** `KitePlayer.selectTrack`: [track] of [kind], or none of that kind for null. */
    public fun selectTrackAsync(kind: TrackKind, track: TrackInfo?): CompletableFuture<TrackChange> =
        calls.future { player.selectTrack(kind, track?.id) }

    /** `KitePlayer.selectSecondarySubtitle`: [track], or none for null. */
    public fun selectSecondarySubtitleAsync(track: TrackInfo?): CompletableFuture<TrackChange> =
        calls.future { player.selectSecondarySubtitle(track?.id) }

    /** `KitePlayer.selectAngle`: the camera [index] of `Tracks.angles`. */
    public fun selectAngleAsync(index: Int): CompletableFuture<Void?> = launchCall { player.selectAngle(index) }

    /** `KitePlayer.selectVariant`: the variant with [index], or the automatic choice for null. */
    public fun selectVariantAsync(index: Int?): CompletableFuture<Void?> = launchCall { player.selectVariant(index) }

    /** `KitePlayer.selectProgram`: the channel numbered [number], or the automatic choice for null. */
    public fun selectProgramAsync(number: Int?): CompletableFuture<Void?> = launchCall { player.selectProgram(number) }

    /** `KitePlayer.selectEdition`: edition [index] of the snapshot's editions, such as another cut of a film. */
    public fun selectEditionAsync(index: Int): CompletableFuture<Void?> = launchCall { player.selectEdition(index) }

    /** `KitePlayer.setAudioOutputDevice`: the output device with [id], or the default one for null (#1182). */
    public fun setAudioOutputDeviceAsync(id: String?): CompletableFuture<Void?> = launchCall { player.setAudioOutputDevice(id) }

    /**
     * `KitePlayer.addExternalSubtitle`. Completes once the file's track shows, selected; it is then
     * the subtitle track of `Tracks.selectedTrack`.
     */
    public fun addExternalSubtitleAsync(source: SubtitleSource): CompletableFuture<Void?> =
        launchCall { player.addExternalSubtitle(source) }

    /**
     * `KitePlayer.addExternalAudio`. Completes once the file's first track plays, selected; it is then
     * the audio track of `Tracks.selectedTrack`.
     */
    public fun addExternalAudioAsync(source: AudioSource): CompletableFuture<Void?> =
        launchCall { player.addExternalAudio(source) }

    /**
     * `KitePlayer.reloadExternalSubtitle`: reads the file of [track] again, in [encoding], or by the
     * guess for null. Completes once the track holds the new reading, in the same place and with the
     * same selection.
     */
    @JvmOverloads
    public fun reloadExternalSubtitleAsync(track: TrackInfo, encoding: String? = null): CompletableFuture<Void?> =
        launchCall { player.reloadExternalSubtitle(track.id, encoding) }

    /** `KitePlayer.openQueue`. */
    @JvmOverloads
    public fun openQueueAsync(items: List<MediaItem>, startIndex: Int = 0): CompletableFuture<Void?> {
        // Copied on the caller's thread before the call runs on another one, so a caller that
        // reuses its list as soon as this returns changes nothing in the queue (#409).
        val owned = items.toList()
        return launchCall { player.openQueue(owned, startIndex) }
    }

    /** `KitePlayer.next`. */
    public fun nextAsync(): CompletableFuture<Void?> = launchCall { player.next() }

    /** `KitePlayer.previous`. */
    public fun previousAsync(): CompletableFuture<Void?> = launchCall { player.previous() }

    /** `KitePlayer.previousOrRestart`. */
    public fun previousOrRestartAsync(): CompletableFuture<Void?> = launchCall { player.previousOrRestart() }

    /** `KitePlayer.addToQueue` with [items], at [index] or at the end for null. */
    @JvmOverloads
    public fun addToQueueAsync(items: List<MediaItem>, index: Int? = null): CompletableFuture<Void?> {
        // Copied here for the reason openQueueAsync gives (#409).
        val owned = items.toList()
        return launchCall { player.addToQueue(owned, index) }
    }

    /** `KitePlayer.addToQueue` with [item], at [index] or at the end for null. */
    @JvmOverloads
    public fun addToQueueAsync(item: MediaItem, index: Int? = null): CompletableFuture<Void?> =
        launchCall { player.addToQueue(item, index) }

    /** `KitePlayer.removeFromQueue`. */
    public fun removeFromQueueAsync(index: Int): CompletableFuture<Void?> = launchCall { player.removeFromQueue(index) }

    /** `KitePlayer.setQueueOrder`: plays the queue in [order], the positions of its items, each one once. */
    public fun setQueueOrderAsync(order: List<Int>): CompletableFuture<Void?> = launchCall { player.setQueueOrder(order) }

    /** `KitePlayer.moveInQueue`. */
    public fun moveInQueueAsync(from: Int, to: Int): CompletableFuture<Void?> = launchCall { player.moveInQueue(from, to) }

    /** `KitePlayer.clearQueue`. */
    public fun clearQueueAsync(): CompletableFuture<Void?> = launchCall { player.clearQueue() }

    /** `KitePlayer.stepFrame`. */
    @JvmOverloads
    public fun stepFrameAsync(direction: StepDirection = StepDirection.Forward): CompletableFuture<Void?> =
        launchCall { player.stepFrame(direction) }

    /** `KitePlayer.framePosition`. */
    public fun framePositionAsync(): CompletableFuture<FramePosition> = calls.future { player.framePosition() }

    /** `KitePlayer.seekToFrame`. */
    public fun seekToFrameAsync(number: Long): CompletableFuture<Void?> = launchCall { player.seekToFrame(number) }

    /** `KitePlayer.seekToTimecode`. */
    public fun seekToTimecodeAsync(timecode: String): CompletableFuture<Void?> = launchCall { player.seekToTimecode(timecode) }

    /** `KitePlayer.captureFrame`. */
    @JvmOverloads
    public fun captureFrameAsync(withSubtitles: Boolean = false): CompletableFuture<CapturedFrame> =
        calls.future { player.captureFrame(withSubtitles) }

    /** `KitePlayer.captureView`. */
    @JvmOverloads
    public fun captureViewAsync(width: Int, height: Int, withSubtitles: Boolean = false): CompletableFuture<CapturedFrame> =
        calls.future { player.captureView(width, height, withSubtitles) }

    /**
     * `KitePlayer.recordStream` into files at [path] (#1537). The times are milliseconds since 1970, and null for now and
     * for no end. [partMillis] and [partBytes] begin another file, and null never does.
     */
    @JvmOverloads
    public fun recordStream(
        media: MediaItem,
        path: String,
        startEpochMillis: Long? = null,
        endEpochMillis: Long? = null,
        partMillis: Long? = null,
        partBytes: Long? = null,
    ): StreamRecording = player.recordStream(media, path, recordingOptions(startEpochMillis, endEpochMillis, partMillis, partBytes))

    /** The same into the places that [sinks] opens. */
    @JvmOverloads
    public fun recordStream(
        media: MediaItem,
        sinks: RecordingSinkFactory,
        startEpochMillis: Long? = null,
        endEpochMillis: Long? = null,
        partMillis: Long? = null,
        partBytes: Long? = null,
    ): StreamRecording = player.recordStream(media, sinks, recordingOptions(startEpochMillis, endEpochMillis, partMillis, partBytes))

    private fun recordingOptions(startEpochMillis: Long?, endEpochMillis: Long?, partMillis: Long?, partBytes: Long?) = RecordingOptions(
        start = startEpochMillis?.let(kotlin.time.Instant::fromEpochMilliseconds),
        end = endEpochMillis?.let(kotlin.time.Instant::fromEpochMilliseconds),
        partDuration = partMillis?.milliseconds,
        partBytes = partBytes,
    )

    /** `StreamRecording.stop`: completes with what the recording made, once its last file is whole. */
    public fun stopStreamAsync(recording: StreamRecording): CompletableFuture<StreamRecordingState> =
        calls.future { recording.stop() }

    /** `KitePlayer.startRecording`. */
    public fun startRecordingAsync(path: String): CompletableFuture<Void?> = launchCall { player.startRecording(path) }

    /** `KitePlayer.startRecording`, into a sink. */
    public fun startRecordingAsync(sink: RecordingSink): CompletableFuture<Void?> = launchCall { player.startRecording(sink) }

    /** `KitePlayer.stopRecording`. */
    public fun stopRecordingAsync(): CompletableFuture<Void?> = launchCall { player.stopRecording() }

    /** `KitePlayer.seekToChapter`. */
    public fun seekToChapterAsync(index: Int): CompletableFuture<Void?> = launchCall { player.seekToChapter(index) }

    /** `KitePlayer.nextChapter`. */
    public fun nextChapterAsync(): CompletableFuture<Void?> = launchCall { player.nextChapter() }

    /** `KitePlayer.previousChapter`. */
    public fun previousChapterAsync(): CompletableFuture<Void?> = launchCall { player.previousChapter() }

    /** `KitePlayer.restore`, with a memento from `KitePlayer.memento()`. */
    public fun restoreAsync(memento: PlayerMemento): CompletableFuture<Void?> = launchCall { player.restore(memento) }

    /** `KitePlayer.fingerprint` of the open item, with null for one that has none (#1633). */
    public fun fingerprintAsync(): CompletableFuture<MediaFingerprint?> = calls.future { player.fingerprint() }

    /** `KitePlayer.fingerprint` of [media], with null for one that has none (#1633). */
    public fun fingerprintAsync(media: MediaItem): CompletableFuture<MediaFingerprint?> = calls.future { player.fingerprint(media) }

    /** `KitePlayer.findSubtitles`, with a provider from [subtitleProvider] (#1633). */
    @JvmOverloads
    public fun findSubtitlesAsync(
        provider: SubtitleProvider,
        languages: List<String> = emptyList(),
        season: Int? = null,
        episode: Int? = null,
    ): CompletableFuture<List<SubtitleChoice>> = calls.future { player.findSubtitles(provider, languages, season, episode) }

    /** `KitePlayer.inspect`. */
    public fun inspectAsync(media: MediaItem): CompletableFuture<MediaInspection> =
        calls.future { player.inspect(media) }

    /** `KitePlayer.inspect` with the cover, and with the length of a file that does not state it. */
    public fun inspectAsync(media: MediaItem, cover: Boolean, exactDuration: Boolean): CompletableFuture<MediaInspection> =
        calls.future { player.inspect(media, cover, exactDuration) }

    /** `KitePlayer.measureLoudness`, with null for a silent item (#1679). Cancelling the future stops the reading. */
    public fun measureLoudnessAsync(media: MediaItem): CompletableFuture<MeasuredLoudness?> =
        calls.future { player.measureLoudness(media) }

    /** `KitePlayer.setItemDetails`: the title, artist and album the media session shows (#650). */
    public fun setItemDetailsAsync(title: String?, artist: String?, album: String?): CompletableFuture<Void?> =
        launchCall { player.setItemDetails(title, artist, album) }

    /** `KitePlayer.setItemChapters`: chapters for the item that plays, in place of the file's own or beside them (#1682). */
    @JvmOverloads
    public fun setItemChaptersAsync(chapters: List<Chapter>, keepsFileChapters: Boolean = false): CompletableFuture<Void?> =
        launchCall { player.setItemChapters(chapters, keepsFileChapters) }

    /** `KitePlayer.setItemCover`: the picture of the item that plays, or null for the file's own (#1681). */
    public fun setItemCoverAsync(cover: CoverSource?): CompletableFuture<Void?> = launchCall { player.setItemCover(cover) }

    /** `KitePlayer.readPlaylist`: the items of the playlist file at [uri] (#650). */
    @JvmOverloads
    public fun readPlaylistAsync(uri: String, headers: Map<String, String> = emptyMap()): CompletableFuture<List<MediaItem>> =
        calls.future { player.readPlaylist(uri, headers) }

    /** `KitePlayer.readPlaylistEntries`: the entries of the playlist file at [uri], with what the list says of each. */
    @JvmOverloads
    public fun readPlaylistEntriesAsync(uri: String, headers: Map<String, String> = emptyMap()): CompletableFuture<List<PlaylistEntry>> =
        calls.future { player.readPlaylistEntries(uri, headers) }

    /** `KitePlayer.readPlaylistContents`: the playlist file at [uri] with its entries and what it says of itself. */
    @JvmOverloads
    public fun readPlaylistContentsAsync(uri: String, headers: Map<String, String> = emptyMap()): CompletableFuture<PlaylistContents> =
        calls.future { player.readPlaylistContents(uri, headers) }

    /**
     * `KitePlayer.reconfigure`: changes the settings of a player that plays (#1246). [change] runs on
     * the player's own thread and must only set fields of the builder it is given.
     */
    public fun reconfigureAsync(change: Consumer<PlayerConfigBuilder>): CompletableFuture<Void?> =
        launchCall { player.reconfigure { change.accept(this) } }

    /** `KitePlayer.openPlaylist`: the playlist file at [uri] as the queue, from [startIndex] (#650). */
    @JvmOverloads
    public fun openPlaylistAsync(
        uri: String,
        startIndex: Int = 0,
        headers: Map<String, String> = emptyMap(),
    ): CompletableFuture<Void?> = launchCall { player.openPlaylist(uri, startIndex, headers) }

    /** `KitePlayer.thumbnailAt` the position [positionMillis]: the seek bar picture there, or null (#650). */
    public fun thumbnailAtAsync(positionMillis: Long): CompletableFuture<StreamThumbnail?> =
        calls.future { player.thumbnailAt(positionMillis.milliseconds) }

    /** `KitePlayer.chapterPictureAt` the position [positionMillis]: the picture of the chapter there, or null (#1730). */
    public fun chapterPictureAtAsync(positionMillis: Long): CompletableFuture<CoverArt?> =
        calls.future { player.chapterPictureAt(positionMillis.milliseconds) }

    /** `KitePlayer.loadSessionData`: the content behind [data], an entry of an HLS stream with an address (#1590). */
    public fun loadSessionDataAsync(data: HlsSessionData): CompletableFuture<ByteArray> =
        calls.future { player.loadSessionData(data) }

    /**
     * `KitePlayer.seekToSubtitleLine`: seeks to the subtitle line [offset] lines from the current
     * one, and completes with where that line starts, in milliseconds (#650).
     */
    @JvmOverloads
    public fun seekToSubtitleLineAsync(offset: Int = 0): CompletableFuture<Long> =
        calls.future { player.seekToSubtitleLine(offset).inWholeMilliseconds }

    /**
     * `KitePlayer.stepSubtitleDelay`: shifts the subtitle delay so the line [offset] lines away
     * starts now, and completes with the new delay, in milliseconds (#650).
     */
    public fun stepSubtitleDelayAsync(offset: Int): CompletableFuture<Long> =
        calls.future { player.stepSubtitleDelay(offset).inWholeMilliseconds }

    /**
     * `KitePlayer.setSubtitleLineFilter`: [filter] answers the lines to show for each subtitle line, at once
     * with `CompletableFuture.completedFuture` or later (#1638). Null takes the filter away.
     */
    public fun setSubtitleLineFilter(filter: BiFunction<TrackInfo, SubtitleCue.Text, CompletionStage<List<SubtitleCue.Text>>>?) {
        player.setSubtitleLineFilter(filter?.let { asked -> SubtitleLineFilter { track, line -> asked.apply(track, line).await() } })
    }

    /** `KitePlayer.addSubtitleTrack`: a track whose lines the app gives (#1637). [subtitleLine] makes a line. */
    @JvmOverloads
    public fun addSubtitleTrackAsync(title: String, language: String? = null, select: Boolean = true): CompletableFuture<SubtitleLineTrack> =
        calls.future { player.addSubtitleTrack(title, language, select) }

    /**
     * `KitePlayer.subtitleLines`: calls [onLines] on [executor] with the lines known of the subtitle
     * track [track], and again as the player reads more (#1636). It ends with the item, and when the
     * returned [AutoCloseable] is closed. [onFailure] gets the reason when the track has no such list,
     * for example one of pictures.
     */
    @JvmOverloads
    public fun subtitleLines(
        track: TrackInfo,
        executor: Executor,
        onLines: Consumer<SubtitleLines>,
        onFailure: Consumer<Throwable>? = null,
    ): AutoCloseable {
        val watch = CoroutineScope(root + executor.asCoroutineDispatcher()).launch {
            // Only the player's own refusal. A failure inside onLines goes on to the executor.
            player.subtitleLines(track.id).catch { failure -> onFailure?.accept(failure) }.collect { onLines.accept(it) }
        }
        return AutoCloseable { watch.cancel() }
    }

    /** `KitePlayer.readSubtitleLines`: every line of the subtitle track [track], read without playing (#1636). */
    public fun readSubtitleLinesAsync(track: TrackInfo): CompletableFuture<SubtitleLines> =
        calls.future { player.readSubtitleLines(track.id) }

    /** `KitePlayer.exportSubtitles`: the subtitle track [track] of the open item as a file, in its own format when [format] is null (#1635). */
    @JvmOverloads
    public fun exportSubtitlesAsync(track: TrackInfo, format: SubtitleFileFormat? = null, timing: SubtitleTiming = SubtitleTiming()): CompletableFuture<SubtitleFile> =
        calls.future { player.exportSubtitles(track.id, format, timing) }

    /** `KitePlayer.exportSubtitles` of [media], which need not be open. */
    @JvmOverloads
    public fun exportSubtitlesAsync(
        media: MediaItem,
        track: TrackInfo,
        format: SubtitleFileFormat? = null,
        timing: SubtitleTiming = SubtitleTiming(),
    ): CompletableFuture<SubtitleFile> = calls.future { player.exportSubtitles(media, track.id, format, timing) }

    /** `KitePlayer.attachRendererAndAwait`. */
    public fun attachRendererAsync(renderer: VideoRenderer): CompletableFuture<Void?> =
        launchCall { player.attachRendererAndAwait(renderer) }

    /**
     * `KitePlayer.scanAudio`: decodes the sound of [track] of [media], or of the track an open would
     * pick for null, from [fromMillis] to [untilMillis], and hands it to [sink]. Null bounds scan
     * from the start or to the end.
     */
    @JvmOverloads
    public fun scanAudioAsync(
        media: MediaItem,
        track: TrackInfo?,
        sink: AudioBlockSink,
        fromMillis: Long? = null,
        untilMillis: Long? = null,
    ): CompletableFuture<AudioScanResult> = calls.future {
        val range = if (fromMillis == null && untilMillis == null) {
            null
        } else {
            AudioScanRange(fromMillis?.let { Pts(it * 1_000) }, untilMillis?.let { Pts(it * 1_000) })
        }
        player.scanAudio(media, track?.id, range) { pts, interleaved, frames, format ->
            sink.onAudio(pts.micros, interleaved, frames, format)
        }
    }

    /** What [scanAudioAsync] hands the decoded sound to, on a background thread. */
    public fun interface AudioBlockSink {
        /**
         * [interleaved] holds [frames] sample frames starting at [ptsMicros] and is borrowed: copy
         * whatever outlives the call. The scan waits while this runs.
         */
        public fun onAudio(ptsMicros: Long, interleaved: FloatArray, frames: Int, format: AudioFormat)
    }

    /**
     * `KitePlayer.attachAudioTap` with a tap Java can implement (#970): `AudioTap` takes a `Pts`,
     * whose value class gives its method a name Java cannot declare. Attaching the same tap twice
     * changes nothing, and `AudioTap` says when and where it is called.
     */
    public fun attachAudioTap(tap: AudioBlockTap) {
        player.attachAudioTap(taps.computeIfAbsent(tap) { java -> JavaAudioTap(java) })
    }

    /** `KitePlayer.detachAudioTap` for a tap given to [attachAudioTap]. A tap that is not attached is ignored. */
    public fun detachAudioTap(tap: AudioBlockTap) {
        taps.remove(tap)?.let(player::detachAudioTap)
    }

    /** `AudioTap`, with each block's time in microseconds, for [attachAudioTap]. */
    public interface AudioBlockTap {
        /**
         * One block of decoded audio that plays at [ptsMicros]. [interleaved] holds [frames] sample
         * frames and is the engine's own array, reused for the next block, so copy what you keep.
         * The audio device waits while this runs.
         */
        public fun onAudio(ptsMicros: Long, interleaved: FloatArray, frames: Int, format: AudioFormat)

        /** What the tap holds is stale: the next block continues from somewhere else. It may arrive on another thread. */
        public fun onDiscontinuity() {}
    }

    private class JavaAudioTap(private val tap: AudioBlockTap) : AudioTap {
        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            tap.onAudio(pts.micros, interleaved, frames, format)
        }

        override fun onDiscontinuity() {
            tap.onDiscontinuity()
        }
    }

    // ---- Milliseconds ---------------------------------------------------------------------------

    /** `KitePlayer.position`, in milliseconds. */
    public fun positionMillis(): Long = player.position().inWholeMilliseconds

    /** `KitePlayer.requestSeek` to [positionMillis]. Returns at once. */
    @JvmOverloads
    public fun requestSeek(positionMillis: Long, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        player.requestSeek(positionMillis.milliseconds, mode)
    }

    /** `KitePlayer.requestSeekBy`: [offsetMillis] on from here, or back when it is negative. Returns at once. */
    @JvmOverloads
    public fun requestSeekBy(offsetMillis: Long, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        player.requestSeekBy(offsetMillis.milliseconds, mode)
    }

    /** `KitePlayer.setAudioDelay`, in milliseconds. */
    public fun setAudioDelay(millis: Long) {
        player.setAudioDelay(millis.milliseconds)
    }

    /** `KitePlayer.setAudioDelays`, in milliseconds. Null goes back to one delay for every output. */
    public fun setAudioDelays(millis: Map<String, Long>?) {
        player.setAudioDelays(millis?.mapValues { it.value.milliseconds })
    }

    /** `KitePlayer.setSubtitleDelay`, in milliseconds. */
    public fun setSubtitleDelay(millis: Long) {
        player.setSubtitleDelay(millis.milliseconds)
    }

    /**
     * `KitePlayer.setSleepTimer`, fading for [fadeMillis]. Make the timer with [sleepAfter],
     * [sleepAt] or `SleepTimer.EndOfItem.INSTANCE`, or pass null to clear it.
     */
    @JvmOverloads
    public fun setSleepTimer(timer: SleepTimer?, fadeMillis: Long = KitePlayer.DEFAULT_SLEEP_FADE.inWholeMilliseconds) {
        player.setSleepTimer(timer, fadeMillis.milliseconds)
    }

    /** `KitePlayer.setFurthestPosition` at [positionMillis] of the item at [queueIndex], or of the open one for null (#1810). */
    @JvmOverloads
    public fun setFurthestPosition(positionMillis: Long, queueIndex: Int? = null) {
        player.setFurthestPosition(positionMillis.milliseconds, queueIndex)
    }

    /** `KitePlayer.setAbLoop` between [aMillis] and [bMillis]. Null for A clears the loop. */
    @JvmOverloads
    public fun setAbLoop(aMillis: Long?, bMillis: Long? = null) {
        player.setAbLoop(aMillis?.milliseconds, bMillis?.milliseconds)
    }

    /** `KitePlayer.setAbLoop` with [rounds], which `LoopRounds.ofMillis` makes. Null for B is the end of the media. */
    public fun setAbLoop(aMillis: Long, bMillis: Long?, rounds: LoopRounds) {
        player.setAbLoop(aMillis.milliseconds, bMillis?.milliseconds, rounds)
    }

    /** `KitePlayer.chapterAt` the position [positionMillis]. */
    public fun chapterAt(positionMillis: Long): Chapter? = player.chapterAt(positionMillis.milliseconds)

    /**
     * `KitePlayer.setExternalClock` with a clock that answers in milliseconds, which Java can
     * implement (#918): `ExternalClock` answers a `kotlin.time.Duration`, which Java cannot make.
     * Null clears the clock.
     */
    public fun setExternalClockMillis(clock: ExternalClockMillis?) {
        player.setExternalClock(clock?.let { millis -> ExternalClock { atNanos -> millis.positionMillisAt(atNanos)?.milliseconds } })
    }

    /** `ExternalClock`, in milliseconds, for [setExternalClockMillis]. */
    public fun interface ExternalClockMillis {
        /**
         * The media position, in milliseconds, that should be audible at [atNanos], or null when
         * this clock has no answer now. As `ExternalClock.positionAt`, it is called on the
         * player's session thread, so it must return at once and must not call back into the player.
         */
        public fun positionMillisAt(atNanos: Long): Long?
    }

    /**
     * `KitePlayer.close`: asks the player to close and returns at once. [closeAsync] completes when
     * it has. Listeners stay until [removeListener], so they hear the closing state.
     */
    override fun close() {
        player.close()
    }

    /** Launches [call] as a future that completes with null, as a Java `CompletableFuture<Void>` does. */
    private fun launchCall(call: suspend () -> Unit): CompletableFuture<Void?> = calls.future {
        call()
        null
    }

    public companion object {
        /**
         * A player on this platform's default stack, as `KitePlayer()` builds it.
         *
         * @throws PlaybackException where the platform has no default stack, as `KitePlayer()`
         *   does. Declared, so a Java caller can catch it by its type (#913).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(PlaybackException::class)
        public fun create(config: PlayerConfig = PlayerConfig()): KitePlayerJava = KitePlayerJava(KitePlayer(config))

        /** Whether [create] can build a player here, as `KitePlayer.isAvailable` says. */
        @JvmStatic
        public fun isAvailable(): Boolean = KitePlayer.isAvailable

        /** Why [create] can or cannot build a player here, as `KitePlayer.availability` says. */
        @JvmStatic
        public fun availability(): KitePlayerAvailability = KitePlayer.availability

        /**
         * A subtitle line that shows from [startMillis] up to [endMillis] of the item, for
         * [SubtitleLineTrack.add] (#1637), spoken by [voice] when that is not null.
         */
        @JvmStatic
        @JvmOverloads
        public fun subtitleLine(text: String, startMillis: Long, endMillis: Long, voice: String? = null): SubtitleCue.Text =
            SubtitleCue.Text(text, startMillis.milliseconds, endMillis.milliseconds, voice = voice)

        /** A sleep timer that stops playback [millis] from when it is set. */
        @JvmStatic
        public fun sleepAfter(millis: Long): SleepTimer = SleepTimer.After(millis.milliseconds)

        /** A sleep timer that stops playback when it reaches [positionMillis]. */
        @JvmStatic
        public fun sleepAt(positionMillis: Long): SleepTimer = SleepTimer.At(positionMillis.milliseconds)

        /**
         * A [MediaItemResolver] that asks [lookup] for the item to open, for
         * [PlayerConfigBuilder.itemResolver] (#1573). The future can take its time, and one that fails is a
         * failed open of the item. [validFor] answers how many milliseconds the address of an answer
         * works, or null when that is not known.
         */
        @JvmStatic
        @JvmOverloads
        public fun itemResolver(
            lookup: Function<MediaItem, CompletableFuture<MediaItem>>,
            validFor: Function<MediaItem, Long?>? = null,
        ): MediaItemResolver = object : MediaItemResolver {
            override suspend fun resolve(item: MediaItem): MediaItem = lookup.apply(item).await()

            override fun validFor(resolved: MediaItem): Duration? = validFor?.apply(resolved)?.milliseconds
        }

        /** A [SubtitleProvider] that asks [search], for [findSubtitlesAsync] (#1633). */
        @JvmStatic
        public fun subtitleProvider(search: Function<SubtitleQuery, CompletableFuture<List<SubtitleChoice>>>): SubtitleProvider =
            SubtitleProvider { query -> search.apply(query).await() }

        /**
         * A [WatchHistory] that [read] gives the text of, or null at the first start, and that hands each change to
         * [write] (#1683). Both run on a thread of the background, one call at a time.
         */
        @JvmStatic
        @JvmOverloads
        public fun loadWatchHistoryAsync(
            read: Supplier<String?>,
            write: Consumer<String>,
            rules: WatchHistoryRules = WatchHistoryRules(),
        ): CompletableFuture<WatchHistory> = CoroutineScope(Dispatchers.IO).future {
            val store = object : WatchHistoryStore {
                override suspend fun read(): String? = withContext(Dispatchers.IO) { read.get() }

                override suspend fun write(text: String) = withContext(Dispatchers.IO) { write.accept(text) }
            }
            WatchHistory.load(store, rules)
        }

        /**
         * A marker at [positionMillis] named [id], for `KitePlayer.setMarkers` (#650). Java cannot
         * call `Marker`'s own constructor, which takes a `kotlin.time.Duration`.
         */
        @JvmStatic
        public fun marker(positionMillis: Long, id: String): Marker = Marker(positionMillis.milliseconds, id)
    }
}

/**
 * Whether this listener has its own version of a method (#1334). True when that cannot be told, as
 * in an app whose shrinker renamed the method: the call then reaches the empty default.
 */
internal fun KitePlayerListener.overrides(method: String, argument: Class<*>): Boolean =
    runCatching { javaClass.getMethod(method, argument).declaringClass != KitePlayerListener::class.java }.getOrDefault(true)
