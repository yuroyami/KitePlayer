# Platforms

This page says what KitePlayer does on each platform, and what it does not do yet. The tables of every module
and every video renderer, built from the code, are in [Capabilities](capabilities.md).
A part marked *(not released yet)* is in the `main` branch only, and the next release brings it.

## At a glance

| | Android | iOS | macOS | Desktop JVM | Web |
| --- | :---: | :---: | :---: | :---: | :---: |
| **Video in** | Compose, `View` | Compose, `UIView` | Compose, AppKit | Compose, AWT | Compose, `<canvas>` |
| **Hardware decoding** | ✓ | ✓ | ✓ | ✓ | Where the browser has it |
| **HDR on an HDR screen** | ✓ | ✓ | ✓ | | |
| **HLS and DASH** | ✓ | ✓ | ✓ | ✓ | ✓ |
| **Background playback** | ✓ | ✓ | ✓ | ✓ | While the tab is open |
| **Picture-in-picture** | ✓ | ✓ | ✓ | A floating window | ✓ |

An empty cell means that the player tone maps HDR for a standard screen.

## Oldest versions

| Platform | Oldest version |
| --- | --- |
| Android | 8.0 (API level 26) |
| iOS, tvOS | 15.0 |
| macOS, native and desktop JVM | 12.0 |
| Desktop JVM | Java 11 |
| Linux, desktop JVM | glibc 2.17, with `libz.so.1` and `libstdc++.so.6`. Alpine and other musl systems cannot load the libraries. |
| Web | A browser with WebAssembly garbage collection. The Compose module also needs WebGL2. |

These versions come from the build files and the published libraries. Nobody has run KitePlayer on each of them.

An app needs Gradle with Kotlin 2.5.0 or newer, or the Kotlin Toolchain 0.15.0 or newer *(not released yet; 0.4.0
needs Kotlin 2.4)*. From 0.5.0 on, the libraries are Kotlin Archives (KAR), and older versions cannot read that format. An app
for the JVM or Android alone can name the platform's own artifact instead, such as `kiteplayer-jvm` or
`kiteplayer-android`, which is not a Kotlin Archive.

## Hardware decoding

