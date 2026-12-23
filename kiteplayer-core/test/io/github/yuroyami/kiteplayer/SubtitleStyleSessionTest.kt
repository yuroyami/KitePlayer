@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The live half of the style override: a change re-rasterises the text that is already showing,
 * without waiting for a cue edge, and what reaches the rasteriser carries the override.
 */
class SubtitleStyleSessionTest {

    private val script = MediaScript(
        durationUs = 6_000_000,
        subtitleCues = listOf(
            SubtitleCue.Text(200_000, 5_500_000, listOf(StyledSpan("long line"))),
        ),
    )

    private suspend fun CoreHarness.setStyle(override: SubtitleStyleOverride?) {
        val reply = CompletableDeferred<Unit>()
        core.post(CoreCommand.SetSubtitleStyle(override, reply))
        run(100.milliseconds)
    }

    @Test
    fun `a live style change re-rasterises the showing cue with the override applied`() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        val rasterCallsBefore = harness.output.rasterizedCueStyles.size
        assertTrue(rasterCallsBefore > 0, "the scripted cue never reached the rasteriser at all")

        harness.setStyle(SubtitleStyleOverride(primaryColor = 0xFF123456.toInt()))
        harness.run(300.milliseconds)

        assertTrue(
            harness.output.rasterizedCueStyles.size > rasterCallsBefore,
            "the style change must re-rasterise without waiting for a cue edge",
        )
        val styles = harness.output.rasterizedCueStyles.last()
        assertTrue(styles.isNotEmpty() && styles.all { it.primaryColor == 0xFF123456.toInt() })
        assertEquals(
            SubtitleStyleOverride(primaryColor = 0xFF123456.toInt()),
            harness.core.snapshots.value.subtitleStyle,
            "the snapshot must carry the override so an application can show its settings screen",
        )

        harness.setStyle(null)
        harness.run(300.milliseconds)
        val cleared = harness.output.rasterizedCueStyles.last()
        assertTrue(
            cleared.none { it.primaryColor == 0xFF123456.toInt() },
            "clearing the override must put the authored style back on screen",
        )
        harness.close()
    }

    /** The application's fonts reach the rasterizer of plain text, not the ASS engine alone (#1382). */
    @Test
    fun theFontsOfTheConfigurationReachTheRasterizerOnce() = runTest {
        val fonts = listOf(SubtitleFont("Brand.ttf", byteArrayOf(1)))
        val harness = CoreHarness(this, config = PlayerConfig(subtitles = SubtitleConfig(fonts = fonts)), script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        harness.setStyle(SubtitleStyleOverride(fontFamily = "Brand"))
        assertTrue(harness.output.rasterizedCueTexts.size >= 2, "the text was not drawn twice")
        assertEquals(listOf("Brand.ttf"), harness.output.rasterizerFonts)
        harness.close()
    }

    /** A value of the system's look that gives way shows where the author states nothing, and only there (#1216). */
    @Test
    @OptIn(KitePlayerInternalApi::class)
    fun theSystemsLookThatGivesWayStandsUnderTheAuthor() = runTest {
        val yellow = 0xFFFFFF00.toInt()
        val green = 0xFF00FF00.toInt()
        val black = 0xFF000000.toInt()
        val two = MediaScript(
            durationUs = 6_000_000,
            subtitleCues = listOf(
                SubtitleCue.Text(200_000, 5_500_000, listOf(StyledSpan("plain"))),
                SubtitleCue.Text(200_000, 5_500_000, listOf(StyledSpan("green", CueStyle(primaryColor = green)))),
            ),
        )
        val harness = CoreHarness(this, script = two)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        val under = SubtitleStyleOverride(primaryColor = yellow, backgroundColor = black)
        harness.core.post(CoreCommand.SetSystemCaptionLook(SystemCaptionLook(null, 1f, under), CompletableDeferred()))
        harness.run(300.milliseconds)

        val drawn = harness.output.rasterizedCueStyles.last()
        assertEquals(setOf(yellow, green), drawn.map { it.primaryColor }.toSet())
        assertTrue(drawn.all { it.backgroundColor == black }, "neither author states a box")
        harness.close()
    }
}
