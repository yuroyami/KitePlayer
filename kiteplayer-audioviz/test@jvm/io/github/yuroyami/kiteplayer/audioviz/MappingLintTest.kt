package io.github.yuroyami.kiteplayer.audioviz

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reads the drawings as text and refuses two mistakes that make drawings look alike.
 *
 * None of them is visible in a screenshot. They only show up when you play two different songs and notice the
 * picture did not change, which is not something a normal test run does. So they are caught here,
 * in the source, where they are obvious.
 */
class MappingLintTest {

    private val root = File("src/io/github/yuroyami/kiteplayer/audioviz/viz/presets")
    private val shaders = File("src/io/github/yuroyami/kiteplayer/audioviz/viz/shader")

    private class Complaint(val file: String, val line: Int, val text: String, val why: String) {
        override fun toString(): String = "$file:$line  $why\n      ${text.trim()}"
    }

    @Test
    fun noDrawingRunsOnTheWallClock() {
        // The strongest signal a viewer has for how busy the music is, is how fast things move.
        // A rate built from the wall clock cannot answer that. Drawings use the music clock, which
        // slows in quiet passages, or ask for a paced rate, or lock to the bar.
        // Any reading of the wall clock is refused, not only a product with it. A shader has no wall
        // clock to read (#1311).
        val wallClock = Regex("""\bstate\.timeSeconds\b""")
        val check: (String) -> String? = { line ->
            if (wallClock.containsMatchIn(line)) {
                "the wall clock. Use state.musicTime, state.paced(), state.stepSeconds or a MusicClock"
            } else {
                null
            }
        }
        val complaints = scan(root, check) + scan(shaders, check)
        assertTrue(complaints.isEmpty(), "motion that ignores the music:\n" + complaints.joinToString("\n"))
    }

    @Test
    fun noPositionIsTheClockTimesAChangingSpeed() {
        // Position equals time times speed only while the speed never changes. When the speed follows
        // the music, every change moves the position by the change times all the time so far, and a
        // few minutes into a song the picture lurches on every flicker of loudness. Add up speed
        // times frame time instead.
        val clockTimesLive = Regex(
            """(?:musicTime|timeSeconds|uMusicTime)\s*\*\s*(?:[\d.]+f?\s*\*\s*)?\([^)]*\b(?:drive|energy|mood|uEnergy|uBass)\b""",
        )
        val check: (String) -> String? = { line ->
            if (clockTimesLive.containsMatchIn(line)) "a clock multiplied by a speed that changes. Add up speed times frame time" else null
        }
        val complaints = scan(root, check) + scan(shaders, check)
        assertTrue(complaints.isEmpty(), "positions that jump when the music changes:\n" + complaints.joinToString("\n"))
    }

    private fun scan(folder: File, check: (String) -> String?): List<Complaint> {
        val files = folder.listFiles { file: File -> file.name.endsWith(".kt") }
        assertTrue(files != null && files.isNotEmpty(), "no drawings found at ${folder.absolutePath}")
        val complaints = ArrayList<Complaint>()
        for (file in files.sortedBy { it.name }) {
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trimStart()
                // Comments explain the rules, so they are allowed to mention them.
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@forEachIndexed
                check(line)?.let { complaints += Complaint(file.name, index + 1, line, it) }
            }
        }
        return complaints
    }
}
