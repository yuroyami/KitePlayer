package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.view.PlayerControlsCurve
import io.github.yuroyami.kiteplayer.view.PlayerControlsStatistic
import io.github.yuroyami.kiteplayer.view.PlayerControlsStrings
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * How [KitePlayerControls] look: the colours and the sizes, in place of a theme. The defaults are
 * white controls over a dark veil, which read over any picture, plain white included.
 */
@Immutable
public class KitePlayerControlsStyle(
    /** The icons and the text. */
    public val contentColor: Color = Color.White,
    /** A control that cannot act now, such as next at the end of a queue. */
    public val disabledColor: Color = Color.White.copy(alpha = 0.38f),
    /** The played part of the seek bar, its thumb, the volume and the mark of a chosen option. */
    public val accentColor: Color = Color.White,
    /** The buffered part of the seek bar. */
    public val bufferedColor: Color = Color.White.copy(alpha = 0.7f),
    /** The rest of the seek bar and of the volume. */
    public val trackColor: Color = Color.White.copy(alpha = 0.42f),
    /**
     * The veil over the picture while the controls show. The default is darker under the bar and the
     * buttons at the bottom. A colour of the application's own is one even veil.
     */
    public val scrimColor: Color = DefaultScrim,
    /** The background of a menu and of the scrub preview. */
    public val menuColor: Color = Color(0xF0202124),
    /** The ring round the control that has the keyboard or D-pad focus. */
    public val focusColor: Color = Color(0xFF8AB4F8),
    /** Each button's touch target. */
    public val buttonSize: Dp = 48.dp,
    /** The play button's touch target. */
    public val playButtonSize: Dp = 64.dp,
    /** Each icon. */
    public val iconSize: Dp = 24.dp,
    /** The thickness of the seek bar's line. */
    public val seekBarThickness: Dp = 4.dp,
    /** The times, the menus and the scrub target. */
    public val textSize: TextUnit = 14.sp,
)

/** Signs reach a contrast of 3 to 1 over plain white with it. */
internal val DefaultScrim: Color = Color.Black.copy(alpha = 0.45f)

/** What comes on top of [DefaultScrim] under the bar, for 4.5 to 1 in the times and 3 to 1 in the seek bar (#1865). */
internal val BottomScrim: Color = Color.Black.copy(alpha = 0.55f)

/**
 * Every word of [KitePlayerControls]. A screen reader reads the same words, the times and the track
 * names included. The controls take those of the language of the application unless they are given
 * others. `KitePlayerControlsLabels(PlayerControlsStrings.of("fr"))` has them in one of the languages of
 * [PlayerControlsStrings.languages], and this constructor takes an application's own, in English where
 * it names none. An application that also has a
 * native player view translates once, and gives both the same [PlayerControlsStrings].
 */
