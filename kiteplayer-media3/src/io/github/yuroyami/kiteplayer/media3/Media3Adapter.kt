@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.media3

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.ViewerSeeking
import io.github.yuroyami.kiteplayer.internal.viewerMayGoBack
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerPlace
import io.github.yuroyami.kiteplayer.internal.viewerReach
import io.github.yuroyami.kiteplayer.internal.viewerRulesOf
import io.github.yuroyami.kiteplayer.internal.viewerTopSpeed
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.view.AndroidPlayerViewRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import androidx.media3.common.MediaItem as Media3Item

/**
 * Media3's `Player` over [door]. Media3 calls it on [looper]'s thread, and every field here belongs to that
 * thread. The suspending calls run beside it one after another, and answer Media3 with a future.
 */
@UnstableApi
internal class Media3Adapter(
    private val door: PlayerDoor,
    private val looper: Looper,
    private val toMediaItem: (Media3Item) -> MediaItem,
) : SimpleBasePlayer(looper) {

    private val handler = Handler(looper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Keeps the calls that change the queue or the position in the order they came. */
    private val order = Mutex()

    /** The Media3 items that were given, by the item each one opened as. */
    private val given = HashMap<MediaItem, Media3Item>()

    /** Whether the app asked for play before anything was open. */
    private var playWhenOpen = false
    private var trackParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
    private var cues: CueGroup = CueGroup.EMPTY_TIME_ZERO
    private var output: VideoOutput? = null
    private var renderer: AndroidPlayerViewRenderer? = null
    private var surfaceSize: Size = Size.UNKNOWN

    private val refresh = Runnable { invalidateState() }

    init {
        scope.launch {
            combine(door.state, door.progress.map { Triple(it.liveWindow, it.bufferedAhead, ruledPlace(it)) }.distinctUntilChanged()) { _, _ -> }.collect { refreshSoon() }
        }
    }

    private fun refreshSoon() {
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun getState(): State {
        val snapshot = door.state.value
        val queue = snapshot.queue.ifEmpty { listOfNotNull(snapshot.media) }
        val index = if (snapshot.queue.isEmpty()) 0 else snapshot.queueIndex.coerceIn(0, queue.lastIndex)
        val progress = door.progress.value
        val window = progress.liveWindow
        val start = window?.start ?: Duration.ZERO
        val waits = waitsAtItemEnd(snapshot)
        val playbackState = when {
            queue.isEmpty() && snapshot.status != PlaybackStatus.Ended -> Player.STATE_IDLE
            waits -> Player.STATE_READY
            else -> playbackStateOf(snapshot.status)
        }
        val commands = commandsFor(snapshot, live = window != null)
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(
                if (queue.isEmpty()) playWhenOpen else snapshot.playRequested,
                if (waits) Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM else playWhenReadyReasonOf(snapshot.pauseReason),
            )
            .setPlaybackState(playbackState)
            .setPlayerError(snapshot.error?.takeIf { snapshot.status == PlaybackStatus.Failed }?.let(::media3ExceptionOf))
            .setRepeatMode(
                when (snapshot.loop) {
                    LoopMode.Off -> Player.REPEAT_MODE_OFF
                    LoopMode.One -> Player.REPEAT_MODE_ONE
                    LoopMode.All -> Player.REPEAT_MODE_ALL
                },
            )
            .setShuffleModeEnabled(snapshot.shuffle)
            .setIsLoading(playbackState == Player.STATE_BUFFERING)
            .setSeekBackIncrementMs(SEEK_STEP_MILLIS)
            .setSeekForwardIncrementMs(SEEK_STEP_MILLIS)
            .setPlaybackParameters(PlaybackParameters(snapshot.speed.toFloat()))
            .setTrackSelectionParameters(trackParameters)
            .setVolume(if (snapshot.muted) 0f else snapshot.volume.coerceIn(0f, 1f))
            .setUnmuteVolume(snapshot.volume.coerceIn(0f, 1f))
            .setVideoSize(videoSizeOf(snapshot))
            .setCurrentCues(cues)
            .setSurfaceSize(surfaceSize)
        if (queue.isEmpty()) return builder.build()

        val seen = HashMap<MediaItem, Int>()
        val playlist = queue.mapIndexed { at, item ->
            val copy = seen.merge(item, 1, Int::plus)
            val current = at == index
            val shown = given[item] ?: media3Item(item)
            MediaItemData.Builder(item to copy)
                .setMediaItem(shown)
                .setIsDynamic(!current || window != null)
                .setIsSeekable(!current || snapshot.seekable || window != null)
                .apply {
                    if (current) {
                        setMediaMetadata(metadataOf(snapshot, shown.mediaMetadata))
                        setTracks(tracksOf(snapshot))
                        val length = window?.let { it.edge - it.start } ?: snapshot.duration
                        if (length != null && length.isFinite()) setDurationUs(length.inWholeMicroseconds)
                        if (window != null) {
                            setLiveConfiguration(Media3Item.LiveConfiguration.UNSET)
                            setDefaultPositionUs((window.edge - window.start).inWholeMicroseconds)
                        }
                    }
                }
                .build()
        }
        val state = builder
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(index)
            .setContentPositionMs { (door.position() - liveStart()).inWholeMilliseconds.coerceAtLeast(0) }
            .setContentBufferedPositionMs { (door.position() - liveStart() + door.progress.value.bufferedAhead).inWholeMilliseconds.coerceAtLeast(0) }
            .setTotalBufferedDurationMs { door.progress.value.bufferedAhead.inWholeMilliseconds.coerceAtLeast(0) }
            .build()
        val shuffled = snapshot.queueOrder.takeIf { snapshot.shuffle && it.size == queue.size } ?: return state
        return state.buildUpon()
            .setPlaylist(ShuffledTimeline(state.timeline, shuffled), state.currentTracks, state.currentMetadata)
            .build()
    }

    /** What the commands of an item with rules for the viewer follow (#1810), or null for one without. */
    private fun ruledPlace(progress: Progress): Pair<Duration, Boolean>? =
        if (viewerRulesOf(door.state.value).seeking == ViewerSeeking.Anywhere) null else progress.furthest to (progress.furthest > progress.position)

    /** Where the window of a live stream starts, which is zero to Media3. */
    private fun liveStart(): Duration = door.progress.value.liveWindow?.start ?: Duration.ZERO

    private fun commandsFor(snapshot: PlayerSnapshot, live: Boolean): Player.Commands {
        val progress = door.progress.value
        val seekable = (snapshot.seekable || live) && viewerRulesOf(snapshot).seeking != ViewerSeeking.Nowhere
        val leaves = viewerMayLeave(snapshot, progress)
        val goesBack = viewerMayGoBack(snapshot, progress)
        return Player.Commands.Builder()
            .addAll(*ALWAYS)
            .addIf(Player.COMMAND_SEEK_TO_NEXT, leaves)
            .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, leaves)
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS, goesBack)
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, goesBack)
            .addIf(Player.COMMAND_SEEK_TO_DEFAULT_POSITION, goesBack)
            .addIf(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seekable)
            .addIf(Player.COMMAND_SEEK_BACK, seekable)
            .addIf(Player.COMMAND_SEEK_FORWARD, seekable && viewerReach(snapshot, progress, progress.position).let { it == null || it > progress.position })
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        playWhenOpen = playWhenReady
        val snapshot = door.state.value
        if (snapshot.media == null && snapshot.queue.isEmpty()) return DONE
        if (playWhenReady) door.play() else door.pause()
        return settled { it.playRequested == playWhenReady }
    }

    /** An item opens when it is set, so only one that failed is left to prepare. */
    override fun handlePrepare(): ListenableFuture<*> {
        val snapshot = door.state.value
        if (snapshot.status != PlaybackStatus.Failed) return DONE
        val plays = snapshot.playRequested
        // Play opens a failed item again where it stopped. Without a wish to play, it stays paused there.
        door.play()
        if (!plays && !playWhenOpen) door.pause()
        return settled { it.status != PlaybackStatus.Failed }
    }

    override fun handleStop(): ListenableFuture<*> = later("stop") { door.stop() }

    override fun handleRelease(): ListenableFuture<*> {
        handler.removeCallbacks(refresh)
        setOutput(null)
        renderer?.let { old ->
            door.detachRenderer(old)
            old.close()
        }
        renderer = null
        scope.cancel()
        door.close()
        return DONE
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        val mode = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> LoopMode.One
            Player.REPEAT_MODE_ALL -> LoopMode.All
            else -> LoopMode.Off
        }
        door.setLoop(mode)
        return settled { it.loop == mode }
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        door.setShuffle(shuffleModeEnabled)
        return settled { it.shuffle == shuffleModeEnabled }
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        val speed = playbackParameters.speed.toDouble().coerceAtMost(viewerTopSpeed(door.state.value))
        door.setSpeed(speed)
        return settled { it.speed == speed }
    }

    /** Media3 mutes by a volume of zero that it remembers the old one of, and KitePlayer by a switch beside the volume. */
    override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
        val muted = volumeOperationType == C.VOLUME_OPERATION_TYPE_MUTE
        if (door.state.value.muted != muted) door.setMuted(muted)
        if (volumeOperationType != C.VOLUME_OPERATION_TYPE_SET_VOLUME) return settled { it.muted == muted }
        door.setVolume(volume)
        return settled { it.volume == volume && !it.muted }
    }

    override fun handleSetMediaItems(mediaItems: List<Media3Item>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        if (mediaItems.isEmpty()) {
            given.clear()
            return later("clear") { door.stop() }
        }
        val at = if (startIndex == C.INDEX_UNSET) 0 else startIndex
        val items = kiteItems(mediaItems).mapIndexed { index, item ->
            // Media3 names the start apart from the item.
            if (index == at && startPositionMs != C.TIME_UNSET && startPositionMs > 0) item.copy(startPosition = startPositionMs.milliseconds).also { given[it] = mediaItems[index] } else item
        }
        given.keys.retainAll(items.toSet())
        val snapshot = door.state.value
        val plays = if (snapshot.media == null) playWhenOpen else snapshot.playRequested
        return opening(items, at, plays)
    }

    /** Opens [items], and answers as soon as the player shows them, so the app sees the open going on. */
    private fun opening(items: List<MediaItem>, at: Int, plays: Boolean): ListenableFuture<*> {
        val shown = SettableFuture.create<Unit>()
        scope.launch {
            order.withLock {
                val watch = launch {
                    val _ = door.state.first { it.queue == items && it.status != PlaybackStatus.Idle }
                    answer(shown)
                }
                quietly("open") { door.openQueue(items, at) }
                if (plays && door.state.value.status != PlaybackStatus.Failed) quietly("play") { door.play() }
                watch.cancel()
            }
            answer(shown)
        }
        return shown
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<Media3Item>): ListenableFuture<*> {
        if (mediaItems.isEmpty()) return DONE
        val items = kiteItems(mediaItems)
        val snapshot = door.state.value
        if (snapshot.media == null && snapshot.queue.isEmpty()) return opening(items, 0, playWhenOpen)
        return later("add") { door.addToQueue(items, index) }
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        val whole = fromIndex == 0 && toIndex >= door.state.value.queue.size
        return later("remove") {
            // The player keeps one item at least, so an empty playlist is a stop.
            if (whole) door.stop() else for (index in toIndex - 1 downTo fromIndex) door.removeFromQueue(index)
        }
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> = later("move") {
        val count = toIndex - fromIndex
        if (newIndex < fromIndex) for (step in 0 until count) door.moveInQueue(fromIndex + step, newIndex + step)
        // Towards the end, each move closes the gap, so the first item left is always at the start of the run.
        if (newIndex > fromIndex) repeat(count) { door.moveInQueue(fromIndex, newIndex + count - 1) }
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (mediaItemIndex == C.INDEX_UNSET) return DONE
        val snapshot = door.state.value
        val start = liveStart()
        val window = door.progress.value.liveWindow
        val current = snapshot.queue.isEmpty() || mediaItemIndex == snapshot.queueIndex
        if (current && seekCommand !in ITEM_STEPS) {
            // The default position of a live stream is its edge.
            val target = if (positionMs == C.TIME_UNSET) window?.edge ?: Duration.ZERO else start + positionMs.milliseconds
            val allowed = viewerPlace(snapshot, door.progress.value, door.position(), target) ?: return DONE
            return later("seek") { door.seek(allowed) }
        }
        val back = seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ||
            seekCommand !in ITEM_STEPS && mediaItemIndex < snapshot.queueIndex
        val allowed = if (back) viewerMayGoBack(snapshot, door.progress.value) else viewerMayLeave(snapshot, door.progress.value)
        if (!allowed) return DONE
        val plays = snapshot.playRequested
        val to = positionMs.takeIf { it != C.TIME_UNSET && it > 0 }?.milliseconds
        return later("change of item") {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> door.next()
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> door.previous()
                else -> {
                    door.openQueue(snapshot.queue, mediaItemIndex)
                    if (plays) door.play()
                }
            }
            if (to != null) door.seek(to)
        }
    }

    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        val before = trackParameters
        trackParameters = trackSelectionParameters
        if (before.maxVideoBitrate != trackSelectionParameters.maxVideoBitrate || before.maxVideoHeight != trackSelectionParameters.maxVideoHeight) {
            door.setVariantLimits(
                trackSelectionParameters.maxVideoBitrate.takeIf { it != Int.MAX_VALUE }?.toLong(),
                trackSelectionParameters.maxVideoHeight.takeIf { it != Int.MAX_VALUE },
            )
        }
        val videoOff = C.TRACK_TYPE_VIDEO in trackSelectionParameters.disabledTrackTypes
        if (videoOff != C.TRACK_TYPE_VIDEO in before.disabledTrackTypes) door.setVideoEnabled(!videoOff)
        return later("track change") {
            for ((kind, type) in KINDS) {
                val off = type in trackSelectionParameters.disabledTrackTypes
                val wasOff = type in before.disabledTrackTypes
                val chosen = trackSelectionParameters.overrides.values
                    .firstOrNull { it.type == type && it.trackIndices.isNotEmpty() }?.let { trackOf(it.mediaTrackGroup) }
                when {
                    kind != TrackKind.Video && off && !wasOff -> door.selectTrack(kind, null)
                    !off && chosen != null && (wasOff || chosen != selected(kind)) -> door.selectTrack(kind, chosen)
                }
            }
        }
    }

    private fun selected(kind: TrackKind) = door.state.value.tracks.let {
        when (kind) {
            TrackKind.Video -> it.selectedVideo
            TrackKind.Audio -> it.selectedAudio
            TrackKind.Subtitle -> it.selectedSubtitle
        }
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        setOutput(VideoOutput(videoOutput))
        return DONE
    }

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        if (videoOutput == null || output?.given === videoOutput) setOutput(null)
        return DONE
    }

    private fun setOutput(next: VideoOutput?) {
        output?.leave()
        output = next
        next?.enter()
    }

    private fun showOn(surface: Surface?, width: Int, height: Int) {
        val target = renderer ?: if (surface == null) return else door.attachRenderer(::onOverlay).also { renderer = it }
        // Null waits for the drawing in flight, so the owner may destroy its surface right after.
        target.setSurface(surface)
        if (surface != null && width > 0 && height > 0) target.setViewport(width, height, 1f)
        surfaceSize = if (surface == null) Size.ZERO else if (width > 0 && height > 0) Size(width, height) else Size.UNKNOWN
        refreshSoon()
    }

    private fun onOverlay(overlay: SubtitleOverlay?) {
        // The renderer calls on its own thread.
        val shown = cuesOf(overlay)
        handler.post {
            cues = if (shown.isEmpty()) CueGroup.EMPTY_TIME_ZERO else CueGroup(shown, door.position().inWholeMicroseconds)
            refreshSoon()
        }
    }

    /** One surface, holder or view that Media3 handed over, watched for as long as it is the output. */
    private inner class VideoOutput(val given: Any) : SurfaceHolder.Callback, TextureView.SurfaceTextureListener {
        private val holder = when (given) {
            is SurfaceView -> given.holder
            is SurfaceHolder -> given
            else -> null
        }

        /** The surface made for a texture, which is this class's to release. */
        private var made: Surface? = null

        fun enter() {
            when {
                given is Surface -> showOn(given, 0, 0)
                given is TextureView -> {
                    given.surfaceTextureListener = this
                    given.surfaceTexture?.let { onSurfaceTextureAvailable(it, given.width, given.height) }
                }
                holder != null -> {
                    holder.addCallback(this)
                    holder.surface?.takeIf { it.isValid }?.let { showOn(it, holder.surfaceFrame.width(), holder.surfaceFrame.height()) }
                }
                else -> KiteLog.log(TAG, "a ${given.javaClass.name} is no video output")
            }
        }

        fun leave() {
            holder?.removeCallback(this)
            if (given is TextureView && given.surfaceTextureListener === this) given.surfaceTextureListener = null
            showOn(null, 0, 0)
            made?.release()
            made = null
        }

        override fun surfaceCreated(holder: SurfaceHolder) = showOn(holder.surface, holder.surfaceFrame.width(), holder.surfaceFrame.height())
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = showOn(holder.surface, width, height)
        override fun surfaceDestroyed(holder: SurfaceHolder) = showOn(null, 0, 0)

        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            made?.release()
            showOn(Surface(texture).also { made = it }, width, height)
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = showOn(made, width, height)

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            showOn(null, 0, 0)
            made?.release()
            made = null
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }

    private fun kiteItems(items: List<Media3Item>): List<MediaItem> = items.map { item -> toMediaItem(item).also { given[it] = item } }

    /** Runs [work] after the calls before it, and answers Media3 when it is done, whatever came of it. */
    private fun later(what: String, work: suspend () -> Unit): ListenableFuture<*> {
        val future = SettableFuture.create<Unit>()
        scope.launch {
            order.withLock { quietly(what, work) }
            answer(future)
        }
        return future
    }

    /** Answers once the player shows [reached], or after a second when it does not take the value. */
    private fun settled(reached: (PlayerSnapshot) -> Boolean): ListenableFuture<*> {
        if (reached(door.state.value)) return DONE
        val future = SettableFuture.create<Unit>()
        scope.launch {
            val _ = withTimeoutOrNull(SETTLE_MILLIS) { door.state.first(reached) }
            answer(future)
        }
        return future
    }

    /** Media3 reads the state again on the thread that completes its future, so this has to be its own. */
    private fun answer(future: SettableFuture<Unit>) {
        val _ = handler.post { val _ = future.set(Unit) }
    }

    /** A refusal shows in the state of the player, so Media3 is told through that and not by a throw. */
    private suspend fun quietly(what: String, work: suspend () -> Unit) {
        try {
            work()
        } catch (cancellation: CancellationException) {
            // A newer seek or open replaced this one. The scope's own end still ends the coroutine.
            if (currentCoroutineContext()[Job]?.isActive == false) throw cancellation
        } catch (refused: Exception) {
            KiteLog.log(TAG, "the $what was refused: ${refused.message}")
        }
    }

    private companion object {
        const val TAG = "Media3"
        const val SEEK_STEP_MILLIS = 15_000L
        const val SETTLE_MILLIS = 1_000L
        val DONE: ListenableFuture<*> = Futures.immediateVoidFuture()

        val KINDS = listOf(
            TrackKind.Video to C.TRACK_TYPE_VIDEO,
            TrackKind.Audio to C.TRACK_TYPE_AUDIO,
            TrackKind.Subtitle to C.TRACK_TYPE_TEXT,
        )

        /** Always a change of item, whichever index Media3 worked out. */
        val ITEM_STEPS = setOf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)

        val ALWAYS = intArrayOf(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_VOLUME,
            Player.COMMAND_SET_VIDEO_SURFACE, Player.COMMAND_GET_TEXT,
            Player.COMMAND_GET_TRACKS, Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
        )
    }
}

/** Why the wish to play changed, in the words of Media3 (#1758). */
internal fun playWhenReadyReasonOf(reason: PauseReason?): Int = when (reason) {
    PauseReason.Remote -> Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
    PauseReason.Interruption -> Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
    PauseReason.HeadphonesUnplugged -> Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
    PauseReason.ItemEnd -> Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
    else -> Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
}
