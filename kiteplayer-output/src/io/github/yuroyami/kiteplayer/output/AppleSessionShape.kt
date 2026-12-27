package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose

/** The categories of `AVAudioSession` that a player uses (#1808). */
internal enum class AppleSessionCategory { Playback, Ambient, PlayAndRecord }

/** The modes of `AVAudioSession` that a player uses. */
internal enum class AppleSessionMode { Default, SpokenAudio, MoviePlayback, VoicePrompt }

/** The options of `AVAudioSession` that a player uses. */
internal enum class AppleSessionOption { MixWithOthers, DuckOthers, InterruptSpokenAudio, BluetoothA2dp }

/** The category, the mode and the options of the audio session for one sound. */
internal data class AppleSessionShape(
    val category: AppleSessionCategory,
    val mode: AppleSessionMode,
    val options: Set<AppleSessionOption>,
)

/**
 * The session for [content] played for [purpose] (#446, #1808). [mixesWithOthers] is true until the player
 * first plays, so an item that only opened leaves the sound of other apps alone (#436).
 *
 * The ambient category follows the silent switch and always mixes, which is what a game and a
 * notification need. Only a category that records too can play from the earpiece, and it needs no
 * permission for the microphone as long as nothing records. Its headphones over Bluetooth stay with the
 * full quality profile through [AppleSessionOption.BluetoothA2dp].
 */
internal fun appleSessionShape(purpose: AudioPurpose, content: AudioContent, mixesWithOthers: Boolean): AppleSessionShape {
    val mixing = if (mixesWithOthers) setOf(AppleSessionOption.MixWithOthers) else emptySet()
    return when (purpose) {
        AudioPurpose.Media -> AppleSessionShape(
            AppleSessionCategory.Playback,
            when (content) {
                AudioContent.Music -> AppleSessionMode.Default
                AudioContent.Speech -> AppleSessionMode.SpokenAudio
                AudioContent.Movie, AudioContent.Automatic -> AppleSessionMode.MoviePlayback
            },
            mixing,
        )
        AudioPurpose.Alarm -> AppleSessionShape(AppleSessionCategory.Playback, AppleSessionMode.Default, mixing)
        AudioPurpose.VoiceMessage -> AppleSessionShape(AppleSessionCategory.Playback, AppleSessionMode.SpokenAudio, mixing)
        AudioPurpose.VoiceMessageAtEar ->
            AppleSessionShape(AppleSessionCategory.PlayAndRecord, AppleSessionMode.Default, mixing + AppleSessionOption.BluetoothA2dp)
        AudioPurpose.Notification, AudioPurpose.Game ->
            AppleSessionShape(AppleSessionCategory.Ambient, AppleSessionMode.Default, emptySet())
        AudioPurpose.Navigation -> AppleSessionShape(
            AppleSessionCategory.Playback,
            AppleSessionMode.VoicePrompt,
            // An item that only opened turns nothing down yet.
            if (mixesWithOthers) mixing else setOf(AppleSessionOption.DuckOthers, AppleSessionOption.InterruptSpokenAudio),
        )
    }
}
