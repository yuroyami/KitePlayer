# Swift

The Swift package lets an iOS or macOS app use KitePlayer from Swift alone. It has two parts:

- `KitePlayerKit`, a prebuilt XCFramework. It holds the whole Kotlin player for `iosArm64`,
  `iosSimulatorArm64` and `macosArm64`, with FFmpeg, libass and the Apple audio and video output.
- `KitePlayer`, a thin Swift layer over that framework. It holds no player logic of its own: every
  call goes to the Kotlin player.

## Add the package

The package is not released yet. No release holds the framework, so Xcode finds no version to add.
Until the next release, [build the framework](#build-the-framework) and use the package from a
checkout, with `KITEPLAYER_LOCAL_XCFRAMEWORK=1` set.

In Xcode, choose **File > Add Package Dependencies** and enter
`https://github.com/yuroyami/KitePlayer`. The package needs iOS 15 or macOS 12.

The framework is dynamic, so the app needs no linker flags. It carries a privacy manifest with the
two entries that the [iOS setup](../README.md#ios-setup) lists, so the app does not have to declare
them again.

### Intel Macs

The framework has one architecture for each platform: arm64 for iOS devices, for the iOS simulator and
for macOS. It has no x86_64 slice, so two builds need a setting in Xcode:

- A Mac app that is archived for both architectures does not link. Set `EXCLUDED_ARCHS` to `x86_64`,
  and the app then runs on Apple silicon only.
- A simulator build on Apple silicon links when `ONLY_ACTIVE_ARCH` is `YES`, the default of a debug
  build. For another configuration, set `EXCLUDED_ARCHS[sdk=iphonesimulator*]` to `x86_64`. The
  simulator of an Intel Mac cannot run the framework.

## What the Swift layer gives

| Kotlin | Swift |
| --- | --- |
| `suspend fun open`, `seek`, `stop`, `selectTrack`, `closeAndAwait` | `async throws` calls. Cancelling the Swift task cancels the Kotlin call. |
| `StateFlow` and `SharedFlow`: `state`, `progress`, `stats`, `subtitleCues`, `events` | `AsyncStream`s with the same names. The watch stops when the loop ends. |
| `PlayerSnapshot` | The published properties `status`, `position`, `duration` and `error`, for SwiftUI. |
| `kotlin.time.Duration` | `TimeInterval`, in seconds. |
| `PlaybackStatus` | The Swift enum `PlayerStatus`. |
| `PlaybackError`, `PlaybackWarning`, `PlayerEvent` | The Swift enums `PlayerError`, `PlayerWarning` and `PlayerEvent`. A `switch` over them is exhaustive. Each case carries the Kotlin value with its details. |
| A failed call | `KitePlayerFailure.playback(PlayerError, message:)` or `KitePlayerFailure.refused(message)`. A cancelled call throws `CancellationError`. |

The video views:

- `KitePlayerVideoView(player:)` is the SwiftUI view on both platforms.
- On iOS, `KitePlayerVideoUIView` is the UIKit view. It draws into a sample buffer layer. Swift
  cannot import a Kotlin subclass of a UIKit class, so the Kotlin `KitePlayerUIView` is not
  available from Swift.
- On macOS, `KitePlayerNSView` is the AppKit view. It draws into a sample buffer layer.

Everything else is on `player.kotlin`, the Kotlin `KitePlayer`, as Kotlin's Objective-C export
shapes it. A Kotlin call that can fail throws a Swift error there too.

## Licenses

KitePlayer is Apache-2.0. The framework also holds FFmpeg, LAME and FriBidi, which use the LGPL, and
other libraries whose licenses ask for their text. An app that ships the framework has the duties
that [App size and licensing](../README.md#app-size-and-licensing) lists.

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
