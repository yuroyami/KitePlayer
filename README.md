<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/kiteplayer-feature-graphic.png">
    <img src="art/readme/kiteplayer-feature-graphic-light.png" width="100%" alt="KitePlayer, a native media player for Kotlin Multiplatform: video, audio, subtitles, HLS and DASH, HDR, picture-in-picture, and video in Compose or in native views. A player window shows an audio visualizer, a film strip, the subtitle line Subtitles, drawn by libass, with a karaoke sweep, and a control bar. Android, iOS, macOS, desktop JVM and web.">
  </picture>
</p>

<p align="center">
  A native media player for Kotlin Multiplatform. Its engine is written in Kotlin and built on FFmpeg.<br>
  It plays the video and audio formats that FFmpeg supports (through KiteFFmpeg) and every common subtitle format (with <code>libass</code> for ASS and SSA).<br>
  It runs on Android, iOS, macOS, the desktop JVM and the web, with one API in <code>commonMain</code>.<br>
  It gives you native video views on Android, iOS and the desktop, and a renderer that draws the video inside Compose for Compose Multiplatform apps.<br>
  It aims to match or beat mpv and VLC in performance and features.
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

A Kotlin Multiplatform player is usually a common API over ExoPlayer on Android and AVPlayer on
Apple. Your app then has two engines that support different files and behave differently.
KitePlayer doesn't wrap any platform player. It is one engine written in Kotlin with
FFmpeg underneath, which is why an MKV file with ASS subtitles plays the same way on a phone, on a
desktop and in a browser.

Since the seeking, the audio and video sync and the subtitle timing are all Kotlin code in
`commonMain`, a platform only has to supply the audio output, the video surface and (where the
device has one) a hardware decoder. Here is what each platform gives you today:

| | Android | iOS | macOS | Desktop JVM | Web |
| --- | :---: | :---: | :---: | :---: | :---: |
| **Hardware decoding** | H.264, HEVC, VP9, AV1 | H.264, HEVC, AV1 | H.264, HEVC, VP9, AV1 | On a Mac, Direct3D 11 on Windows, NVDEC or VA-API on Linux | H.264, HEVC, VP9, AV1, where the browser decodes them in hardware |
| **HDR on an HDR screen** | In `KitePlayerView` | In the native view | In the native view | | |
| **HLS and DASH** | ✓ | ✓ | ✓ | ✓ | In a web worker, or on the page with an async codec module |
| **`PlayerConfig`** | ✓ | ✓ | ✓ | ✓ | In a web worker, all but the parts that hold code *(not released yet)* |
| **Video in** | Compose, `View` | Compose, `UIView` | AppKit | Compose, AWT | `<canvas>` |
| **Background playback** | ✓ | ✓ | ✓ | ✓ | While the tab is open |
| **Picture-in-picture** | ✓ | ✓ | ✓ | A floating window | ✓ |

