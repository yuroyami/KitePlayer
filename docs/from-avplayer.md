# Moving from AVPlayer

This page shows the calls of AVFoundation beside the calls of KitePlayer, with an example for each common task. The table
has the Kotlin names. A Swift app uses the [Swift package](swift.md), whose calls have the same names, are `async` and
count in seconds.

## What is different everywhere

- **No status to observe first.** `open` reads the file, shows the first picture paused, and then returns. It throws when
  it cannot.
- **One object.** There is no asset, no player item and no player layer to hold together. A `MediaItem` is only a
  description, so it can be used twice.
- **No key-value observing.** `player.state` and `player.progress` are flows, and streams in Swift. They tell the position
  without a time observer.
- **The rate and the playing are apart.** `setSpeed` does not start a paused player.
- **FFmpeg reads every file**, so an MKV, an AVI or an Ogg plays too. VideoToolbox decodes what it can.

## The calls

| AVFoundation | KitePlayer | What is different |
| --- | --- | --- |
| `AVPlayer`, `AVPlayerItem`, `AVURLAsset` | `KitePlayer`, `MediaItem` | |
| `AVPlayer.replaceCurrentItem(with:)` | `KitePlayer.stop`, `KitePlayer.open` | |
| `AVPlayer.play`, `AVPlayer.pause` | `KitePlayer.play`, `KitePlayer.pause` | |
| `AVPlayer.rate`, `AVPlayer.defaultRate` | `KitePlayer.setSpeed` | From 0.25 to 4. It does not start the player, and it does not play backwards. |
| `AVPlayer.seek(to:)` | `KitePlayer.seek`, `KitePlayer.requestSeek` | `SeekMode` takes the place of the tolerances. `requestSeek` merges the seeks of a dragged bar. |
| `AVPlayer.currentTime()` | `KitePlayer.position` | |
| `AVPlayer.addPeriodicTimeObserver` | `KitePlayer.progress`, `PlayerConfig.progressInterval` | |
| `AVPlayer.addBoundaryTimeObserver` | `KitePlayer.setMarkers`, `PlayerEvent.MarkerReached` | |
| `AVPlayer.timeControlStatus`, `AVPlayerItem.status` | `PlaybackStatus` | One value for both. |
| `AVPlayer.volume`, `AVPlayer.isMuted` | `KitePlayer.setVolume`, `KitePlayer.setMuted` | |
| `AVPlayer.automaticallyWaitsToMinimizeStalling` | `BufferPolicy` | |
| `AVPlayer.audiovisualBackgroundPlaybackPolicy` | `BackgroundPolicy` | |
| `AVPlayer.audioOutputDeviceUniqueID` | `KitePlayer.setAudioOutputDevice` | On a Mac. |
| `AVPlayerItem.duration` | `PlayerSnapshot.duration` | Null when nothing says it. |
| `AVPlayerItem.loadedTimeRanges` | `Progress.bufferedRanges`, `Progress.bufferedAhead` | |
| `AVPlayerItem.seekableTimeRanges` | `Progress.liveWindow`, `PlayerSnapshot.seekable` | |
| `AVPlayerItem.preferredForwardBufferDuration` | `BufferPolicy.totalDuration` | |
| `AVPlayerItem.preferredPeakBitRate`, `AVPlayerItem.preferredMaximumResolution` | `KitePlayer.setVariantLimits` | |
| `AVPlayerItem.select(_:in:)` | `KitePlayer.selectTrack` | Every track is in one list for its kind. |
| `AVPlayerItem.forwardPlaybackEndTime` | `MediaItem.clip` | |
| `AVPlayerItem.audioTimePitchAlgorithm` | `KitePlayer.setPreservePitch` | |
| `AVPlayerItem.videoComposition` | `KitePlayer.setVideoAdjustments`, `KitePlayer.setVideoTransform` | |
| `AVPlayerItem.textStyleRules` | `KitePlayer.setSubtitleStyle` | |
| `AVPlayerItem.accessLog`, `AVPlayerItem.errorLog` | `KitePlayer.stats`, `PlayerEvent.ItemFinished` | |
| `AVPlayerItem.didPlayToEndTimeNotification` | `PlaybackStatus.Ended`, `PlayerEvent.ItemFinished` | |
| `AVPlayerItemMetadataOutput` | `KitePlayer.timedEvents`, `PlayerEvent.TimedEventReached` | See [timed events](timed-events.md). |
| `AVPlayerItemLegibleOutput` | `KitePlayer.subtitleCues` | |
| `AVPlayerItemVideoOutput` | `VideoRenderer`, `KitePlayer.captureFrame` | See [Play without a view](without-a-view.md). |
| `AVPlayerInterstitialEventController` | `MediaItem.interstitials`, `KitePlayer.skipInterstitial` | |
| `AVQueuePlayer` | `KitePlayer.openQueue`, `KitePlayer.addToQueue`, `KitePlayer.next` | It goes back too. The items join without a gap. |
| `AVPlayerLooper` | `KitePlayer.setLoop`, `KitePlayer.setAbLoop` | |
| `AVPlayerLayer` | `KitePlayerUIView`, `KitePlayerNSView`, `MetalVideoRenderer` | In Swift, `KitePlayerVideoView`. |
| `AVPictureInPictureController` | `KitePlayerPictureInPicture` | |
| `AVAssetImageGenerator` | `KitePlayer.thumbnailAt`, `Thumbnails.at` | |
| `AVAssetResourceLoaderDelegate` | `MediaIo`, `MediaItem.io` | |
| `AVAssetDownloadURLSession` | `KiteDownloads`, `KiteDownloadManager` | From Kotlin only. |
| Headers of a request | `MediaItem.headers` | AVFoundation has no public option for them. |

