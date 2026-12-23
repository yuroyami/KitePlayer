package io.github.yuroyami.kiteplayer.sample.level

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LevelSampleTest {

    /** What the module is for: the analysis brings no user interface library with it (#1325). */
    @Test
    fun noComposeIsOnTheClassPath() {
        Class.forName("io.github.yuroyami.kiteplayer.audioviz.AudioAnalysis")
        for (name in listOf("androidx.compose.runtime.Composer", "androidx.compose.ui.Modifier", "org.jetbrains.skia.Canvas")) {
            assertFailsWith<ClassNotFoundException> { Class.forName(name) }
        }
    }

    @Test
    fun theMeterFollowsTheLevel() {
        assertEquals(".".repeat(40) + "   0%", meter(0f, kick = false))
        assertEquals("#".repeat(20) + ".".repeat(20) + "  50%", meter(0.5f, kick = false))
        assertEquals("#".repeat(40) + " 100%  kick", meter(1f, kick = true))
    }
}
