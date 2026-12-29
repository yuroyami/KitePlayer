# Showing the video

This page shows how to put the video on screen, with Compose and without it. For a surface that is not a view, such as a
wallpaper or the texture of a game engine, see [Play without a view](without-a-view.md).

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

### Your own buttons in the controls

An app adds its own buttons to the default controls, each with an icon, a name and an action. They stand in the row at
the bottom or in one at the top:

```kotlin
var liked by remember { mutableStateOf(false) }

KitePlayerControls(
    player,
    buttons = listOf(
        KitePlayerControlsButton("like", "Like", HeartIcon, isOn = liked) { liked = !liked },
        KitePlayerControlsButton("share", "Share", ShareIcon, place = PlayerControlsPlace.Top) { share() },
    ),
    hiddenButtons = setOf(PlayerControlsStandardButton.Speed),
    topContent = { BasicText("Channel 4") },
)
```

- `isOn` makes a button that is on or off. Give the controls a new list to change a button while the player plays.
- In a narrow player, a button with no place moves into the menu for more, as the buttons of the player do. Full screen,
  the subtitles and the audio keep their place longer than your buttons, and the quality and the speed do not.
- The keyboard, a D-pad and a screen reader reach your buttons like all the others.
- `hiddenButtons` leaves out buttons of the player, for example the speed for a live channel.
- `topContent` and `bottomContent` put any content of your own into the rows. It takes up to half of the row and does
  not move into the menu.

### Your own controls

The building blocks of `KitePlayerControls` are public too. You can build your own controls from
the same state holders, such as `rememberSeekBarState` and `rememberTrackMenuState`. The default
controls take their words from your own `KitePlayerControlsLabels` when you pass one.

## A poster before the first picture

Until the first picture is there, a player shows a black box. `KitePlayerPoster` puts anything of yours in its place, and
fades it away when the film shows:

```kotlin
KitePlayerVideo(player, Modifier.fillMaxSize()) {
    KitePlayerPoster(player) { scale ->
        Image(painter, contentDescription = null, Modifier.fillMaxSize(), contentScale = scale)
    }
    KitePlayerControls(player)
}
```

- It stands before the open too, comes back for the next item, and stays under the words of an open that failed.
- `scale` gives your picture the fit of the film.
- With no content of yours it draws the item's own cover, `player.coverArt`, once the player has read it.
- `PosterOptions` brings it back at the end, takes it away for sound with no picture, and sets the length of the fade.

The player loads nothing for a poster. The views for Android, iOS and the desktop take a picture that you loaded:

```kotlin
view.poster = picture                // a Drawable, a UIImage or a java.awt.Image
view.showsCoverAsPoster = true       // for the items without one
view.posterOptions = PosterOptions(showsAtEnd = true)
```

`KitePlayerNSView` for macOS has no poster yet. A view of your own can follow `player.pictureShown`, which is true once the
open item has shown a picture.

## Black bars in the picture

Many wide films are stored with black bars above and below, as a part of the picture. On a wide phone such a film then has
bars at all four sides. `player.setCutsBlackBars(true)` finds the bars and cuts them, and the scale mode fits what is left.

- The player looks at a small copy of the picture five times a second, and cuts after about a second in which every picture
  had the same bars. Bars at all four sides take three seconds, and bars of different width at two opposite sides five.
- A dark scene is not cut, because most of the picture between the bars must be lit and the bars must end in a straight line.
- Light in a part that was cut brings the part back with the next picture, for example in a film that changes its shape for
  some scenes. When it was only a few words, the bars stay for at least half a minute.
- A picture subtitle that its disc put into a bar moves into the picture. See [where subtitles go](subtitle-placement.md).

An app that knows the edges names them: `player.setPictureCrop(PictureCrop(top = 140, bottom = 140))`, in pixels of the
picture as it is stored. This stands before the search. It stays for the items after this one, and `null` ends it.

`PlayerSnapshot.cutEdges` says what is cut now. Screenshots and the colours of the picture leave the same edges out. Nothing is
cut from a 360 degree or a stereo 3D film. A renderer of an app's own needs no change when it honours `VideoFrame.crop`, and a
frame of an app's own takes part once it implements `VideoFrame.cropTo`.

## Colours of the picture

`player.pictureColors()` is a flow of the colours of the picture, for a page that glows around the film or for lamps that
follow it:

```kotlin
player.pictureColors(columns = 8, rows = 6, timesPerSecond = 10.0).collect { colours ->
    leftLamp.set(colours.colorAt(column = 0, row = 3))      // 0xFFRRGGBB
    page.background = colours.average
}
```

- The grid lies over the picture as the viewer sees it, turned and mirrored. The zoom, the subtitles, the picture controls and
  the black around the picture are not in it.
- A colour is the mean light of its field. The colours of an HDR film are those of a normal screen.
- A value comes only when a colour changed. A paused player gives the colours of its picture once.
- Nothing is read while nobody collects the flow. A reading takes a small copy of 128 by 72 points: about 0.1 ms for a 1080p or
  a 4K film on a desktop processor. On a desktop that decodes in hardware, a reading first copies the picture to main memory,
  unless the renderer did so already.
