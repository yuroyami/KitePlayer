# Controlling the player

This page lists what a `KitePlayer` can do, grouped by area. The player publishes the
result of each call on `player.state`, which lets a UI read it back. `open`, `openQueue` and
`openPlaylist` throw an `IllegalStateException` while something is open, so call `stop()` first. They
return with the player paused on the first frame, so call `play()` after them. Every other call works
while media plays. The
[API reference](https://yuroyami.github.io/KitePlayer/) has the full signatures.

Calls such as `open`, `seek` and `selectTrack` suspend until they are done. `play`, `pause` and the setters
return at once:

```kotlin
import io.github.yuroyami.kiteplayer.TrackKind
import kotlin.time.Duration.Companion.seconds

player.seek(90.seconds)
player.setSpeed(1.5)
player.setVolume(0.8f)

// isLanguage("fr") also matches the fra and fre spellings that a container may use
val french = player.state.value.tracks.audio.firstOrNull { it.isLanguage("fr") }
if (french != null) player.selectTrack(TrackKind.Audio, french.id)
```

| Area | What to call |
| --- | --- |
| **Playback** | `open`, `play`, `pause`, `stop`, `seek`, `requestSeek`, `stepFrame`, `close`, `closeAndAwait` |
| **Your own names for items** | `MediaItem.id`, and `MediaItem.extras` for more of your texts. They come back in `PlayerSnapshot.media`, in `queue`, in `PlayerEvent.Opened` and in a memento |
| **What kind of file it is** | `PlayerSnapshot.container` names it from its content, such as `MediaContainer.Matroska` or `MediaContainer.Hls`, with a `displayName` for the viewer and a `mimeType`. `PlayerSnapshot.sizeBytes` is the size of the file, or null when nothing says so. `inspect` gives both without playing |
| **How long it is** | A file that states no length, such as a browser recording or an AAC song without a container, gets its real one a moment after the open. The player reads it beside playback: all packets of a file on the device, and only the end of a Matroska file on a server. `durationIsEstimate` says when a length is still a guess. `inspect(item, cover = false, exactDuration = true)` finds it for a library and can read the whole file |
| **The picture of an item** | `coverArt` is the picture of the item that plays, from its file or from `MediaItem.cover`. `setItemCover` changes it while the item plays. See [the picture of an item](media-sources.md#the-picture-of-an-item) |
| **Queue** | `openQueue`, `next`, `previous` and `setLoop`. `previousOrRestart` is what a previous button does: it starts the item again, or near its start opens the one before. `addToQueue`, `removeFromQueue`, `moveInQueue` and `clearQueue` work while the queue plays. Items follow each other on the same audio device with no gap. `QueueConfig.gapless = false` turns that off, and [Gapless queue playback](gapless-queue.md) says when an item opens from scratch instead. `QueueConfig.crossfade` fades one song into the next. `setPauseAtItemEnd(true)` stops after each item until `play`, for a viewer who turned the automatic next episode off. `QueueConfig.onItemFailure` makes the queue skip an item that does not open, instead of stopping on it |
| **Playlists** | `openPlaylist` opens an M3U, PLS or XSPF file as the queue, and also a JSPF file, the ASX and WPL lists of Windows Media Player and the XML that iTunes exports. It also opens an album's cue sheet as the album's tracks, which play from one open of the file with no sample lost or repeated. A FLAC or WavPack file with its cue sheet inside opens the same way, and `inspect` lists its songs in `MediaInspection.songs`. `readPlaylist` gives you the items first, so you can filter or reorder them. `readPlaylistContents` also gives the length and the picture that the list states for each item, and the title, the author, the picture and the TV guides of the list itself. `Playlists.write(player.state.value.queue, PlaylistFormat.M3u8, base = "/music/list.m3u8")` gives the text of a list to save. `addFolderToQueue` of `kiteplayer-io` adds the files beside the open one, see [media-sources.md](media-sources.md#a-folder-as-a-queue). |
| **Shuffle** | `setShuffle`. The items stay in their places, and `PlayerSnapshot.queueOrder` tells you what plays next. `QueueConfig.reshuffleEachLap` draws a new order on each lap under `LoopMode.All`. `QueueConfig.shuffleRule = ShuffleRule.SpreadArtists` keeps two songs of one artist apart, a `ShuffleRule` of your own makes any other order, and `setQueueOrder` takes one order as it is |
| **Speed** | `setSpeed`, from 0.25x to 4x with the pitch kept. `setPreservePitch(false)` lets the pitch change with the speed, as on a tape. `setPitch` moves the pitch by up to 12 semitones, and the speed stays the same |
| **Why it paused** | `PlayerSnapshot.pauseReason` names a call, the headphones, the sleep timer and the others, and `resumesByItself` says whether playback goes on by itself. Your own button calls `pause(PauseReason.Viewer)`. |
| **Still watching?** | `PlayerConfig.viewerCheck = ViewerCheck(after = 3.hours)` asks after three hours without an act of the viewer, `items = 4` after four items in a row. `PlayerSnapshot.asksViewer` is then true for `wait`, a minute by default, and the ready made controls show a button. With no answer the player pauses, or with `atItemEnd` stops at the end of the item. Presses on the controls, the lock screen and a headset count by themselves, and `reportViewerAct` counts one of your own. It is off by default |
| **After a long pause** | `PlayerConfig.resumeRewind = ResumeRewind.Speech` goes back 5 seconds after a pause of a minute, 15 after ten minutes and 30 after a day, and you can give steps of your own. A pause that a phone call made counts too, and so does the time since a memento was made. It is off by default |
| **Sync** | `setExternalClock` makes playback follow a clock that your app owns, for watching together. The player closes a small difference with a speed change of at most 0.5 percent, with the pitch kept. `PlayerConfig.externalClock` sets that limit. The player closes a large difference with one seek. Play and pause stay with your commands |
| **Sound** | `setVolume` (at once, or over a time as a second argument), `AudioConfig.fades` (the sound fades at a pause, a play and a seek, off by default; the picture stops with the sound at the end of the fade), `setMuted`, `setBalance`, `setStereoMode` (mono, one side only, or swapped), `setNightMode` (quiet speech up, loud effects down), `setDialogueLevel` (the voices up or down: the center channel, or what the player finds in the middle of a stereo film), `setVocalRemoval` (takes the singer out of a stereo song, for karaoke; its KDoc says what this simple way cannot do), `setSkipSilence` (every pause longer than a fifth of a second cut down to that, on media with no picture), `setEqualizer` (ten bands and a preamp, and up to 64 filters of your own; `EqualizerSettings.parse` reads the text of a headphone profile, and `EqualizerSettings.graphic` draws a curve through points), `attachAudioEffect` (your own code changes the samples), `setReplayGain`, `setBinauralDownmix` (surround for headphones), `AudioConfig.dolbyCompression` (how much of its own compression a Dolby Digital sound keeps, all of it by default; sound that passes to a receiver undecoded keeps it always, because the receiver decides), `setCrossfeed` (a little of each side in the other ear, on headphones only if you like), `setOutputMode` (compressed sound to a receiver), `setAudioDelay`, `setAudioDelays` (one for each output), `setSleepTimer` (with a fade), `setVideoEnabled(false)` for audio only |
| **Loudness** | `PlayerConfig.audio.volumeCeiling` lets the volume go up to 2.0. Above 1.0, the player softens loud peaks instead of clipping them. `PlayerConfig.audio.replayGain` applies the file's own ReplayGain tags. ReplayGain is off by default. `setLoudnessTarget` brings every item to [one loudness](#one-loudness-for-every-item) |
| **Surround** | Multichannel audio folds into the speakers the device has. `PlayerConfig.audio.upmix = UpmixMode.Surround` also plays mono and stereo from the other speakers of a surround device. Upmix is off by default. `PlayerConfig.audio.binauralDownmix = true` folds 5.1 and 7.1 into stereo for headphones through measured head-related responses (SADIE II, named in `NOTICE`), except where the system spatialises the sound itself; off by default |
| **Output mode** | `PlayerConfig.audio.outputMode` asks for `Pcm` (the default), `Passthrough` or `BitPerfect`, and `PlayerSnapshot.audioOutput` says what the output plays, with its channels, rate and whether the system spatialises it. A refused mode plays PCM and warns once with `AudioOutputModeRefused`, whose detail says why. `Passthrough` sends AC-3, E-AC-3 (with Atmos), DTS, DTS-HD and TrueHD to a receiver unchanged, on Android 10 and later when the route says it takes that format, as an HDMI or S/PDIF receiver does. The receiver decodes the sound, so the volume, equaliser, balance, ReplayGain, audio taps, fades and crossfades do not reach it, and a speed change is refused with `CommandRefused` while it plays. A seek starts the receiver on a whole frame. Passthrough is not yet proven on a receiver. `BitPerfect` works on Android 14 and later with a USB audio device that lists a bit-perfect mixer at the file's own rate and channel count in an integer format, at speed 1 only: the samples then reach the device unchanged, and the player's volume, equaliser, balance, ReplayGain, limiter, upmix and speed should be greyed out, because each of them changes the samples. On Android, spatial audio and `BitPerfect` need `AndroidOutputBackend.withContext(context)`. On iOS, 5.1 and 7.1 go to the system as surround when the route has spatial audio turned on, as AirPods can, and `audioOutput.spatialized` is then true; this is not yet checked on AirPods |
| **What the sound is for** | `PlayerConfig.audio.purpose`, and `setAudioPurpose` while it plays: media (the default), an alarm, a notification, a voice message, a game or spoken directions. See [what the sound is for](background-playback.md#what-the-sound-is-for) |
| **Tracks** | `selectTrack` picks an audio, video or subtitle track. The audio output then opens in the format of the chosen audio track, unless it has that format already. `addExternalAudio` opens an audio file, such as a dub, while the media plays, and plays it. `selectVariant` picks an HLS or DASH variant, `selectAngle` shows another [camera](streaming.md#cameras), `selectProgram` picks a channel of a transport stream, and `selectEdition` picks an edition of a Matroska file, such as another cut of a film (see [Editions and linked files](media-sources.md#editions-and-linked-files)) |
| **Picture** | `setVideoScale` (fit, fill, stretch), `setVideoAdjustments` (brightness, contrast, saturation, hue, gamma, and [a colour matrix](#colours-for-colour-blind-viewers)), `setVideoTransform` (forced aspect, zoom, pan, quarter turns, mirrors), `setRenderQuality` (dithering, debanding, the scaler and the animation upscaler), `setFlashGuard` (dims flashing video, see [Dimming flashing video](video-flash-guard.md)) |
| **Display rate** | On Android 11 and later the video asks the display for its own frame rate. `KitePlayerView.displayRateMatch` is `Seamless` by default, which never shows, `Always` for a film on a television, whose screen goes black for the change, or `Off` |
| **Fading and turning the picture on Android** | `KitePlayerView(context, VideoSurfaceKind.Texture)`, or `surfaceKind="texture"` in a layout, draws the picture in the window, so it fades and turns with the view. It costs one more GPU copy for each frame and shows no HDR, so keep the default for normal playback |
| **Black bars** | `setCutsBlackBars` finds the bars that are part of the picture and cuts them, off by default. `setPictureCrop` cuts the edges the app names. `PlayerSnapshot.cutEdges` says what is cut now. See [black bars](video-on-screen.md#black-bars-in-the-picture) |
| **360 degree video** | `TrackInfo.projection` says whether the video is a 360 degree one. `setSphericalView` turns the view into it and sets how wide the view is, or shows the whole picture flat. `KiteVideo` draws the view on the desktop JVM, iOS, Android 13 and later and the web, and so do the native views of Android, iOS, macOS and the desktop JVM. See [360 degree video](spherical-video.md) |
| **HDR** | `setHdrPolicy`. `HdrPolicy.ToneMap` tone maps everywhere. `PlaybackWarning.HdrToneMapped` tells you when the player tone maps, and `PlayerSnapshot.videoDynamicRange` tells you what the screen shows. `TrackInfo.dolbyVision` names the profile of a Dolby Vision track |
| **Subtitles** | `selectSecondarySubtitle`, `addExternalSubtitle`, `findSubtitles` and `fingerprint` to look a film up at a subtitle site, `addSubtitleTrack` for lines that your app writes, `setSubtitleLineFilter` to change lines before they show, `exportSubtitles` to save a track as a file, `seekToSubtitleLine` (the line showing, the previous or the next), `stepSubtitleDelay` (a line forward or back), `setSubtitleScale`, `setSubtitleDelay`, `setSubtitleStretch` for subtitles made for another picture rate, `setSubtitlePosition`, `setSubtitleStyle`, `setSubtitleSafeArea`, `setForcedPicturesOnly`, `subtitleCues` to draw the lines yourself, and `subtitleLines` and `readSubtitleLines` for all lines of a track as a list. [Subtitles](subtitles.md) describes the formats and the choices |
| **Sections** | `setAbLoop` repeats between two points, and `LoopRounds` gives it a number of rounds, a silent pause between them and a speed that rises or falls. `setLoop(LoopMode.One, rounds)` does the same for the whole item. `setMarkers` fires an event when playback crosses a position, and a `Marker` with `stops` pauses playback at its exact moment. One with `showsOnSeekBar` is a dot on the seek bar of the ready-made controls. `timedEvents` lists the ad breaks and other moments the stream announces, and `PlayerEvent.TimedEventReached` fires as playback reaches each one (see [Timed events](timed-events.md)). `MediaItem.interstitials` puts advertisements or clips into any item, and an HLS stream can ask for its own. `interstitial` reports the asset that plays in place of the main content, and `skipInterstitial` ends it (see [Interstitials](interstitials.md)) |
| **Chapters** | `chapterAt`, `seekToChapter`, `nextChapter`, `previousChapter`. `MediaItem.chapters` and `setItemChapters` give an item a list of your own. See [chapters of your own](media-sources.md#chapters-of-your-own) |
| **Continue at 42:10** | `PlayerConfig.watchHistory = WatchHistory()` notes where each item was stopped, with its length, its tracks and its speed, and opens it there the next time. `WatchHistory.entries` is the list, the latest first, for a row of films to continue. `WatchHistory.load(store)` keeps it between two starts of the app. An item seen up to its credits starts from the beginning. It is off by default, because it says what a person watched |
| **Resume** | `memento()` saves the item, position, tracks and speed. `restore(memento)` puts them back |
| **Picture numbers and timecodes** | `framePosition` says which picture is on the screen: its exact time, its number in the file and its timecode, which counts on from the one that the file states. `seekToFrame` and `seekToTimecode` go to exactly that picture. For an MP4, MOV or AVI with a fixed rate that is known at once. Any other file on the device is read through once, on the first call, and from a server it has a time only |
| **Colours of the picture** | `pictureColors`, a small grid of colours a few times a second, for lamps or a page that glow with the film. See [Colours of the picture](video-on-screen.md#colours-of-the-picture) |
| **Screenshots** | `captureFrame` takes the film's own picture, and `captureView` the picture as the screen shows it, at a size of your choice: the view into a 360 degree video, the zoom, the turn and the picture controls. A paused live stream moves on by one picture for it, because it cannot read the picture on the screen again. `kiteplayer-ffmpeg` encodes the frame to PNG or JPEG with `encodeImage`, and makes thumbnails and waveforms. `captureFrame(withSubtitles = true)` takes the subtitles too, `encodeImage` draws them, and `toRgba` gives the picture as pixels. On the web, the browser encodes the images |
| **Seek bar pictures** | `thumbnailAt` gives the picture of a position: from `MediaItem.thumbnails`, a WebVTT or a BIF file, or from the set an HLS or DASH stream carries, or else from the film itself. A picture of the film is the keyframe at or before the position, read through a second open of the file. That is on for a file on the device and off for an address, and `MediaItem.thumbnailsFromVideo` changes both. `Thumbnails.at` makes a grid of pictures without a player |
| **Recording** | `startRecording` copies what the viewer watches, or on a live stream what the player reads, into a Matroska file, with no re-encode, or into a `RecordingSink` for a place with no path, such as a document the user picked on Android. `stopRecording` finishes the file. A seek ends a recording. `recordStream` records a stream with a reader of its own instead, whatever the viewer does: see [below](#recording-a-programme). The web build cannot record |
| **Picture-in-picture** | `KitePlayerPictureInPicture.createOrNull` on iOS, macOS, the desktop JVM and the web, then `start` and `stop`. On the desktop JVM it opens a floating window. On Android, call `KitePlayerView.enterPictureInPicture(activity)`. The activity needs `android:supportsPictureInPicture`, and the window has its buttons once `attachMediaSession` is called |
| **Rendering** | `attachRenderer`, `detachRenderer`, swappable while media plays. `attachRendererAndAwait` refuses a renderer that cannot show the running decoder's frames, and keeps the renderer that was there before |
| **Diagnosis** | `diagnosticsDump`, `warningHistory`, `supportBundle`, and `KiteLog` as the one logging seam, silent by default. `KitePlayer.openPlayers` counts the players that are not closed. `KiteTrace` records a timeline that Chrome's trace viewer and Perfetto open, also silent by default |

## Changing the configuration

`KitePlayer.reconfigure` changes the `PlayerConfig` of a player that exists, also while a film plays:

```kotlin
player.reconfigure { audio { upmix = UpmixMode.Surround } }
```

The position, the queue, the tracks, the markers and the volume stay. The block starts from the settings
in force, so what a setter changed earlier is kept.

| When it changes | Settings |
|---|---|
| **At once** | `subtitles.reduceMotion`, `stillDuration`, `resumeRewind`, `viewerCheck`, `meteredLimits`, `startQuality`, `watchHistory`, `variantPolicy`, `renderQuality`, `hdrPolicy`, `flashGuard`, `keyframeChoice`, `videoEnabled`, `maxBitrate`, `maxVideoHeight`, `externalClock`, `interstitials`, `interstitialWait`, `progressInterval`, `statsInterval`, `frameEvents`, everything in `queue`, `network.recovery`, `audio.equalizer`, `audio.preservePitch`, `audio.volumeCeiling`, `subtitles.delay`, `fontScale`, `style`, `forcedPicturesOnly`, `forcedPicturesWhenOff` and `secondaryPlacement`, and `buffer.readyDuration`, `readyPackets`, `totalBytes`, `totalDuration` and `liveDelay` |
| **At once, by opening the item again at its position** | `hardwareDecode`, `deinterlace`, `decoderTuning`, `frameDrop`, `syncMode`, the rest of `audio`, `subtitles.typesetting`, `fonts`, `assColorMatching` and `hearingImpairedNotes`, and `buffer.softTarget`, `videoFrameQueue`, `stallTimeout` and `decoderTimeout`. A source that can neither seek nor be joined live refuses these |
| **When the next item opens** | `itemResolver`, `videoCodecOrder`, the lower limits of `savesMemory`, the rest of `network`, and what chooses tracks at an open: `audio.preferredLanguages`, `subtitles.preferredLanguages`, `secondaryLanguages`, `autoSelect`, `autoSelectForced`, `withMatchingAudio` and `fallbackEncoding` |
| **Never** | `backends`. Build a new player, and carry the item over with `memento` and `restore` |

A subtitle file added with `addExternalSubtitle` was read with the old `hearingImpairedNotes`, so add it
again to change that.

## What the viewer may do

A safety course must be watched in full, so its item says that the viewer may go back and may not jump over a part
that was not seen:

```kotlin
val lesson = MediaItem(
    "https://school.example/lesson-2.mp4",
    viewerRules = ViewerRules(seeking = ViewerSeeking.UpToFurthest, fasterSpeed = false),
)
player.open(lesson)
player.setFurthestPosition(server.furthestPlaceOf("lesson-2")) // what this viewer saw on another device
```

- `UpToFurthest` stops a jump ahead at the furthest place seen, and the next item of the queue opens once this one was
  seen to its end. `Nowhere` allows no jump at all. `fasterSpeed = false` keeps the viewer at normal speed or slower.
- The rules hold for the ready-made controls and their keys, the lock screen, the notification, a headset, a car, MPRIS, the
  picture in picture window and [Media3](media3.md). The system shows only the buttons that work.
- Your own calls always work: `seek`, `next` and `setSpeed` ask no rule. A control that you draw yourself has to read
  `state.value.media?.viewerRules` and `progress.value.furthest`.
- `Progress.furthest` is the furthest place seen of the open item, for every item. The player keeps one for each item of the
  queue, and a memento carries them. A seek of the app counts as seen once it lands.

## One loudness for every item

`setLoudnessTarget` plays a quiet recording and a loud one at the same level, in LUFS, and needs no tags in the files:

```kotlin
player.setLoudnessTarget(-16f)

// Keep what the player measures, so that it measures each file once.
player.losslessEvents.filterIsInstance<PlayerEvent.LoudnessMeasured>().collect { library.save(it.media.uri, it.loudness) }

player.addToQueue(listOf(MediaItem(path, loudness = library.loudnessOf(path))))
```

- ReplayGain and R128 tags win. After them come `MediaItem.replayGainDb` and `MediaItem.loudness`.
- A file on the device with none of these is measured while the song before it plays. `measureLoudness` does the same for
  any item, at any time.
- A stream, a film and the first song are levelled while they play. The gain moves by at most half a decibel in a
  second, and downwards by up to 1.5 in the first ten seconds.
- A boost of a measured song stops where its highest sample is at full scale, so such a song can stay softer than the
  target. A stream gets at most 12 dB, and the player softens a peak that would still go over.
- With `setReplayGain(ReplayGainMode.Album)`, songs of one album that follow each other keep the gain of the first, so
  the album keeps its own differences.

## Colours for colour blind viewers

About one man in twelve cannot tell some reds from some greens. `VideoColorMatrix.forColorBlindness` moves the difference
that the viewer cannot see into colours that the viewer can see:

```kotlin
player.setVideoAdjustments(
    VideoAdjustments(colors = VideoColorMatrix.forColorBlindness(ColorBlindness.Deutan, strength = 0.8f)),
)
```

- `Protan` is for eyes without red, `Deutan` for eyes without green, which is the most common, and `Tritan` for eyes
  without blue. `strength` goes from 0 to 1.
- `colors` takes any matrix: `VideoColorMatrix.Grey`, `Sepia`, `Inverted`, twelve numbers of your own, or two of them
  joined with `then`.
- It changes at once while the film plays. The subtitles and the controls keep their colours.
- It works in every renderer that has the picture controls. The others warn with `PictureControlsUnavailable`.

## Recording a programme

`recordStream` reads an item for itself, so the viewer can jump back, pause, or watch another channel. It needs no
playback, and it can start and end by the clock, for a programme picked from a guide:

```kotlin
val recording = player.recordStream(
    MediaItem("https://tv.example/news.m3u8"),
    "$folder/news.mkv",
    RecordingOptions(start = programme.start, end = programme.end, partDuration = 30.minutes),
)
recording.state.collect { println("${it.status}: ${it.recorded}, ${it.bytesRead} bytes") }
```

- The files after `news.mkv` are `news-2.mkv` and so on. Each begins at a keyframe, and no picture or sound is lost
  between two of them. A `RecordingSinkFactory` gives a place for each file where there is no path.
- The stream is read a second time, so on a mobile network it costs data beside the playback. `bytesRead` says how
  much. With `NetworkConfig.segmentStore` set, HLS and DASH segments that the player read already come from the store.
- A file has everything up to its last few seconds when the app crashes.
- A live stream that breaks off is opened again for `retryFor`, and goes on in another file, which can repeat the last
  seconds of the one before.
- The process has to be alive at the start time: the recording does not wake the device. On Android and iOS that is the
  part of your app.
- The recording ends when the player closes.

## State and events

Flows tell your UI what is happening: `state`, `progress`, `stats`, `events`, `subtitleCues`,
`coverArt` and `timedEvents`. `events` can drop an event when one collector falls 64 events behind, so collect
`losslessEvents` when you must see every event. `position()` reads the current time without
collecting anything.

A suspending call that the player cannot carry out fails with a typed error, instead of accepting
the call and ignoring it. A setter that returns at once reports a refusal later, as
`PlaybackWarning.CommandRefused` on `events`, because there is nobody to throw to by then.
`requestSeek` drops a request that a newer one replaced, on purpose, and ignores one on a source
that cannot seek, and `setRenderQuality` asks the renderer for what it can do and never fails.
A renderer with no shader of its own applies none of it, and the player then warns
`PlaybackWarning.RenderQualityUnavailable` once, as it warns `PictureControlsUnavailable` for picture
controls a renderer does not draw. The same warning comes when `RenderQuality.smoothMotion` is on
and the renderer cannot mix frames. The Smooth motion column of the
[renderer table](capabilities.md#video-renderers) says which ones do. Two
players in one process work.

## How an item went

`PlayerEvent.ItemFinished` comes once for each showing of an item, with a `PlaybackSummary`: the time to the
first picture, the time it played, was paused, loaded, sought and gave way to ad breaks, the number of stops
and seeks, how long each quality played, the dropped pictures, the bytes read, and why it ended.
`playbackSummary()` reads the same for the item that plays now.

```kotlin
player.losslessEvents.filterIsInstance<PlayerEvent.ItemFinished>().collect { sendToMyService(it.summary.toJson()) }
```

A summary holds no address, no title and no login. `itemId` is the `MediaItem.id` that you gave. An item that
the player opened ahead and threw away has `SummaryEnd.NeverShown`, and its `bytes` were read for nothing.

## Seeking

`seek` suspends until the seek has landed. `requestSeek` returns at once, which suits a seek bar
that the user drags.

`SeekMode.Precise` is the default. `SeekMode.KeyframeThenRefine` shows the nearest keyframe at once
and replaces it with the exact frame a moment later, which makes scrubbing feel instant on large
files.

While the user drags, a running seek has 300 ms to show its first picture before it ends for a newer
request. A precise seek that has not reached its target by then shows the next picture on the way.
The last request always lands.

A live HLS or DASH stream seeks inside the window of recent segments it lists,
`Progress.liveWindow`, and `seekToLiveEdge` goes back to the live edge. See
[Seeking back in a live stream](live-window.md).

## Audio devices

On the desktop JVM and on macOS, the app can choose the audio output device, also while media plays:

```kotlin
player.audioOutputDevices.collect { devices -> menu.show(devices) }
player.setAudioOutputDevice(device.id)   // null for the default one
```

`audioOutputDevices` gives a new list each time a device comes or goes. After `setAudioOutputDevice`
the picture and the position go on, and the sound moves to the new device with a short gap. A device
that is gone or does not open throws `PlaybackError.AudioDeviceUnavailable`, and the old one plays on.
A memento keeps the choice.

To start on a device, pass `DesktopOutputBackend.withAudioOutputDevice(id)`, or the same call of
`AppleOutputBackend`, in `PlayerConfig.backends`.

A player on a chosen device never moves to another one by itself. When the device disappears,
playback fails with `PlaybackError.AudioDeviceUnavailable`. On Android and iOS, the operating system
owns the route, and `audioOutputDevices` gives one empty list.

`PlayerSnapshot.audioRoute` says which output plays now, on Android and iOS too: its name, its kind (the device's own
speaker, a cable, Bluetooth, USB, HDMI or AirPlay) and an id that stays the same when it comes back. A browser does not
tell, and the desktop JVM gives the name alone.

A wireless speaker is often late, and the phone's own speaker is not. To keep a sound delay for each output:

```kotlin
player.setAudioDelays(settings.savedDelays())       // a map from the id of an output to its delay, empty at first
player.setAudioDelay((-200).milliseconds)           // for the output that plays now
player.state.value.audioDelays                      // all of them, to store
```

When the sound moves to another output, its delay comes with it. A memento keeps the delays too.

## The display

While a video plays on screen, the display stays awake. Every view, `KitePlayerVideo`, the Mac's
`AppKitVideoRenderer` and the web's canvas renderers hold it, and let it sleep at a pause, at the
end, or with sound only. Pass `keepDisplayAwake = false` to turn that off.

A desktop app asks its system without a library of its own. macOS runs `caffeinate`, Windows runs a hidden PowerShell
that calls `SetThreadExecutionState`, and both end with the app. Linux asks the session's screen saver over D-Bus, or
else the desktop portal, which takes Java 16 or later. A system that allows none of these lets the display sleep.

## A second screen on iPhone and iPad

`KitePlayerExternalDisplay.attach(player, scene)` in `kiteplayer-view` shows the video full screen
on a connected display, such as a TV on a cable or an AirPlay receiver. The phone keeps its
controls. iOS gives an external display scene only to the app's own scene delegate, so the app
does this step itself:

1. Declare a scene configuration for the external display role
   (`UIWindowSceneSessionRoleExternalDisplayNonInteractive`).
2. In that scene's delegate, call `attach` when the scene connects, and keep the handle.
3. Close the handle when the scene disconnects.

While the handle is open, each `KitePlayerUIView` of that player shows black, so the app can lay
its controls over it. The picture on the external screen follows that screen's size, scale and HDR
headroom. Playback does not pause when the picture moves. `KiteRoutePicker` is the system's route
picker as a view, so a user can pick an AirPlay receiver from the app; a Compose app hosts it in a
`UIKitView`. The library does not move the picture by itself, and it does not hand the stream's
address to an Apple TV. A wired display and HDR on a TV are not proven on hardware yet.

## Screen readers

The Android, iOS and desktop views, and both paths of `KitePlayerVideo`, tell a screen reader that
they are the video and what the player is doing, for example "Playing, 1:23 of 4:56".
`accessibilityVideoLabel` and `accessibilityStateFormat` take translated words. `KiteVideo`, the
bare canvas, gets its semantics from the modifier you pass. On the web, the page owns the canvas and
labels it.
