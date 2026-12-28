package io.github.yuroyami.kiteplayer.media3

import android.content.Context
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerPlatform
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.mobile.MobileAndroidPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.session.attachInterruptionHandling
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.view.AndroidPlayerViewRenderer
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** What the adapter needs of a player. A test gives its own. */
internal interface PlayerDoor {
    val state: StateFlow<PlayerSnapshot>
    val progress: StateFlow<Progress>
    fun position(): Duration

    fun play()
    fun pause()
    suspend fun stop()
    suspend fun openQueue(items: List<MediaItem>, startIndex: Int)
    suspend fun seek(to: Duration)
    suspend fun next()
    suspend fun previous()
    suspend fun addToQueue(items: List<MediaItem>, index: Int)
    suspend fun removeFromQueue(index: Int)
    suspend fun moveInQueue(from: Int, to: Int)
    suspend fun selectTrack(kind: TrackKind, track: TrackId?)

    fun setSpeed(value: Double)
    fun setVolume(value: Float)
    fun setMuted(value: Boolean)
    fun setLoop(mode: LoopMode)
    fun setShuffle(enabled: Boolean)
    fun setVideoEnabled(enabled: Boolean)
    fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?)

    /** Makes the renderer for a surface and gives it to the player. */
    fun attachRenderer(onOverlay: (SubtitleOverlay?) -> Unit): AndroidPlayerViewRenderer
    fun detachRenderer(renderer: AndroidPlayerViewRenderer)
    fun close()
}

/** The real player. */
internal class KitePlayerDoor(private val player: KitePlayer, focusContext: Context?) : PlayerDoor {

    // The session part that takes the focus stands alone here, because Media3 holds the session.
    @Suppress("DEPRECATION")
    private val focus: AutoCloseable? = focusContext?.let { KitePlayerPlatform.attachInterruptionHandling(player, it) }

    override val state: StateFlow<PlayerSnapshot> get() = player.state
    override val progress: StateFlow<Progress> get() = player.progress
    override fun position(): Duration = player.position()

    // Media3 gives the presses of its session and its views through the same calls as the app's, so each of these counts.
    override fun play() {
        player.reportViewerAct()
        player.play()
    }

    override fun pause() {
        player.reportViewerAct()
        player.pause()
    }

    override suspend fun stop() = player.stop()

    override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) {
        // A queue replaces what plays only after a stop.
        if (player.state.value.status !in REPLACEABLE) player.stop()
        player.openQueue(items, startIndex)
    }

    override suspend fun seek(to: Duration) {
        player.reportViewerAct()
        player.seek(to)
    }

    override suspend fun next() {
        player.reportViewerAct()
        player.next()
    }

    override suspend fun previous() {
        player.reportViewerAct()
        player.previous()
    }

    override suspend fun addToQueue(items: List<MediaItem>, index: Int) = player.addToQueue(items, index)
    override suspend fun removeFromQueue(index: Int) = player.removeFromQueue(index)
    override suspend fun moveInQueue(from: Int, to: Int) = player.moveInQueue(from, to)

    override suspend fun selectTrack(kind: TrackKind, track: TrackId?) {
        val _ = player.selectTrack(kind, track)
    }

    override fun setSpeed(value: Double) = player.setSpeed(value)
    override fun setVolume(value: Float) = player.setVolume(value)
    override fun setMuted(value: Boolean) = player.setMuted(value)
    override fun setLoop(mode: LoopMode) = player.setLoop(mode)
    override fun setShuffle(enabled: Boolean) = player.setShuffle(enabled)
    override fun setVideoEnabled(enabled: Boolean) = player.setVideoEnabled(enabled)
    override fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) = player.setVariantLimits(maxBitrate, maxVideoHeight)

    override fun attachRenderer(onOverlay: (SubtitleOverlay?) -> Unit): AndroidPlayerViewRenderer =
        MobileAndroidPlayerViewRendererFactory.create(onOverlay, onVideoGeometry = { _, _, _ -> }, onScaleMode = {})
            .also { player.attachRenderer(it) }

    override fun detachRenderer(renderer: AndroidPlayerViewRenderer) = player.detachRenderer(renderer)
    override fun close() {
        focus?.close()
        player.close()
    }

    private companion object {
        val REPLACEABLE = setOf(PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed)
    }
}
