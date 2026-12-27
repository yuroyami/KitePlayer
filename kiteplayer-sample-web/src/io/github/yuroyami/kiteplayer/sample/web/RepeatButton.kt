package io.github.yuroyami.kiteplayer.sample.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.compose.KitePlayerControlsButton

/** A button of the sample's own in the default controls: it repeats the clip, and shows whether it does. */
@Composable
internal fun repeatButton(player: KitePlayer): KitePlayerControlsButton {
    val snapshot by player.state.collectAsState()
    val on = snapshot.loop == LoopMode.One
    return KitePlayerControlsButton("repeat", "Repeat", RepeatIcon, isOn = on) {
        player.setLoop(if (on) LoopMode.Off else LoopMode.One)
    }
}

private val RepeatIcon: ImageVector = ImageVector.Builder("Repeat", 24.dp, 24.dp, 24f, 24f)
    .addPath(addPathNodes("M7 7h10v3l4-4-4-4v3H5v6h2zM17 17H7v-3l-4 4 4 4v-3h12v-6h-2z"), fill = SolidColor(Color.White))
    .build()
