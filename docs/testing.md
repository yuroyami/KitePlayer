# Testing your app

*Not released yet.*

`kiteplayer-test` makes a real `KitePlayer` for the tests of your own code. The engine is the one your users get,
so its states, its events and its errors are the real ones. The media is made up, and time is the time of the
test. A test needs no media file, no sound device and no native library, and an hour of a film takes moments.

Add it to your tests:

```kotlin
commonTest.dependencies {
    implementation("io.github.yuroyami:kiteplayer-test:<version>")
}
```

## Test a view model

Let your code take the player from outside, so that a test can hand it another one:

```kotlin
class FilmViewModel(private val player: KitePlayer, private val scope: CoroutineScope) {
    val message: Flow<String?> = player.state.map { state ->
        when (val error = state.error) {
            null -> if (state.status == PlaybackStatus.Buffering) "Loading" else null
            is PlaybackError.SourceUnavailable ->
                if (error.reason == SourceFailureReason.NotFound) "This film is gone" else "No connection"
            else -> "This film cannot be played"
        }
    }

    fun show(address: String) {
        scope.launch {
            try {
                player.open(MediaItem(address))
                player.play()
            } catch (_: PlaybackException) {
                // The state says it too.
            }
        }
    }
}
```

The test puts media at an address, and moves the time by hand:

```kotlin
@Test
fun aMissingFilmSaysSo() = runTest {
    val test = TestPlayer(this)
    test.put("https://cdn.example/film.mp4", TestMedia(failsToOpen = SourceFailureReason.NotFound))
    val model = FilmViewModel(test.player, backgroundScope)

    model.show("https://cdn.example/film.mp4")
    test.run(1.seconds)

    assertEquals("This film is gone", model.message.first())
}

@Test
fun aSlowNetworkSaysThatItLoads() = runTest {
    val test = TestPlayer(this)
    val model = FilmViewModel(test.player, backgroundScope)
    model.show("https://cdn.example/film.mp4")
    test.run(10.seconds)

    test.waitsForData = true
    // The player first plays what it read ahead.
    test.run(5.minutes)
    assertEquals("Loading", model.message.first())
}
```

Two rules:

- Time stands still until `run` moves it. A call that suspends, such as `player.seekTo`, waits for that time. Start
  it with `launch` or `async`, then call `run`.
- Do not call `advanceUntilIdle`. A player that plays always has more to do, so that call never comes back.

## Say what the media is

| You want | Write |
| --- | --- |
| A film of 20 minutes | `TestMedia(duration = 20.minutes)` |
| A song | `TestMedia(tracks = listOf(TestTrack.audio()))` |
| Two languages and subtitles | `TestMedia(tracks = listOf(TestTrack.video(), TestTrack.audio("en"), TestTrack.audio("fr"), TestTrack.subtitles(lines, "en")))` |
| A subtitle line | `TestTrack.line(1.seconds, 3.seconds, "Hello")` |
| A live stream | `TestMedia(duration = null)` |
| A slow open | `TestMedia(openTakes = 4.seconds)` |
| A film that cannot be opened | `TestMedia(failsToOpen = SourceFailureReason.NotAllowed)` |
| A film that breaks off | `TestMedia(failsAt = 5.minutes)` |

An address that `put` did not name gets `otherMedia`, a film of ten minutes. The sound is silent and the pictures
are grey: this module tests your app, not decoding.

## Test a Compose screen

The test of a screen holds the time itself:

```kotlin
@Test
fun theButtonPausesTheFilm() = runComposeUiTest {
    val test = TestPlayer(TestScope())
    test.play(MediaItem("film"))
    test.run(3.seconds)
    setContent { KitePlayerControls(test.player) }

    onNodeWithContentDescription("Pause").performClick()
    test.run(1.seconds)

    assertEquals(PlaybackStatus.Paused, test.player.state.value.status)
}
```

On the desktop, show the video with `KiteRenderPath.ComposeCanvas` in such a test. The native view is a Swing panel,
and a test has no window for it.

## Compose previews

A preview in an IDE has no native library. `rememberKitePlayer` gives a player there that stays idle and opens
nothing. `KitePlayerVideo`, `KitePlayerSurface` and `KiteVideo` draw a still placeholder, and the controls show over
it. You do not need a second version of your screen for the preview. A view model that makes its own `KitePlayer()`
still needs one, as any view model with real services does.
