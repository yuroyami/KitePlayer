package io.github.yuroyami.kiteplayer.media3

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.ViewerRules
import io.github.yuroyami.kiteplayer.ViewerSeeking
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.view.AndroidPlayerViewRenderer
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import androidx.media3.common.MediaItem as Media3Item

/** A screen written for Media3's `Player`, on a KitePlayer (#1301). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class Media3PlayerTest {

    /** A player that takes each call at once and notes it. */
    private class NotingDoor : PlayerDoor {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override val state = MutableStateFlow(PlayerSnapshot())
        override val progress = MutableStateFlow(Progress())
        private fun note(call: String, change: (PlayerSnapshot) -> PlayerSnapshot) {
            calls += call
            state.value = change(state.value)
        }

        override fun position(): Duration = progress.value.position
        override fun play() = note("play") { it.copy(status = PlaybackStatus.Playing, playRequested = true, error = null) }
        override fun pause() = note("pause") { it.copy(status = PlaybackStatus.Paused, playRequested = false) }
        override suspend fun stop() = note("stop") { PlayerSnapshot() }
        override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) = note("open $startIndex") {
            PlayerSnapshot(
                status = PlaybackStatus.Paused, media = items[startIndex], queue = items, queueIndex = startIndex,
                queueOrder = items.indices.toList(), duration = 60.seconds,
                seekable = true, metadata = mapOf("artist" to "Tagged"),
                tracks = Tracks(
                    all = listOf(
                        TrackInfo(TrackId(0), TrackKind.Audio, "aac", language = "eng"),
                        TrackInfo(TrackId(1), TrackKind.Audio, "ac3", language = "fra"),
                        TrackInfo(TrackId(2), TrackKind.Subtitle, "ass", language = "eng"),
                    ),
                    selectedAudio = TrackId(0), selectedSubtitle = TrackId(2),
                ),
            )
        }

        override suspend fun seek(to: Duration) = note("seek $to") { it }.also { progress.value = Progress(position = to) }
        override suspend fun next() = step("next", 1)
        override suspend fun previous() = step("previous", -1)
        private fun step(name: String, by: Int) =
            note(name) { it.copy(queueIndex = it.queueIndex + by, media = it.queue[it.queueIndex + by]) }.also { progress.value = Progress() }

        override suspend fun addToQueue(items: List<MediaItem>, index: Int) =
            note("add $index") { it.copy(queue = it.queue.take(index) + items + it.queue.drop(index)) }

        override suspend fun removeFromQueue(index: Int) = note("remove $index") { it.copy(queue = it.queue.filterIndexed { at, _ -> at != index }) }
        override suspend fun moveInQueue(from: Int, to: Int) =
            note("move $from $to") { it.copy(queue = it.queue.toMutableList().apply { add(to, removeAt(from)) }) }

        override suspend fun selectTrack(kind: TrackKind, track: TrackId?) = note("select $kind ${track?.value}") {
            val tracks = it.tracks
            it.copy(tracks = if (kind == TrackKind.Audio) tracks.copy(selectedAudio = track) else tracks.copy(selectedSubtitle = track))
        }

        override fun setSpeed(value: Double) = note("speed $value") { it.copy(speed = value) }
        override fun setVolume(value: Float) = note("volume $value") { it.copy(volume = value) }
        override fun setMuted(value: Boolean) = note("muted $value") { it.copy(muted = value) }
        override fun setLoop(mode: LoopMode) = note("loop $mode") { it.copy(loop = mode) }
        override fun setShuffle(enabled: Boolean) = note("shuffle $enabled") { it.copy(shuffle = enabled, queueOrder = listOf(1, 0, 2).filter { at -> at < it.queue.size }) }
        override fun setVideoEnabled(enabled: Boolean) = note("video $enabled") { it.copy(videoEnabled = enabled) }
        override fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) = note("limits $maxBitrate $maxVideoHeight") { it }
        override fun attachRenderer(onOverlay: (SubtitleOverlay?) -> Unit): AndroidPlayerViewRenderer = error("no surface in this test")
        override fun detachRenderer(renderer: AndroidPlayerViewRenderer) = Unit
        override fun close() = note("close") { it }
    }

    private val door = NotingDoor()
    private val player: Player = Media3Adapter(door, Looper.getMainLooper(), ::kiteMediaItem)

    /** Runs the main thread until [done], while the adapter's own thread works. */
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < end) { "$what never came, after ${door.calls}" }
            Thread.sleep(2)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun item(name: String) = Media3Item.Builder().setUri("https://cdn.test/$name.mkv").setMediaId(name)
        .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle("The $name").build()).build()

    /** An item keeps its id both ways, and one without an id goes by its address (#1559). */
    @Test
    fun theIdOfAnItemIsTheMediaId() {
        assertEquals("one", kiteMediaItem(item("one")).id)
        assertEquals(null, kiteMediaItem(Media3Item.fromUri("https://cdn.test/one.mkv")).id)
        assertEquals("film-7", media3Item(MediaItem("https://cdn.test/one.mkv", id = "film-7")).mediaId)
        assertEquals("https://cdn.test/one.mkv", media3Item(MediaItem("https://cdn.test/one.mkv")).mediaId)
    }

    private fun open(vararg names: String) {
        player.setMediaItems(names.map(::item))
        player.prepare()
        until("the open") { door.state.value.media != null && player.playbackState == Player.STATE_READY }
    }

    @Test
    fun anItemOpensPlaysAndPauses() {
        player.playWhenReady = true
        assertTrue(player.playWhenReady, "the wish to play is kept before anything is open")
        open("one", "two")
        until("play") { player.isPlaying }
        assertEquals(listOf("open 0", "play"), door.calls.toList())
        assertEquals("one", player.currentMediaItem?.mediaId)
        assertEquals("The one", player.mediaMetadata.title)
        assertEquals("Tagged", player.mediaMetadata.artist, "a tag of the file fills what the item leaves out")
        assertEquals(60_000, player.duration)
        player.pause()
        until("pause") { !player.isPlaying }
        assertEquals("pause", door.calls.last())
        assertEquals(Player.STATE_READY, player.playbackState)
    }

    @Test
    fun aSeekAndTheNextItem() {
        open("one", "two")
        player.seekTo(20_000)
        until("the seek") { "seek 20s" in door.calls }
        assertEquals(20_000, player.currentPosition)
        assertTrue(player.hasNextMediaItem())
        player.seekToNextMediaItem()
        until("the next item") { player.currentMediaItemIndex == 1 && "next" in door.calls }
        assertEquals("two", player.currentMediaItem?.mediaId)
        assertFalse(player.hasNextMediaItem())
        player.seekTo(0, 5_000)
        until("the first item") { "seek 5s" in door.calls }
        assertEquals(listOf("open 0", "seek 5s"), door.calls.takeLast(2))
    }

    /** The play button of Media3 would start an ended item again (#1757). */
    @Test
    fun aQueueThatWaitsAtAnItemsEndIsPausedAndGoesOn() {
        open("one", "two")
        door.state.value = door.state.value.copy(status = PlaybackStatus.Ended, playRequested = false, pauseAtItemEnd = true)
        until("the wait") { player.playbackState == Player.STATE_READY && !player.playWhenReady }
        val _ = androidx.media3.common.util.Util.handlePlayButtonAction(player)
        until("the play") { "play" in door.calls }
        assertTrue(door.calls.none { it.startsWith("seek") }, "${door.calls}")
        door.state.value = door.state.value.copy(status = PlaybackStatus.Ended, playRequested = false, queueIndex = 1)
        until("the end of the queue") { player.playbackState == Player.STATE_ENDED }
    }

    @Test
    fun aShuffledQueueGoesInThePlayersOrder() {
        open("one", "two", "three")
        player.shuffleModeEnabled = true
        until("the shuffle") { door.state.value.shuffle && player.nextMediaItemIndex == 2 }
        assertEquals(1, player.previousMediaItemIndex)
    }

    @Test
    fun theTrackMenuChoosesATrack() {
        open("one")
        val groups = player.currentTracks.groups
        assertEquals(listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT), groups.map { it.type })
        assertEquals(listOf(true, false, true), groups.map { it.isSelected })
        assertEquals(listOf("en", "fr", "en"), groups.map { it.getTrackFormat(0).language })
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(groups[1].mediaTrackGroup, 0))
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        until("the choice") { door.state.value.tracks.selectedSubtitle == null && !player.currentTracks.groups[2].isSelected }
        assertEquals(listOf(false, true, false), player.currentTracks.groups.map { it.isSelected })
        assertEquals(listOf("select Audio 1", "select Subtitle null"), door.calls.takeLast(2))
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setMaxVideoSize(1280, 720).build()
        until("the limit") { "limits null 720" in door.calls }
        assertEquals("limits null 720", door.calls.last(), "a limit chooses no track again")
    }

    @Test
    fun aFailureShowsAndPrepareTriesAgain() {
        open("one")
        door.state.value = door.state.value.copy(status = PlaybackStatus.Failed, error = PlaybackError.SourceStalled("https://cdn.test/one.mkv", 30.seconds))
        until("the error") { player.playerError != null }
        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertIs<io.github.yuroyami.kiteplayer.PlaybackException>(player.playerError?.cause)
        player.prepare()
        until("the second try") { player.playerError == null && player.playbackState == Player.STATE_READY }
        assertEquals(listOf("play", "pause"), door.calls.takeLast(2), "it was paused, so it stays paused")
    }

    @Test
    fun theQueueSpeedVolumeAndLoopFollow() {
        open("one", "two", "three")
        player.moveMediaItems(0, 2, 1)
        until("the move") { player.getMediaItemAt(0).mediaId == "three" && door.calls.count { it.startsWith("move") } == 2 }
        assertEquals(listOf("three", "one", "two"), List(3) { player.getMediaItemAt(it).mediaId })
        player.addMediaItem(1, item("four"))
        until("the new item") { player.mediaItemCount == 4 && "add 1" in door.calls }
        player.removeMediaItem(0)
        until("the removal") { player.mediaItemCount == 3 && "remove 0" in door.calls }
        player.setPlaybackSpeed(1.5f)
        player.volume = 0.5f
        player.repeatMode = Player.REPEAT_MODE_ALL
        until("the settings") { player.playbackParameters.speed == 1.5f && player.volume == 0.5f && door.state.value.loop == LoopMode.All }
        player.mute()
        until("the mute") { door.state.value.muted && player.volume == 0f }
        player.unmute()
        until("the sound") { !door.state.value.muted && player.volume == 0.5f }
        assertEquals(0.5f, door.state.value.volume)
        player.release()
        assertEquals("close", door.calls.last())
    }

    @Test
    fun whatHasNoEqualIsNotOffered() {
        open("one")
        for (command in listOf(Player.COMMAND_SET_AUDIO_ATTRIBUTES, Player.COMMAND_GET_DEVICE_VOLUME, Player.COMMAND_SET_PLAYLIST_METADATA)) {
            assertFalse(player.isCommandAvailable(command), "command $command")
        }
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        door.state.value = door.state.value.copy(seekable = false)
        until("the change") { !player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) }
    }

    @Test
    fun aMissingKeyIsAMissingLicence() {
        val error = media3ExceptionOf(PlaybackError.DrmKeyMissing("film.mp4", "9eb4050de44b4802932e27d75083e266"))
        assertEquals(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, error.errorCode)
    }

    @Test
    fun aFilmThatCannotBeReachedSaysWhy() {
        fun codeOf(reason: SourceFailureReason, status: Int? = null) =
            media3ExceptionOf(PlaybackError.SourceUnavailable("film.mp4", null, null, reason, status)).errorCode
        assertEquals(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, codeOf(SourceFailureReason.NotFound, 404))
        assertEquals(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, codeOf(SourceFailureReason.NotFound))
        assertEquals(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, codeOf(SourceFailureReason.NoFileAccess))
        assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, codeOf(SourceFailureReason.NoNetwork))
        assertEquals(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, codeOf(SourceFailureReason.Other))
    }

    @Test
    fun aSubtitleImageIsACueAtItsPlace() {
        val overlay = SubtitleOverlay(listOf(OverlayImage(480, 810, RgbaBitmap(960, 135, ByteArray(960 * 135 * 4)))), 1920, 1080, 1)
        val cue = cuesOf(overlay).single()
        assertEquals(listOf(0.25f, 0.75f, 0.5f, 0.125f), listOf(cue.position, cue.line, cue.size, cue.bitmapHeight))
        assertEquals(emptyList(), cuesOf(null))
    }

    /** A course that must be seen in full, behind a screen or a session of Media3 (#1810). */
    @Test
    fun theRulesOfTheItemHoldForEveryPress() {
        val course = MediaItem("a.mp4", viewerRules = ViewerRules(ViewerSeeking.UpToFurthest, fasterSpeed = false))
        door.progress.value = Progress(position = 20.seconds, furthest = 20.seconds)
        door.state.value = PlayerSnapshot(
            status = PlaybackStatus.Playing, playRequested = true, media = course, queue = listOf(course, MediaItem("b.mp4")), queueIndex = 0,
            queueOrder = listOf(0, 1), duration = 60.seconds, seekable = true,
        )
        until("the course") { player.mediaItemCount == 2 }
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_FORWARD))
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_BACK))
        player.seekTo(50_000)
        until("the seek") { door.calls.any { it.startsWith("seek") } }
        assertEquals("seek 20s", door.calls.last())
        player.seekTo(1, 0)
        player.setPlaybackSpeed(2f)
        until("the speed") { door.calls.any { it.startsWith("speed") } }
        assertEquals("speed 1.0", door.calls.last())
        assertTrue(door.calls.none { it.startsWith("open") }, "the viewer left the course: ${door.calls}")
    }
}
