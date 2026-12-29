@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.ObjectAudio
import io.github.yuroyami.kiteplayer.TrackDynamicRange
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.internal.menuLanguageTag
import io.github.yuroyami.kiteplayer.view.words.Arabic
import io.github.yuroyami.kiteplayer.view.words.English
import io.github.yuroyami.kiteplayer.view.words.French
import io.github.yuroyami.kiteplayer.view.words.German
import io.github.yuroyami.kiteplayer.view.words.Hindi
import io.github.yuroyami.kiteplayer.view.words.Indonesian
import io.github.yuroyami.kiteplayer.view.words.Japanese
import io.github.yuroyami.kiteplayer.view.words.Korean
import io.github.yuroyami.kiteplayer.view.words.Portuguese
import io.github.yuroyami.kiteplayer.view.words.Russian
import io.github.yuroyami.kiteplayer.view.words.SimplifiedChinese
import io.github.yuroyami.kiteplayer.view.words.Spanish
import io.github.yuroyami.kiteplayer.view.words.TraditionalChinese
import io.github.yuroyami.kiteplayer.view.words.Turkish
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/*
 * The words of the controls in other languages (#1697). Each language is a table of lines in the folder
 * `words`, a key and its phrase. `{0}` stands for a number or a name, and a phrase with a number has a line
 * for each plural form of its language.
 */

/** The BCP 47 tags of the languages that [wordTable] has, English first. */
internal val WORD_LANGUAGES: List<String> =
    listOf("en", "es", "fr", "de", "pt", "ar", "ru", "tr", "zh-Hans", "zh-Hant", "ja", "ko", "hi", "id")

/** The language of [WORD_LANGUAGES] that a reader of [tag] reads, or null. */
internal fun wordLanguage(tag: String?): String? {
    val parts = (menuLanguageTag(tag) ?: tag ?: return null).split('-', '_')
    return when (val language = parts.first().lowercase()) {
        "zh" -> if (parts.drop(1).any { it.lowercase() in TRADITIONAL }) "zh-Hant" else "zh-Hans"
        // What Java called Indonesian for a long time.
        "in" -> "id"
        else -> language.takeIf { it in WORD_LANGUAGES }
    }
}

private val TRADITIONAL = setOf("hant", "tw", "hk", "mo")

/** The keys and the phrases of [language], one of [WORD_LANGUAGES]. */
internal fun wordTable(language: String): Map<String, String> = when (language) {
    "es" -> Spanish
    "fr" -> French
    "de" -> German
    "pt" -> Portuguese
    "ar" -> Arabic
    "ru" -> Russian
    "tr" -> Turkish
    "zh-Hans" -> SimplifiedChinese
    "zh-Hant" -> TraditionalChinese
    "ja" -> Japanese
    "ko" -> Korean
    "hi" -> Hindi
    "id" -> Indonesian
    else -> English
}.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

/** The plural forms that [language] tells apart for whole numbers, by the names that Unicode gives them. */
internal fun pluralForms(language: String): List<String> = when (language) {
    "zh-Hans", "zh-Hant", "ja", "ko", "id" -> listOf("other")
    "ru" -> listOf("one", "few", "many")
    "ar" -> listOf("zero", "one", "two", "few", "many", "other")
    else -> listOf("one", "other")
}

/** The form of [pluralForms] that [count] takes in [language]. */
internal fun pluralForm(language: String, count: Int): String {
    val hundredth = count % 100
    val tenth = count % 10
    return when (language) {
        "zh-Hans", "zh-Hant", "ja", "ko", "id" -> "other"
        "fr", "pt", "hi" -> if (count in 0..1) "one" else "other"
        "ru" -> when {
            tenth == 1 && hundredth != 11 -> "one"
            tenth in 2..4 && hundredth !in 12..14 -> "few"
            else -> "many"
        }
        "ar" -> when {
            count == 0 -> "zero"
            count == 1 -> "one"
            count == 2 -> "two"
            hundredth in 3..10 -> "few"
            hundredth in 11..99 -> "many"
            else -> "other"
        }
        else -> if (count == 1) "one" else "other"
    }
}

/** The phrases of one language, with an application's own in place of some. */
private class Words(val language: String, private val own: Map<String, String>) {
    private val table = wordTable(language)
    private val english = if (language == "en") table else wordTable("en")

    operator fun get(key: String): String = own[key] ?: table[key] ?: english[key] ?: key

    fun with(key: String, vararg values: String): String {
        var text = get(key)
        values.forEachIndexed { index, value -> text = text.replace("{$index}", value) }
        return text
    }

