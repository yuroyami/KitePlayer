# KitePlayer behind Media3

`kiteplayer-media3` gives a KitePlayer the `Player` interface of AndroidX Media3. An app whose screens,
media session and statistics are written for that interface can then play some of its files with
KitePlayer and keep ExoPlayer for the rest. The module is for Android only. [Moving from ExoPlayer](from-exoplayer.md) has the calls of
both side by side.

```kotlin
androidMain.dependencies {
    implementation("io.github.yuroyami:kiteplayer-media3:<version>")
}
```

```kotlin
val media3: Player = KitePlayer().asMedia3Player()
playerView.player = media3
media3.setMediaItem(MediaItem.fromUri("https://example.com/movie.mkv"))
media3.prepare()
media3.play()
```

`Media3Activity` in `kiteplayer-sample-android` is that screen.

- Use the Media3 player on the thread of its looper, the main thread by default.
- The `KitePlayer` stays yours to call. What you change there shows in the Media3 player.
- `release()` closes the KitePlayer. Make one adapter for each player.

## Items

The default mapping takes the address, the media id, the title, artist and album, the clipping and the subtitle
files of a Media3 item. For anything else, such as request headers, pass a mapping of your own:

```kotlin
player.asMedia3Player(toMediaItem = { item -> kiteMediaItem(item).copy(headers = headersFor(item)) })
```

An item opens as soon as it is set, paused, so `prepare()` has nothing left to do. After an error,
`prepare()` opens the item again where it stopped.

The [rules for the viewer](player-api.md#what-the-viewer-may-do) of an item hold for every call on the Media3 player, because
a screen, a media session and a car all press its buttons through it. Call the `KitePlayer` itself where the rules
must not hold.

## Tracks and subtitles

Each track is in a group of its own. The track menu of `PlayerView` works, and so do track overrides,
disabled track types, and the largest video height and bitrate. The other constraints of
`TrackSelectionParameters` do nothing.

KitePlayer lays the subtitles out and styles them, and Media3 gets them as bitmap cues. So the caption
style of a `SubtitleView` does not change them, and `KitePlayer.setSubtitleStyle` does. They need a video
surface to be laid out for.

## What has no equal

`getAvailableCommands()` does not offer these:

- audio attributes, which come from `MediaItem.audioContent`, and their focus setting. Pass
  `focusContext` to `asMedia3Player` to take audio focus
- the volume of the device
- playlist metadata
- timed metadata and advertisements as events. An advertisement of the stream plays, and shows as part of
  the item.

A volume above 1, which `KitePlayer.setVolume` can give, reads as 1.
