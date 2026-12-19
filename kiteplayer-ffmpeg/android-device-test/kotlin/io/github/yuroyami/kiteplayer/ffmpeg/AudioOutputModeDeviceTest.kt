package io.github.yuroyami.kiteplayer.ffmpeg

import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.AudioConfig
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NeedsPushedMedia
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.output.AndroidOutputBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An output mode the route cannot take plays as PCM, warns once and reports PCM (#1008). On a
 * phone with only its own speaker, passthrough has no receiver (#180) and bit-perfect output has
 * no USB audio device (#432).
 */
@NeedsPushedMedia
internal class AudioOutputModeDeviceTest {

    @Test
    fun passthroughWithNoReceiverPlaysPcmAndWarnsOnce() = refusedPlaysPcm(AudioOutputMode.Passthrough)

    @Test
    fun bitPerfectWithNoUsbDevicePlaysPcmAndWarnsOnce() = refusedPlaysPcm(AudioOutputMode.BitPerfect)

    private fun refusedPlaysPcm(mode: AudioOutputMode) = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: error("no media dir on this device")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(backend = KiteFFmpegMediaBackend(), output = AndroidOutputBackend.withContext(context)),
                audio = AudioConfig(outputMode = mode),
                progressInterval = 50.milliseconds,
            ),
        )
        try {
            withTimeout(30_000) { player.open(MediaItem("$mediaDir/audio-eac3.mkv")) }
            player.play()
            val played = withTimeoutOrNull(10.seconds) {
                while (player.position() < 1.seconds) delay(20)
                true
            }
            assertNotNull(played, "the sound did not play: ${player.state.value.status}, ${player.warningHistory().map { it.warning }}")
            assertEquals(PlaybackStatus.Playing, player.state.value.status)
            val refusals = player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AudioOutputModeRefused>()
            println("OUTPUT MODE DEVICE $mode: ${refusals.map { it.detail }}, output ${player.state.value.audioOutput?.let { "${it.mode} ${it.channels} ch ${it.sampleRate} Hz" }}")
            assertEquals(1, refusals.size, "one refusal warning for $mode: $refusals")
            assertEquals(mode, refusals.single().requested)
            val output = assertNotNull(player.state.value.audioOutput, "no output state while sound plays")
            assertEquals(AudioOutputMode.Pcm, output.mode, "the state must say what the output got")
            assertTrue(output.channels > 0 && output.sampleRate > 0, "the output state names no format: ${output.channels} ch ${output.sampleRate} Hz")
        } finally {
            player.closeAndAwait()
        }
    }
}