## An address

<!-- example: swift/Tests/ImportCheck/MovingFromAVPlayer.swift#swift address -->
```swift
struct FilmScreen: View {
    @StateObject private var player = KitePlayer()

    var body: some View {
        KitePlayerVideoView(player: player)
            .task {
                do {
                    // Comes back once the first picture is there. There is no status to observe first.
                    try await player.open(URL(string: "https://example.com/film.m3u8")!)
                    try await player.seek(to: 600)
                    try player.play()
                } catch {
                    print(error.localizedDescription)
                }
            }
    }
}
```

In Kotlin:

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#address -->
```kotlin
fun playFilm(player: KitePlayer, scope: CoroutineScope) = scope.launch {
    // Comes back once the first picture is there, or throws. There is no prepare.
    player.open(MediaItem("https://example.com/film.m3u8", headers = mapOf("Authorization" to "Bearer 123")))
    player.seek(10.minutes)
    player.play()
}
```

## A queue

<!-- example: swift/Tests/ImportCheck/MovingFromAVPlayer.swift#swift queue -->
```swift
@MainActor
func playSeason(_ player: KitePlayer, _ addresses: [String], from index: Int) async throws {
    let items = try addresses.map { try MediaItemBuilder(uri: $0).id(text: $0).build() }
    try await player.stop()
    try await player.openQueue(items, startIndex: index)
    try player.play()
}
```

## Tracks

<!-- example: swift/Tests/ImportCheck/MovingFromAVPlayer.swift#swift tracks -->
```swift
@MainActor
func chooseFrench(_ player: KitePlayer) async throws {
    for await state in player.states where state.status == .paused || state.status == .playing {
        if let french = state.snapshot.tracks.audio.first(where: { $0.isLanguage(tag: "fr") }) {
            _ = try await player.selectTrack(french)
        }
        break
    }
    _ = try await player.deselectTrack(.subtitle)
}
```

## Subtitles