- A picture from Android's own decoder is read back from the graphics chip, up to 50 ms after it is shown.
- The player in a Web Worker has no such flow. ICtCp films give no colours where FFmpeg decodes them.

A renderer of your own gets this for free when its frames can answer `VideoFrame.sampledRgba`, as FFmpeg's do. For frames that
only the renderer can read, answer `VideoRenderer.sampleShown`.

## Full screen

The full screen button calls your code, because the window is yours. These helpers do the usual work. They change
the window only, so give the player the whole window while `isFullScreen` is true. The player keeps playing.

In Compose:

```kotlin
val fullScreen = rememberKitePlayerFullScreen(player)
Column {
    if (!fullScreen.isFullScreen) Title()
    Box(if (fullScreen.isFullScreen) Modifier.fillMaxSize() else Modifier.aspectRatio(16f / 9f)) {
        KitePlayerVideo(player, Modifier.matchParentSize())
        KitePlayerControls(player, Modifier.matchParentSize(), onFullScreen = fullScreen.toggle, isFullScreen = fullScreen.isFullScreen)
    }
}
```

With a native view, make the helper of your platform and connect it to the button:

```kotlin
val fullScreen = ActivityFullScreen(activity)
view.onFullScreen = { fullScreen.toggle(player.state.value.videoSize) }
scope.launch { fullScreen.isFullScreen.collect { view.isFullScreen = it } }
```

| Platform | Helper | What it does | What your app does |
|---|---|---|---|
| Android | `ActivityFullScreen(activity)` | Hides the system bars, shows the picture beside the camera hole, turns the phone for the film, leaves with the back gesture. | Puts `android:configChanges="orientation\|screenSize\|smallestScreenSize\|screenLayout"` on the activity. The phone does not turn without it. |
| iPhone and iPad | `SceneFullScreen()` | Turns the screen from iOS 16 on, hides the status bar and the home indicator. | Lists the landscape orientations in `UISupportedInterfaceOrientations`. |
| Desktop JVM | `WindowFullScreen(window)` | Covers the screen that the window is on, leaves with Escape. | Nothing. |
| macOS native | `WindowFullScreen(window)` | Gives the window a space of its own, as the green button does. | Nothing. |
| Web | `PageFullScreen(element)` | Asks the browser for the element, or for the whole page. Turns an Android phone. | Calls it from the click itself. |

The browser of an iPhone gives full screen to a video element only, and KitePlayer draws into a canvas. There
`isAvailable` is false, `toggle` is null and the button is left out. Let the player fill the page instead. An iPad has
full screen in its browser. A page inside an `<iframe>` needs `allow="fullscreen"`, see [web-page-rules.md](web-page-rules.md).

## The language of the controls

The controls of Compose and of the native views follow the language of your application. They have words
in English, Spanish, French, German, Portuguese, Arabic, Russian, Turkish, Chinese in both scripts,
Japanese, Korean, Hindi and Indonesian, and they are in English for any other language. The language
comes from the default `Locale` on Android and the desktop, from the localizations of the app's bundle
on Apple's systems, and from the page's `lang` or else the browser on the web.

```kotlin
view.controlsStrings = PlayerControlsStrings.of("fr")                              // one language
view.controlsStrings = PlayerControlsStrings.of("fr", mapOf("play" to "Lire"))     // with a phrase of your own
view.controlsStrings = PlayerControlsStrings.Default                               // English everywhere
KitePlayerControls(player, labels = KitePlayerControlsLabels(PlayerControlsStrings.of("fr")))
```

`PlayerControlsStrings.words("fr")` lists the phrases and their keys. No native speaker has checked the
translations yet, and each file in `kiteplayer-view/src/io/github/yuroyami/kiteplayer/view/words` says so.
Corrections are welcome.

## Native views

Each platform has a native view that takes the player: `KitePlayerView` on Android (from XML or
code), `KitePlayerUIView` on iOS, `KitePlayerNSView` in a native macOS app and `KitePlayerAwtView` on the
desktop JVM, all in `io.github.yuroyami.kiteplayer.view`. Each view except the macOS one can also draw
default controls with its own toolkit:

```kotlin
view.player = player
view.showsControls = true
```

These controls take your own buttons too. The icon is the path of an SVG file on a grid of 24 by 24 units:

```kotlin
val heart = PlayerControlsIcon("M12 21l-1.5-1.3C5.4 15.4 2 12.3 2 8.5 2 5.4 4.4 3 7.5 3c1.7 0 3.4.8 4.5 2.1C13.1 3.8 14.8 3 16.5 3 19.6 3 22 5.4 22 8.5c0 3.8-3.4 6.9-8.6 11.5z")

fun showLike(liked: Boolean) {
    view.controlsButtons = listOf(PlayerControlsButton("like", "Like", heart, isOn = liked) { showLike(!liked) })
}
view.hiddenControlsButtons = setOf(PlayerControlsStandardButton.Speed)
```

On the desktop and with a hardware keyboard on iOS, the keys 1 to 9 press your buttons in the order of the list. On an
Apple TV, a button with no place in the row at the bottom stands in the one at the top.

A native macOS program with no window of its own can draw into an `AppKitWindow`, as the sample in
`kiteplayer-sample` does. A web page without Compose draws on a `<canvas>`, as the
[web setup](setup.md#web) describes.
