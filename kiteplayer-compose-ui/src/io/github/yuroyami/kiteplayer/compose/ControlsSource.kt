@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStats
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import io.github.yuroyami.kiteplayer.view.PanelChange
import io.github.yuroyami.kiteplayer.view.make
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** The player commands the controls give, so the state holders can be tested against a script. */
internal interface ControlsTarget {
    val volumeCeiling: Float
    fun position(): Duration
    fun play()
    fun pause()
    fun requestSeek(to: Duration, mode: SeekMode)
    fun setSpeed(value: Double)
    fun setVolume(value: Float)
    fun setMuted(value: Boolean)
    fun setSubtitlePosition(value: Float)

    /** Keeps subtitles above the controls, which cover [bottom] of the output, or none for 0 (#648). */
    fun setControlsInset(bottom: Float)
    fun setSleepTimer(timer: SleepTimer?, fade: Duration)
    fun setVideoScale(mode: VideoScale)
    fun setVideoTransform(value: VideoTransform)

    /** Makes a change of a panel that the player takes at once. */
    fun make(change: PanelChange)
    suspend fun alignSubtitle()
    suspend fun seekToLiveEdge()
    suspend fun stepFrame(direction: StepDirection)
    suspend fun skipInterstitial()
    suspend fun next()

    /** [next] at the end of the countdown, which no viewer pressed. */
    suspend fun nextByItself() = next()

    /** The viewer touched, pressed or turned something (#1790). */
    fun viewerActed() = Unit
    suspend fun previous()
    suspend fun selectTrack(kind: TrackKind, track: TrackId?)
    suspend fun selectSecondarySubtitle(track: TrackId?)
    suspend fun selectVariant(index: Int?)
    suspend fun thumbnailAt(position: Duration): StreamThumbnail?
}

private class PlayerTarget(private val player: KitePlayer) : ControlsTarget {
    private val presses = ViewerPresses(player)
    override val volumeCeiling: Float get() = player.volumeCeiling
    override fun position(): Duration = player.position()
    override fun play() = player.play()
    override fun pause() = player.pause(PauseReason.Viewer)
    override fun requestSeek(to: Duration, mode: SeekMode) = presses.requestSeek(to, mode)
    override fun setSpeed(value: Double) = presses.setSpeed(value)
    override fun setVolume(value: Float) = player.setVolume(value)
    override fun setMuted(value: Boolean) = player.setMuted(value)
    override fun setSubtitlePosition(value: Float) = player.setSubtitlePosition(value)

    override fun setControlsInset(bottom: Float) = player.setControlsInset(bottom)
    override fun setSleepTimer(timer: SleepTimer?, fade: Duration) = player.setSleepTimer(timer, fade)
    override fun setVideoScale(mode: VideoScale) = player.setVideoScale(mode)
    override fun setVideoTransform(value: VideoTransform) = player.setVideoTransform(value)

    override fun make(change: PanelChange) = player.make(change)

    override suspend fun alignSubtitle() = player.alignSubtitle()
    override suspend fun seekToLiveEdge() {
        presses.seekToLiveEdge()
    }
    override suspend fun stepFrame(direction: StepDirection) = presses.stepFrame(direction)
    override suspend fun skipInterstitial() {
        val _ = player.skipInterstitial()
    }
    override suspend fun next() = presses.next()
    override suspend fun nextByItself() = presses.nextByItself()
    override fun viewerActed() = player.reportViewerAct()
    override suspend fun previous() = presses.previousOrRestart()
    override suspend fun selectTrack(kind: TrackKind, track: TrackId?) {
        player.selectTrack(kind, track)
    }
    override suspend fun selectSecondarySubtitle(track: TrackId?) {
        player.selectSecondarySubtitle(track)
    }
    override suspend fun selectVariant(index: Int?) = player.selectVariant(index)
    override suspend fun thumbnailAt(position: Duration): StreamThumbnail? = player.thumbnailAt(position)
}

/**
 * What every state holder reads and calls: the player's state as Compose state, and its commands.
 *
 * A command the player refuses, because nothing is open, the queue has no next item or the player
 * has closed, is logged through `KiteLog` and otherwise ignored: a control has nobody to throw to.
 */
internal class ControlsSource(
    val target: ControlsTarget,
    private val snapshotState: State<PlayerSnapshot>,
    private val progressState: State<Progress>,
    /**
     * Runs the commands that wait for the player, such as a move to the next item. It is not the
     * composition's scope on purpose: leaving the screen while the next item opens would cancel the
     * wait, and the player stops an open whose caller was cancelled.
     */
    private val commands: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val interstitialState: State<InterstitialPlayback?>? = null,
    /** The statistics, which only their panel reads. */
    val stats: () -> PlaybackStats = { PlaybackStats() },
) {
    val snapshot: PlayerSnapshot get() = snapshotState.value
    val progress: Progress get() = progressState.value
    val interstitial: InterstitialPlayback? get() = interstitialState?.value

    /** [byViewer] is false for what the controls do by themselves. */
    fun send(name: String, byViewer: Boolean = true, command: ControlsTarget.() -> Unit) {
        if (byViewer) target.viewerActed()
        try {
            target.command()
        } catch (refused: IllegalStateException) {
            refusedCommand(name, refused)
        } catch (refused: IllegalArgumentException) {
            refusedCommand(name, refused)
        }
    }

    fun launch(name: String, byViewer: Boolean = true, command: suspend ControlsTarget.() -> Unit): Job {
        if (byViewer) target.viewerActed()
        return commands.launch {
            try {
                target.command()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: Exception) {
                refusedCommand(name, refused)
            }
        }
    }

    private fun refusedCommand(name: String, error: Exception) {
        KiteLog.log(LOG_TAG, "the player refused $name from the controls: ${error.message}")
    }
}

private const val LOG_TAG = "KitePlayerControls"

@Composable
internal fun rememberControlsSource(player: KitePlayer): ControlsSource {
    val snapshot = player.state.collectAsState()
    val progress = player.progress.collectAsState()
    val interstitial = player.interstitial.collectAsState()
    return remember(player, snapshot, progress, interstitial) {
        ControlsSource(PlayerTarget(player), snapshot, progress, interstitialState = interstitial, stats = { player.stats.value })
    }
}