@Immutable
public class KitePlayerControlsLabels(
    public val play: String = DefaultStrings.play,
    public val pause: String = DefaultStrings.pause,
    public val previous: String = DefaultStrings.previous,
    public val next: String = DefaultStrings.next,
    public val seekBar: String = DefaultStrings.seekBar,
    public val volume: String = DefaultStrings.volume,
    public val mute: String = DefaultStrings.mute,
    public val unmute: String = DefaultStrings.unmute,
    public val audio: String = DefaultStrings.audio,
    public val subtitles: String = DefaultStrings.subtitles,
    public val quality: String = DefaultStrings.quality,
    public val speed: String = DefaultStrings.speed,
    public val fullScreen: String = DefaultStrings.fullScreen,
    public val pictureInPicture: String = DefaultStrings.pictureInPicture,
    /** What the picture does when tapped while the controls are hidden. */
    public val showControls: String = DefaultStrings.showControls,
    /** What the picture does when tapped while the controls show. */
    public val hideControls: String = DefaultStrings.hideControls,
    /** The first option of the subtitle menu. */
    public val subtitlesOff: String = DefaultStrings.subtitlesOff,
    /** The first option of the quality menu, where the player chooses by itself. */
    public val automaticQuality: String = DefaultStrings.automaticQuality,
    /** A time on screen, `1:23` or `1:02:03` by default. */
    public val time: (Duration) -> String = DefaultStrings.time,
    /**
     * What a screen reader says the seek bar stands at, from the position and the duration, which is
     * null for a live item. `1:23 of 4:56` by default.
     */
    public val positionOf: (Duration, Duration?) -> String = DefaultStrings.positionOf,
    /** What a screen reader says the volume stands at, from 0 to 1. `50 percent` by default. */
    public val volumeLevel: (Float) -> String = DefaultStrings.volumeLevel,
    /**
     * A track in the audio and subtitle menus. By default its title and its language, in the
     * language of the device, as [TrackInfo.label] with `French` for `fre`, then what stands out in its
     * format: `French, 5.1, Dolby Atmos`. A menu adds a detail to names that are equal, such as [channelsName].
     */
    public val trackName: (TrackInfo) -> String = DefaultStrings.trackName,
    /**
     * A quality in the quality menu. Its height, `720p`, by default, else its bitrate. The menu adds
     * a detail to names that are equal, such as the bitrate.
     */
    public val variantName: (StreamVariant) -> String = DefaultStrings.variantName,
    /** A speed in the speed menu. `Normal` for 1 by default, else the factor, `1.5x`. */
    public val speedName: (Double) -> String = DefaultStrings.speedName,
    /** The full screen button while the player is full screen. */
    public val exitFullScreen: String = DefaultStrings.exitFullScreen,
    /** The button that goes to the live edge of a live stream, and what the time says there. */
    public val live: String = DefaultStrings.live,
    /** The time of a live stream that plays [Duration] behind its live edge. `-1:23` by default. */
    public val behindLive: (Duration) -> String = DefaultStrings.behindLive,
    /** The menu of the buttons that have no place of their own in a narrow player. */
    public val more: String = DefaultStrings.more,
    /** What a screen reader says of the mark that shows while the player opens or waits for data. */
    public val loading: String = DefaultStrings.loading,
    /**
     * What the controls say of an item that cannot play. By default a short sentence for each kind of
     * error, such as `You are offline`, with no address in it.
     */
    public val failed: (PlaybackError) -> String = DefaultStrings.failed,
    /** The button that opens a failed item again. */
    public val retry: String = DefaultStrings.retry,
    /** The channels of an audio track, where two tracks are equal without them. `5.1` for six by default. */
    public val channelsName: (Int) -> String = DefaultStrings.channelsName,
    /** The button that leaves the player. */
    public val back: String = DefaultStrings.back,
    /** The keys that go back and forward by ten seconds, in the list of the keys. */
    public val stepBack: String = DefaultStrings.stepBack,
    public val stepForward: String = DefaultStrings.stepForward,
    /** The list of the keys that do something. */
    public val shortcuts: String = DefaultStrings.shortcuts,
    public val nextChapter: String = DefaultStrings.nextChapter,
    public val previousChapter: String = DefaultStrings.previousChapter,
    public val toStart: String = DefaultStrings.toStart,
    public val toEnd: String = DefaultStrings.toEnd,
    /** What the number keys do. */
    public val toTenth: String = DefaultStrings.toTenth,
    /** The picture after this one, in a paused film. */
    public val nextPicture: String = DefaultStrings.nextPicture,
    /** The picture before this one, in a paused film. */
    public val previousPicture: String = DefaultStrings.previousPicture,
    public val faster: String = DefaultStrings.faster,
    public val slower: String = DefaultStrings.slower,
    public val toggleSubtitles: String = DefaultStrings.toggleSubtitles,
    public val nextSubtitles: String = DefaultStrings.nextSubtitles,
    public val nextAudio: String = DefaultStrings.nextAudio,
    /** What the list of the keys calls the key that presses the button to skip. */
    public val skip: String = DefaultStrings.skip,
    /** The button that goes to the end of a chapter of a kind. `Skip intro` for the opening credits by default. */
    public val skipSection: (ChapterSkipType) -> String = DefaultStrings.skipSection,
    /** The button that ends an ad. */
    public val skipAd: String = DefaultStrings.skipAd,
    /** The button that opens the next item during the credits. */
    public val playNext: String = DefaultStrings.playNext,
    /** The same button while the next item opens by itself in a number of seconds. */
    public val nextIn: (Int) -> String = DefaultStrings.nextIn,
    /** The button that stops the countdown to the next item. */
    public val stayHere: String = DefaultStrings.stayHere,
    /** The button that asks whether somebody still watches, and goes on. See [io.github.yuroyami.kiteplayer.PlayerConfig.viewerCheck]. */
    public val stillWatching: String = DefaultStrings.stillWatching,
    /** The button that locks the controls against touches. */
    public val lock: String = DefaultStrings.lock,
    /** What a screen reader calls the way out of the locked controls. */
    public val unlock: String = DefaultStrings.unlock,
    /** Stands beside the lock after a touch while the controls are locked. */
    public val lockHint: String = DefaultStrings.lockHint,
    /** Stands beside the lock after the first way back while the controls are locked. */
    public val lockLeave: String = DefaultStrings.lockLeave,
    /** The menu of the chapters. */
    public val chapters: String = DefaultStrings.chapters,
    /** A chapter in the menu. By default its start and its title, or its number without one, as `1:23  The bridge`. */
    public val chapterName: (Chapter) -> String = DefaultStrings.chapterName,
    /** The menu of the ways the picture fills the player. */
    public val pictureSize: String = DefaultStrings.pictureSize,
    /** The whole picture, with bars where the shapes differ. */
    public val pictureFit: String = DefaultStrings.pictureFit,
    /** A picture that fills the player and loses what does not fit. */
    public val pictureFill: String = DefaultStrings.pictureFill,
    /** A picture drawn out to the shape of the player. */
    public val pictureStretch: String = DefaultStrings.pictureStretch,
    /** The menu of the sleep timer. */
    public val sleepTimer: String = DefaultStrings.sleepTimer,
    /** No sleep timer. */
    public val sleepOff: String = DefaultStrings.sleepOff,
    /** A sleep timer of a number of minutes. `30 minutes` by default. */
    public val sleepMinutes: (Int) -> String = DefaultStrings.sleepMinutes,
    /** The entry that gives a running sleep timer more minutes. `15 more minutes` by default. */
    public val sleepMore: (Int) -> String = DefaultStrings.sleepMore,
    /** A sleep timer that pauses when the item ends. */
    public val sleepAtEnd: String = DefaultStrings.sleepAtEnd,
    /** A sleep timer that pauses when the chapter ends. */
    public val sleepAtChapterEnd: String = DefaultStrings.sleepAtChapterEnd,
    /** How many minutes the sleep timer still has, less than one as 0. `12 minutes left` by default. */
    public val sleepLeft: (Int) -> String = DefaultStrings.sleepLeft,
    /** The panel that changes the sound. */
    public val sound: String = DefaultStrings.sound,
    public val nightMode: String = DefaultStrings.nightMode,
    /** The slider that makes the voices of a film louder. */
    public val clearSpeech: String = DefaultStrings.clearSpeech,
    /** A step of [clearSpeech], from 0 to 3. `Off`, `Low`, `Medium` and `High` by default. */
    public val speechLevel: (Int) -> String = DefaultStrings.speechLevel,
    /** The slider that moves the sound against the picture. */
    public val soundDelay: String = DefaultStrings.soundDelay,
    /** A delay of the sound or the subtitles. `+150 ms` by default. */
    public val delay: (Duration) -> String = DefaultStrings.delay,
    public val equalizer: String = DefaultStrings.equalizer,
    /** A named curve of the equalizer. */
    public val equalizerCurve: (PlayerControlsCurve) -> String = DefaultStrings.equalizerCurve,
    /** The band of the equalizer around a frequency in Hz. `4 kHz` by default. */
    public val equalizerBand: (Float) -> String = DefaultStrings.equalizerBand,
    /** The gain of a band. `+3 dB` by default. */
    public val decibels: (Float) -> String = DefaultStrings.decibels,
    /** The panel that changes the look and the timing of the subtitles. */
    public val subtitleLook: String = DefaultStrings.subtitleLook,
    /** The line that shows the size and the background of the subtitles. */
    public val subtitleExample: String = DefaultStrings.subtitleExample,
    public val subtitleSize: String = DefaultStrings.subtitleSize,
    /** The slider that moves the subtitles up the picture. */
    public val subtitlePlace: String = DefaultStrings.subtitlePlace,
    /** How far up the picture the subtitles stand, from 0 to 1. `Bottom` for 0 by default, else `10 percent up`. */
    public val subtitleHeight: (Float) -> String = DefaultStrings.subtitleHeight,
    /** The slider of the dark box behind the subtitles. */
    public val subtitleBackground: String = DefaultStrings.subtitleBackground,
    public val subtitleDelay: String = DefaultStrings.subtitleDelay,
    /** The button that starts the nearest subtitle line now. */
    public val alignSubtitle: String = DefaultStrings.alignSubtitle,
    /** The choices of a second subtitle track. */
    public val secondSubtitles: String = DefaultStrings.secondSubtitles,
    /** The button that sets everything in a panel back. */
    public val resetSettings: String = DefaultStrings.resetSettings,
    /** The button that closes a panel. */
    public val close: String = DefaultStrings.close,
    /** The panel of the numbers of the player. */
    public val statistics: String = DefaultStrings.statistics,
    /** The name of a line of the statistics. */
    public val statistic: (PlayerControlsStatistic) -> String = DefaultStrings.statistic,
    /** What decodes the picture when the hardware does not. */
    public val softwareDecoder: String = DefaultStrings.softwareDecoder,
    /** What decodes the picture, with the name of the system's decoder. */
    public val hardwareDecoder: (String) -> String = DefaultStrings.hardwareDecoder,
    public val channels: (Int) -> String = DefaultStrings.channels,
    /** The button that copies the statistics. */
    public val copyText: String = DefaultStrings.copyText,
    /** The buttons that go back and forward, for another length than ten seconds. */
    public val stepBackBy: (Duration) -> String = DefaultStrings.stepBackBy,
    public val stepForwardBy: (Duration) -> String = DefaultStrings.stepForwardBy,
    /** The brightness of the screen, which [volumeLevel] gives a number. */
    public val brightness: String = DefaultStrings.brightness,
) {
    /** The words of [strings], as the native player views take them. */
    public constructor(strings: PlayerControlsStrings) : this(
        play = strings.play, pause = strings.pause, previous = strings.previous,
        next = strings.next, seekBar = strings.seekBar, volume = strings.volume,
        mute = strings.mute, unmute = strings.unmute, audio = strings.audio,
        subtitles = strings.subtitles, quality = strings.quality, speed = strings.speed,
        fullScreen = strings.fullScreen, pictureInPicture = strings.pictureInPicture,
        showControls = strings.showControls, hideControls = strings.hideControls,
        subtitlesOff = strings.subtitlesOff, automaticQuality = strings.automaticQuality,
        time = strings.time, positionOf = strings.positionOf, volumeLevel = strings.volumeLevel,
        trackName = strings.trackName, variantName = strings.variantName,
        speedName = strings.speedName, exitFullScreen = strings.exitFullScreen, live = strings.live,
        behindLive = strings.behindLive, more = strings.more, loading = strings.loading,
        failed = strings.failed, retry = strings.retry, channelsName = strings.channelsName,
        stepBack = strings.stepBack, stepForward = strings.stepForward, shortcuts = strings.shortcuts,
        nextChapter = strings.nextChapter, previousChapter = strings.previousChapter,
        toStart = strings.toStart, toEnd = strings.toEnd, toTenth = strings.toTenth,
        nextPicture = strings.nextPicture, previousPicture = strings.previousPicture,
        faster = strings.faster, slower = strings.slower, toggleSubtitles = strings.toggleSubtitles,
        nextSubtitles = strings.nextSubtitles, nextAudio = strings.nextAudio,
        lock = strings.lock, unlock = strings.unlock, lockHint = strings.lockHint, lockLeave = strings.lockLeave,
        skip = strings.skip, skipSection = strings.skipSection, skipAd = strings.skipAd, playNext = strings.playNext,
        nextIn = strings.nextIn, stayHere = strings.stayHere, stillWatching = strings.stillWatching,
        back = strings.back, chapters = strings.chapters, chapterName = strings.chapterName,
        pictureSize = strings.pictureSize, pictureFit = strings.pictureFit,
        pictureFill = strings.pictureFill, pictureStretch = strings.pictureStretch,
        sleepTimer = strings.sleepTimer, sleepOff = strings.sleepOff,
        sleepMinutes = strings.sleepMinutes, sleepMore = strings.sleepMore,
        sleepAtEnd = strings.sleepAtEnd, sleepAtChapterEnd = strings.sleepAtChapterEnd,
        sleepLeft = strings.sleepLeft,
        sound = strings.sound, nightMode = strings.nightMode, clearSpeech = strings.clearSpeech, speechLevel = strings.speechLevel,
        soundDelay = strings.soundDelay, delay = strings.delay, equalizer = strings.equalizer, equalizerCurve = strings.equalizerCurve,
        equalizerBand = strings.equalizerBand, decibels = strings.decibels, subtitleLook = strings.subtitleLook, subtitleExample = strings.subtitleExample,
        subtitleSize = strings.subtitleSize, subtitlePlace = strings.subtitlePlace, subtitleHeight = strings.subtitleHeight, subtitleBackground = strings.subtitleBackground,
        subtitleDelay = strings.subtitleDelay, alignSubtitle = strings.alignSubtitle, secondSubtitles = strings.secondSubtitles, resetSettings = strings.resetSettings,
        close = strings.close,
        statistics = strings.statistics, statistic = strings.statistic, softwareDecoder = strings.softwareDecoder,
        hardwareDecoder = strings.hardwareDecoder, channels = strings.channels, copyText = strings.copyText,
        stepBackBy = strings.stepBackBy, stepForwardBy = strings.stepForwardBy, brightness = strings.brightness,
    )

    /** The constructor from before [exitFullScreen], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        play: String = DefaultStrings.play,
        pause: String = DefaultStrings.pause,
        previous: String = DefaultStrings.previous,
        next: String = DefaultStrings.next,
        seekBar: String = DefaultStrings.seekBar,
        volume: String = DefaultStrings.volume,
        mute: String = DefaultStrings.mute,
        unmute: String = DefaultStrings.unmute,
        audio: String = DefaultStrings.audio,
        subtitles: String = DefaultStrings.subtitles,
        quality: String = DefaultStrings.quality,
        speed: String = DefaultStrings.speed,
        fullScreen: String = DefaultStrings.fullScreen,
        pictureInPicture: String = DefaultStrings.pictureInPicture,
        showControls: String = DefaultStrings.showControls,
        hideControls: String = DefaultStrings.hideControls,
        subtitlesOff: String = DefaultStrings.subtitlesOff,
        automaticQuality: String = DefaultStrings.automaticQuality,
        time: (Duration) -> String = DefaultStrings.time,
        positionOf: (Duration, Duration?) -> String = DefaultStrings.positionOf,
        volumeLevel: (Float) -> String = DefaultStrings.volumeLevel,
        trackName: (TrackInfo) -> String = DefaultStrings.trackName,
        variantName: (StreamVariant) -> String = DefaultStrings.variantName,
        speedName: (Double) -> String = DefaultStrings.speedName,
    ) : this(
        play, pause, previous, next, seekBar, volume, mute, unmute, audio, subtitles, quality,
        speed, fullScreen, pictureInPicture, showControls, hideControls, subtitlesOff,
        automaticQuality, time, positionOf, volumeLevel, trackName, variantName, speedName,
        exitFullScreen = DefaultStrings.exitFullScreen,
    )

    /** These words as the shared rules of the controls take them. */
    internal val strings: PlayerControlsStrings = PlayerControlsStrings(
        play = play, pause = pause, previous = previous, next = next, seekBar = seekBar,
        volume = volume, mute = mute, unmute = unmute, audio = audio, subtitles = subtitles,
        quality = quality, speed = speed, fullScreen = fullScreen,
        pictureInPicture = pictureInPicture, showControls = showControls,
        hideControls = hideControls, subtitlesOff = subtitlesOff,
        automaticQuality = automaticQuality, time = time, positionOf = positionOf,
        volumeLevel = volumeLevel, trackName = trackName, variantName = variantName,
        speedName = speedName, exitFullScreen = exitFullScreen, live = live,
        behindLive = behindLive, more = more, loading = loading, failed = failed, retry = retry,
        channelsName = channelsName,
        stepBack = stepBack, stepForward = stepForward, shortcuts = shortcuts, nextChapter = nextChapter,
        previousChapter = previousChapter, toStart = toStart, toEnd = toEnd, toTenth = toTenth,
        nextPicture = nextPicture, previousPicture = previousPicture, faster = faster, slower = slower,
        toggleSubtitles = toggleSubtitles, nextSubtitles = nextSubtitles, nextAudio = nextAudio,
        lock = lock, unlock = unlock, lockHint = lockHint, lockLeave = lockLeave,
        skip = skip, skipSection = skipSection, skipAd = skipAd, playNext = playNext, nextIn = nextIn, stayHere = stayHere,
        stillWatching = stillWatching,
        back = back, chapters = chapters, chapterName = chapterName, pictureSize = pictureSize,
        pictureFit = pictureFit, pictureFill = pictureFill, pictureStretch = pictureStretch,
        sleepTimer = sleepTimer, sleepOff = sleepOff, sleepMinutes = sleepMinutes,
        sleepMore = sleepMore, sleepAtEnd = sleepAtEnd, sleepAtChapterEnd = sleepAtChapterEnd,
        sleepLeft = sleepLeft,
        sound = sound, nightMode = nightMode, clearSpeech = clearSpeech, speechLevel = speechLevel,
        soundDelay = soundDelay, delay = delay, equalizer = equalizer, equalizerCurve = equalizerCurve,
        equalizerBand = equalizerBand, decibels = decibels, subtitleLook = subtitleLook, subtitleExample = subtitleExample,
        subtitleSize = subtitleSize, subtitlePlace = subtitlePlace, subtitleHeight = subtitleHeight, subtitleBackground = subtitleBackground,
        subtitleDelay = subtitleDelay, alignSubtitle = alignSubtitle, secondSubtitles = secondSubtitles, resetSettings = resetSettings,
        close = close,
        statistics = statistics, statistic = statistic, softwareDecoder = softwareDecoder,
        hardwareDecoder = hardwareDecoder, channels = channels, copyText = copyText,
        stepBackBy = stepBackBy, stepForwardBy = stepForwardBy, brightness = brightness,
    )
}

/** The English words, which the native views have too. */
private val DefaultStrings: PlayerControlsStrings get() = PlayerControlsStrings.Default

/** The words in the language of the application, one instance while it stays, so a default never defeats Compose's skipping. */
internal val DefaultControlsLabels: KitePlayerControlsLabels
    get() {
        val strings = PlayerControlsStrings.ofApp()
        appLabels?.let { (known, labels) -> if (known === strings) return labels }
        return KitePlayerControlsLabels(strings).also { appLabels = strings to it }
    }

@Volatile
private var appLabels: Pair<PlayerControlsStrings, KitePlayerControlsLabels>? = null

/** One instance for every default parameter, so a default never defeats Compose's skipping. */
internal val DefaultControlsStyle: KitePlayerControlsStyle = KitePlayerControlsStyle()
