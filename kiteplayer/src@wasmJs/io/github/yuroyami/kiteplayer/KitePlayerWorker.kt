@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, KitePlayerLowLevelApi::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.output.WebDisplayAwake
import io.github.yuroyami.kiteplayer.output.WebOutputBackend
import io.github.yuroyami.kiteplayer.output.WebWorkletAudio
import io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import io.github.yuroyami.kiteplayer.view.KitePlayerPictureInPicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlin.js.JsAny
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A player that runs in a Web Worker, so the page's own thread stays free while it opens, decodes
 * and draws (#100).
 *
 * ```kotlin
 * val player = KitePlayerWorker.start(canvas)
 * try {
 *     player.open(MediaItem("https://example.com/movie.mp4"))
 *     button.onclick = { player.play() }
 * } catch (failure: PlaybackException) {
 *     showProblem(failure.message)
 * }
 * ```
 *
 * The worker holds the engine, the codec module, the libass module and the readers. The page keeps
 * only what a worker cannot have: the audio device, whose sound goes from the worker to the device
 * without passing through the page, and the canvas, whose drawing is handed to the worker. Frames,
 * sound and subtitles never cross between the two threads; commands and state do.
 *
 * An `http`, `https` or `blob` item plays here. The page's own `KitePlayer` plays network items too, once
 * `KiteWebModules.loadAsyncCodec()` has loaded an async codec module (#906), and decodes them on the
 * page's thread. A relative address, of an item or of one of its
 * subtitles, is read against the page's.
 *
 * ### The same calls as `KitePlayer`
 *
 * Every member below has the name, the parameters, the defaults and the meaning of the `KitePlayer`
 * member of the same name, and a call that fails throws what `KitePlayer` would throw:
 * [PlaybackException], [IllegalArgumentException], [IllegalStateException] or
 * [UnsupportedOperationException]. [state], [progress], [stats] and [events] carry what the worker's
 * player publishes, and `state.media` and `state.queue` hold the items this facade was given rather
 * than copies of them.
 *
 * Two differences come from the thread between the page and the player:
 *
 * - A setter, such as [setSpeed], returns at once and is checked by the player in the worker, so
 *   the rule is written once. A value the player refuses does not throw at the call, as it does on
 *   `KitePlayer`: it arrives on [events] as [PlaybackWarning.CommandRefused], naming the setter.
 *   That warning is not in [warningHistory], which is the worker player's own.
 * - [diagnosticsDump], [supportBundle] and [warningHistory] ask the worker, so they suspend.
 *
 * ### What does not cross
 *
 * - `subtitleCues`: the worker draws the subtitles on the canvas itself. `subtitleLines`,
 *   `readSubtitleLines` and `exportSubtitles`: the lines of a track stay in the worker. `addSubtitleTrack`: the worker plays
 *   files, and has no lines from the page. `setSubtitleLineFilter`: a function of the page does not
 *   cross into the worker.
 * - `position()` and `audioClock()`: read [progress] instead. `transportMark` and `awaitClose`.
 * - `timeOfDayAt`, `positionAtTimeOfDay`, `seekToTimeOfDay` and `timeOfDayClock`: read the time
 *   of day of the position, and the first and last moments the stream dates, from [progress].
 * - `inspect`, `fingerprint`, `findSubtitles`, `scanAudio`, `captureFrame`, `captureView`, `framePosition`, `seekToFrame`, `seekToTimecode`, `thumbnailAt`, `chapterPicture`, `chapterPictureAt`,
 *   `measureLoudness`, `measuredStartQuality`, `readPlaylistEntries`, `readPlaylistContents`, `loadSessionData`, and recording
 *   with `recordStream`, `startRecording` and `stopRecording`.
 * - `pictureShown` and `pictureColors`, and the events of the ads and of the stream: `interstitial`, `skipInterstitial` and
 *   `timedEvents`.
 * - The output is the worker's own: `audioOutputDevices`, `setAudioOutputDevice`, `volumeCeiling` and `releaseMemory`.
 * - `requestSeekBy` and the old `seekLater`: call [requestSeek].
 * - Attaching or detaching a renderer, an audio tap or an effect: `attachRenderer`, `attachRendererAndAwait`, `detachRenderer`,
 *   `attachAudioTap`, `detachAudioTap`, `attachAudioEffect` and `detachAudioEffect`. `setExternalClock` too.
 * - An item, or an external subtitle or a thumbnail file, with its own reader: it is refused with
 *   [PlaybackError.ConfigurationInvalid]. Give it an address instead.
 * - The parts of a `PlayerConfig` that hold code: its backends, its reader resolver, its segment
 *   store, its network status and its resampler. [WorkerOptions.config] carries every other
 *   setting, and starting refuses a config that sets one of these.
 * - `reconfigure`: the worker keeps the [WorkerOptions.config] it started with.
 * - `setControlsInset` and `redrawPicture`: the canvas is the worker's, and it lays out and redraws
 *   its own picture.
 * - `losslessEvents`: [events] is the one flow, and it counts what a slow collector drops in
 *   [PlaybackStats.droppedEvents].
 * - `keyframeChoice`, `maxBitrate` and `maxVideoHeight` as values to read: set them with
 *   [setKeyframeChoice] and [setVariantLimits].
 *
 * The page's own `KitePlayer` is unchanged and stays the web default.
 */
public class KitePlayerWorker private constructor(
    private val worker: JsAny,
    private val audio: WebWorkletAudio?,
    private val canvas: JsAny?,
    private val keepDisplayAwake: Boolean,
) : AutoCloseable {

    /** True while this page holds its screen awake for the worker's picture (#238). */
    private var holdingDisplay = false

    /** Holds the page's screen awake while the worker draws a playing picture on its canvas (#238). */
    private fun holdDisplay(snapshot: PlayerSnapshot?) {
        val wanted = keepDisplayAwake && canvas != null && dead == null && !closed &&
            snapshot != null && snapshot.status == PlaybackStatus.Playing && snapshot.videoSize != null
        if (wanted == holdingDisplay) return
        holdingDisplay = wanted
        WebDisplayAwake.setHeld(wanted)
    }

    private val stateFlow = MutableStateFlow(PlayerSnapshot())
    private val progressFlow = MutableStateFlow(Progress())
    private val statsFlow = MutableStateFlow(PlaybackStats())
    private val eventFlow = CountedEvents()

    /** The worker's stats as it last sent them, before this page's dropped events join them. */
    private var workerStats = PlaybackStats()

    private val coverFlow = MutableStateFlow<CoverArt?>(null)

    /** The current item's own cover picture, as `KitePlayer.coverArt` has it. `attachMediaSession` shows it. */
    public val coverArt: StateFlow<CoverArt?> = coverFlow.asStateFlow()

    /** The player's state, as the worker last sent it. Position is not in it; see [progress]. */
    public val state: StateFlow<PlayerSnapshot> = stateFlow.asStateFlow()

    /** The position and how far ahead the worker has read, as the worker last sent them. */
    public val progress: StateFlow<Progress> = progressFlow.asStateFlow()

    /**
     * Diagnostics, as the worker last sent them, once a second by default. [PlaybackStats.droppedEvents]
     * also counts the events this page dropped because a collector of [events] fell behind (#903).
     */
    public val stats: StateFlow<PlaybackStats> = statsFlow.asStateFlow()

    /**
     * What happened in the player. A worker that dies sends [PlayerEvent.Failed] from here, and a
     * setter the player refused sends [PlaybackWarning.CommandRefused].
     */
    public val events: SharedFlow<PlayerEvent> = eventFlow.events

    private val pending = HashMap<Int, CompletableDeferred<Answer?>>()
    private var nextId = 1
    private var closeId: Int? = null
    private var dead: PlaybackError? = null
    private val closed: Boolean get() = closeId != null

    /**
     * Each item as it crossed to the worker, mapped to the caller's own. The worker's snapshot and
     * its [PlayerEvent.Opened] are mapped back through this, so the page reads the objects it gave,
     * relative addresses and all. An item the worker changed, or one this map has forgotten, reads
     * as it crossed.
     *
     * Bounded by what the worker still holds (#687): each state keeps only the items it shows and
     * those a command has sent that no state has shown yet, a refused add takes its own back, and
     * the end of the player clears it. It once kept every item a long radio page had ever queued.
     */
    private val sentItems = HashMap<MediaItem, MediaItem>()

    /** Items sent by a command that no state has shown yet, which a state must not forget. */
    private val awaitingState = HashSet<MediaItem>()

    /** The items the newest state holds, as they crossed. */
    private var shown: Set<MediaItem> = emptySet()

    /** How many items [sentItems] maps, for a test. */
    internal val retainedItemCount: Int get() = sentItems.size

    /** Set by [start] until the worker has answered the first message. */
    private var started: CompletableDeferred<Unit>? = null

    /**
     * Opens [media] and returns once the first frame is ready and the player is paused on it.
     *
     * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] for an item with a reader
     *         of its own, which cannot cross to the worker, or with the error the open failed with.
     */
    public suspend fun open(media: MediaItem) {
        sending(listOf(media), replaces = true) { (crossing) -> call(Command.Open(crossing)) }
    }

    /** Opens [items] as the queue, starting at [startIndex], as `KitePlayer.openQueue` does. */
    public suspend fun openQueue(items: List<MediaItem>, startIndex: Int = 0) {
        sending(items, replaces = true) { crossing -> call(Command.OpenQueue(crossing, startIndex)) }
    }

    /**
     * Starts or resumes playback. Call it from a user gesture's own handler: the browser starts the
     * page's audio device only there, and this starts it before it tells the worker.
     */
    public fun play() {
        checkOpen()
        audio?.resume()
        send(Control.Play)
    }

    /** Pauses playback. */
    public fun pause() {
        pause(PauseReason.App)
    }

    /** Pauses and says why. See [KitePlayer.pause]. */
    public fun pause(reason: PauseReason) {
        send(Control.Pause(reason))
    }

    /** Seeks to [to] and returns once the worker has landed there, as `KitePlayer.seek` does. */
    public suspend fun seek(to: Duration, mode: SeekMode = SeekMode.Precise) {
        call(Command.Seek(to, mode))
    }

    /** Asks for a seek and returns at once, for a seek bar being dragged. */
    public fun requestSeek(to: Duration, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        send(Control.RequestSeek(to, mode))
    }

    /** Stops playback and closes what was open. The player stays usable. */
    public suspend fun stop() {
        call(Command.Stop)
    }

    /** Opens the next queue item, keeping the play or pause intent. */
    public suspend fun next() {
        call(Command.Next)
    }

    /** Opens the previous queue item, keeping the play or pause intent. */
    public suspend fun previous() {
        call(Command.Previous)
    }

    /** What a previous button does, as `KitePlayer.previousOrRestart` says it. */
    public suspend fun previousOrRestart() {
        val snapshot = state.value
        when (previousPress(position(), snapshot.seekable, snapshot.hasPrevious, isLive = progress.value.liveWindow != null)) {
            PreviousPress.Restart -> seek(Duration.ZERO)
            PreviousPress.GoBack -> previous()
            PreviousPress.Nothing -> Unit
        }
    }

    /** Inserts [items] at [index], or at the end when [index] is null. */
    public suspend fun addToQueue(items: List<MediaItem>, index: Int? = null) {
        sending(items) { crossing -> call(Command.AddToQueue(crossing, index)) }
    }

    /**
     * Runs [send] with [items] as they cross, and remembers each as the caller's own. A command
     * that fails takes its entries back, so the items the worker still plays keep theirs (#1321).
     */
    private suspend fun sending(items: List<MediaItem>, replaces: Boolean = false, send: suspend (List<MediaItem>) -> Unit) {
        val crossing = items.map(::crossing)
        // By what each becomes in the worker: an item loses there what cannot cross, and the
        // worker's states name what is left (#1321).
        val keys = crossing.map(::asItCrosses)
        val before = keys.associateWith { sentItems[it] }
        keys.forEachIndexed { i, key -> sentItems[key] = items[i] }
        val added = keys.filter { it !in shown }
        awaitingState += added
        try {
            send(crossing)
            // Items of an earlier command that this one put away may never show.
            if (replaces) awaitingState.retainAll(keys.toSet())
        } catch (refused: Throwable) {
            awaitingState -= added.toSet()
            for ((key, earlier) in before) {
                // An item that failed to play is still in the state, as the caller's own.
                if (earlier != null) sentItems[key] = earlier else if (key !in shown) sentItems.remove(key)
            }
            throw refused
        }
    }

    /** Inserts one item. See the list overload. */
    public suspend fun addToQueue(item: MediaItem, index: Int? = null) {
        addToQueue(listOf(item), index)
    }

    /** Removes the queue item at [index]. */
    public suspend fun removeFromQueue(index: Int) {
        call(Command.RemoveFromQueue(index))
    }

    /** Moves the queue item at [from] so that it sits at [to]. */
    public suspend fun moveInQueue(from: Int, to: Int) {
        call(Command.MoveInQueue(from, to))
    }

    /** Plays the queue in [order], the positions of its items, each one once. See [KitePlayer.setQueueOrder]. */
    public suspend fun setQueueOrder(order: List<Int>) {
        call(Command.SetQueueOrder(order))
    }

    /** Removes every queue item except the one playing. */
    public suspend fun clearQueue() {
        call(Command.ClearQueue)
    }

    /** Steps a paused player by exactly one decoded frame. */
    public suspend fun stepFrame(direction: StepDirection = StepDirection.Forward) {
        call(Command.StepFrame(direction))
    }

    /**
     * The chapter whose span holds [position], or null: at or after its start and before its end,
     * and the last such chapter when spans overlap, the rule `KitePlayer.chapterAt` follows.
     */
    public fun chapterAt(position: Duration): Chapter? =
        state.value.chapters.lastOrNull { chapter -> chapter.start <= position && chapter.end.let { it == null || position < it } }

    /** Goes back to the live edge of a live stream's window (#677). */
    public suspend fun seekToLiveEdge() {
        call(Command.SeekToLiveEdge)
    }

    /** Seeks to the start of chapter [index]. */
    public suspend fun seekToChapter(index: Int) {
        call(Command.SeekToChapter(index))
    }

    /** Seeks to the start of the next chapter. The worker reads the position, so it is exact. */
    public suspend fun nextChapter() {
        call(Command.NextChapter)
    }

    /** Seeks to the start of this chapter, or the one before within its first three seconds. */
    public suspend fun previousChapter() {
        call(Command.PreviousChapter)
    }

    /** Selects a track, or deselects the kind with a null [track], and says what happened. */
    public suspend fun selectTrack(kind: TrackKind, track: TrackId?): TrackChange =
        ask<Answer.Change>(Command.SelectTrack(kind, track)).change

    /** Shows a second subtitle track at the top of the picture, or clears it with null. */
    public suspend fun selectSecondarySubtitle(track: TrackId?): TrackChange =
        ask<Answer.Change>(Command.SelectSecondarySubtitle(track)).change

    /** Shows the camera [index] of the tracks' angles. */
    public suspend fun selectAngle(index: Int) {
        call(Command.SelectAngle(index))
    }

    /** Plays the variant at [index] of the tracks' variants, or lets the player choose with null. */
    public suspend fun selectVariant(index: Int?) {
        call(Command.SelectVariant(index))
    }

    /** Plays the channel numbered [number] of the tracks' programmes, or lets the player choose with null. */
    public suspend fun selectProgram(number: Int?) {
        call(Command.SelectProgram(number))
    }

    /** Plays edition [index] of the snapshot's editions, such as another cut of a film (#501). */
    public suspend fun selectEdition(index: Int) {
        call(Command.SelectEdition(index))
    }

    /**
     * Loads a subtitle file, selects it, and returns its id once it is showing. [source] needs an
     * address: one with its own reader is refused with [PlaybackError.ConfigurationInvalid].
     */
    public suspend fun addExternalSubtitle(source: SubtitleSource): TrackId {
        crossingRefusal(source)?.let { throw it }
        return ask<Answer.Track>(Command.AddExternalSubtitle(source.copy(uri = pageAddress(source.uri)))).id
    }

    /**
     * Opens an audio file to play beside the media, selects its first track, and returns its id once
     * it plays, as `KitePlayer.addExternalAudio` does. [source] needs an address: one with its own
     * reader is refused with [PlaybackError.ConfigurationInvalid].
     */
    public suspend fun addExternalAudio(source: AudioSource): TrackId {
        crossingRefusal(source)?.let { throw it }
        return ask<Answer.Track>(Command.AddExternalAudio(source.copy(uri = pageAddress(source.uri)))).id
    }

    /**
     * Reads an external subtitle track's file again in [encoding], or decided from its bytes for
     * null, as `KitePlayer.reloadExternalSubtitle` does, and returns once the new reading shows.
     */
    public suspend fun reloadExternalSubtitle(track: TrackId, encoding: String? = null) {
        call(Command.ReloadExternalSubtitle(track, encoding))
    }

    /** The worker player's diagnostics dump. */
    public suspend fun diagnosticsDump(): String = ask<Answer.Text>(Command.DiagnosticsDump).text

    /** The worker player's support bundle. */
    public suspend fun supportBundle(): String = ask<Answer.Text>(Command.SupportBundle).text

    /** The worker player's last warnings, oldest first. */
    public suspend fun warningHistory(): List<TimedWarning> = ask<Answer.Warnings>(Command.WarningHistory).warnings

    /** How the item that plays now goes so far, as `KitePlayer.playbackSummary` (#1539). It asks the worker, so it suspends. */
    public suspend fun playbackSummary(): PlaybackSummary? = ask<Answer.Summary>(Command.Summary).summary

    /**
     * Where the worker player is, as `KitePlayer.memento` gives it (#902). It asks the worker, so
     * it suspends. The settings cross as the text of [PlayerMemento.asProperties], and the queue
     * as the items this page gave.
     */
    public suspend fun memento(): PlayerMemento {
        val answer = ask<Answer.Memento>(Command.Memento)
        return PlayerMemento.fromProperties(answer.properties).copy(queue = answer.items.map(::own))
    }

    /**
     * Takes the worker player back to [memento], as `KitePlayer.restore` does (#902). The settings
     * cross as the text of [PlayerMemento.asProperties], and the queue as items, so an item keeps
     * its external subtitles.
     *
     * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] when an item of the
     *         queue has a reader of its own, which cannot cross to the worker, or with the error
     *         the open failed with.
     * @throws IllegalArgumentException when the worker player refuses the memento, as `KitePlayer`
     *         does.
     */
    public suspend fun restore(memento: PlayerMemento) {
        sending(memento.queue, replaces = true) { crossing ->
            call(Command.Restore(memento.asProperties(includeSecrets = true), crossing))
        }
        volumeWanted = memento.volume
        mutedWanted = memento.muted
        tellAudible()
    }

    /**
     * The items the playlist at [uri] names, read in the worker, as `KitePlayer.readPlaylist` reads
     * them (#907). A page without an async codec module of its own reads a network playlist this way.
     * A relative [uri] is read against the page.
     */
    public suspend fun readPlaylist(uri: String, headers: Map<String, String> = emptyMap()): List<MediaItem> =
        ask<Answer.Items>(Command.ReadPlaylist(pageAddress(uri), headers)).items

    /** Opens the playlist at [uri] as a queue from [startIndex], as `KitePlayer.openPlaylist` does. */
    public suspend fun openPlaylist(uri: String, startIndex: Int = 0, headers: Map<String, String> = emptyMap()) {
        openQueue(readPlaylist(uri, headers), startIndex)
    }

    /**
     * Seeks to the start of the subtitle line [offset] lines from the one showing, as
     * `KitePlayer.seekToSubtitleLine` does, and returns where it went.
     */
    public suspend fun seekToSubtitleLine(offset: Int = 0): Duration =
        ask<Answer.Time>(Command.SeekToSubtitleLine(offset)).value

    /** Moves the subtitle delay to line up [offset] lines, as `KitePlayer.stepSubtitleDelay` does, and returns the new delay. */
    public suspend fun stepSubtitleDelay(offset: Int): Duration = ask<Answer.Time>(Command.StepSubtitleDelay(offset)).value

    /** Names the item for the system's media controls, as `KitePlayer.setItemDetails` does. */
    public suspend fun setItemDetails(title: String?, artist: String?, album: String?) {
        call(Command.SetItemDetails(title, artist, album))
    }

    /**
     * Changes the picture of the item that plays, as `KitePlayer.setItemCover` does. Give an address:
     * a [cover] with a reader of its own cannot cross to the worker.
     */
    public suspend fun setItemCover(cover: CoverSource?) {
        cover?.let(::crossingRefusal)?.let { throw it }
        call(Command.SetItemCover(cover?.let { it.copy(uri = pageAddress(it.uri)) }))
    }

    /** Gives the item that plays a list of chapters, as `KitePlayer.setItemChapters` does. */
    public suspend fun setItemChapters(chapters: List<Chapter>, keepsFileChapters: Boolean = false) {
        call(Command.SetItemChapters(chapters, keepsFileChapters))
    }

    /** Sets the playback rate. */
    public fun setSpeed(value: Double): Unit = send(Control.SetSpeed(value))

    /** Chooses whether [setSpeed] keeps pitch. */
    public fun setPreservePitch(value: Boolean): Unit = send(Control.SetPreservePitch(value))

    /** Chooses which keyframe a [SeekMode.Keyframe] seek lands on; see [KitePlayer.setKeyframeChoice]. */
    public fun setKeyframeChoice(choice: KeyframeChoice): Unit = send(Control.SetKeyframeChoice(choice))

    /** Sets the volume. */
    public fun setVolume(value: Float) {
        volumeWanted = value
        tellAudible()
        send(Control.SetVolume(value))
    }

    /** Moves the volume to [value] over the time [over]; see [KitePlayer.setVolume]. */
    public fun setVolume(value: Float, over: Duration) {
        volumeWanted = value
        tellAudible()
        send(Control.SetVolume(value, over))
    }

    private var volumeWanted = 1f
    private var mutedWanted = false

    /** Tells the page's audio session whether this player has sound (#1096). */
    private fun tellAudible() {
        audio?.tellSound(audible = !mutedWanted && volumeWanted > 0f)
    }

    /** Lowers the sound by [level] without touching the volume. */
    public fun setDuckLevel(level: Float): Unit = send(Control.SetDuckLevel(level))

    /** Sets the stereo balance. */
    public fun setBalance(value: Float): Unit = send(Control.SetBalance(value))

    /** Sets what the two front speakers play (#462). */
    public fun setStereoMode(mode: StereoMode): Unit = send(Control.SetStereoMode(mode))

    /** Turns the night mode on or off (#442). */
    public fun setNightMode(on: Boolean): Unit = send(Control.SetNightMode(on))

    /** Raises or lowers the dialogue in a downmix, in decibels (#442). */
    public fun setDialogueLevel(db: Float): Unit = send(Control.SetDialogueLevel(db))

    /** See `KitePlayer.setReplayGain`. */
    public fun setReplayGain(mode: ReplayGainMode, preampDb: Float = 0f, fallbackDb: Float = 0f): Unit =
        send(Control.SetReplayGain(mode, preampDb, fallbackDb))

    /** See `KitePlayer.setBinauralDownmix`. */
    public fun setBinauralDownmix(enabled: Boolean): Unit = send(Control.SetBinauralDownmix(enabled))

    /** See `KitePlayer.setLoudnessTarget`. A page measures nothing ahead, so an item with no known loudness is levelled as it plays. */
    public fun setLoudnessTarget(lufs: Float?) {
        require(lufs == null || lufs in -60f..0f) { "the loudness target must be within -60..0 LUFS, was $lufs" }
        send(Control.SetLoudnessTarget(lufs))
    }

    /** See `KitePlayer.setVocalRemoval`. */
    public fun setVocalRemoval(strength: Float) {
        require(strength in 0f..1f) { "the strength of the vocal removal must be within 0..1, was $strength" }
        send(Control.SetVocalRemoval(strength))
    }

    /** See `KitePlayer.setCrossfeed`. A browser does not say what plays the sound. */
    public fun setCrossfeed(strength: Float, onlyOnHeadphones: Boolean = false) {
        require(strength in 0f..1f) { "the strength of the crossfeed must be within 0..1, was $strength" }
        send(Control.SetCrossfeed(strength, onlyOnHeadphones))
    }

    /** See `KitePlayer.setAudioPurpose`. A browser ignores it. */
    public fun setAudioPurpose(purpose: AudioPurpose): Unit = send(Control.SetAudioPurpose(purpose))

    /** See `KitePlayer.setOutputMode`. */
    public fun setOutputMode(mode: AudioOutputMode, passthrough: PassthroughConfig = PassthroughConfig.Everything): Unit =
        send(Control.SetOutputMode(mode, passthrough))

    /** Moves the pitch by semitones without changing the speed (#465). */
    public fun setPitch(semitones: Double): Unit = send(Control.SetPitch(semitones))

    /** Shortens the silent stretches of a podcast or an audiobook (#429). */
    public fun setSkipSilence(on: Boolean): Unit = send(Control.SetSkipSilence(on))

    /** Silences the sound without losing the volume. */
    public fun setMuted(value: Boolean) {
        mutedWanted = value
        tellAudible()
        send(Control.SetMuted(value))
    }

    /** Parks or resumes video decoding in place. */
    public fun setVideoEnabled(enabled: Boolean): Unit = send(Control.SetVideoEnabled(enabled))

    /** Sets what happens at the end of the media. */
    public fun setLoop(mode: LoopMode): Unit = send(Control.SetLoop(mode))

    /** Repeats the item as often as [rounds] says. [mode] must be [LoopMode.One]. See [KitePlayer.setLoop]. */
    public fun setLoop(mode: LoopMode, rounds: LoopRounds) {
        require(mode == LoopMode.One) { "rounds need LoopMode.One, which repeats the item, was $mode" }
        send(Control.SetLoop(mode, rounds))
    }

    /** Replaces the choice of tracks that the next items play. See [KitePlayer.setKeptTracks]. */
    public fun setKeptTracks(tracks: KeptTracks?): Unit = send(Control.SetKeptTracks(tracks))

    /** Says that the viewer did something. See [KitePlayer.reportViewerAct]. */
    public fun reportViewerAct(): Unit = send(Control.ReportViewerAct)

    /** Stops the queue at the end of each item until [play]. See [KitePlayer.setPauseAtItemEnd]. */
    public fun setPauseAtItemEnd(on: Boolean): Unit = send(Control.SetPauseAtItemEnd(on))

    /** Plays the queue in a shuffled order, or in the order it was given. */
    public fun setShuffle(enabled: Boolean, seed: Long? = null): Unit = send(Control.SetShuffle(enabled, seed))

    /** Arms or clears the A-B loop. */
    public fun setAbLoop(a: Duration?, b: Duration? = null): Unit = send(Control.SetAbLoop(a, b))

    /** An A-B loop that plays as often as [rounds] says. See [KitePlayer.setAbLoop]. */
    public fun setAbLoop(a: Duration, b: Duration?, rounds: LoopRounds): Unit = send(Control.SetAbLoop(a, b, rounds))

    /** Sets how the picture occupies the canvas. */
    public fun setVideoScale(mode: VideoScale): Unit = send(Control.SetVideoScale(mode))

    /** Sets the live picture controls. */
    public fun setVideoAdjustments(value: VideoAdjustments): Unit = send(Control.SetVideoAdjustments(value))

    /** Sets how much work the renderer spends on the picture. */
    public fun setRenderQuality(value: RenderQuality): Unit = send(Control.SetRenderQuality(value))

    /** Sets the framing controls. */
    public fun setVideoTransform(value: VideoTransform): Unit = send(Control.SetVideoTransform(value))

    /** Cuts the black bars that are part of a film's picture. See `KitePlayer.setCutsBlackBars`. */
    public fun setCutsBlackBars(on: Boolean): Unit = send(Control.SetCutsBlackBars(on))

    /** Cuts edges that the page names from every picture. See `KitePlayer.setPictureCrop`. */
    public fun setPictureCrop(crop: PictureCrop?) {
        require(crop == null || (crop.top >= 0 && crop.bottom >= 0 && crop.left >= 0 && crop.right >= 0)) {
            "the counts of a crop must not be negative, was $crop"
        }
        send(Control.SetPictureCrop(crop))
    }

    /**
     * Turns the view into a 360 degree video. See `KitePlayer.setSphericalView`. The worker's
     * canvas draws only flat pictures, so it changes nothing drawn, and a 360 degree video warns
     * [PlaybackWarning.ProjectionUnavailable].
     */
    public fun setSphericalView(view: SphericalView): Unit = send(Control.SetSphericalView(view))

    /**
     * Chooses what the player shows of a stereo 3D video. See `KitePlayer.setStereo3dMode`. The
     * worker's canvas draws no anaglyph, so [Stereo3dMode.Anaglyph] shows the primary eye and warns
     * [PlaybackWarning.Stereo3dModeUnavailable].
     */
    public fun setStereo3dMode(mode: Stereo3dMode): Unit = send(Control.SetStereo3dMode(mode))

    /** Sets how HDR video reaches the screen. */
    public fun setHdrPolicy(value: HdrPolicy): Unit = send(Control.SetHdrPolicy(value))

    /**
     * Limits the variant the player chooses from an adaptive stream, for this item and every later
     * one, or lifts a limit with null. See `KitePlayer.setVariantLimits`.
     */
    public fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) {
        require(maxBitrate == null || maxBitrate > 0) { "maxBitrate must be positive, was $maxBitrate" }
        require(maxVideoHeight == null || maxVideoHeight > 0) { "maxVideoHeight must be positive, was $maxVideoHeight" }
        send(Control.SetVariantLimits(maxBitrate, maxVideoHeight))
    }

    /** See `KitePlayer.setFlashGuard`. The worker's canvas has no guard yet, so it changes nothing drawn. */
    public fun setFlashGuard(mode: FlashGuard): Unit = send(Control.SetFlashGuard(mode))

    /** Shifts subtitle timing. Positive shows cues later. */
    public fun setSubtitleDelay(value: Duration): Unit = send(Control.SetSubtitleDelay(value))

    /** Multiplies the times of the subtitle lines, as `KitePlayer.setSubtitleStretch` does. */
    public fun setSubtitleStretch(value: Double): Unit = send(Control.SetSubtitleStretch(value, secondary = false))

    /** [setSubtitleStretch] for the second subtitle track. */
    public fun setSecondarySubtitleStretch(value: Double): Unit = send(Control.SetSubtitleStretch(value, secondary = true))

    /** Scales subtitle text over the authored size. */
    public fun setSubtitleScale(value: Float): Unit = send(Control.SetSubtitleScale(value))

    /** Overrides the authored subtitle style, or clears the override with null. */
    public fun setSubtitleStyle(override: SubtitleStyleOverride?): Unit = send(Control.SetSubtitleStyle(override))

    /** Moves the subtitles up the screen. */
    public fun setSubtitlePosition(value: Float): Unit = send(Control.SetSubtitlePosition(value))

    /** Draws only the forced pictures of a Blu-ray or DVD subtitle track, or every picture again. */
    public fun setForcedPicturesOnly(value: Boolean): Unit = send(Control.SetForcedPicturesOnly(value))

    /** Keeps subtitles inside the safe area of the output. */
    public fun setSubtitleSafeArea(value: SubtitleSafeArea): Unit = send(Control.SetSubtitleSafeArea(value))

    /** Delays the sound against the picture. */
    public fun setAudioDelay(value: Duration): Unit = send(Control.SetAudioDelay(value))

    /** Keeps a sound delay for each output. A browser does not name its output, so all of them share the one under the empty id. */
    public fun setAudioDelays(delays: Map<String, Duration>?): Unit = send(Control.SetAudioDelays(delays))

    /** Stops playback later, fading the sound down first. Null cancels an armed timer. */
    public fun setSleepTimer(timer: SleepTimer?, fade: Duration = KitePlayer.DEFAULT_SLEEP_FADE): Unit =
        send(Control.SetSleepTimer(timer, fade))

    /** Sets the ten-band equaliser. */
    public fun setEqualizer(settings: EqualizerSettings): Unit = send(Control.SetEqualizer(settings))

    /** Says how far the viewer has seen an item. See [KitePlayer.setFurthestPosition]. */
    public fun setFurthestPosition(position: Duration, queueIndex: Int? = null): Unit =
        send(Control.SetFurthestPosition(position, queueIndex))

    /** Sets the positions to announce with [PlayerEvent.MarkerReached]. */
    public fun setMarkers(markers: List<Marker>): Unit = send(Control.SetMarkers(markers))

    /**
     * Picture in picture for the canvas this player draws on, or null when it was started without
     * one or this browser has neither feature `KitePlayerPictureInPicture` uses. The canvas belongs
     * to the worker, and both features still carry its frames: the document window takes the page's
     * canvas element, and the video element's window plays a live capture of it. Its play and pause
     * buttons play and pause this player. Call `start` from the viewer's click, as there.
     */
    public fun pictureInPictureOrNull(): KitePlayerPictureInPicture? {
        checkOpen()
        val canvas = canvas ?: return null
        return KitePlayerPictureInPicture.createOrNull(
            canvas = canvas,
            // The window may outlive the player, and a closed player refuses every call.
            setViewport = { width, height, scale -> if (!closed) setViewport(width, height, scale) },
            play = { if (!closed) play() },
            pause = { if (!closed) pause() },
            playRequested = state.map { it.playRequested },
            seeks = events.filterIsInstance<PlayerEvent.SeekCompleted>(),
        )
    }

    /**
     * Sizes the canvas's drawing buffer to [width] by [height] CSS pixels at [scale] device pixels
     * each, as `VideoRenderer.setViewport` does. The canvas belongs to the worker, so the page sets
     * its size through here rather than on the element.
     */
    public fun setViewport(width: Int, height: Int, scale: Float) {
        send(Control.SetViewport(width, height, scale))
    }

    private var positionBase = Duration.ZERO
    private var positionSince = TimeSource.Monotonic.markNow()

    /** The position now, counted on from the last report while the player plays (#1337). */
    internal fun position(): Duration {
        val snapshot = stateFlow.value
        if (snapshot.status != PlaybackStatus.Playing) return positionBase
        val now = positionBase + positionSince.elapsedNow() * snapshot.speed
        return snapshot.duration?.let { minOf(now, it) } ?: now
    }

    /** Asks for a seek by [by] from [position], so presses that come faster than the reports add up. */
    internal fun requestSeekBy(by: Duration) {
        var to = (position() + by).coerceAtLeast(Duration.ZERO)
        stateFlow.value.duration?.let { to = minOf(to, it) }
        requestSeek(to)
        positionBase = to
        positionSince = TimeSource.Monotonic.markNow()
    }

    private val closeAsked = CompletableDeferred<Unit>()

    /** Returns once [close] is called. */
    internal suspend fun awaitClose(): Unit = closeAsked.await()

    /**
     * Asks the worker to close the player and end, and returns at once. The worker ends when the
     * player has closed. [closeAndAwait] waits for that.
     *
     * A worker that is inside a read does not see the request until the read returns, and a live
     * stream that stopped growing never returns it (#568). The page ends a worker that has not
     * answered within three seconds, and every command still waiting on it fails.
     */
    override fun close() {
        if (closed) return
        val id = nextId++
        closeId = id
        closeAsked.complete(Unit)
        if (dead != null) {
            finish()
            return
        }
        pending[id] = CompletableDeferred()
        post(PageMessage.Close(id))
        afterMillis(CLOSE_GRACE_MILLIS) { endUnanswered(id) }
    }

    /** Ends a worker that did not answer the close [id]. */
    private fun endUnanswered(id: Int) {
        val closing = pending.remove(id) ?: return
        val error = PlaybackError.Internal("the player closed while its worker did not answer")
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(PlaybackException(error)) }
        finish()
        closing.complete(null)
    }

    /** [close], returning once the worker has closed the player and ended. */
    public suspend fun closeAndAwait() {
        close()
        closeId?.let { pending[it] }?.await()
    }

    private fun checkOpen() {
        check(!closed) { "the player is closed" }
    }

    /** [media] as it crosses: with its addresses made whole here, where they mean what the page meant. */
    private fun crossing(media: MediaItem): MediaItem {
        crossingRefusal(media)?.let { throw it }
        return media.copy(
            uri = pageAddress(media.uri),
            externalSubtitles = media.externalSubtitles.map { it.copy(uri = pageAddress(it.uri)) },
            externalAudio = media.externalAudio.map { it.copy(uri = pageAddress(it.uri)) },
            // A relative address has no scheme in the worker, so its reader never opens it (#894).
            thumbnails = media.thumbnails?.let { it.copy(uri = pageAddress(it.uri)) },
            cover = media.cover?.let { it.copy(uri = pageAddress(it.uri)) },
            parts = media.parts.map { it.copy(uri = pageAddress(it.uri)) },
            linkedFiles = media.linkedFiles.map { it.copy(uri = pageAddress(it.uri)) },
            interstitials = media.interstitials.map { asked -> asked.copy(assets = asked.assets.map(::crossing)) },
        )
    }

    private fun own(item: MediaItem): MediaItem = sentItems[item] ?: item

    /** Sends [command] with a fresh id, and waits for its one reply. */
    private suspend fun call(command: Command): Answer? {
        checkOpen()
        dead?.let { throw PlaybackException(it) }
        val id = nextId++
        val reply = CompletableDeferred<Answer?>()
        pending[id] = reply
        post(PageMessage.Call(id, command))
        try {
            return reply.await()
        } catch (cancelled: CancellationException) {
            // The caller left before the reply, so the worker stops the call too (#893). A reply
            // that already arrived took the entry, and then there is nothing left to cancel.
            if (pending.remove(id) != null) post(PageMessage.Cancel(id))
            throw cancelled
        } finally {
            pending.remove(id)
        }
    }

    /** [call], for a command whose reply carries an answer of the kind [A]. */
    private suspend inline fun <reified A : Answer> ask(command: Command): A =
        call(command) as? A ?: throw PlaybackException(
            PlaybackError.Internal("the worker answered ${command.member} without what it returns"),
        )

    private fun send(control: Control) {
        checkOpen()
        post(PageMessage.Send(control))
    }

    private fun post(message: PageMessage) {
        if (dead == null) workerPostTo(worker, message.encode())
    }

    /**
     * The output latency the worker was last given. The page reads the figure afresh on each
     * message from the worker, which come several times a second while it plays, and sends it when
     * it moved, as when the sound moves to Bluetooth headphones: the worker used to keep the one it
     * was given at the start for good, and the picture ran ahead of the sound by the difference (#901).
     */
    internal var sentLatency: Double? = null

    private fun sendLatencyWhenMoved() {
        val now = audio?.outputLatencySeconds
        val last = sentLatency
        val moved = if (now == null || last == null) (now == null) != (last == null) else kotlin.math.abs(now - last) >= LATENCY_STEP_SECONDS
        if (!moved || closed || dead != null) return
        sentLatency = now
        post(PageMessage.Send(Control.SetOutputLatency(now)))
    }

    internal fun receive(data: JsAny?) {
        if (audio != null) sendLatencyWhenMoved()
        when (val message = decodeWorkerMessage(data) ?: return) {
            is WorkerMessage.Hello -> Unit
            WorkerMessage.Ready -> started?.complete(Unit)
            is WorkerMessage.InitFailed ->
                started?.completeExceptionally(PlaybackException(PlaybackError.Internal(message.message)))
            is WorkerMessage.Reply -> {
                val reply = pending.remove(message.id) ?: return
                val failure = message.failure
                if (failure == null) reply.complete(message.answer) else reply.completeExceptionally(failure.toException())
                if (message.id == closeId) finish()
            }
            is WorkerMessage.State -> {
                stateFlow.value = message.snapshot.let { snapshot ->
                    snapshot.copy(media = snapshot.media?.let(::own), queue = snapshot.queue.map(::own))
                }
                forgetWhatTheWorkerLetGo(message.snapshot)
                holdDisplay(message.snapshot)
            }
            is WorkerMessage.Progressed -> {
                positionBase = message.progress.position
                positionSince = TimeSource.Monotonic.markNow()
                progressFlow.value = message.progress
            }
            is WorkerMessage.Cover -> coverFlow.value = message.cover
            is WorkerMessage.Stats -> {
                workerStats = message.stats
                statsFlow.value = eventFlow.withDrops(message.stats)
            }
            is WorkerMessage.Event -> emit(
                when (val event = message.event) {
                    is PlayerEvent.Opened -> event.copy(media = own(event.media))
                    else -> event
                },
            )
            is WorkerMessage.Audio -> {
                audio?.tellSound(playing = message.resume)
                if (message.resume) audio?.resume() else audio?.suspend()
            }
        }
    }

    /** Hands [event] to the collectors, and shows a drop in [stats] at once rather than at the next tick. */
    private fun emit(event: PlayerEvent) {
        if (!eventFlow.emit(event)) statsFlow.value = eventFlow.withDrops(workerStats)
    }

    /**
     * The worker died, or its script could not load. Every command waiting on it fails, and the
     * player reports [PlaybackStatus.Failed], rather than a player that stops answering. A close
     * that was waiting is done instead: the player it asked to close is gone.
     */
    private fun died(detail: String) {
        if (dead != null) return
        val error = PlaybackError.Internal("the player's worker stopped: $detail")
        dead = error
        holdDisplay(null)
        started?.completeExceptionally(PlaybackException(error))
        val closing = closeId?.let { pending.remove(it) }
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(PlaybackException(error)) }
        if (closed) {
            finish()
            closing?.complete(null)
            return
        }
        stateFlow.update { it.copy(status = PlaybackStatus.Failed, error = error) }
        emit(PlayerEvent.Failed(error))
        workerTerminate(worker)
        // A dead worker cannot come back through this player, so its page side goes with it, rather
        // than leaving the worklet running until the application closes a player it may replace (#686).
        releaseAudio()
    }

    private var audioReleased = false

    /** Closes the page's audio once, whichever of a close and a dead worker comes first. */
    private fun releaseAudio() {
        if (audioReleased) return
        audioReleased = true
        audio?.close()
    }

    /** Keeps of [sentItems] only what [snapshot] shows and what no state has shown yet (#687). */
    private fun forgetWhatTheWorkerLetGo(snapshot: PlayerSnapshot) {
        shown = HashSet(snapshot.queue).also { items -> snapshot.media?.let(items::add) }
        awaitingState.removeAll(shown)
        sentItems.keys.retainAll { it in shown || it in awaitingState }
    }

    /** Ends the worker and the page's audio once the close is answered, or the worker is gone. */
    private fun finish() {
        sentItems.clear()
        awaitingState.clear()
        holdDisplay(null)
        workerTerminate(worker)
        releaseAudio()
        val closing = closeId?.let { pending.remove(it) }
        // A call the worker had not answered when it closed never will be, so it fails with the
        // closed player's error rather than waiting for ever, as the other two endings do (#908).
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(IllegalStateException("the player is closed")) }
        closing?.complete(null)
    }

    public companion object {
        /** A player on [worker], an object with `postMessage` and `terminate`, for a test that plays the worker. */
        internal fun onWorkerForTest(worker: JsAny): KitePlayerWorker = KitePlayerWorker(worker, null, null, false)

        /** Keeps the original startup entry point with display wake enabled. */
        public suspend fun start(
            canvas: JsAny?,
            workerUrl: String = "./kiteplayer-web-worker.mjs",
            codecUrl: String = "./kite.mjs",
            libassUrl: String? = "./kiteass.mjs",
        ): KitePlayerWorker = start(canvas, WorkerOptions(workerUrl, codecUrl, libassUrl))

        /** Starts a worker player on the default [PlayerConfig]. See the overload that takes [WorkerOptions]. */
        public suspend fun start(
            canvas: JsAny?,
            workerUrl: String = "./kiteplayer-web-worker.mjs",
            codecUrl: String = "./kite.mjs",
            libassUrl: String? = "./kiteass.mjs",
            keepDisplayAwake: Boolean = true,
        ): KitePlayerWorker = start(canvas, WorkerOptions(workerUrl, codecUrl, libassUrl, keepDisplayAwake))

        /**
         * Starts a worker player, hands it [canvas] and the page's audio, and returns once it can
         * play (#902).
         *
         * @param canvas the `HTMLCanvasElement` to draw on, or null for sound only. Its drawing
         *        passes to the worker for good, so the page cannot draw on it afterwards.
         * @param options where the worker's modules are, and the [PlayerConfig] its player is
         *        built on. See [WorkerOptions].
         * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] when the config sets
         *         a field that holds code, which cannot cross to the worker, naming the field, and
         *         with [PlaybackError.Internal] when the worker cannot load, or cannot load the
         *         codec module.
         */
        public suspend fun start(canvas: JsAny?, options: WorkerOptions): KitePlayerWorker {
            crossingRefusal(options.config)?.let { throw it }
            val workerUrl = options.workerUrl
            val codecUrl = options.codecUrl
            val libassUrl = options.libassUrl
            val keepDisplayAwake = options.keepDisplayAwake
            val audio = WebWorkletAudio.createOrNull()
            val hello = CompletableDeferred<Unit>()
            var player: KitePlayerWorker? = null
            // The audio has one owner from here: a canvas that cannot be transferred, or a worker
            // address the browser refuses, used to throw past the cleanup below and leave the page's
            // audio context and its worklet running with no player to close them (#686).
            val offscreen: JsAny?
            val worker: JsAny
            try {
                offscreen = canvas?.let(::canvasTransfer)
                worker = workerCreate(
                    workerUrl,
                    { data ->
                        val current = player
                        if (current != null) {
                            current.receive(data)
                        } else {
                            // A worker file of another release answers nothing it cannot read, so
                            // the two halves agree on the protocol before any call (#905).
                            val greeting = decodeWorkerMessage(data) as? WorkerMessage.Hello
                            if (greeting != null) {
                                helloRefusal(greeting)?.let(hello::completeExceptionally) ?: hello.complete(Unit)
                            }
                        }
                    },
                    { detail ->
                        val current = player
                        if (current != null) {
                            current.died(detail)
                        } else {
                            hello.completeExceptionally(PlaybackException(PlaybackError.Internal("the player's worker stopped: $detail")))
                        }
                    },
                )
            } catch (failure: Throwable) {
                try {
                    audio?.close()
                } catch (closeFailure: Throwable) {
                    if (closeFailure !== failure) failure.addSuppressed(closeFailure)
                }
                throw failure
            }
            try {
                // The worker sets its listener once its code has loaded. A message sent before that
                // is lost, so the first one waits for the worker to say it is listening.
                hello.await()
                val created = KitePlayerWorker(worker, audio, canvas, keepDisplayAwake)
                val ready = CompletableDeferred<Unit>()
                created.started = ready
                player = created
                // Whole here, where a relative address means what the page meant: the worker would
                // read it against its own address.
                val init = PageMessage.Init(
                    codecUrl = pageAddress(codecUrl),
                    sampleRate = audio?.sampleRate ?: 0,
                    channels = audio?.channels ?: 0,
                    latencySeconds = audio?.outputLatencySeconds,
                    libassUrl = libassUrl?.let(::pageAddress),
                    config = options.config.let { config ->
                        // The worker has no window to ask (#1641).
                        val calm = config.subtitles.reduceMotion ?: WebOutputBackend.reducesMotion
                        config.copy(subtitles = config.subtitles.copy(reduceMotion = calm))
                    },
                    jspiUrl = options.jspiUrl?.let(::pageAddress),
                    asyncifyUrl = options.asyncifyUrl?.let(::pageAddress),
                ).also { created.sentLatency = it.latencySeconds }.encode()
                workerPostInit(worker, init, offscreen, audio?.workerPort)
                ready.await()
                created.started = null
                return created
            } catch (failure: Throwable) {
                workerTerminate(worker)
                audio?.close()
                throw failure
            }
        }
    }
}

