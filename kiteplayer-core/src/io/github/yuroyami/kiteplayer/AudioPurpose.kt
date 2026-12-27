package io.github.yuroyami.kiteplayer

/**
 * What the sound of the player is for (#1808), for [AudioConfig.purpose] and [KitePlayer.setAudioPurpose].
 *
 * It decides which volume of the device the sound follows, what a silent switch does to it, and
 * what happens to the sound of other apps:
 *
 * | Purpose | Android volume | iOS and iPadOS |
 * | --- | --- | --- |
 * | [Media] | media | plays with the silent switch on, and stops other apps |
 * | [Alarm] | alarm | as [Media] |
 * | [Notification] | notification | silent with the silent switch on, and mixes with other apps |
 * | [VoiceMessage] | media | as [Media], and spoken sound of another app pauses the player |
 * | [VoiceMessageAtEar] | call | the earpiece, as in a call |
 * | [Game] | media | silent with the silent switch on, and mixes with other apps |
 * | [Navigation] | navigation | turns other apps down, and pauses their spoken sound |
 *
 * The desktop, the web and macOS have no such choice and ignore it. What a sound holds, music
 * or speech or a film, is [AudioContent].
 */
public enum class AudioPurpose {
    /** Music, films and everything a viewer chose to play. */
    Media,

    /** A sound that wakes or warns, such as an alarm clock or a timer. */
    Alarm,

    /** A short sound that tells of something new. */
    Notification,

    /** A recorded message from a person, on the loudspeaker or in the headphones. */
    VoiceMessage,

    /**
     * A recorded message for a phone held at the ear: it plays from the earpiece, or in the headphones.
     * The app watches the sensor at the ear and moves the message there and back with
     * [KitePlayer.setAudioPurpose].
     */
    VoiceMessageAtEar,

    /** The music and the sounds of a game. */
    Game,

    /** Spoken directions, over the music of another app. */
    Navigation,
}
