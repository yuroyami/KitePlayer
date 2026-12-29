package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.ObjectAudio
import io.github.yuroyami.kiteplayer.TrackDynamicRange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The words of the controls in each language (#1697). */
class ControlsWordsTest {

    private val counted = wordTable("en").keys.filter { '.' in it }.map { it.substringBefore('.') }.toSet()

    @Test
    fun noLanguageLacksAWordOrAPluralForm() {
        val plain = wordTable("en").keys.filter { '.' !in it }
        for (language in PlayerControlsStrings.languages) {
            val wanted = plain + counted.flatMap { key -> pluralForms(language).map { "$key.$it" } }
            val table = wordTable(language)
            assertEquals(emptySet(), wanted.toSet() - table.keys, "$language lacks these")
            assertEquals(emptySet(), table.keys - wanted.toSet(), "$language has these for nothing")
            for ((key, phrase) in table) {
                assertTrue(phrase.isNotBlank() && phrase == phrase.trim(), "$language $key")
                val places = Regex("\\{\\d\\}").findAll(phrase).map { it.value }.toSet()
                val english = Regex("\\{\\d\\}").findAll(wordTable("en")[key] ?: "{0}").map { it.value }.toSet()
                // One and two of a thing are words of their own in Arabic.
                if (key.substringAfter('.') !in setOf("one", "two")) assertEquals(english, places, "$language $key: $phrase")
            }
            for (count in 0..200) assertTrue(pluralForm(language, count) in pluralForms(language), "$language $count")
        }
    }

    /** Everything a [PlayerControlsStrings] says, each function asked a few times. */
    private fun PlayerControlsStrings.everything(): List<String> = listOf(
        play, pause, previous, next, seekBar, volume, mute, unmute, audio, subtitles, quality, speed, fullScreen, pictureInPicture,
        showControls, hideControls, subtitlesOff, automaticQuality, time(83.seconds), positionOf(83.seconds, 296.seconds), positionOf(83.seconds, null),
        volumeLevel(0.5f), speedName(1.0), speedName(1.25), exitFullScreen, live, behindLive(83.seconds), more, loading,
        failed(PlaybackError.RuntimeCompromised("x")), retry, stepBack, stepForward, back, shortcuts, nextChapter, previousChapter, toStart, toEnd,
        toTenth, nextPicture, previousPicture, faster, slower, toggleSubtitles, nextSubtitles, nextAudio, skip, skipAd, playNext, nextIn(4), stayHere, stillWatching,
        lock, unlock, lockHint, lockLeave, chapters, chapterName(Chapter(0, 83.seconds, 90.seconds, "The bridge")), chapterName(Chapter(1, 83.seconds, 90.seconds, null)),
        pictureSize, pictureFit, pictureFill, pictureStretch, sleepTimer, sleepOff, sleepAtEnd, sleepAtChapterEnd, sound, nightMode, clearSpeech,
        soundDelay, delay(150.milliseconds), delay((-50).milliseconds), delay(0.minutes), equalizer, equalizerBand(60f), equalizerBand(2_500f),
        decibels(3f), decibels(-1.5f), decibels(0f), subtitleLook, subtitleExample, subtitleSize, subtitlePlace, subtitleHeight(0f), subtitleHeight(0.1f),
        subtitleBackground, subtitleDelay, alignSubtitle, secondSubtitles, resetSettings, close, statistics, softwareDecoder, hardwareDecoder("MediaCodec"),
        copyText, stepBackBy(5.seconds), stepForwardBy(30.seconds), brightness,
    ) + (1..8).map(channelsName) + (1..3).map(channels) + ChapterSkipType.entries.map(skipSection) + PlayerControlsCurve.entries.map(equalizerCurve) +
        PlayerControlsStatistic.entries.map(statistic) + (0..4).map(speechLevel) + (0..12).map(sleepLeft) + listOf(5, 30).flatMap { listOf(sleepMinutes(it), sleepMore(it)) }

    @Test
    fun theEnglishTableSaysWhatTheDefaultsSay() {
        assertEquals(PlayerControlsStrings.Default.everything(), PlayerControlsStrings.of("en-GB").everything())
        assertEquals(PlayerControlsStrings.Default.everything(), PlayerControlsStrings.of("tlh").everything(), "an unknown language is English")
    }

    @Test
    fun noPhraseShowsAPlaceOrAKey() {
        for (language in PlayerControlsStrings.languages) {
            val keys = wordTable("en").keys
            for (phrase in PlayerControlsStrings.of(language).everything()) {
                assertTrue('{' !in phrase && phrase !in keys.filter { it.any(Char::isUpperCase) || '.' in it }, "$language: $phrase")
            }
        }
    }

    @Test
    fun noTwoMenusHaveOneName() {
        for (language in PlayerControlsStrings.languages) with(PlayerControlsStrings.of(language)) {
            val menus = listOf(audio, subtitles, quality, speed, chapters, pictureSize, sleepTimer, sound, subtitleLook, statistics, shortcuts)
            assertEquals(menus.toSet().size, menus.size, "$language: $menus")
        }
    }

    @Test
    fun numbersAndPluralsFollowTheLanguage() {
        val russian = PlayerControlsStrings.of("ru")
        assertEquals(listOf("1 минута", "2 минуты", "5 минут", "11 минут", "21 минута", "112 минут"), listOf(1, 2, 5, 11, 21, 112).map(russian.sleepMinutes))
        val arabic = PlayerControlsStrings.of("ar-EG")
        assertEquals(listOf("دقيقتان", "3 دقائق", "11 دقيقة", "100 دقيقة"), listOf(2, 3, 11, 100).map(arabic.sleepMinutes))
        val french = PlayerControlsStrings.of("fr_CA")
        assertEquals("1,5x", french.speedName(1.5))
        assertEquals("+2,5 dB", french.decibels(2.5f))
        assertEquals("50 pour cent", french.volumeLevel(0.5f))
        assertEquals("Reculer de 10 secondes", french.stepBack)
    }

    @Test
    fun aTagFindsItsLanguage() {
        val tags = mapOf(
            "zh" to "zh-Hans", "zh-CN" to "zh-Hans", "zh-TW" to "zh-Hant", "zh-Hant-HK" to "zh-Hant", "zh_HK" to "zh-Hant",
            "in-ID" to "id", "id" to "id", "pt-PT" to "pt", "DE" to "de", "fra" to "fr", "nl" to null, "" to null, "C" to null,
        )
        for ((tag, language) in tags) assertEquals(language, wordLanguage(tag), tag)
        assertEquals(null, wordLanguage(null))
    }

    @Test
    fun anApplicationReplacesSinglePhrases() {
        val own = PlayerControlsStrings.of("fr", mapOf("play" to "Lire", "sleepMinutes.other" to "{0} min"))
        assertEquals(listOf("Lire", "Pause", "30 min", "1 minute"), listOf(own.play, own.pause, own.sleepMinutes(30), own.sleepMinutes(1)))
        assertEquals("Lecture", PlayerControlsStrings.words("fr")["play"])
        assertTrue(assertFailsWith<IllegalArgumentException> { PlayerControlsStrings.of("fr", mapOf("plya" to "x")) }.message!!.contains("plya"))
    }

    @Test
    fun theWordsOfTheAppStayOneInstanceWhileItsLanguageStays() {
        val german = stringsOfApp("de-AT")
        assertEquals("Vollbild", german.fullScreen)
        assertSame(german, stringsOfApp("de-AT"))
        assertEquals("Tela cheia", stringsOfApp("pt-BR").fullScreen)
        assertSame(PlayerControlsStrings.Default, stringsOfApp(null))
    }

    @Test
    fun aTrackIsNamedInTheLanguage() {
        val track = TrackInfo(TrackId(1), TrackKind.Subtitle, "subrip", language = "ger", title = "Kino", isForced = true)
        val name = PlayerControlsStrings.of("es").trackName(track)
        assertTrue(name.startsWith("Kino (") && name.endsWith(") [forzados]"), name)
        assertEquals("subrip", PlayerControlsStrings.of("es").trackName(track.copy(language = null, title = null, isForced = false)))
    }

    @Test
    fun aTrackIsNamedWithWhatStandsOutInItsFormat() {
        val sound = TrackInfo(TrackId(1), TrackKind.Audio, "eac3", title = "Film", channelLayout = "5.1(side)", objectAudio = ObjectAudio.DolbyAtmos)
        val film = TrackInfo(TrackId(0), TrackKind.Video, "hevc", dynamicRange = TrackDynamicRange.Hdr10Plus, bitDepth = 10)
        for (strings in listOf(PlayerControlsStrings.Default, PlayerControlsStrings.of("ja"))) {
            assertEquals("Film, 5.1, Dolby Atmos", strings.trackName(sound))
            assertEquals("Surround 5.1 (Atmos)", strings.trackName(sound.copy(title = "Surround 5.1 (Atmos)")))
            assertEquals("Film", strings.trackName(sound.copy(channelLayout = "stereo", objectAudio = null)))
            assertEquals("hevc, HDR10+", strings.trackName(film))
            assertEquals("hevc", strings.trackName(film.copy(dynamicRange = TrackDynamicRange.Standard)))
        }
    }
}
