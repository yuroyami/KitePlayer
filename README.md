<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="KitePlayer, a media playback library for Kotlin Multiplatform. Targets: Android, iOS, macOS, JVM, JS and Wasm. It is powered by FFmpeg and plays DASH, HLS, AV1, TrueHD, DTS and more, Dolby Vision and HDR, 360° video, and subtitles with full styling. The Gradle line is implementation(&quot;io.github.yuroyami:kiteplayer:0.4.0&quot;). One film plays on four screens at the same time. A whale and its calf swim through a browser window, leap out of a golden sea on a PC monitor, dive into an Android phone and swim home through an iPhone.">
  </picture>
</p>

<p align="center">
  A media playback library for Kotlin Multiplatform, powered by FFmpeg. Its engine is written in Kotlin.<br>
  It plays 360° video, Dolby Vision and HDR, the common video and audio formats, and subtitles with their full styling.<br>
  It runs on Android, iOS, macOS, the desktop JVM and the web, with one API.
</p>

<p align="center">
  <sub>AI tools helped a great deal in building this project, which would not have been possible
  without them. Its author directed and reviewed all of the work.</sub>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.yuroyami/kiteplayer"><img src="https://img.shields.io/maven-central/v/io.github.yuroyami/kiteplayer?label=Maven%20Central&color=7F52FF&style=flat-square" alt="Maven Central"></a>
  <a href="https://github.com/yuroyami/KitePlayer/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/yuroyami/KitePlayer/ci.yml?label=CI&style=flat-square" alt="CI"></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white&style=flat-square" alt="Kotlin 2.5.0"></a>
  <a href="https://www.jetbrains.com/compose-multiplatform/"><img src="https://img.shields.io/badge/Compose%20Multiplatform-1.13.0-C518CB?logo=jetpackcompose&logoColor=white&style=flat-square" alt="Compose Multiplatform 1.13.0"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-ED464C?style=flat-square" alt="License: Apache-2.0"></a>
</p>

<p align="center">
  <b><a href="docs/README.md">Guides</a></b>&ensp;·&ensp;<b><a href="https://yuroyami.github.io/KitePlayer/">API reference</a></b>&ensp;·&ensp;<a href="CHANGELOG.md">Changelog</a>
</p>

## Why KitePlayer

Most Kotlin Multiplatform players wrap ExoPlayer on Android and AVPlayer on iOS. A file can then play on one and fail
on the other. KitePlayer is one engine for every platform, so a file behaves the same way on a phone and on a desktop.

- **Video and audio** in the formats that FFmpeg supports, with hardware decoding
- **Subtitles** with full styling, from files or from the video itself
- **Streams** over HTTP, HLS and DASH
- **Queues** without gaps, with crossfade, shuffle and loop
- **Background playback** and picture-in-picture
- **Controls** that are ready to use, or your own

## Install

```kotlin
commonMain.dependencies {
    // With Compose
    implementation("io.github.yuroyami:kiteplayer-compose:0.4.0")

    // Or without Compose, with native views
    implementation("io.github.yuroyami:kiteplayer:0.4.0")
}
```

The version in `main`, which becomes 0.5.0, needs Kotlin 2.5.0 or newer in Gradle, or the Kotlin Toolchain 0.15.0 or
newer *(not released yet; 0.4.0 needs Kotlin 2.4)*. [Platforms](docs/platforms.md) says more.

FFmpeg comes with it. Android, iOS and web apps need one more step. Without that step, the build, the App Store upload
or the playback can fail. [Setup](docs/setup.md) shows it for each platform.

## Play a video

```kotlin
@Composable
fun MovieScreen() {
    val player = rememberKitePlayer()

    KitePlayerVideo(player, Modifier.fillMaxSize()) {
        KitePlayerControls(player)
    }

    LaunchedEffect(player) {
        try {
            player.open(MediaItem("https://example.com/movie.mkv"))
            player.play()
        } catch (failure: PlaybackException) {
            println("Cannot play this movie: ${failure.message}")
        }
    }
}
```

The player closes by itself when the screen goes away. [Showing the video](docs/video-on-screen.md) has this sample
with its imports, and the native views for apps without Compose.

## Guides

| I want to | Read |
| --- | --- |
| Play into a surface of my own, or on a server | [Play without a view](docs/without-a-view.md) |
| Move an app over from ExoPlayer or AVPlayer | [From ExoPlayer](docs/from-exoplayer.md), [from AVPlayer](docs/from-avplayer.md) |
| Seek, change the speed, pick a track | [Controlling the player](docs/player-api.md) |
| Open a local file or a file the user picked | [Opening media](docs/media-sources.md) |
| Add subtitles | [Subtitles](docs/subtitles.md) |
| Play a stream | [Network streams](docs/streaming.md) |
| Keep playing in the background | [Background playback](docs/background-playback.md) |
| Show a visualizer for music | [The audio visualizer](docs/audio-visualizer.md) |
| Handle errors | [Errors](docs/errors.md) |
| Use Java or Swift | [Java](docs/java.md), or [Swift](docs/swift.md) from the next release |

[All guides](docs/README.md) lists the rest.

## Good to know

- KitePlayer is not at 1.0 yet, so the API can still change.
- It does not play films that need Widevine, FairPlay or PlayReady.
- The web version plays fewer formats than the others. [Platforms](docs/platforms.md) has the details.
- It adds about 21 MB to an Android app for each processor type, before compression.

## Try it

This opens the desktop sample app, with music and the visualizer:

```bash
./kotlin run -m kiteplayer-sample-desktop
```

There are [samples for the other platforms](docs/samples.md) too. To work on KitePlayer itself, start with
[CONTRIBUTING.md](CONTRIBUTING.md).

## License

KitePlayer is Apache-2.0. It contains FFmpeg and a few other libraries under the LGPL, so an app that ships it has to
show their notices and meet two more duties. [App size and licensing](docs/app-size-and-licensing.md) explains them.

Part of the Kite family: [KiteFFmpeg](https://github.com/yuroyami/KiteFFmpeg),
[Kite3D](https://github.com/yuroyami/Kite3D),
[KitePDF](https://github.com/yuroyami/KitePDF).
