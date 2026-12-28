@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.mutableStateOf
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.view.PanelChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.math.roundToInt
import kotlin.time.Duration

/**
 * A player that writes down every command the controls give, and answers as a player would: a
 * setting it is given shows in its state at once.
 */
internal class ScriptedTarget(snapshot: PlayerSnapshot = PlayerSnapshot(), progress: Progress = Progress()) : ControlsTarget {
    override var volumeCeiling: Float = 1f
    val snapshot = mutableStateOf(snapshot)
    val progress = mutableStateOf(progress)
    val calls = mutableListOf<String>()
    var thumbnails: suspend (Duration) -> StreamThumbnail? = { null }
    var refuseEverything = false

    fun source(scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)): ControlsSource =
        ControlsSource(this, snapshot, progress, scope)

    private fun record(call: String) {
        if (refuseEverything) throw IllegalStateException("the player is closed")
        synchronized(calls) { calls += call }
    }

    fun callsSoFar(): List<String> = synchronized(calls) { calls.toList() }

    override fun position(): Duration = progress.value.position
    override fun play() = record("play")
    override fun pause() = record("pause")
    override fun requestSeek(to: Duration, mode: SeekMode) = record("seek $to $mode")

    private fun thousandths(value: Float): Int = (value * 1000).roundToInt()

    override fun make(change: PanelChange) {
        when (change) {
            is PanelChange.NightMode -> record("night ${change.on}").also { snapshot.value = snapshot.value.copy(nightMode = change.on) }
            is PanelChange.DialogueLevel -> record("speech ${thousandths(change.db)}").also { snapshot.value = snapshot.value.copy(dialogueLevelDb = change.db) }
            is PanelChange.AudioDelay -> record("sound delay ${change.value}").also { snapshot.value = snapshot.value.copy(audioDelay = change.value) }
            is PanelChange.Equalizer -> record("equalizer ${change.value.gainsDb.map { it.roundToInt() }} ${change.value.preampDb.roundToInt()}")
                .also { snapshot.value = snapshot.value.copy(equalizer = change.value) }
            is PanelChange.SubtitleScale -> record("size ${thousandths(change.value)}").also { snapshot.value = snapshot.value.copy(subtitleScale = change.value) }
            is PanelChange.SubtitlePosition -> record("place ${thousandths(change.value)}").also { snapshot.value = snapshot.value.copy(subtitlePosition = change.value) }
            is PanelChange.SubtitleStyle -> record("box ${change.value?.backgroundColor?.toUInt()?.toString(16)}").also { snapshot.value = snapshot.value.copy(subtitleStyle = change.value) }
            is PanelChange.SubtitleDelay -> record("delay ${change.value}").also { snapshot.value = snapshot.value.copy(subtitleDelay = change.value) }
            PanelChange.AlignSubtitle, is PanelChange.SecondSubtitle, PanelChange.CopyText -> error("the player answers $change late")
        }
    }

    override suspend fun alignSubtitle() = record("align")

    override fun setSpeed(value: Double) {
        record("speed $value")
        snapshot.value = snapshot.value.copy(speed = value)
    }

    override fun setVolume(value: Float) {
        record("volume $value")
        snapshot.value = snapshot.value.copy(volume = value)
    }

    override fun setMuted(value: Boolean) {
        record("muted $value")
        snapshot.value = snapshot.value.copy(muted = value)
    }

    override fun setSubtitlePosition(value: Float) {
        record("subtitles $value")
        snapshot.value = snapshot.value.copy(subtitlePosition = value)
    }

    /** The inset the controls asked for, which the snapshot never shows (#648). */
    var insetAsked: Float = 0f

    override fun setControlsInset(bottom: Float) {
        record("inset $bottom")
        insetAsked = bottom
    }

    override fun setSleepTimer(timer: SleepTimer?, fade: Duration) {
        record("sleep $timer $fade")
        snapshot.value = snapshot.value.copy(sleepTimer = timer)
    }

    override fun setVideoScale(mode: VideoScale) {
        record("scale $mode")
        snapshot.value = snapshot.value.copy(videoScale = mode)
    }

    override fun setVideoTransform(value: VideoTransform) {
        record("aspect ${value.aspectOverride?.let { (it * 100).roundToInt() }} zoom ${(value.zoom * 100).roundToInt()}")
        snapshot.value = snapshot.value.copy(videoTransform = value)
    }

    override suspend fun seekToLiveEdge() = record("live")
    override suspend fun stepFrame(direction: io.github.yuroyami.kiteplayer.StepDirection) = record("step $direction")
    override suspend fun skipInterstitial() = record("skip ad")
    override suspend fun next() = record("next")
    override suspend fun previous() = record("previous")
    override suspend fun selectTrack(kind: TrackKind, track: TrackId?) = record("select $kind $track")
    override suspend fun selectSecondarySubtitle(track: TrackId?) = record("second $track")
    override suspend fun selectVariant(index: Int?) = record("variant $index")

    override suspend fun thumbnailAt(position: Duration): StreamThumbnail? {
        record("thumbnail $position")
        return thumbnails(position)
    }
}
