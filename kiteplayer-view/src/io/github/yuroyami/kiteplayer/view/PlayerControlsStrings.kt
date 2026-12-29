package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.internal.menuLanguageTag
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Duration

/**
 * Every word of the default controls of a native view. A screen reader reads the same words, the
 * times and the track names included. [of] gives them in one of [languages], [ofApp] in the language
 * of the application, and this constructor takes an application's own, in English where it names none.
 *
 * `KitePlayerControlsLabels` in `kiteplayer-compose-ui` takes one of these, so one translation
 * serves the Compose controls and the native ones.
 */
public class PlayerControlsStrings(
    public val play: String = "Play",
    public val pause: String = "Pause",
    public val previous: String = "Previous",
    public val next: String = "Next",
    public val seekBar: String = "Seek",
    public val volume: String = "Volume",
    public val mute: String = "Mute",
    public val unmute: String = "Unmute",
    public val audio: String = "Audio",
    public val subtitles: String = "Subtitles",
    public val quality: String = "Quality",
    public val speed: String = "Speed",
    public val fullScreen: String = "Full screen",
    public val pictureInPicture: String = "Picture in picture",
    /** What the picture does when tapped while the controls are hidden. */
    public val showControls: String = "Show controls",
    /** What the picture does when tapped while the controls show. */
    public val hideControls: String = "Hide controls",
    /** The first option of the subtitle menu. */
    public val subtitlesOff: String = "Off",
    /** The first option of the quality menu, where the player chooses by itself. */
    public val automaticQuality: String = "Automatic",
    /** A time on screen, `1:23` or `1:02:03` by default. */
    public val time: (Duration) -> String = ::clockText,
    /**
     * What a screen reader says the seek bar stands at, from the position and the duration, which is
     * null for a live item. `1:23 of 4:56` by default.
     */
    public val positionOf: (Duration, Duration?) -> String = ::positionText,
    /** What a screen reader says the volume stands at, from 0 to 1. `50 percent` by default. */
    public val volumeLevel: (Float) -> String = { "${(it * 100).roundToInt()} percent" },
    /**
     * A track in the audio and subtitle menus. By default its title and its language, in the
     * language of the device, as [TrackInfo.label] with `French` for `fre`, then what stands out in its
     * format: `French, 5.1, Dolby Atmos`. A menu adds a detail to names that are equal, such as [channelsName].
     */
    public val trackName: (TrackInfo) -> String = ::trackText,
    /**
     * A quality in the quality menu. Its height, `720p`, by default, else its bitrate. The menu adds
     * a detail to names that are equal, such as the bitrate.
     */
    public val variantName: (StreamVariant) -> String = ::variantText,
    /** A speed in the speed menu. `Normal` for 1 by default, else the factor, `1.5x`. */
    public val speedName: (Double) -> String = ::speedText,
    /** The full screen button while the player is full screen. */
    public val exitFullScreen: String = "Exit full screen",
    /** The button that goes to the live edge of a live stream, and what the time says there. */
    public val live: String = "Live",
    /** The time of a live stream that plays [Duration] behind its live edge. `-1:23` by default. */
    public val behindLive: (Duration) -> String = { "-${clockText(it)}" },
    /** The menu of the buttons that have no place of their own in a narrow player. */
    public val more: String = "More",
    /** What a screen reader says of the mark that shows while the player opens or waits for data. */
    public val loading: String = "Loading",
    /**
     * What the controls say of an item that cannot play. By default a short sentence for each kind of
     * error, such as `You are offline`, with no address in it.
     */
    public val failed: (PlaybackError) -> String = ::failureText,
    /** The button that opens a failed item again. */
    public val retry: String = "Try again",
    /** The channels of an audio track, where two tracks are equal without them. `5.1` for six by default. */
    public val channelsName: (Int) -> String = ::channelsText,
    /** The keys and the buttons of a television that go back and forward by [PlayerControlsModel.SeekStep]. */
    public val stepBack: String = "Back 10 seconds",
    public val stepForward: String = "Forward 10 seconds",
    /** The button that leaves the player. */
    public val back: String = "Back",
    /** The list of the keys that do something. */
    public val shortcuts: String = "Keyboard shortcuts",
    public val nextChapter: String = "Next chapter",
    public val previousChapter: String = "Previous chapter",
    public val toStart: String = "Go to the start",
    public val toEnd: String = "Go to the end",
    /** What the number keys do. */
    public val toTenth: String = "Go to 0 to 90 percent",
    /** The picture after this one, in a paused film. */
    public val nextPicture: String = "Next picture",
    /** The picture before this one, in a paused film. */
    public val previousPicture: String = "Previous picture",
    public val faster: String = "Faster",
    public val slower: String = "Slower",
    public val toggleSubtitles: String = "Subtitles on or off",
    public val nextSubtitles: String = "Next subtitles",
    public val nextAudio: String = "Next audio track",
    /** What the list of the keys calls the key that presses the button to skip. */
    public val skip: String = "Skip",
    /** The button that goes to the end of a chapter of a kind. `Skip intro` for the opening credits by default. */
    public val skipSection: (ChapterSkipType) -> String = ::skipText,
    /** The button that ends an ad. */
    public val skipAd: String = "Skip ad",
    /** The button that opens the next item during the credits. */
    public val playNext: String = "Play next",
    /** The same button while the next item opens by itself in a number of seconds. */
    public val nextIn: (Int) -> String = { "Next in $it" },
    /** The button that stops the countdown to the next item. */
    public val stayHere: String = "Stay here",
    /** The button that asks whether somebody still watches, and goes on. See [io.github.yuroyami.kiteplayer.PlayerConfig.viewerCheck]. */
    public val stillWatching: String = "Still watching? Continue",
    /** The button that locks the controls against touches. */
    public val lock: String = "Lock the controls",
    /** What a screen reader calls the way out of the locked controls. */
    public val unlock: String = "Unlock the controls",
    /** Stands beside the lock after a touch while the controls are locked. */
    public val lockHint: String = "Hold the lock to unlock",
    /** Stands beside the lock after the first way back while the controls are locked. */
    public val lockLeave: String = "Go back once more to leave",
    /** The menu of the chapters. */
    public val chapters: String = "Chapters",
    /** A chapter in the menu. By default its start and its title, or its number without one, as `1:23  The bridge`. */
    public val chapterName: (Chapter) -> String = ::chapterText,
    /** The menu of the ways the picture fills the player. */
    public val pictureSize: String = "Picture size",
    /** The whole picture, with bars where the shapes differ. */
    public val pictureFit: String = "Fit",
    /** A picture that fills the player and loses what does not fit. */
    public val pictureFill: String = "Fill",
    /** A picture drawn out to the shape of the player. */
    public val pictureStretch: String = "Stretch",
    /** The menu of the sleep timer. */
    public val sleepTimer: String = "Sleep timer",
    /** No sleep timer. */
    public val sleepOff: String = "Off",
    /** A sleep timer of a number of minutes. `30 minutes` by default. */
    public val sleepMinutes: (Int) -> String = { "$it minutes" },
    /** The entry that gives a running sleep timer more minutes. `15 more minutes` by default. */
    public val sleepMore: (Int) -> String = { "$it more minutes" },
    /** A sleep timer that pauses when the item ends. */
    public val sleepAtEnd: String = "At the end",
    /** A sleep timer that pauses when the chapter ends. */
    public val sleepAtChapterEnd: String = "At the end of the chapter",
    /** How many minutes the sleep timer still has, less than one as 0. `12 minutes left` by default. */
    public val sleepLeft: (Int) -> String = ::sleepLeftText,
    /** The panel that changes the sound. */
    public val sound: String = "Sound",
    public val nightMode: String = "Night mode",
    /** The slider that makes the voices of a film louder. */
    public val clearSpeech: String = "Clearer speech",
    /** A step of [clearSpeech], from 0 to 3. `Off`, `Low`, `Medium` and `High` by default. */
    public val speechLevel: (Int) -> String = ::speechText,
    /** The slider that moves the sound against the picture. */
    public val soundDelay: String = "Sound delay",
    /** A delay of the sound or the subtitles. `+150 ms` by default. */
    public val delay: (Duration) -> String = ::delayText,
    public val equalizer: String = "Equalizer",
    /** A named curve of the equalizer. */
    public val equalizerCurve: (PlayerControlsCurve) -> String = ::curveText,
    /** The band of the equalizer around a frequency in Hz. `4 kHz` by default. */
    public val equalizerBand: (Float) -> String = ::bandText,
    /** The gain of a band. `+3 dB` by default. */
    public val decibels: (Float) -> String = ::decibelText,
    /** The panel that changes the look and the timing of the subtitles. */
    public val subtitleLook: String = "Subtitle settings",
    /** The line that shows the size and the background of the subtitles. */
    public val subtitleExample: String = "Subtitles look like this",
    public val subtitleSize: String = "Size",
    /** The slider that moves the subtitles up the picture. */
    public val subtitlePlace: String = "Height",
    /** How far up the picture the subtitles stand, from 0 to 1. `Bottom` for 0 by default, else `10 percent up`. */
    public val subtitleHeight: (Float) -> String = ::heightText,
    /** The slider of the dark box behind the subtitles. */
    public val subtitleBackground: String = "Background",
    public val subtitleDelay: String = "Subtitle delay",
    /** The button that starts the nearest subtitle line now. */
    public val alignSubtitle: String = "Press when a voice starts",
    /** The choices of a second subtitle track. */
    public val secondSubtitles: String = "Second subtitles",
    /** The button that sets everything in a panel back. */
    public val resetSettings: String = "Reset",
    /** The button that closes a panel. */
    public val close: String = "Close",
    /** The panel of [PlayerControlsOptions.showsStatistics]. */
    public val statistics: String = "Statistics",
    /** The name of a line of the statistics. */
    public val statistic: (PlayerControlsStatistic) -> String = ::statisticText,
    /** What decodes the picture when the hardware does not. */
    public val softwareDecoder: String = "Software",
    /** What decodes the picture, with the name of the system's decoder. */
    public val hardwareDecoder: (String) -> String = { "Hardware, $it" },
    public val channels: (Int) -> String = { if (it == 1) "1 channel" else "$it channels" },
    /** The button that copies the statistics. */
    public val copyText: String = "Copy as text",
    /** The buttons that go back and forward, for another length than ten seconds. */
    public val stepBackBy: (Duration) -> String = { "Back ${it.inWholeSeconds} seconds" },
    public val stepForwardBy: (Duration) -> String = { "Forward ${it.inWholeSeconds} seconds" },
    /** The brightness of the screen, which [volumeLevel] gives a number. */
    public val brightness: String = "Brightness",
) {
    /** The constructor from before [exitFullScreen], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        play: String = "Play",
        pause: String = "Pause",
        previous: String = "Previous",
        next: String = "Next",
        seekBar: String = "Seek",
        volume: String = "Volume",
        mute: String = "Mute",
        unmute: String = "Unmute",
        audio: String = "Audio",
        subtitles: String = "Subtitles",
        quality: String = "Quality",
        speed: String = "Speed",
        fullScreen: String = "Full screen",
        pictureInPicture: String = "Picture in picture",
        showControls: String = "Show controls",
        hideControls: String = "Hide controls",
        subtitlesOff: String = "Off",
        automaticQuality: String = "Automatic",
        time: (Duration) -> String = ::clockText,
        positionOf: (Duration, Duration?) -> String = ::positionText,
        volumeLevel: (Float) -> String = { "${(it * 100).roundToInt()} percent" },
        trackName: (TrackInfo) -> String = ::trackText,
        variantName: (StreamVariant) -> String = ::variantText,
        speedName: (Double) -> String = ::speedText,
    ) : this(
        play, pause, previous, next, seekBar, volume, mute, unmute, audio, subtitles, quality,
        speed, fullScreen, pictureInPicture, showControls, hideControls, subtitlesOff,
        automaticQuality, time, positionOf, volumeLevel, trackName, variantName, speedName,
        exitFullScreen = "Exit full screen",
    )

    public companion object {
        /** The English words, one instance for every default parameter. */
        public val Default: PlayerControlsStrings = PlayerControlsStrings()

        /** The languages that [of] has words in, as BCP 47 tags (#1697). */
        public val languages: List<String> get() = WORD_LANGUAGES

        /**
         * The words in [language], a BCP 47 tag such as `fr` or `zh-TW`. A region or a script counts for
         * Chinese only, and a language that is not among [languages] gives the English words.
         *
         * [own] replaces single phrases by the keys of [words], such as `mapOf("play" to "Lire")`.
         *
         * @throws IllegalArgumentException for a key in [own] that [words] does not have.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun of(language: String, own: Map<String, String> = emptyMap()): PlayerControlsStrings {
            val known = wordLanguage(language) ?: return stringsOf("en", "en", own)
            return stringsOf(known, language, own)
        }

        /**
         * The words in the language that the application shows itself in, which the views use unless they are
         * given others. Android and the desktop take it from the default `Locale`, Apple's systems from the
         * localizations of the app's bundle, and a web page from its `lang` or else from the browser.
         */
        @JvmStatic
        public fun ofApp(): PlayerControlsStrings = stringsOfApp()

        /**
         * The phrases of [language] by their keys, as [of] takes them. `{0}` stands for a number or a name. A key
         * that ends in `.one` or `.other` is a plural form, and languages have different ones.
         */
        @JvmStatic
        public fun words(language: String): Map<String, String> = wordTable(wordLanguage(language) ?: "en")
    }
}

