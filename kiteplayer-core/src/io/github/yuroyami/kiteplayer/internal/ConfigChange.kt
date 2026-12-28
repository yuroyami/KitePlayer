package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PlayerConfig

/** What a change of the configuration of a running player takes (#1246), decided from the two values alone. */
internal enum class ConfigChange {
    /** Nothing beyond the new value: the engine reads it as it works, or at its next open. */
    InPlace,

    /** The open item opens again at its position, because its decoders, queues or sound were built with the old value. */
    Reopens,
}

/** The settings that [wanted] changes and that a running player cannot take, by name. */
internal fun PlayerConfig.fixedSettingsChangedBy(wanted: PlayerConfig): List<String> = listOfNotNull(
    "backends.backend".takeIf { backends.backend !== wanted.backends.backend },
    "backends.output".takeIf { backends.output !== wanted.backends.output },
)

/**
 * How [wanted] reaches a player that runs on this configuration. A setting with a setter of its own on
 * the player is [ConfigChange.InPlace], because the engine applies it through that setter.
 */
internal fun PlayerConfig.changeTo(wanted: PlayerConfig): ConfigChange {
    val reopens = hardwareDecode != wanted.hardwareDecode ||
        deinterlace != wanted.deinterlace ||
        decoderTuning != wanted.decoderTuning ||
        frameDrop != wanted.frameDrop ||
        syncMode != wanted.syncMode ||
        // Everything of the sound but what has a setter, and the languages, which only choose at an open.
        audio != wanted.audio.copy(
            preferredLanguages = audio.preferredLanguages,
            preservePitch = audio.preservePitch,
            volumeCeiling = audio.volumeCeiling,
            equalizer = audio.equalizer,
            // The decode lane tells its decoder before the next packet (#1820).
            dolbyCompression = audio.dolbyCompression,
        ) ||
        subtitles.typesetting != wanted.subtitles.typesetting ||
        subtitles.fonts != wanted.subtitles.fonts ||
        subtitles.assColorMatching != wanted.subtitles.assColorMatching ||
        subtitles.hearingImpairedNotes != wanted.subtitles.hearingImpairedNotes ||
        buffer.softTarget != wanted.buffer.softTarget ||
        buffer.videoFrameQueue != wanted.buffer.videoFrameQueue ||
        buffer.stallTimeout != wanted.buffer.stallTimeout ||
        buffer.decoderTimeout != wanted.buffer.decoderTimeout
    return if (reopens) ConfigChange.Reopens else ConfigChange.InPlace
}
