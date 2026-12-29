# Setup

This page lists what a project needs beside the install line of the [README](../README.md#install).
A part marked *(not released yet)* is in the `main` branch only, and the next release brings it.

You don't install FFmpeg, because it comes inside the artifacts. There is no Gradle plugin to apply.
Which Kotlin and Gradle versions work is on the [Platforms](platforms.md) page.

| If you build | You also need |
| --- | --- |
| An Android app | Two permissions in the manifest ([Android](#android)) |
| An Android app that plays in the background | A service and three permissions ([Background playback](background-playback.md)) |
| An iOS app | Two entries in the privacy manifest ([iOS](#ios)) |
| An iOS app with a static framework (`isStatic = true`) | Linker flags in Xcode ([iOS](#ios)) |
| A web app (`wasmJs`) | FFmpeg and libass as WebAssembly modules next to the page ([Web](#web)) |
| A desktop app | Nothing, until ProGuard shrinks it, as the release tasks of Compose Desktop do: see [A desktop app that ProGuard shrinks](desktop-proguard.md). To make it smaller, see [App size](app-size-and-licensing.md) |

## Android

Every artifact needs `minSdk` 26. The Compose modules bring in Compose 1.13, whose Android artifacts need
`compileSdk` 37 with minor API level 1. The Android Gradle plugin refuses the build when an app compiles
against less. KitePlayer's own artifacts set no `compileSdk` floor.

Declare two permissions, and a provider or a call of `KitePlayer.install(context)` *(not released yet)*. The
[module contract](module-contract.md#automatic-network-transport) has the lines to copy.

## iOS

### Linker flags

A dynamic framework needs no flags, because Kotlin links it with the system frameworks. Xcode links
a static framework instead, which needs these Other Linker Flags, the iOS linker options of
KiteFFmpeg's FFmpeg, the libass chain and the audio callback together. libass's HarfBuzz needs the
C++ runtime and its FriBidi needs iconv, which a Swift app does not link by itself:

```text
-ObjC -lz -liconv -lc++ -framework CoreFoundation -framework CoreMedia -framework CoreVideo -framework VideoToolbox -framework AudioToolbox -framework CoreText -framework CoreGraphics
```

### Privacy manifest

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

## Web

A browser cannot link FFmpeg or libass into the Kotlin binary, so the page serves them as separate
WebAssembly modules. KiteFFmpeg publishes its module as the `kiteffmpeg-web` jar on Maven
Central. KitePlayer's web zips are assets of the KitePlayer release on GitHub:

1. Download `kiteffmpeg-web-<version>.jar` (`io.github.yuroyami:kiteffmpeg-web`) from Maven Central
   and unpack it next to `index.html`. A jar is a zip file. Use the KiteFFmpeg version that
   KitePlayer depends on: 0.6.0 for KitePlayer 0.4.0, and 0.10.0 for `main`.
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

### Serving the files

Serve `.mjs` as `text/javascript` and `.wasm` as `application/wasm`. All these modules are
single-threaded, so the page needs no cross-origin isolation headers. A browser starts audio only
after the user interacts with the page, and the position stays at zero until then.

A page with a content security policy, a player in a frame, and media on another server each need a few
permissions: [What a web page must allow](web-page-rules.md) lists them, and says how to compress and cache these
files.

### On the page or in a worker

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
`network.recovery.status`, `itemResolver`, `variantPolicy`, `watchHistory` and `audio.resampler`.
`memento()` and `restore()` work there too. `WorkerOptions` and these two calls are *not released
yet*.

## Optional modules

| Module | What it adds |
| --- | --- |
| `kiteplayer-audioviz` | [A visualizer](audio-visualizer.md) for media with no picture |
| `kiteplayer-analysis` | [The spectrum, the level and the beat](audio-analysis.md) of the sound, without Compose *(not released yet)*. `kiteplayer-audioviz` brings it in. |
| `kiteplayer-media3` | A KitePlayer behind the `Player` interface of [AndroidX Media3](media3.md), for an app that already has a `PlayerView` or a `MediaSessionService`. An `androidMain` dependency *(not released yet)*. |
| `kiteplayer-carplay` | Your media library in [CarPlay](media-library.md). An `iosMain` dependency *(not released yet)*. |
| `kiteplayer-smb`, `kiteplayer-nfs` | Files on [a network share](media-sources.md#files-on-a-network-share) *(not released yet)* |
| `kiteplayer-srt` | [`srt://` streams](streaming.md#srt) *(not released yet)* |
| `kiteplayer-test` | [A real player on made-up media](testing.md) for the tests of your own screens. A test dependency *(not released yet)*. |

To build a smaller stack of your own, the [module contract](module-contract.md) explains what each module
brings in.