private fun positionText(position: Duration, duration: Duration?): String =
    if (duration == null) clockText(position) else "${clockText(position)} of ${clockText(duration)}"

private fun speechText(step: Int): String = listOf("Off", "Low", "Medium", "High").getOrElse(step) { "$step" }

private fun delayText(delay: Duration): String {
    val milliseconds = delay.inWholeMilliseconds
    return if (milliseconds > 0) "+$milliseconds ms" else "$milliseconds ms"
}

private fun curveText(curve: PlayerControlsCurve): String = when (curve) {
    PlayerControlsCurve.Flat -> "No change"
    PlayerControlsCurve.MoreBass -> "More bass"
    PlayerControlsCurve.ClearVoice -> "Clear voice"
    PlayerControlsCurve.MoreTreble -> "More treble"
}

private fun statisticText(statistic: PlayerControlsStatistic): String = when (statistic) {
    PlayerControlsStatistic.Video -> "Video"
    PlayerControlsStatistic.Audio -> "Audio"
    PlayerControlsStatistic.Decoder -> "Decoder"
    PlayerControlsStatistic.View -> "Shown in"
    PlayerControlsStatistic.Dropped -> "Dropped pictures"
    PlayerControlsStatistic.Offset -> "Picture against sound"
    PlayerControlsStatistic.Buffer -> "Buffer"
    PlayerControlsStatistic.Network -> "Network"
}

