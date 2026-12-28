package io.github.yuroyami.kiteplayer.view

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// The controls model types are plain classes with hand-written equals, hashCode, toString and copy (#676).
class ControlsValueTypeTest {
    @Test
    fun playerControlsOptionKeepsTheContractOfADataClass() {
        val base = PlayerControlsOption("English", true)
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf("label", "selected"),
            listOf(base.copy(label = "French"), base.copy(selected = false)),
        )
    }

    @Test
    fun playerControlsSnapshotKeepsTheContractOfADataClass() {
        val base = PlayerControlsSnapshot()
        val option = PlayerControlsOption("x", false)
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf(
                "visible", "showsPlay", "hasQueue", "canGoPrevious", "canGoNext", "position", "duration",
                "seekable", "scrubTarget", "fraction", "buffered", "positionText", "durationText", "scrubText",
                "seekBarValueText", "volumeLevel", "muted", "volumeText", "audioTracks", "subtitleTracks",
                "qualities", "speeds", "canFullScreen", "canPictureInPicture", "errorText", "canRetry", "buttons", "hiddenButtons",
                "moreChoices", "chapterText", "chapterMarks", "markerDots", "title", "subtitle", "canGoBack", "skipText", "skipStopText", "locked", "lockText", "canLock", "panels", "panel", "rows", "note", "hidesPointer", "stepLength",
            ),
            listOf(
                base.copy(visible = false), base.copy(showsPlay = false), base.copy(hasQueue = true),
                base.copy(canGoPrevious = true), base.copy(canGoNext = true), base.copy(position = 1.seconds),
                base.copy(duration = 1.seconds), base.copy(seekable = true), base.copy(scrubTarget = 1.seconds),
                base.copy(fraction = 0.5f), base.copy(buffered = listOf(0f..0.5f)), base.copy(positionText = "0:01"),
                base.copy(durationText = "1:00"), base.copy(scrubText = "0:30"), base.copy(seekBarValueText = "0:01"),
                base.copy(volumeLevel = 0.5f), base.copy(muted = true), base.copy(volumeText = "50%"),
                base.copy(audioTracks = listOf(option)), base.copy(subtitleTracks = listOf(option)),
                base.copy(qualities = listOf(option)), base.copy(speeds = listOf(option)),
                base.copy(canFullScreen = true), base.copy(canPictureInPicture = true),
                base.copy(errorText = "You are offline"), base.copy(canRetry = true),
                base.copy(buttons = listOf(PlayerControlsButton("a", "A", PlayerControlsIcon("M0 0h1v1z")) {})),
                base.copy(hiddenButtons = setOf(PlayerControlsStandardButton.Speed)),
                base.copy(moreChoices = mapOf(PlayerControlsMenu.Chapters to listOf(option))), base.copy(chapterText = "One"),
                base.copy(chapterMarks = listOf(0.5f)), base.copy(markerDots = listOf(0.5f)),
                base.copy(title = "A"), base.copy(subtitle = "B"), base.copy(canGoBack = true),
                base.copy(skipText = "C"), base.copy(skipStopText = "D"),
                base.copy(locked = true), base.copy(lockText = "E"), base.copy(canLock = true),
                base.copy(panels = setOf(PlayerControlsPanel.Sound)), base.copy(panel = PlayerControlsPanel.Sound),
                base.copy(rows = listOf(PlayerControlsRow("a", PlayerControlsRowKind.Switch, "A"))),
                base.copy(note = PlayerControlsNote("Volume")), base.copy(hidesPointer = true), base.copy(stepLength = 5.seconds),
            ),
        )
    }

    @Test
    fun theOptionsGrowLikeADataClass() {
        val base = PlayerControlsOptions()
        assertGrowsLikeADataClass(base, base.copy(), listOf("sleepFade", "showsTitle", "shortcuts", "showsSkipButton", "skipPlace", "nextCountdown", "lockKeepsMediaKeys", "soundParts", "subtitleParts", "showsStatistics", "hidesPointer", "wheel",
                "stepLength", "showsStepButtons", "doubleTapSteps", "holdSpeed", "dragsLevels"), listOf(base.copy(sleepFade = 1.seconds), base.copy(showsTitle = false), base.copy(shortcuts = emptyList()), base.copy(showsSkipButton = false), base.copy(skipPlace = PlayerControlsSkipPlace.Start), base.copy(nextCountdown = 5.seconds), base.copy(lockKeepsMediaKeys = false), base.copy(soundParts = setOf(PlayerControlsSoundPart.Delay)), base.copy(subtitleParts = emptySet()), base.copy(showsStatistics = true), base.copy(hidesPointer = false), base.copy(wheel = PlayerControlsWheel.Seek),
                base.copy(stepLength = 5.seconds), base.copy(showsStepButtons = false), base.copy(doubleTapSteps = false),
                base.copy(holdSpeed = null), base.copy(dragsLevels = true)))
    }

    @Test
    fun aNoteGrowsLikeADataClass() {
        val base = PlayerControlsNote("a")
        assertGrowsLikeADataClass(base, base.copy(), listOf("text", "level", "mark", "place"),
            listOf(base.copy(text = "b"), base.copy(level = 0.5f), base.copy(mark = 0.5f), base.copy(place = PlayerControlsNotePlace.Left)))
    }

    @Test
    fun aRowGrowsLikeADataClass() {
        val base = PlayerControlsRow("a", PlayerControlsRowKind.Switch, "A")
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf("key", "kind", "label", "value", "isOn", "step", "lastStep", "textScale", "backgroundColor", "points"),
            listOf(
                base.copy(key = "b"), base.copy(kind = PlayerControlsRowKind.Slider), base.copy(label = "B"), base.copy(value = "1"),
                base.copy(isOn = true), base.copy(step = 1), base.copy(lastStep = 2), base.copy(textScale = 2f), base.copy(backgroundColor = 1), base.copy(points = listOf(1f)),
            ),
        )
    }
}

/**
 * Checks the hand-written members of [base]. [copied], made by `copy()`, is an equal and separate
 * value with the same hash. `toString` lists [names] in order, in the data class format. Each value
 * of [changed] changes one property, in the order of [names], and differs from [base] in equality,
 * hash and text.
 */
internal fun <T : Any> assertGrowsLikeADataClass(base: T, copied: T, names: List<String>, changed: List<T>) {
    assertNotSame(base, copied)
    assertEquals(base, copied)
    assertEquals(base.hashCode(), copied.hashCode())
    assertEquals(names.size, changed.size, "one changed value for each property")
    val simpleName = base::class.simpleName
    val text = base.toString()
    assertTrue(text.startsWith("$simpleName(") && text.endsWith(")"), text)
    var at = 0
    for (name in names) {
        val found = text.indexOf("$name=", at)
        assertTrue(found >= at, "$simpleName.toString lists no $name in order: $text")
        at = found
    }
    for ((index, value) in changed.withIndex()) {
        val where = "$simpleName.${names[index]}"
        assertNotEquals(base, value, "$where does not take part in equals")
        assertNotEquals(text, value.toString(), "$where does not take part in toString")
        assertNotEquals(base.hashCode(), value.hashCode(), "$where does not take part in hashCode")
    }
}
