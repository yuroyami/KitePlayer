package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import io.github.yuroyami.kiteplayer.view.PlayerControlsSoundPart
import io.github.yuroyami.kiteplayer.view.PlayerControlsStrings
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The controls in every language, at the width of a small phone (#1697): no phrase is cut off, and the menus and panels
 * open under their names. With `KITEPLAYER_PICTURES` set to a folder, the pictures are kept there.
 */
@OptIn(ExperimentalTestApi::class)
class ControlsWordsPictureTest {

    private val film = PlayerSnapshot(
        status = PlaybackStatus.Paused, duration = 100.seconds, seekable = true, videoSize = VideoSize(640, 360),
        queue = List(3) { MediaItem("item$it.mp4") }, queueIndex = 1,
        chapters = List(3) { Chapter(it, (it * 30).seconds, (it * 30 + 30).seconds, null) },
        tracks = Tracks(
            all = listOf(
                TrackInfo(TrackId(1), TrackKind.Audio, "aac", language = "ja"),
                TrackInfo(TrackId(2), TrackKind.Audio, "aac", language = "en"),
                TrackInfo(TrackId(3), TrackKind.Subtitle, "ass", language = "en", isHearingImpaired = true),
            ),
            selectedAudio = TrackId(1), selectedSubtitle = TrackId(3),
            variants = listOf(StreamVariant(index = 0, bitrate = 800_000, height = 360), StreamVariant(index = 1, bitrate = 3_000_000, height = 720)),
            selectedVariant = 0,
        ),
    )

    private fun ComposeUiTest.show(language: String, snapshot: PlayerSnapshot, words: PlayerControlsStrings) = setContent {
        val direction = if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            Box(Modifier.size(360.dp, 640.dp).background(Color.DarkGray)) {
                val source = remember { ScriptedTarget(snapshot).source() }
                Controls(
                    source, Modifier.fillMaxSize(), remember { ControlsVisibility() }, DefaultControlsStyle, remember { KitePlayerControlsLabels(words) }, {}, {},
                    options = PlayerControlsOptions(soundParts = PlayerControlsSoundPart.entries.toSet(), showsStatistics = true),
                )
            }
        }
    }

    private fun ComposeUiTest.check(language: String, name: String) {
        waitForIdle()
        System.getenv("KITEPLAYER_PICTURES")?.let { folder ->
            val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!
            File(folder, "$language-$name.png").writeBytes(png.bytes)
        }
        val texts = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(texts.isNotEmpty(), "$language $name shows no text")
        for (node in texts) {
            val layouts = ArrayList<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            // The box of a text can be a little smaller than its line, by 3.2 pixels for 14 letters with the Japanese font of some
            // Macs. Every letter is there then, so a line may pass its box by a quarter of a letter.
            val cut = layouts.filter { layout ->
                val lines = 0 until layout.lineCount
                lines.any(layout::isLineEllipsized) || layout.getLineEnd(lines.last) < layout.layoutInput.text.length ||
                    lines.any {
                        val width = layout.getLineRight(it) - layout.getLineLeft(it)
                        width > layout.size.width + maxOf(3f, width / (layout.getLineEnd(it) - layout.getLineStart(it)).coerceAtLeast(1) / 4)
                    } ||
                    // A letter from another font can make a line a quarter higher than its box, with all of its ink inside.
                    layout.multiParagraph.height > layout.size.height + maxOf(2f, layout.multiParagraph.height / layout.lineCount / 4)
            }
            val sizes = cut.map { layout ->
                val lines = (0 until layout.lineCount).map { "${layout.getLineLeft(it)}..${layout.getLineRight(it)} to ${layout.getLineEnd(it)}" }
                "${layout.size} for $lines, ${layout.multiParagraph.height} high"
            }
            assertEquals(emptyList(), cut.map { it.layoutInput.text.text }, "$language $name cuts these off: $sizes")
        }
    }

    /** A check that finds nothing proves nothing, so a phrase too long for its place has to be found. */
    @Test
    fun aPhraseTooLongForItsPlaceIsFound() = runComposeUiTest {
        val long = PlayerControlsStrings.of("en", mapOf("failedOther" to "This cannot be played ".repeat(20).trim(), "failedLocked" to "too long ".repeat(60).trim()))
        val error = PlaybackError.DrmKeyMissing("x", null)
        assertTrue(long.failed(error).length > 400, "the failure in this test has the long phrase")
        show("en", film.copy(status = PlaybackStatus.Failed, error = error), long)
        assertTrue(runCatching { check("en", "long") }.exceptionOrNull() is AssertionError)
    }

    @Test
    fun noLanguageIsCutOffInTheMenusAndPanels() {
        for (language in PlayerControlsStrings.languages) {
            val words = PlayerControlsStrings.of(language)
            runComposeUiTest {
                show(language, film, words)
                check(language, "bar")
                onNode(hasContentDescription(words.more)).performClick()
                check(language, "more")
                onNodeWithText(words.sound).performScrollTo().performClick()
                check(language, "sound")
                onNodeWithText(words.close).performClick()
                onNodeWithContentDescription(words.more).performClick()
                onNodeWithText(words.subtitleLook).performScrollTo().performClick()
                check(language, "subtitles")
            }
            runComposeUiTest {
                show(language, film.copy(status = PlaybackStatus.Failed, error = PlaybackError.RuntimeCompromised("x")), words)
                check(language, "failed")
            }
        }
    }
}
