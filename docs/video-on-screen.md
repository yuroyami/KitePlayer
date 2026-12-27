# Showing the video

This page shows how to put the video on screen, with Compose and without it.

## Compose

`rememberKitePlayer()` creates a player that closes when the composable leaves the composition.
`KitePlayerVideo` shows its video, here with the default controls on top:

```kotlin
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.compose.KitePlayerControls
import io.github.yuroyami.kiteplayer.compose.KitePlayerVideo
import io.github.yuroyami.kiteplayer.compose.rememberKitePlayer

@Composable
fun MovieScreen() {
    val player = rememberKitePlayer()
    var problem by remember { mutableStateOf<String?>(null) }

    KitePlayerVideo(player, Modifier.fillMaxSize()) {
        // Play, pause, seek, volume, tracks and speed
        KitePlayerControls(player)
    }
    problem?.let { BasicText("Cannot play this movie: $it") }

    LaunchedEffect(player) {
        try {
            // Returns once the movie is open
            player.open(MediaItem("https://example.com/movie.mkv"))
            player.play()
        } catch (failure: PlaybackException) {
            problem = failure.message
        }
    }
}
```

`open` throws a `PlaybackException` when the movie cannot be opened, for example with no network.
Catch it: an exception that leaves a `LaunchedEffect` ends the app. [Errors](errors.md) lists
what can fail and whether a new try can help.

### Native view or Compose canvas

By default, `KitePlayerVideo` hosts the platform's own video view. The system compositor then shows
the frames, and the GPU stays idle during long playback. With controls drawn over the video, as
above, the desktop draws the video as Compose content instead, because a native view there takes
every click and the controls would get none. Pass `path = KiteRenderPath.ComposeCanvas`
when the video has to clip, fade or take part in a shared element transition. That path draws the
frames inside Compose. You can switch paths while the video plays.

> [!WARNING]
> On the desktop JVM, the native view takes every click. Controls that you draw over it do not
> receive clicks. Use `KiteRenderPath.ComposeCanvas` there, or put the controls beside the video.

### Rotation on Android

A rotation recreates the activity, which closes a player that `rememberKitePlayer()`
holds. To keep playing through a rotation, keep the player in a `ViewModel` instead, and close it
in `onCleared`.

### Your own controls

The building blocks of `KitePlayerControls` are public too. You can build your own controls from
the same state holders, such as `rememberSeekBarState` and `rememberTrackMenuState`. The default
controls are in English unless you pass your own `KitePlayerControlsLabels`.

## Native views

Each platform has a native view that takes the player: `KitePlayerView` on Android (from XML or
code), `KitePlayerUIView` on iOS, `KitePlayerNSView` in a native macOS app and `KitePlayerAwtView` on the
desktop JVM, all in `io.github.yuroyami.kiteplayer.view`. Each view except the macOS one can also draw
default controls with its own toolkit:

```kotlin
view.player = player
view.showsControls = true
```

A native macOS program with no window of its own can draw into an `AppKitWindow`, as the sample in
`kiteplayer-sample` does. A web page without Compose draws on a `<canvas>`, as the
[web setup](setup.md#web) describes.
