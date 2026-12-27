# The audio visualizer

`kiteplayer-audioviz` draws a visualizer for media without video. `isAudioOnly` tells you when to
show it instead of the video. A song with cover art counts as audio only:

```kotlin
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.audioviz.KiteAudioViz
import io.github.yuroyami.kiteplayer.audioviz.isAudioOnly
import io.github.yuroyami.kiteplayer.audioviz.rememberAudioVizState
import io.github.yuroyami.kiteplayer.compose.KitePlayerVideo

@Composable
fun NowPlaying(player: KitePlayer) {
    val viz = rememberAudioVizState(player)
    val snapshot by player.state.collectAsState()

    if (snapshot.isAudioOnly) {
        KiteAudioViz(viz, Modifier.fillMaxSize())
    } else {
        KitePlayerVideo(player, Modifier.fillMaxSize())
    }
}
```

Create the state next to the player, not inside the audio-only branch, so that it listens from the
first note of a song. `viz.drawing` and `viz.palette` choose what it draws, and
`viz.directed = true` lets the drawing change with the music. `AudioVizBrowser` shows every drawing
in a live grid. Both take drawings of your own too, see
[audioviz-custom-drawings.md](audioviz-custom-drawings.md).

If your player lives in a `ViewModel`, keep the visualizer beside it: `AudioVizState(player)` makes a
state outside a composition, and you close it in `onCleared`, before the player. The drawing, the
colours and the analysis then go on while the phone turns. `rememberAudioVizState` saves only what
the viewer chose, and its analysis starts over.

For a level meter or a beat light of your own, `kiteplayer-analysis` gives the numbers without a
picture and without Compose *(not released yet)*:

```kotlin
val analysis = player.audioAnalysis()
val level = analysis.latest()?.level ?: 0f // the sound that is heard now, from 0 to 1
analysis.close()
```

[audio-analysis.md](audio-analysis.md) shows the rest, from Java too. `kiteplayer-sample-level`
prints the level of a file in a terminal.