    fun count(key: String, count: Int): String = with("$key.${pluralForm(language, count)}", "$count")

    /** [text], a number written in English, as the language writes it. */
    fun number(text: String): String = text.replace(".", get("decimal"))

    fun percent(part: Float): String = with("percent", "${(part * 100).roundToInt()}")

    fun knows(key: String): Boolean = key in table || key in english
}

/** What [PlayerControlsStrings.of] answers for one of [WORD_LANGUAGES]. [tag] is the language as it was asked for. */
internal fun stringsOf(language: String, tag: String, own: Map<String, String>): PlayerControlsStrings {
    val words = Words(language, own)
    for (key in own.keys) require(words.knows(key)) { "the controls have no word named $key" }
    val step = PlayerControlsModel.SeekStep
    return PlayerControlsStrings(
        play = words["play"], pause = words["pause"], previous = words["previous"], next = words["next"],
        seekBar = words["seekBar"], volume = words["volume"], mute = words["mute"], unmute = words["unmute"],
        audio = words["audio"], subtitles = words["subtitles"], quality = words["quality"], speed = words["speed"],
        fullScreen = words["fullScreen"], pictureInPicture = words["pictureInPicture"],
        showControls = words["showControls"], hideControls = words["hideControls"],
        subtitlesOff = words["subtitlesOff"], automaticQuality = words["automaticQuality"],
        positionOf = { position, duration ->
            if (duration == null) clockText(position) else words.with("positionOf", clockText(position), clockText(duration))
        },
        volumeLevel = words::percent,
        trackName = { trackName(it, words, tag) },
        speedName = { if (it == 1.0) words["speedNormal"] else words.number(decimalText(it)) + "x" },
        exitFullScreen = words["exitFullScreen"], live = words["live"], more = words["more"], loading = words["loading"],
        failed = { words[failureKey(it)] },
        retry = words["retry"],
        channelsName = {
            when (it) {
                1 -> words["mono"]
                2 -> words["stereo"]
                6, 7, 8 -> channelsText(it)
                else -> words.count("channels", it)
            }
        },
        stepBack = words.count("stepBackBy", step.inWholeSeconds.toInt()),
        stepForward = words.count("stepForwardBy", step.inWholeSeconds.toInt()),
        back = words["back"], shortcuts = words["shortcuts"], nextChapter = words["nextChapter"],
        previousChapter = words["previousChapter"], toStart = words["toStart"], toEnd = words["toEnd"],
        toTenth = words["toTenth"], nextPicture = words["nextPicture"], previousPicture = words["previousPicture"],
        faster = words["faster"], slower = words["slower"], toggleSubtitles = words["toggleSubtitles"],
        nextSubtitles = words["nextSubtitles"], nextAudio = words["nextAudio"], skip = words["skip"],
        skipSection = { words[skipKey(it)] },
        skipAd = words["skipAd"], playNext = words["playNext"], stillWatching = words["stillWatching"],
        nextIn = { words.with("nextIn", "$it") },
        stayHere = words["stayHere"], lock = words["lock"], unlock = words["unlock"],
        lockHint = words["lockHint"], lockLeave = words["lockLeave"], chapters = words["chapters"],
        chapterName = { chapter ->
            val title = chapter.title?.takeIf { it.isNotBlank() } ?: words.with("chapter", "${chapter.index + 1}")
            "${clockText(chapter.start)}  $title"
        },
        pictureSize = words["pictureSize"], pictureFit = words["pictureFit"], pictureFill = words["pictureFill"],
        pictureStretch = words["pictureStretch"], sleepTimer = words["sleepTimer"], sleepOff = words["off"],
        sleepMinutes = { words.count("sleepMinutes", it) },
        sleepMore = { words.count("sleepMore", it) },
        sleepAtEnd = words["sleepAtEnd"], sleepAtChapterEnd = words["sleepAtChapterEnd"],
        sleepLeft = { if (it == 0) words["sleepLeftLast"] else words.count("sleepLeft", it) },
        sound = words["sound"], nightMode = words["nightMode"], clearSpeech = words["clearSpeech"],
        speechLevel = { step -> listOf("off", "speechLow", "speechMedium", "speechHigh").getOrNull(step)?.let(words::get) ?: "$step" },
        soundDelay = words["soundDelay"],
        delay = { words.with("milliseconds", signed(it.inWholeMilliseconds > 0, "${it.inWholeMilliseconds}")) },
        equalizer = words["equalizer"],
        equalizerCurve = { words["curve${it.name}"] },
        equalizerBand = {
            if (it >= 1000) words.with("kilohertz", words.number(decimalText(it / 1000.0))) else words.with("hertz", "${it.roundToInt()}")
        },
        decibels = { words.with("decibels", signed(it > 0, words.number(decimalText(it.toDouble())))) },
        subtitleLook = words["subtitleLook"], subtitleExample = words["subtitleExample"], subtitleSize = words["subtitleSize"],
        subtitlePlace = words["subtitlePlace"],
        subtitleHeight = { up -> (up * 100).roundToInt().let { if (it == 0) words["subtitleBottom"] else words.with("subtitleUp", "$it") } },
        subtitleBackground = words["subtitleBackground"], subtitleDelay = words["subtitleDelay"],
        alignSubtitle = words["alignSubtitle"], secondSubtitles = words["secondSubtitles"],
        resetSettings = words["resetSettings"], close = words["close"], statistics = words["statistics"],
        statistic = { words["stat${it.name}"] },
        softwareDecoder = words["softwareDecoder"],
        hardwareDecoder = { words.with("hardwareDecoder", it) },
        channels = { words.count("channels", it) },
        copyText = words["copyText"],
        stepBackBy = { words.count("stepBackBy", it.inWholeSeconds.toInt()) },
        stepForwardBy = { words.count("stepForwardBy", it.inWholeSeconds.toInt()) },
        brightness = words["brightness"],
    )
}