private fun bandText(hertz: Float): String = if (hertz >= 1000) "${decimalText(hertz / 1000.0)} kHz" else "${hertz.roundToInt()} Hz"

private fun decibelText(gain: Float): String = decimalText(gain.toDouble()).let { if (gain > 0) "+$it dB" else "$it dB" }

private fun heightText(up: Float): String = (up * 100).roundToInt().let { if (it == 0) "Bottom" else "$it percent up" }

private fun variantText(variant: StreamVariant): String = variant.height?.let { "${it}p" } ?: bitrateText(variant.bitrate)

internal fun bitrateText(bitrate: Long): String {
    val kilobits = bitrate / 1000
    if (kilobits < 1000) return "$kilobits kbps"
    return "${decimalText(bitrate / 1_000_000.0)} Mbps"
}

@OptIn(KitePlayerInternalApi::class)
private fun trackText(track: TrackInfo): String = buildString {
    val name = menuLanguageTag(track.language)?.let { displayLanguage(it) }
    append(if (name == null) track.label else track.copy(language = name).label)
    appendFormat(track)
}

internal fun channelsText(channels: Int): String = when (channels) {
    1 -> "mono"
    2 -> "stereo"
    6 -> "5.1"
    7 -> "6.1"
    8 -> "7.1"
    else -> "$channels channels"
}

/** The name of the language [tag], a BCP 47 tag, in the language [inLanguage] or else in that of the device, or null when the platform has none. */
internal expect fun displayLanguage(tag: String, inLanguage: String? = null): String?

private fun chapterText(chapter: Chapter): String {
    val title = chapter.title?.takeIf { it.isNotBlank() } ?: "Chapter ${chapter.index + 1}"
    return "${clockText(chapter.start)}  $title"
}

private fun sleepLeftText(minutes: Int): String = when (minutes) {
    0 -> "Less than a minute left"
    1 -> "1 minute left"
    else -> "$minutes minutes left"
}

private fun speedText(speed: Double): String = if (speed == 1.0) "Normal" else "${decimalText(speed)}x"

/** Up to two decimals, without trailing zeros: 1.5, 0.75, 2. */
internal fun decimalText(value: Double): String {
    val hundredths = (value * 100).roundToLong()
    val whole = hundredths / 100
    val rest = hundredths % 100
    return when {
        rest == 0L -> "$whole"
        rest % 10 == 0L -> "$whole.${rest / 10}"
        else -> "$whole.${if (rest < 10) "0$rest" else "$rest"}"
    }
}