| Platform | Codecs or route |
| --- | --- |
| Android | H.264, HEVC, VP9 and AV1 |
| iOS | H.264, HEVC and AV1. VP9 decodes in software. |
| macOS | H.264, HEVC and AV1. VP9 when VideoToolbox reports that it can, as on a MacBook Air M2 *(not released yet)*. |
| Desktop JVM on a Mac | VideoToolbox. VP9 decodes in software. |
| Desktop JVM on Windows | Direct3D 11, on by default. It has not run on a real Windows GPU yet (#101). |
| Desktop JVM on Linux | NVDEC first, then VA-API *(not released yet)*. Neither has run on a real GPU yet (#695). |
| Web | H.264, HEVC, VP9 and AV1, where the browser decodes them in hardware |

Where no hardware decoder opens, the player decodes in software. On Linux it also gives a warning.

On Android, VP9 and AV1 decode in hardware through the view's direct MediaCodec path only. H.264 and HEVC also
decode in hardware through FFmpeg.

## HDR and Dolby Vision

HDR shows as HDR in the native views only: `KitePlayerView` on Android, and the Metal views on iOS and macOS.
`KiteRenderPath.ComposeCanvas` tone maps on every platform. The 360 degree view on Android does too.

The Metal renderer converts Dolby Vision profile 5 and 10.0 to HDR10 on the GPU. Every other renderer gets the
picture converted on the CPU, which keeps up at 1080p but not at 4K.

## iOS

`kiteplayer` builds for `iosArm64`, `iosSimulatorArm64` and `iosX64` *(the last one is not released yet)*.
`kiteplayer-compose` and `kiteplayer-audioviz` have no `iosX64`, because Compose Multiplatform publishes none.

## macOS

In a native macOS app, `kiteplayer-compose` draws the video through the Compose canvas
(`KiteRenderPath.ComposeCanvas`). Native macOS Compose cannot host the AppKit view.

## Desktop JVM

The build carries FFmpeg and libass for macOS (Apple silicon and Intel), Linux (x64 and arm64) and Windows (x64).

- Intel Macs are *not released yet*, and nobody has run the player on one.
- Nobody has played sound on a real Linux or Windows computer yet.

## Web

- `kiteplayer-compose` draws the video inside Compose's own WebGL context, so clipping, alpha and other Compose
  content work as on the other platforms. It runs the player on the page's main thread.
- The worker player draws on a canvas of its own. [Setup](setup.md#web) shows both ways.
- HLS and DASH play in the web worker, or on the page with an async codec module.
- The worker takes a `PlayerConfig`, except for the parts that hold code *(not released yet)*.
- `kiteplayer-audioviz` keeps no song maps between visits, because a page has no file system. Implement
  `SongMapStore` over the browser's own storage to keep them.

The web build plays fewer formats, because its codec module is a much smaller FFmpeg:

- **Opens:** MP4 and MOV, Matroska and WebM, MPEG-TS, AVI, MP3, raw AAC, FLAC, Ogg, WAV, HLS and WebVTT.
- **Decodes:** H.264, HEVC, VP8, VP9, AV1 (on one thread), MPEG-4 Part 2, AAC, MP3, FLAC, Opus, Vorbis, AC-3,
  E-AC-3 and PCM.
- **Does not play:** WMV and FLV files, MPEG-2 video, and DTS, TrueHD and ALAC sound.

The [table of the format tests](capabilities.md#formats-on-the-web) shows which clips play in Chrome.
[KiteFFmpeg's platform page](https://github.com/yuroyami/KiteFFmpeg/blob/main/docs/platforms.md) has the full list.

### Kotlin/JS

`kiteplayer`, `kiteplayer-compose` and `kiteplayer-audioviz` also compile for `js`. There, `KitePlayer()` reports
that the target is not available, and the Compose modules draw no video. Use `wasmJs` to play media.

## tvOS

`KitePlayer()` on tvOS is *not released yet*, and nothing has played on an Apple TV yet.

- `KitePlayerUIView` shows the picture. With `showsControls` it draws controls for the focus engine and the remote:
  Play/Pause plays or pauses, and left and right seek by 10 seconds while the bar is hidden.
- `player.attachMediaSession()` fills the Now Playing card and takes the buttons of the remote.
- From tvOS 17, the view asks the television for the frame rate of the video when the viewer allows it.
  `matchesDisplayMode = false` turns that off.
- There is no Compose module and no picture-in-picture, and HDR shows as standard range.

It uses `kiteplayer`, `kiteplayer-ffmpeg`, `kiteplayer-libass` and `kiteplayer-output`, with the same Metal
renderers and CoreAudio output as iOS.

## Linux, Windows and Android Native

These are the Kotlin/Native targets, not the desktop JVM. KitePlayer has no audio output and no HTTPS there.
`KitePlayer()` throws, and `KitePlayer.isAvailable` is false. To use the engine, pass `KiteFFmpegMediaBackend()` and
your own `OutputBackend` to `KitePlayer.create`.

Android Native means `androidNativeArm32`, `androidNativeArm64` and `androidNativeX64`. KiteFFmpeg has no
`androidNativeX86` build.

## watchOS and other engine-only targets

The engine modules `kiteplayer-core`, `kiteplayer-io` and `kiteplayer-subtitles` also build for watchOS and Android
Native. So do `kiteplayer-output`, `kiteplayer-view`, `kiteplayer-adaptive`, `kiteplayer-analysis`,
`kiteplayer-network` and `kiteplayer-test`. Where a platform has no audio output, video view or HTTP engine yet, these modules hold the
common types only, and your app can supply its own.

## Limits on every platform

- **DRM:** KitePlayer asks no license server, so it does not play media that only Widevine, FairPlay or PlayReady
  unlocks. It plays Common Encryption media when the app gives the keys in `MediaItem.drm`.
  [Protected media](protected-media.md) shows how, and what happens without keys.
- **360 degree video:** a cube map or a fisheye picture plays flat. An HDR one plays flat in the native view below
  Android 12, and `KiteVideo` on Android needs Android 13 or later. See [360 degree video](spherical-video.md).

Missing features and known bugs are [open issues](https://github.com/yuroyami/KitePlayer/issues).