private fun signed(positive: Boolean, number: String): String = if (positive) "+$number" else number

/** As [TrackInfo.label], with the language's name and the notes in the language of [words]. */
private fun trackName(track: TrackInfo, words: Words, tag: String): String = buildString {
    val language = menuLanguageTag(track.language)?.let { displayLanguage(it, tag) } ?: track.language
    val title = track.title
    append(title ?: language ?: track.codec)
    if (title != null && language != null) append(" (").append(language).append(")")
    if (track.isForced) append(" [").append(words["trackForced"]).append("]")
    if (track.isCommentary && title?.contains("comment", ignoreCase = true) != true) append(" [").append(words["trackCommentary"]).append("]")
    if (track.isHearingImpaired) append(" [").append(words["trackHearingImpaired"]).append("]")
    if (track.isVisualImpaired) append(" [").append(words["trackDescribed"]).append("]")
    if (track.isKaraoke) append(" [").append(words["trackKaraoke"]).append("]")
    appendFormat(track)
}

/**
 * What is worth a word about the format of [track] (#1777), such as `, 5.1, Dolby Atmos` or `, HDR10+`, unless the name before it
 * has that word. Each is a name or a number that reads the same in every language.
 */
internal fun StringBuilder.appendFormat(track: TrackInfo) {
    val said = toString()
    val layout = track.channelLayout?.substringBefore('(')?.takeIf { it.isNotEmpty() && it.all { char -> char.isDigit() || char == '.' } }
    val objects = when (track.objectAudio) {
        ObjectAudio.DolbyAtmos -> "Dolby Atmos"
        ObjectAudio.DtsX -> "DTS:X"
        null -> null
    }
    val range = when (track.dynamicRange) {
        TrackDynamicRange.Hdr10 -> "HDR10"
        TrackDynamicRange.Hdr10Plus -> "HDR10+"
        TrackDynamicRange.Hlg -> "HLG"
        TrackDynamicRange.DolbyVision -> "Dolby Vision"
        TrackDynamicRange.Standard, null -> null
    }
    for (word in listOfNotNull(layout, objects, range)) if (!said.contains(word.removePrefix("Dolby "), ignoreCase = true)) append(", ").append(word)
}

private fun skipKey(type: ChapterSkipType): String = when (type) {
    ChapterSkipType.OpeningCredits -> "skipIntro"
    ChapterSkipType.EndCredits -> "skipCredits"
    ChapterSkipType.Recap -> "skipRecap"
    ChapterSkipType.NextPreview, ChapterSkipType.Preview -> "skipPreview"
    ChapterSkipType.Advertisement -> "skipAd"
    ChapterSkipType.Intermission -> "skipIntermission"
}

/** The last answer of [PlayerControlsStrings.ofApp], one instance while the language stays, so that Compose can skip. */
@Volatile
private var appStrings: Pair<String?, PlayerControlsStrings>? = null

internal fun stringsOfApp(tag: String? = appLanguage()): PlayerControlsStrings {
    appStrings?.let { (known, strings) -> if (known == tag) return strings }
    return (tag?.let { PlayerControlsStrings.of(it) } ?: PlayerControlsStrings.Default).also { appStrings = tag to it }
}

/** The language that the application shows itself in, a BCP 47 tag, or null when the platform does not say. */
internal expect fun appLanguage(): String?