An empty cell means the player falls back to something else: software decoding, or HDR tone mapped
for a standard screen. HDR shows as HDR only through the native view path, the Metal renderer on
Apple platforms and the surface renderer on Android. `KiteRenderPath.ComposeCanvas` tone maps on
every platform, and so does the 360 degree view on Android. On Android, VP9 and AV1 decode in hardware through the view's direct
MediaCodec path, and H.264 and HEVC through FFmpeg as well. On macOS, VP9 decodes in hardware
when VideoToolbox reports that it can, which a MacBook Air M2 does. iOS and the desktop JVM on
macOS decode VP9 in software. The Direct3D 11 route on Windows, VP9 and AV1 included, is on by
default but has not yet run on a real Windows GPU, which #101 tracks. On Linux the desktop JVM tries
NVDEC first and VA-API second, and plays in software with a warning when neither opens. Neither
Linux route has run on a real GPU yet, which #695 tracks. The Linux routes and VP9 in hardware on
macOS are *not released yet*. `KitePlayer()` also plays on tvOS *(not released yet)*, through the
same Metal renderers and CoreAudio output as iOS, but nothing has played on an Apple TV yet. The
engine alone also builds for Linux and Windows native, watchOS and Android Native, where your app
supplies the missing parts ([Platforms](#platforms) lists them).

> [!NOTE]
> KitePlayer has not reached 1.0. It already runs inside a shipping app, but the API can still
> change between versions.

## Install

This page describes the `main` branch. The latest release is 0.4.0. A part marked *(not released
yet)* is in `main` only, and the next release brings it.

```kotlin
commonMain.dependencies {
    // Native views, no Compose
    implementation("io.github.yuroyami:kiteplayer:0.4.0")

    // Or Compose, with everything that the line above has
    implementation("io.github.yuroyami:kiteplayer-compose:0.4.0")

    // Optional: a visualizer for media with no picture
    implementation("io.github.yuroyami:kiteplayer-audioviz:0.4.0")
}
```

`kiteplayer-analysis` gives the spectrum, the level and the beat of the sound to an app without
Compose *(not released yet)*. `kiteplayer-audioviz` brings it in.

`kiteplayer-carplay` shows your media library in CarPlay. It is an `iosMain` dependency *(not
released yet)*.

`kiteplayer-media3` puts a KitePlayer behind the `Player` interface of AndroidX Media3, for an app
that already has a `PlayerView` or a `MediaSessionService`. It is an `androidMain` dependency *(not
released yet)*. The [Media3 guide](docs/media3.md) shows it.

You don't install FFmpeg (it comes inside the artifacts), and there is no Gradle plugin to apply.
On Android, every artifact needs `minSdk` 26. KitePlayer's own artifacts set no `compileSdk` floor.
The Compose modules bring in Compose 1.13, whose Android artifacts need `compileSdk` 37 with minor
API level 1. The Android Gradle plugin refuses the build when an app compiles against less. To
build a smaller stack of your own, the
[module contract](docs/module-contract.md) explains what each module brings in.

### Swift, without Kotlin

The Swift package is *not released yet*: no release holds its framework, so Xcode cannot add it
until the next one. To use it now, build the framework yourself, as [Swift](docs/swift.md) shows.

With a release that holds it, a Swift app on iOS or macOS adds the package. In Xcode, choose **File >
Add Package Dependencies** and enter `https://github.com/yuroyami/KitePlayer`. The package carries the player as a
prebuilt framework, so the app needs no Gradle, no JDK and no linker flags.

```swift
import KitePlayer
import SwiftUI

struct PlayerScreen: View {
    @StateObject private var player = KitePlayer()

    var body: some View {
        KitePlayerVideoView(player: player)
            .task {
                do {
                    try await player.open(URL(string: "https://example.com/movie.mkv")!)
                    try await player.seek(to: 5)
                    try player.play()
                } catch let KitePlayerFailure.playback(error, message) {
                    print("cannot play: \(message), \(error)")
                } catch {}
            }
    }
}
```

The player stops when SwiftUI frees it with the screen. `try await player.close()` stops it earlier.

`status`, `position`, `duration` and `error` are published properties. `states`, `progress`, `stats`,
`subtitleCues` and `events` are async sequences. A Swift task that is cancelled cancels the Kotlin call
it waits on. `player.kotlin` holds the full Kotlin API. [Swift](docs/swift.md) has the details.

### What else you need

> [!IMPORTANT]
> Some setups need one more step. If you skip it, the build, the App Store upload or the playback
> fails.

| If you build | You also need |
| --- | --- |
| An iOS app with a static framework (`isStatic = true`) | Linker flags in Xcode ([iOS setup](#ios-setup)) |
| Any iOS app | Two entries in the privacy manifest ([iOS setup](#ios-setup)) |
| A web app (`wasmJs`) | FFmpeg and libass as WebAssembly modules next to the page, plus a third module for the worker player ([Web setup](#web-setup)) |
| Any Android app | Two permissions in the manifest, and a provider there or a call of `KitePlayer.install(context)` *(not released yet)* ([module contract](docs/module-contract.md#automatic-network-transport)) |
| An Android app that plays in the background | A service and three permissions in the manifest ([Background playback](#background-playback)) |

<a name="ios-setup"></a>
<details name="setup">
<summary><b>iOS setup</b>: the linker flags and the privacy manifest entries</summary>
<br>

A dynamic framework needs no flags, because Kotlin links it with the system frameworks. Xcode links
a static framework instead, which needs these Other Linker Flags, the iOS linker options of
KiteFFmpeg's FFmpeg, the libass chain and the audio callback together. libass's HarfBuzz needs the
C++ runtime and its FriBidi needs iconv, which a Swift app does not link by itself:

```text
-ObjC -lz -liconv -lc++ -framework CoreFoundation -framework CoreMedia -framework CoreVideo -framework VideoToolbox -framework AudioToolbox -framework CoreText -framework CoreGraphics
```

KitePlayer times playback with `mach_absolute_time`, which Apple lists as a system boot time API.
It also reads file sizes and dates with `stat`, `fstat` and `lstat` (in FFmpeg's file reader, the
libass chain and its own file readers), which Apple lists as file timestamp APIs. App Store Connect
refuses the upload (ITMS-91053) until `PrivacyInfo.xcprivacy` declares both. Keep only the reasons
that apply to your app: `35F9.1` is time measured between events inside the app, `C617.1` is files
inside the app container, and `3B52.1` is files that the user picked.

```xml
<key>NSPrivacyAccessedAPITypes</key>
<array>
    <dict>
        <key>NSPrivacyAccessedAPIType</key>
        <string>NSPrivacyAccessedAPICategorySystemBootTime</string>
        <key>NSPrivacyAccessedAPITypeReasons</key>
        <array><string>35F9.1</string></array>
    </dict>
    <dict>
        <key>NSPrivacyAccessedAPIType</key>
        <string>NSPrivacyAccessedAPICategoryFileTimestamp</string>
        <key>NSPrivacyAccessedAPITypeReasons</key>
        <array><string>C617.1</string><string>3B52.1</string></array>
    </dict>
</array>
```

</details>

<a name="web-setup"></a>
<details name="setup">
<summary><b>Web setup</b>: the modules that a page serves</summary>
<br>

A browser cannot link FFmpeg or libass into the Kotlin binary, so the page serves them as separate
WebAssembly modules. KiteFFmpeg publishes its module as the `kiteffmpeg-web` jar on Maven
Central. KitePlayer's web zips are assets of the KitePlayer release on GitHub:

1. Download `kiteffmpeg-web-<version>.jar` (`io.github.yuroyami:kiteffmpeg-web`) from Maven Central
   and unpack it next to `index.html`. A jar is a zip file. Use the KiteFFmpeg version that
   KitePlayer depends on: 0.6.0 for KitePlayer 0.4.0, and 0.8.0 for `main`.
2. Download `kiteffmpeg-web-async-<version>.jar` (`io.github.yuroyami:kiteffmpeg-web-async`) of the
   same version and unpack `kite-jspi.*` and `kite-asyncify.*` next to it. These two async codec
   modules let a player read network media without blocking. KitePlayer 0.4.0 does not use them.
3. Unpack `kiteplayer-libass-wasm-js-<version>-web.zip` next to it. Without this module, KitePlayer
   draws ASS subtitles with its built-in styling. A browser gives the module no system fonts, so add
   a font through `SubtitleConfig.fonts` for files that attach none.
4. Call `KiteFFmpegWeb.load()` before you create a player. Under a bundler, instantiate the module
   from a plain `<script type="module">` and pass it to `KiteFFmpegWeb.attach()` instead.
5. Call `KiteWebModules.loadAsyncCodec()` after it, so that a player on the page can play network
   media. The browser loads `kite-jspi` when it has JavaScript Promise Integration, and
   `kite-asyncify` otherwise. This call is *not released yet*.

Serve `.mjs` as `text/javascript` and `.wasm` as `application/wasm`. All these modules are
single-threaded, so the page needs no cross-origin isolation headers. A browser starts audio only
after the user interacts with the page, and the position stays at zero until then.

A player on the page's main thread plays network media once `KiteWebModules.loadAsyncCodec()` has
loaded an async codec module. Without one, it plays only bytes that the page has already fetched.
To keep the decoding off the main thread, `KitePlayerWorker.start(canvas)` runs the player in a web
worker. The worker plays `http`, `https` and `blob` addresses, including HLS and DASH, and draws on
your canvas while the main thread stays free. It reads through the async codec modules by itself,
from beside `kite.mjs`. It needs one more module, from `kiteplayer-wasm-js-<version>-web.zip`,
which also goes next to `index.html`. The worker has the same calls and flows as `KitePlayer`, except for a few that its
KDoc lists, such as recording. It takes an address, not an item with its own reader.
`KitePlayerWorker.start(canvas, WorkerOptions(config = ...))` builds the worker's player on your
`PlayerConfig`: the preferred languages, the buffering, the volume ceiling, ReplayGain, network
recovery, the queue and the decode policies all reach it. The parts of a config that hold code
cannot cross to a worker, so `start` refuses a config that sets one: `backends`,
`network.ioResolver`, `network.segmentStore`, `network.downloadStore`,
`network.recovery.status` and `audio.resampler`.
`memento()` and `restore()` work there too. `WorkerOptions` and these two calls are *not released
yet*.

</details>

## Usage

### Play a video in Compose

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
Catch it: an exception that leaves a `LaunchedEffect` ends the app. [Errors](docs/errors.md) lists
what can fail and whether a new try can help.

By default, `KitePlayerVideo` hosts the platform's own video view. The system compositor then shows
the frames, and the GPU stays idle during long playback. With controls drawn over the video, as
above, the desktop draws the video as Compose content instead, because a native view there takes
every click and the controls would get none. Pass `path = KiteRenderPath.ComposeCanvas`
when the video has to clip, fade or take part in a shared element transition. That path draws the
frames inside Compose. You can switch paths while the video plays.

> [!WARNING]
> On the desktop JVM, the native view takes every click. Controls that you draw over it do not
> receive clicks. Use `KiteRenderPath.ComposeCanvas` there, or put the controls beside the video.

On Android, a rotation recreates the activity, which closes a player that `rememberKitePlayer()`
holds. To keep playing through a rotation, keep the player in a `ViewModel` instead, and close it
in `onCleared`.

The building blocks of `KitePlayerControls` are public too. You can build your own controls from
the same state holders, such as `rememberSeekBarState` and `rememberTrackMenuState`. The default
controls are in English unless you pass your own `KitePlayerControlsLabels`.

### Without Compose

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
[web setup](#web-setup) describes.

<details>
<summary><b>From Java</b></summary>
<br>

On Android and the desktop JVM, `KitePlayerJava` wraps the player for Java code. Listeners run on
an executor that you choose, every suspending call returns a `CompletableFuture`, and times are in
milliseconds where Kotlin takes a `Duration`:

```java
KitePlayerJava player;
try {
    player = KitePlayerJava.create();
} catch (PlaybackException noPlayerHere) {
    statusView.setText(noPlayerHere.getMessage());
    return;
}
player.addListener(new KitePlayerListener() {
    @Override
    public void onState(PlayerSnapshot state) {
        statusView.setText(state.getStatus().name());
    }

    @Override
    public void onProgress(Progress progress) {
        seekBar.setProgress((int) progress.getPositionMillis());
    }
}, ContextCompat.getMainExecutor(context));

player.openAsync(new MediaItemBuilder("https://example.com/movie.mkv").build())
        .thenRun(() -> player.getPlayer().play())
        .exceptionally(failure -> {
            // The cause is the PlaybackException, whose getError() says what failed
            String reason = failure.getCause().getMessage();
            ContextCompat.getMainExecutor(context).execute(() -> statusView.setText(reason));
            return null;
        });

// When the screen goes away:
player.close();
```

Canceling a future cancels its call. The other calls, such as `play()`, `pause()` and
`setVolume(float)`, are on `getPlayer()`. A listener only receives the events that happen after you
add it.

On Android, Java attaches the media session and its notification with builders of their own:

```java
MediaNotificationOptions options = new MediaNotificationOptionsBuilder(R.drawable.ic_notification)
        .pausedForegroundTimeoutMillis(600_000)
        .build();
KitePlayerMediaSession.attach(player.getPlayer(), context, options);
```

Do not use a type marked `@KitePlayerInternalApi` from Java. Those types are shared between
KitePlayer's own modules and can change in any release. Java sees the types, but not the marked
functions and properties.

</details>

### Control it and read its state

Calls such as `open`, `seek` and `selectTrack` suspend until they are done, while `play`, `pause`
and the setters return at once:

```kotlin
import io.github.yuroyami.kiteplayer.TrackKind
import kotlin.time.Duration.Companion.seconds

player.seek(90.seconds)
player.setSpeed(1.5)
player.setVolume(0.8f)

// Every audio, video and subtitle track of the open item
val tracks = player.state.value.tracks
// isLanguage("fr") also matches the fra and fre spellings a container may use
val french = tracks.audio.firstOrNull { it.isLanguage("fr") }
if (french != null) player.selectTrack(TrackKind.Audio, french.id)
```

Collect `player.state` for the status, the tracks and every setting, and `player.progress` for the
position and the buffer. `player.events` reports what happens, including warnings and errors. When
the player cannot do what a suspending call asks, the call fails with a typed error, which
[Errors](docs/errors.md) lists. A setter that
returns at once has nobody to throw to, so it reports a refusal later as
`PlaybackWarning.CommandRefused` on `player.events`. `requestSeek` drops a request that a newer one
replaced, on purpose, and `setRenderQuality` asks the renderer for what it can do.

The player can also:

- play a gapless queue, or crossfade between songs, with shuffle and loop
- apply a ten-band equalizer and ReplayGain
- follow an external clock, for watching together
- step frame by frame and take screenshots
- record what plays into a Matroska file, without re-encoding
- play Matroska editions, including ordered chapters that take a season's opening and ending from
  other files ([Editions and linked files](docs/media-sources.md#editions-and-linked-files))
- show a 360 degree video as a view that your app turns with a drag or with the phone's motion
  ([360 degree video](docs/spherical-video.md))

[Controlling the player](docs/player-api.md) lists every call by area.

### Open local and picked files

A file path or a URL goes straight to FFmpeg. So does the `Res.getUri` address of a Compose
resource on Android, iOS and the desktop JVM. Anything else reaches the player through a `MediaIo`.
This is how an Android app plays a file that the user picked:

```kotlin
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.io.ofUri

val io = MediaIo.ofUri(contentResolver, uri)
player.open(MediaItem.from(io, label = "picked.mkv"))
```

`MediaIo` can also read a `ByteArray`, a `File`, an `InputStream`, an Android asset or an Apple
file URL. [Opening media](docs/media-sources.md) lists each one and the platforms it works on. The
same guide covers request headers, files that are still being written, and a separate audio file
that plays with a video, such as a dub.

### Subtitles

KitePlayer reads these subtitle formats:

- ASS and SSA, drawn by libass exactly as authored, including signs and karaoke
- SubRip, WebVTT and TTML
- image subtitles from Blu-ray, DVD and DVB, and DVB teletext
- closed captions inside broadcast video, CEA-608, and each CEA-708 service
- synced lyrics

Each subtitle is a track of the item. A subtitle file that you add during playback becomes a track
too:

```kotlin
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackKind

val id = player.addExternalSubtitle(
    SubtitleSource("https://example.com/movie.en.srt"),
)
player.selectTrack(TrackKind.Subtitle, id)
```

A second subtitle track can show at the same time as the first. Delay, scale, position and style
each have their own call. A safe area keeps the text clear of a camera cutout or your controls.
[Subtitles](docs/subtitles.md) covers the rest, from hearing-impaired notes to forced tracks and
fonts.

### Streams

HTTP, HTTPS, HLS, DASH and Smooth Streaming *(not released yet)* URLs play directly, because every
standard entry point includes `kiteplayer-network` (OkHttp on Android and the JVM, NSURLSession on
Apple). An adaptive stream picks the quality that fits the screen. It steps down when the network slows, steps back up when
the network recovers, and only downloads the audio language that you are listening to. A radio
station's PLS or M3U link also plays directly, and shows each song's title as the station
announces it.

An `srt://` stream plays through the optional `kiteplayer-srt` module *(not released yet)*, on Android,
iOS, macOS and the desktop JVM. It calls a sender or waits for one, asks again for lost packets, and decrypts a
stream that has a passphrase.

A file on an SMB share, such as a Windows share or a NAS, plays from an `smb://` address through
the optional `kiteplayer-smb` module *(not released yet)*, on the same platforms. It signs in with a
user name and password or as a guest, and reads with seeking from SMB 2.1 to 3.1.1, signed or encrypted.
A file on an NFS version 3 export plays from an `nfs://` address through the optional
`kiteplayer-nfs` module *(not released yet)*, on the same platforms. The export needs the `insecure`
option, because an app cannot send from the low ports a Linux server expects by default.

By default, every open downloads the segments of an HLS or DASH stream again. A segment store keeps
them on disk for the next time:

```kotlin
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.network.fileSegmentStore

val store = fileSegmentStore(
    "$cacheDirectory/kite-segments",
    maxBytes = 512L * 1024 * 1024,
)
val player = KitePlayer(
    PlayerConfig(network = NetworkConfig(segmentStore = store)),
)
```

[Segment store](docs/segment-cache.md) explains what the store keeps, and
[Network streams](docs/streaming.md) covers headers, live streams, DASH Periods, radio and recovery
after a network drop. In a browser, network media plays through the worker player that the
[web setup](#web-setup) describes.

### Background playback

Android can stop an app that plays in the background, unless a foreground service keeps it
running. KitePlayer ships that service, `KitePlayerMediaService`. Declare it in your manifest
together with its permissions:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
<uses-permission android:name="android.permission.WAKE_LOCK" />

<application>
    <service
        android:name="io.github.yuroyami.kiteplayer.session.KitePlayerMediaService"
        android:exported="false"
        android:foregroundServiceType="mediaPlayback" />
</application>
```

Then attach a media session with notification options. The session shows the media notification
and keeps the app playing in the background. It also takes audio focus, and it closes with the
player:

```kotlin
import io.github.yuroyami.kiteplayer.session.MediaNotificationOptions
import io.github.yuroyami.kiteplayer.session.attachMediaSession

// smallIcon is your monochrome notification icon
val options = MediaNotificationOptions(smallIcon = R.drawable.ic_notification)
player.attachMediaSession(context, options)
```

On iOS, add `audio` to `UIBackgroundModes` in `Info.plist`, then call
`player.attachMediaSession()` for the lock screen. A native Mac app calls it too, to show the
player in Now Playing and connect it to the media keys. [Background playback](docs/background-playback.md)
covers the notification's buttons, artwork, wake locks and timeouts.

On a Linux desktop with Java 16 or later the same call shows the player in the media controls of
GNOME and KDE and connects it to the media keys. On the JVM on Windows and macOS it does nothing yet,
and `isAvailable` says so.

To show your music in Android Auto and Android Automotive, subclass `MediaLibrary` and
`KitePlayerLibraryService` *(not released yet)*. The car browses your tree and plays what the driver
picks.
[Media library for cars](docs/media-library.md) shows the setup and lists what is proven on
hardware so far.

<a name="audio-visualiser"></a>
### Music and the visualizer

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
[docs/audioviz-custom-drawings.md](docs/audioviz-custom-drawings.md).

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

[docs/audio-analysis.md](docs/audio-analysis.md) shows the rest, from Java too. `kiteplayer-sample-level`
prints the level of a file in a terminal.

<a name="modules"></a>
## Platforms

What each platform means for an app is below. Every module's platforms and each video renderer's
capabilities, built from the code, are in [docs/capabilities.md](docs/capabilities.md).

| | `kiteplayer` | `kiteplayer-compose` | `kiteplayer-audioviz` |
| --- | :---: | :---: | :---: |
| **Android** | ✓ | ✓ | ✓ |
| **iOS** | ✓ | ✓ | ✓ |
| **Desktop JVM** | ✓ | ✓ | ✓ |
| **macOS** (native) | ✓ | ✓ | ✓ |
| **Web** (`wasmJs`) | ✓ | ✓ | ✓ |
| **Linux, Windows and Android Native** | No audio output | | |

- On iOS, `kiteplayer` targets `iosArm64`, `iosSimulatorArm64` and `iosX64`, the last one *not
  released yet*. `kiteplayer-compose`
  and `kiteplayer-audioviz` have no `iosX64`, because Compose Multiplatform publishes none. The
  other modules without Compose also build for `iosX64`.
- The oldest systems that each build is made for:

  | Platform | Oldest version |
  | --- | --- |
  | Android | 8.0 (API level 26) |
  | iOS, tvOS | 15.0 |
  | macOS, native and desktop JVM | 12.0 |
  | Linux, desktop JVM | glibc 2.17, with `libz.so.1` and `libstdc++.so.6`. Alpine and other musl systems cannot load the libraries. |
  | Web | A browser with WebAssembly garbage collection |

  These come from the build files and the published libraries. Nobody has run KitePlayer on each of
  these oldest versions. An app for iOS, macOS, the web or another target that uses klibs needs
  Kotlin 2.5.0 *(not released yet; 0.4.0 needs Kotlin 2.4)*.
- The desktop JVM build carries FFmpeg and libass for macOS (Apple silicon and Intel), Linux (x64
  and arm64) and Windows (x64). It runs on Java 11 or later. Intel Macs are *not released yet*, and
  nobody has run the player on one.
- On Linux, Windows and Android Native, KitePlayer has no audio output and no HTTPS. `KitePlayer()`
  throws there, and `KitePlayer.isAvailable` is false. Pass `KiteFFmpegMediaBackend()` and your own
  `OutputBackend` to `KitePlayer.create`. Android Native means `androidNativeArm32`,
  `androidNativeArm64` and `androidNativeX64`, because KiteFFmpeg has no `androidNativeX86` build.
- On native macOS, `kiteplayer-compose` draws the video through the Compose canvas
  (`KiteRenderPath.ComposeCanvas`). Native macOS Compose cannot host the AppKit view.
- On the web, `kiteplayer-compose` draws the video inside Compose's own WebGL
  context, so it needs a browser with WebGL2. Clipping, alpha and other Compose content apply to it
  as on the other platforms. It runs the player on the page's main thread. The worker player draws
  on a canvas of its own.
- On the web, `kiteplayer-audioviz` keeps no song maps between visits, because a page has no file
  system. Implement `SongMapStore` over the browser's own storage to keep them.
- `kiteplayer`, `kiteplayer-compose` and `kiteplayer-audioviz` also compile for `js`. There,
  `KitePlayer()` reports that the target is not available, and the Compose modules draw no video.
- On tvOS, `kiteplayer`, `kiteplayer-ffmpeg`, `kiteplayer-libass` and `kiteplayer-output` build
  with FFmpeg, libass, the Metal renderers, the Core Text subtitles and the CoreAudio output, so
  `KitePlayer()` makes a player. `KitePlayerUIView` shows the picture, and with `showsControls` it
  draws controls that the focus engine and the remote drive: Play/Pause plays or pauses, and left
  and right seek by 10 seconds while the bar is hidden. `player.attachMediaSession()` fills the Now
  Playing card and takes the buttons of the remote. tvOS has no Compose module. There is no
  picture in picture, and HDR shows as standard range. `KitePlayerUIView` asks the television for the
  frame rate of the video when the viewer allows it, from tvOS 17; `matchesDisplayMode = false` turns
  that off. Nothing has played on an Apple TV yet. `KitePlayer()` on tvOS is *not released yet*.
- The engine modules (`kiteplayer-core`, `kiteplayer-io` and `kiteplayer-subtitles`) also build
  for watchOS and Android Native. So do `kiteplayer-output`, `kiteplayer-view`, `kiteplayer-adaptive`,
  `kiteplayer-analysis` and `kiteplayer-network`. Where a platform has no audio output, video view or
  HTTP engine yet, these modules hold the common types only, so your app can supply its own.

## App size and licensing

KitePlayer puts FFmpeg and libass into your app as native code:

- On Android, they add about 21 MB per ABI before compression (18.8 MB for FFmpeg and 2.6 MB for
  libass, measured on `arm64-v8a`).
- On the desktop JVM, KiteFFmpeg 0.8.0 has one jar of 9 to 12 MB for each of five platforms, and
  the default dependency brings all of them, 52.5 MB together. The libass jar adds about 6 MB. An
  installer for one platform needs only one of the five jars (see below).
- On the web, the page downloads about 1.98 MB for the codec module and 1.14 MB for the worker
  player, with gzip.

To ship one desktop platform, leave out the module that brings all five and add the one you need. In
Gradle, for a Mac with Apple silicon:

```kotlin
dependencies {
    implementation("io.github.yuroyami:kiteplayer:<version>") {
        exclude(group = "io.github.yuroyami", module = "kiteffmpeg-desktop-natives")
    }
    implementation("io.github.yuroyami:kiteffmpeg-natives-macos-arm64:0.8.0")
}
```

The other names end in `macos-x64`, `linux-x64`, `linux-arm64` and `windows-x64`. Exclude the module
from every KitePlayer dependency that brings it, and use the KiteFFmpeg version that your KitePlayer
version names. The five jars are *not released yet* for KitePlayer: 0.4.0 uses KiteFFmpeg 0.6.0.

KitePlayer itself is Apache-2.0. FFmpeg, LAME, FriBidi and, on Windows, GNU libiconv use the LGPL,
and the artifacts link them statically. LAME, the MP3 encoder, is in every build except the web
one. The FFmpeg of the Windows build also compiles a part of mingw-w64's `dxva.h`, under the LGPL
too. An app that ships them has three duties:

| Duty | How to meet it |
| --- | --- |
| Say that the app uses them, under the LGPL | Ship a notice with the license texts. The JVM and Android artifacts carry the texts under `META-INF/licenses/`. For a native app, take the texts from the sources listed in [NOTICE](NOTICE). |
| Make their source available to your users | Point to the source listed in KiteFFmpeg's `NOTICE` and in this repository's [NOTICE](NOTICE). |
| Let users relink against a modified copy | Publish your object files, or give a written offer for them. |

The other components (dav1d, libopus, libvpx, zlib, libass, HarfBuzz and FreeType) use permissive
licenses that only ask for their notices. [NOTICE](NOTICE) has the full list, with the license of
each component. KiteFFmpeg's
[licensing guide](https://yuroyami.github.io/KiteFFmpeg/licensing/) explains the static linking
case in detail.

<a name="limits"></a>
## A few limitations to know about

- KitePlayer asks no license server, so it does not play media that only Widevine, FairPlay or
  PlayReady unlocks. It plays an MP4 file under Common Encryption, and an HLS or DASH stream with
  segments in fragmented MP4, when the app gives the keys in `MediaItem.drm`, as
  [Protected media](docs/protected-media.md) shows. Without keys, it skips encrypted DASH adaptation
  sets. When every picture of a DASH manifest is encrypted, or an HLS stream without keys names a
  Widevine, PlayReady or FairPlay key or uses `SAMPLE-AES-CTR`, the open fails with
  `PlaybackError.DrmUnsupported`, which names the system, so an app can say so or hand the item to
  a platform player. A stream that starts clear plays its clear part first and fails after it.
- The web build plays a much smaller set of formats than the other platforms, because its codec
  module is a much smaller FFmpeg. It opens MP4 and MOV, Matroska and WebM, MPEG-TS, AVI, MP3, raw
  AAC, FLAC, Ogg, WAV, HLS and WebVTT. It decodes H.264, HEVC, VP8, VP9, AV1 (on one thread), MPEG-4
  Part 2, AAC, MP3, FLAC, Opus, Vorbis, AC-3, E-AC-3 and PCM. WMV and FLV files do not open there,
  and MPEG-2 video and DTS, TrueHD and ALAC sound do not decode. The
  [table of the format tests](docs/capabilities.md#formats-on-the-web) shows which clips play in
  Chrome, and [KiteFFmpeg's platform page](https://github.com/yuroyami/KiteFFmpeg/blob/main/docs/platforms.md)
  has the full web list.
- The Metal renderer converts Dolby Vision profile 5 and 10.0 to HDR10 on the GPU. Every other
  renderer gets the picture converted on the CPU, which keeps up at 1080p but not at 4K.
- Nobody has played sound with the desktop JVM build on a real Linux or Windows computer yet.
- A 360 degree video plays as a view that you turn on every platform, in the native views and in
  `KiteVideo`. The limits: a cube map or a fisheye picture plays flat, an HDR one plays flat in the
  native view below Android 12, and `KiteVideo` on Android needs Android 13 or later.

Missing features and known bugs are [open issues](https://github.com/yuroyami/KitePlayer/issues).

## Sample apps

The desktop, Android and iOS sample apps open on the audio visualizer with five songs by Skullbeatz
(under CC BY-SA 3.0, credited in [the media folder](kiteplayer-sample-shared/media/README.md)):

```bash
./kotlin run -m kiteplayer-sample-desktop
```

```bash
./kotlin run -m kiteplayer-sample-android    # with more than one device, add --device-id <serial>
```

```bash
./kotlin run -m kiteplayer-sample-ios -p iosSimulatorArm64
```

The repository builds with the Kotlin Toolchain: the `./kotlin` wrapper downloads it on first use.
`kiteplayer-sample` is a native macOS app: `./kotlin run -m kiteplayer-sample -- <media file> --window`
plays a file in a window. `kiteplayer-sample-web` plays a clip through `KiteVideo` on a Compose web
page: `./kotlin run -m kiteplayer-sample-web`. Open it with `?probe` to measure what a frame costs
there. `kiteplayer-sample-level` plays a file and prints the level of its sound:
`./kotlin run -m kiteplayer-sample-level -- <media file>`.

To work on KitePlayer itself, start with [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache-2.0. [NOTICE](NOTICE) lists each third-party component with its license.

Part of the Kite family: [KiteFFmpeg](https://github.com/yuroyami/KiteFFmpeg),
[Kite3D](https://github.com/yuroyami/Kite3D),
[KitePDF](https://github.com/yuroyami/KitePDF).
