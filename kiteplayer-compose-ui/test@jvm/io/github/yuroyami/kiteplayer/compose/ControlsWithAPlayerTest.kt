@file:OptIn(ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.test.TestPlayer
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The controls drive the real engine, on the media and the time of kiteplayer-test (#1631). */
class ControlsWithAPlayerTest {

    @Test
    fun theButtonPausesAndPlaysTheFilm() = runComposeUiTest {
        val test = TestPlayer(TestScope())
        test.play(MediaItem("film"))
        test.run(3.seconds)
        setContent { KitePlayerControls(test.player, Modifier.size(640.dp, 360.dp)) }

        onNodeWithContentDescription("Pause").performClick()
        test.run(1.seconds)
        assertEquals(PlaybackStatus.Paused, test.player.state.value.status)

        onNodeWithContentDescription("Play").performClick()
        test.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, test.player.state.value.status)
        test.player.close()
        test.run(1.seconds)
    }
}
