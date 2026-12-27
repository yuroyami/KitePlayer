package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose
import kotlin.test.Test
import kotlin.test.assertEquals

/** The audio session of iOS for each purpose of a sound (#1808). */
class AppleSessionShapeTest {

    private fun shape(purpose: AudioPurpose, mixes: Boolean = false, content: AudioContent = AudioContent.Music): String =
        appleSessionShape(purpose, content, mixes).let { "${it.category} ${it.mode} ${it.options.sorted().joinToString("+")}".trim() }

    @Test
    fun mediaKeepsTheModeOfItsContent() {
        assertEquals("Playback Default", shape(AudioPurpose.Media))
        assertEquals("Playback SpokenAudio", shape(AudioPurpose.Media, content = AudioContent.Speech))
        assertEquals("Playback MoviePlayback MixWithOthers", shape(AudioPurpose.Media, mixes = true, content = AudioContent.Movie))
    }

    @Test
    fun aGameAndANotificationFollowTheSilentSwitchAndLeaveOtherAppsAlone() {
        for (purpose in listOf(AudioPurpose.Game, AudioPurpose.Notification)) {
            for (mixes in listOf(true, false)) assertEquals("Ambient Default", shape(purpose, mixes, AudioContent.Movie))
        }
    }

    @Test
    fun aVoiceMessageGoesToTheEarAndBack() {
        assertEquals("Playback SpokenAudio", shape(AudioPurpose.VoiceMessage))
        assertEquals("PlayAndRecord Default BluetoothA2dp", shape(AudioPurpose.VoiceMessageAtEar))
        assertEquals("PlayAndRecord Default MixWithOthers+BluetoothA2dp", shape(AudioPurpose.VoiceMessageAtEar, mixes = true))
    }

    @Test
    fun anAlarmStopsOtherAppsAndDirectionsTurnThemDown() {
        assertEquals("Playback Default", shape(AudioPurpose.Alarm, content = AudioContent.Movie))
        assertEquals("Playback VoicePrompt DuckOthers+InterruptSpokenAudio", shape(AudioPurpose.Navigation))
        assertEquals("Playback VoicePrompt MixWithOthers", shape(AudioPurpose.Navigation, mixes = true))
    }
}