/** [uri] read against the page's address when it has no scheme of its own, and as it is otherwise. */
@JsFun(
    """(uri) => {
      if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(uri) || typeof document === 'undefined') return uri;
      try { return new URL(uri, document.baseURI).href; } catch (e) { return uri; }
    }""",
)
private external fun pageAddress(uri: String): String

/** The canvas's drawing, handed over as an `OffscreenCanvas` that can be transferred to the worker. */
@JsFun("(canvas) => canvas.transferControlToOffscreen()")
private external fun canvasTransfer(canvas: JsAny): JsAny

/** A module worker, with [receive] for its messages and [failed] for its death or a script that does not load. */
@JsFun(
    """(url, receive, failed) => {
      const worker = new Worker(url, { type: 'module' });
      worker.onmessage = (e) => receive(e.data);
      worker.onerror = (e) => { e.preventDefault(); failed((e && e.message) ? e.message : 'the worker failed to load or threw'); };
      worker.onmessageerror = () => failed('a message from the worker could not be read');
      return worker;
    }""",
)
private external fun workerCreate(url: String, receive: (JsAny?) -> Unit, failed: (String) -> Unit): JsAny

@JsFun("(worker, message) => { worker.postMessage(message); }")
private external fun workerPostTo(worker: JsAny, message: JsAny)

/** The first message, with the canvas and the audio port beside it, both transferred. */
@JsFun(
    """(worker, message, canvas, port) => {
      const transfer = [];
      if (canvas) { message.canvas = canvas; transfer.push(canvas); }
      if (port) { message.port = port; transfer.push(port); }
      worker.postMessage(message, transfer);
    }""",
)
private external fun workerPostInit(worker: JsAny, message: JsAny, canvas: JsAny?, port: JsAny?)

@JsFun("(worker) => { worker.terminate(); }")
private external fun workerTerminate(worker: JsAny)

/** How long a close waits for the worker's answer before the page ends the worker. */
private const val CLOSE_GRACE_MILLIS = 3_000

/** A move of the output latency smaller than this is not sent to the worker (#901). */
private const val LATENCY_STEP_SECONDS = 0.005

@JsFun("(millis, run) => { setTimeout(run, millis); }")
private external fun afterMillis(millis: Int, run: () -> Unit)