A subtitle file needs no asset of its own. It goes with the item, or joins the film that plays:

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#subtitles -->
```kotlin
suspend fun playWithSubtitles(player: KitePlayer) {
    val french = SubtitleSource("https://example.com/film.fr.srt", title = "Français", language = "fr", selectImmediately = true)
    player.open(MediaItem("https://example.com/film.mp4", externalSubtitles = listOf(french)))
    player.play()
    // A file that the viewer finds later joins the film that plays.
    player.addExternalSubtitle(SubtitleSource("https://example.com/film.en.vtt", language = "en"))
}
```

## Sound in the background

Add `audio` to `UIBackgroundModes` in `Info.plist`, then call `player.attachMediaSession()` from Kotlin. It sets the audio
session, fills the lock screen, takes its buttons, and pauses for a call. The app writes no `MPNowPlayingInfoCenter` and
no `MPRemoteCommandCenter` code. See [Background playback](background-playback.md#apple).

## Errors

<!-- example: swift/Tests/ImportCheck/MovingFromAVPlayer.swift#swift errors -->
```swift
@MainActor
func openOrTell(_ player: KitePlayer, _ url: URL, tell: (String) -> Void) async {
    do {
        try await player.open(url)
        try player.play()
    } catch let KitePlayerFailure.playback(error, message) {
        if case .drmUnsupported = error { tell("This film is protected") } else { tell(message) }
    } catch {
        tell(error.localizedDescription)
    }
}

/// What goes wrong after the open, and the end of the film.
@MainActor
func watch(_ player: KitePlayer, tell: @escaping (String) -> Void) async {
    for await state in player.states {
        if state.status == .failed { tell("The film stopped") }
        if state.status == .ended { tell("The end") }
    }
}
```

[Errors](errors.md) says what each one means.

## Offline

Downloads are a call of Kotlin:

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#offline -->
```kotlin
suspend fun keepAndPlay(directory: String, film: MediaItem) {
    val store = checkNotNull(fileDownloadStore(directory)) { "this platform has no files" }
    KiteDownloads.download(film, DownloadSelection(maxVideoHeight = 720), store).collect { progress ->
        println("${progress.resourcesDone} of ${progress.resourcesTotal}")
    }
    val player = KitePlayer {
        network {
            downloadStore = store
            offline = true
        }
    }
    player.open(film)
    player.play()
}
```

A `.movpkg` that AVFoundation downloaded cannot be read. See [Offline downloads](offline-downloads.md).

## Protected media

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#keys -->
```kotlin
suspend fun playEncrypted(player: KitePlayer, keyId: String, key: String) {
    player.open(MediaItem("https://example.com/film.mpd", drm = DrmConfig(keys = mapOf(keyId to key))))
    player.play()
}
```

This plays media whose keys the app has. FairPlay does not play. See [Protected media](protected-media.md).

## Both players in one app

- Keep AVPlayer for FairPlay and for AirPlay video, and take KitePlayer for the files that AVPlayer refuses.
- The two have no common interface, so put your own in front of them.
- Play one at a time. Both share the audio session of the app, and both would fill the lock screen, so close the session
  of KitePlayer before AVPlayer takes over.
- FFmpeg adds to the size of the app. See [App size and licensing](app-size-and-licensing.md).

## What has no equal

| AVFoundation | Issue |
| --- | --- |
| FairPlay, with `AVContentKeySession` | [#1516](https://github.com/yuroyami/KitePlayer/issues/1516) |
| `AVPlayer.allowsExternalPlayback`, video over AirPlay | [#1558](https://github.com/yuroyami/KitePlayer/issues/1558) |
| SharePlay, with `AVPlaybackCoordinator` | [#1560](https://github.com/yuroyami/KitePlayer/issues/1560) |
| `AVRoutePickerView` for the sound | [#1670](https://github.com/yuroyami/KitePlayer/issues/1670) |
| Dolby Atmos with head tracking | [#1671](https://github.com/yuroyami/KitePlayer/issues/1671) |
