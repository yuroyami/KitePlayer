# Moving from ExoPlayer

This page shows the calls of ExoPlayer and Media3 beside the calls of KitePlayer, with an example for each common task.
An app that wants to keep its screens and its session takes [the adapter](#both-players-in-one-app) instead.

## What is different everywhere

- **No `prepare`.** `open` reads the file, shows the first picture paused, and then returns. It throws when it cannot.
- **Calls suspend.** `open`, `seek`, `stop` and the choice of a track return when they are done. `play`, `pause` and the
  setters return at once.
- **Any thread.** ExoPlayer belongs to one thread. A `KitePlayer` takes calls from every thread.
- **State is a flow.** `player.state` holds everything a screen shows, and `player.progress` the position.
- **Times are `Duration`**, not milliseconds in a `Long`. An unknown length is null, not `C.TIME_UNSET`.
- **FFmpeg reads every file**, and the phone's decoders decode what they can. There is no extractor, no renderer and no
  media source to choose or to add.

## The calls

| ExoPlayer and Media3 | KitePlayer | What is different |
| --- | --- | --- |
| `ExoPlayer.Builder` | `KitePlayer`, `PlayerConfig` | `KitePlayer { … }` sets the options, and `KitePlayer.reconfigure` changes them later. |
| `Player.setMediaItem`, `Player.prepare` | `KitePlayer.open` | One call, which suspends and throws. |
| `Player.play`, `Player.pause` | `KitePlayer.play`, `KitePlayer.pause` | |
| `Player.setPlayWhenReady` | `KitePlayer.play` | Call it after `open`. `PlayerSnapshot.playRequested` reads it. |
| `Player.seekTo` | `KitePlayer.seek`, `KitePlayer.requestSeek` | `requestSeek` returns at once and merges the seeks of a dragged bar. |
| `Player.seekForward`, `Player.seekBack` | `KitePlayer.requestSeekBy` | You give the step. |
| `ExoPlayer.setSeekParameters` | `SeekMode` | Each seek names its own: exact, or a keyframe near it. |
| `Player.stop` | `KitePlayer.stop` | The item closes, so a later play needs an `open`. |
| `Player.release` | `KitePlayer.close`, `KitePlayer.closeAndAwait` | |
| `Player.getCurrentPosition` | `KitePlayer.position`, `Progress.position` | |
| `Player.getDuration` | `PlayerSnapshot.duration` | |
| `Player.getBufferedPosition` | `Progress.bufferedAhead`, `Progress.bufferedRanges` | |
| `Player.getPlaybackState` | `PlaybackStatus` | `Playing`, `Paused` and `Buffering` are states of their own. |
| `Player.Listener` | `KitePlayer.state`, `KitePlayer.losslessEvents` | |
| `Player.setPlaybackSpeed` | `KitePlayer.setSpeed`, `KitePlayer.setPitch` | |
| `Player.setVolume` | `KitePlayer.setVolume`, `KitePlayer.setMuted` | |
| `Player.setMediaItems` | `KitePlayer.openQueue` | |
| `Player.addMediaItem`, `Player.removeMediaItem`, `Player.moveMediaItem` | `KitePlayer.addToQueue`, `KitePlayer.removeFromQueue`, `KitePlayer.moveInQueue` | |
| `Player.seekToNext`, `Player.seekToPrevious` | `KitePlayer.next`, `KitePlayer.previousOrRestart` | |
| `Player.setRepeatMode`, `Player.setShuffleModeEnabled` | `KitePlayer.setLoop`, `KitePlayer.setShuffle` | |
| `ExoPlayer.setPauseAtEndOfMediaItems` | `KitePlayer.setPauseAtItemEnd` | |
| `Player.getCurrentTracks` | `PlayerSnapshot.tracks`, `TrackInfo` | A plain list for each kind, with no groups. |
| `Player.setTrackSelectionParameters` | `KitePlayer.selectTrack`, `KitePlayer.setVariantLimits` | The preferred languages are in `AudioConfig.preferredLanguages` and `SubtitleConfig.preferredLanguages`. |
| `MediaItem.SubtitleConfiguration` | `SubtitleSource`, `KitePlayer.addExternalSubtitle` | A file can also join the film that plays. |
| `MediaItem.ClippingConfiguration` | `MediaItem.clip` | |
| `MediaItem.LiveConfiguration` | `BufferPolicy.liveDelay` | |
| `MediaItem.DrmConfiguration` | `MediaItem.drm`, `DrmConfig` | Keys that the app holds only. See [what has no equal](#what-has-no-equal). |
| `MediaItem.AdsConfiguration` | `MediaItem.interstitials` | See [ads](ads.md). |
| `MediaMetadata` | `MediaItem.title`, `MediaItem.cover`, `PlayerSnapshot.metadata` | |
| `DefaultHttpDataSource.Factory` | `MediaItem.headers`, `NetworkConfig` | |
| `DataSource` | `MediaIo`, `MediaItem.io` | |
| `SimpleCache` | `NetworkConfig.segmentStore`, `NetworkConfig.ioCache` | |
| `DownloadManager` | `KiteDownloadManager`, `KiteDownloads` | |
| `DefaultLoadControl` | `BufferPolicy` | |
| `Player.setVideoSurface` | `KitePlayer.attachRenderer` | See [Play without a view](without-a-view.md). |
| `PlayerView` | `KitePlayerView`, `KitePlayerControls` | |
| `MediaSession`, `MediaSessionService` | `attachMediaSession`, `KitePlayerMediaService` | |
| `Player.setAudioAttributes`, `ExoPlayer.setHandleAudioBecomingNoisy` | `attachMediaSession`, `AudioConfig.purpose` | The session takes the focus and hears the headphones. |
| `ExoPlayer.setWakeMode` | `MediaNotificationOptions.wakeLocks` | |
| `ExoPlayer.setSkipSilenceEnabled` | `KitePlayer.setSkipSilence` | |
| `AudioProcessor` | `KitePlayer.attachAudioEffect`, `KitePlayer.setEqualizer`, `KitePlayer.attachAudioTap`, `MediaItem.audioFilter` | An effect gives back as many frames as it gets. A tap reads the sound and does not change it. |
| `ExoPlayer.setVideoEffects` | `KitePlayer.setVideoAdjustments`, `KitePlayer.setVideoTransform`, `MediaItem.videoFilter` | |
| `ExoPlayer.createMessage` | `KitePlayer.setMarkers`, `PlayerEvent.MarkerReached` | |
| `AnalyticsListener` | `KitePlayer.stats`, `PlayerEvent.ItemFinished` | |
| `PlaybackException` | `PlaybackException`, `PlaybackError` | A type for each cause, with no error codes. See [Errors](errors.md). |

## An address

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#address -->
```kotlin
fun playFilm(player: KitePlayer, scope: CoroutineScope) = scope.launch {
    // Comes back once the first picture is there, or throws. There is no prepare.
    player.open(MediaItem("https://example.com/film.m3u8", headers = mapOf("Authorization" to "Bearer 123")))
    player.seek(10.minutes)
    player.play()
}
```

The screen shows it with `KitePlayerView`, or with `KitePlayerVideo` in Compose. See
[Showing the video](video-on-screen.md).

## A queue

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#queue -->
```kotlin
suspend fun playSeason(player: KitePlayer, addresses: List<String>, from: Int) {
    if (player.state.value.media != null) player.stop()
    player.openQueue(addresses.map { MediaItem(it, id = it) }, startIndex = from)
    player.setLoop(LoopMode.All)
    player.play()
    player.addToQueue(MediaItem("https://example.com/extra.mp4"))
}
```

## Tracks

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#tracks -->
```kotlin
suspend fun chooseTracks(player: KitePlayer) {
    val tracks = player.state.value.tracks
    tracks.audio.firstOrNull { it.isLanguage("fr") }?.let { player.selectTrack(TrackKind.Audio, it.id) }
    // No subtitles.
    player.selectTrack(TrackKind.Subtitle, null)
    // The automatic choice of quality stays on, below these limits.
    player.setVariantLimits(maxBitrate = 3_000_000, maxVideoHeight = 720)
}
```

## Subtitles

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

The player draws the lines on the picture itself, so there is no `SubtitleView` and no `onCues`. An app that draws them
itself reads `KitePlayer.subtitleCues`.

## Sound in the background

<!-- example: kiteplayer-sample-android/src/io/github/yuroyami/kiteplayer/sample/android/MovingFromExoPlayer.kt#background -->
```kotlin
/** The lock screen, the notification, the audio focus and the headphones. It closes with the player. */
fun playInBackground(player: KitePlayer, context: Context, @DrawableRes icon: Int): KitePlayerMediaSession =
    player.attachMediaSession(context, MediaNotificationOptions(smallIcon = icon))
```

The manifest needs the service of KitePlayer and three permissions, which
[Background playback](background-playback.md#set-up-android) lists.

## Errors

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#errors -->
```kotlin
suspend fun openOrTell(player: KitePlayer, item: MediaItem, tell: (String) -> Unit) {
    try {
        player.open(item)
        player.play()
    } catch (failure: PlaybackException) {
        tell(
            when (val error = failure.error) {
                is PlaybackError.SourceUnavailable -> "The film cannot be reached: ${error.reason}"
                is PlaybackError.DrmUnsupported -> "This film is protected"
                else -> error.message
            },
        )
    }
}

/** What goes wrong after the open, and the end of the film. Both flows never end, so each has a coroutine. */
fun watch(player: KitePlayer, scope: CoroutineScope, tell: (String) -> Unit) {
    scope.launch { player.losslessEvents.collect { if (it is PlayerEvent.Failed) tell(it.error.message) } }
    scope.launch { player.state.collect { if (it.status == PlaybackStatus.Ended) tell("The end") } }
}
```

After an error, `open` the item again. There is nothing to prepare.

## Offline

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

`KiteDownloadManager` keeps a list of downloads through a restart, as the `DownloadManager` of Media3 does. The files of
one cannot be read by the other, so downloads have to be made again. See [Offline downloads](offline-downloads.md).

## Protected media

<!-- example: kiteplayer-sample-shared/src/io/github/yuroyami/kiteplayer/sample/shared/MovingOver.kt#keys -->
```kotlin
suspend fun playEncrypted(player: KitePlayer, keyId: String, key: String) {
    player.open(MediaItem("https://example.com/film.mpd", drm = DrmConfig(keys = mapOf(keyId to key))))
    player.play()
}
```

This plays media whose keys the app has. Widevine does not play. See [Protected media](protected-media.md).

## Both players in one app

`kiteplayer-media3` gives a `KitePlayer` the `Player` interface of Media3. A screen, a session and a car then take it in
the place of an ExoPlayer, and an app can move over one kind of file at a time:

<!-- example: kiteplayer-sample-android/src/io/github/yuroyami/kiteplayer/sample/android/MovingFromExoPlayer.kt#both players -->
```kotlin
/** [exo] plays everything but the containers that it does not know. Both answer to the same screens. */
fun playerFor(context: Context, exo: Player, address: String): Player {
    val ending = address.substringBefore('?').substringAfterLast('.').lowercase()
    val player = if (ending in setOf("wmv", "rmvb", "iso", "m2ts")) KitePlayer().asMedia3Player(focusContext = context) else exo
    player.setMediaItem(MediaItem.fromUri(address))
    player.prepare()
    return player
}
```

- [KitePlayer behind Media3](media3.md) says what the adapter does not offer.
- Play one of the two at a time. Each takes a video decoder of the phone, and small phones have few.
- FFmpeg adds to the size of the app. See [App size and licensing](app-size-and-licensing.md).

## What has no equal

| ExoPlayer and Media3 | Issue |
| --- | --- |
| Widevine, with a licence server | [#1515](https://github.com/yuroyami/KitePlayer/issues/1515) |
| PlayReady | [#1517](https://github.com/yuroyami/KitePlayer/issues/1517) |
| `CastPlayer` | [#1557](https://github.com/yuroyami/KitePlayer/issues/1557) |
| An effect of your own in OpenGL | [#1654](https://github.com/yuroyami/KitePlayer/issues/1654) |
| Downloads of protected films | [#1519](https://github.com/yuroyami/KitePlayer/issues/1519) |
| `ExoPlayer.setPreferredAudioDevice` | [#1670](https://github.com/yuroyami/KitePlayer/issues/1670) |
