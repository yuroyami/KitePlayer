# Swift

The Swift package lets an iOS or macOS app use KitePlayer from Swift alone. It has two parts:

- `KitePlayerKit`, a prebuilt XCFramework. It holds the whole Kotlin player for `iosArm64`,
  `iosSimulatorArm64` and `macosArm64`, with FFmpeg, libass and the Apple audio and video output.
- `KitePlayer`, a thin Swift layer over that framework. It holds no player logic of its own: every
  call goes to the Kotlin player.

[Moving from AVPlayer](from-avplayer.md) has the calls of AVFoundation beside these.

## Add the package

The package is not released yet. No release holds the framework, so Xcode finds no version to add.
Until the next release, [build the framework](#build-the-framework) and use the package from a
checkout, with `KITEPLAYER_LOCAL_XCFRAMEWORK=1` set.

In Xcode, choose **File > Add Package Dependencies** and enter
`https://github.com/yuroyami/KitePlayer`. The package needs iOS 15 or macOS 12.

The framework is dynamic, so the app needs no linker flags. It carries a privacy manifest with the
two entries that the [iOS setup](setup.md#privacy-manifest) lists, so the app does not have to declare
them again.

### Intel Macs

The framework has one architecture for each platform: arm64 for iOS devices, for the iOS simulator and
for macOS. It has no x86_64 slice, so two builds need a setting in Xcode:

- A Mac app that is archived for both architectures does not link. Set `EXCLUDED_ARCHS` to `x86_64`,
  and the app then runs on Apple silicon only.
- A simulator build on Apple silicon links when `ONLY_ACTIVE_ARCH` is `YES`, the default of a debug
  build. For another configuration, set `EXCLUDED_ARCHS[sdk=iphonesimulator*]` to `x86_64`. The
  simulator of an Intel Mac cannot run the framework.
The app writes `import KitePlayer` alone. The Kotlin types that the calls take and give, such as
`TrackInfo` and `MediaItemBuilder`, come with it.

## What the package does not have

- Downloads, waveforms, pictures from a local file for a seek bar, SMB, NFS, SRT and CarPlay. The framework
  does not hold the modules that have them.
- tvOS. The framework has no slice for it.
- Controls that are drawn already. `player.makeControlsModel()` gives the model behind them, and the app
  draws the buttons.
- A Swift form of `readPlaylistEntries`, `readPlaylistContents`, `loadSessionData` and `scanAudio`. `player.kotlin` has them, as the next part says.

## The Kotlin player

`player.kotlin` is the Kotlin player, a `KitePlayerCore` in Swift, with every call it has. Three things
are different there:

- A failure is an `NSError`, and a cancelled Swift task does not cancel a waiting call.
- A time is a raw `Int64` in a format of Kotlin's own, not nanoseconds. `TimeInterval(kotlinDuration:)`
  reads one, and `KiteSwift.shared.duration(seconds:)` makes one.
- A time or a track id that can be nil has the type `Any?`. Do not pass a number for it: it compiles, and
  the player reads it wrongly. Use the calls of the Swift layer instead, such as `selectTrack`, `setLoop`,
  `MediaItemBuilder.startPosition(seconds:)` and `BufferPolicyBuilder.liveDelaySeconds`.

## What the Swift layer gives

| Kotlin | Swift |
| --- | --- |
| The waiting calls: `open`, `seek`, `stop`, the tracks, a second subtitle line, added subtitle files, chapters, quality, programs, editions, the queue, playlists, frame steps, captures, recording, `closeAndAwait` | `async throws` calls. Cancelling the Swift task cancels the Kotlin call. |
| `state` and `progress` | `states` and `progress`, `AsyncStream`s of `KitePlayerState` and `KitePlayerProgress`, with every time in seconds. |
| `stats` and `subtitleCues` | `AsyncStream`s with the same names. |
| `setSubtitleLineFilter` | `setSubtitleLineFilter(_:)`, with an `async` closure that answers the lines. |
| `subtitleLines` | `subtitleLines(_:)`, an `AsyncThrowingStream` that ends with the item. |
| `SubtitleCue.Text` for `addSubtitleTrack` | `KitePlayer.subtitleLine(_:from:to:voice:)`, with times in seconds. |
| `losslessEvents` | `events`, an `AsyncStream` that misses none. The other streams give a slow loop the newest value only. |
| `PlayerSnapshot` | The published properties `status`, `position`, `duration` and `error`, for SwiftUI. |
| `SeekMode` | The Swift enum `KitePlayerSeekMode`: `.keyframe`, `.keyframeThenRefine` and `.precise`. |
| `PlaybackStatus` | The Swift enum `PlayerStatus`. |
| `PlaybackError`, `PlaybackWarning`, `PlayerEvent` | The Swift enums `PlayerError`, `PlayerWarning` and `KitePlayerEvent`. A `switch` over them is exhaustive. Each case carries the Kotlin value with its details. |
| A failed call | `KitePlayerFailure.playback(PlayerError, message:)` or `KitePlayerFailure.refused(message)`, with the message in `localizedDescription` too. A cancelled call throws `CancellationError`. |

`open(_ url:)` takes the URL of a document picker as it is. The player holds its security scope for as
long as it reads the file.

## Closing

The player stops and frees everything when Swift frees the `KitePlayer`, for example with the screen that
keeps it in a `@StateObject`. Call `try await player.close()` to do that earlier or to wait for it, for
example before you delete the file. After that `status` is `.idle`, and each call throws.

`KitePlayer(kotlin:)` takes a player that the app made in Kotlin's own form. It closes that one in the same
way, unless `closesKotlinPlayer` is false.

## The video views

- `KitePlayerVideoView(player:)` is the SwiftUI view on both platforms. With
  `pictureInPicture: $isSmall` it has the small floating window: setting the binding opens or closes the
  window, and the binding follows a window that the system opened or closed. An iOS app declares the
  background audio mode for it.
- `KitePlayerVideoUIView` is the UIKit view, and `KitePlayerVideoNSView` the AppKit view. A storyboard can
  name them. Their `displayLayer` is the sample buffer layer that a `KitePlayerPictureInPicture` of your own
  takes.

Swift cannot import a Kotlin subclass of a UIKit or AppKit class, so the Kotlin `KitePlayerUIView` and
`KitePlayerNSView` are not available from Swift.

## Licenses

KitePlayer is Apache-2.0. The framework also holds FFmpeg, LAME and FriBidi, which use the LGPL, and
other libraries whose licenses ask for their text. An app that ships the framework has the duties
that [App size and licensing](app-size-and-licensing.md) lists.

The texts are in the `Licenses` folder of each framework, which is `Resources/Licenses` on macOS.
[NOTICE](../NOTICE) lists each component.

## Build the framework

The Kotlin Toolchain has no framework product, so `scripts/build-xcframework.py` links the framework
itself. For each platform it relinks the test binary of `kiteplayer-swift`, reads the klibs from the
toolchain's log and links them with `-produce=framework`. It also writes
`swift/Sources/KitePlayer/Generated.swift`, the Swift enums, from the framework's header.

```bash
python3 scripts/build-xcframework.py            # build/xcframework/KitePlayerKit.xcframework
python3 scripts/build-xcframework.py --zip      # the release zip, and Package.swift's checksum
```

Each platform is a full Kotlin/Native link of the player, so the script runs them one at a time.

To build and test the Swift layer against the local framework:

```bash
KITEPLAYER_LOCAL_XCFRAMEWORK=1 swift test
```

## Release

`Package.swift` points at `KitePlayerKit-<version>.xcframework.zip` on the GitHub release of the same
version, with its checksum. Before you publish the GitHub release:

1. Take the `-dev` off the version in `library.module-template.yaml` and in
   `kiteplayer-libass-android-natives/module.yaml`, then run
   `python3 scripts/build-xcframework.py --zip`. It updates the version and the checksum in
   `Package.swift`.
2. Commit `Package.swift` with the release commit.
3. Run `publish.yml`. It refuses another version in `Package.swift`, builds the zip again, and stops
   before the upload when the checksum is another one. The artifact `swift-package-<version>` of the
   run then holds the zip with the `Package.swift` that fits it.
4. Tag that commit and attach the zip of the run to the GitHub release.

When the release is public, `swift-package.yml` resolves the package from the tag, as an app does.

The zip with its three platforms is about 64 MB. It does not count toward the klib size check.
