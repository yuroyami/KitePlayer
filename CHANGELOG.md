# Changelog

All notable changes to KitePlayer are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

**Versioning policy:** KitePlayer is pre-1.0. During 0.x, minor versions may contain breaking API changes; they are called out here when they happen. From 1.0 on, breaking changes only land in major versions. A public type that can gain a field is a plain class, not a data class, so a new field is not a breaking change (see "Value types that grow" in `CONTRIBUTING.md`).

The entries under a version are written by hand. `scripts/release-notes.sh` gives a starting point: the commits since the previous tag, grouped by a subject prefix where one exists, and every commit that changed a public API dump, each of which is a change an entry must name, and a break when a member went away. `publish.yml` refuses a version that has no section here.

## [Unreleased]

## [0.5.0] - 2027-01-01

### Added

- The player finds the real length of a file that does not state it, such as a WebM that a browser recorded, a file from
  a pipe or an AAC song without a container. It reads beside playback, all packets of a file on the device and only the
  last ones of a Matroska file on a server, and `PlayerSnapshot.duration` then changes once. `inspect(media, cover,
  exactDuration = true)` answers it for a library, and `MediaInspection.durationIsEstimate` says when a length is a
  guess. An AVI from a pipe no longer claims hours, and a file that played to its end has the length it played (#1826).
- An app can look up subtitles by the film itself: `KitePlayer.fingerprint` gives the hash and the size that subtitle sites
  match by, and `findSubtitles` asks a `SubtitleProvider` of the app with them, the title, the season, the episode and the
  languages. `docs/subtitles.md` shows a provider for OpenSubtitles (#1633).
- One item can play several files as one film, such as the two discs of a film or the pieces that a camera cuts a recording
  into: `MediaItem.parts`, `MediaItem.ofParts` and `MediaPart`. Each file can have a start, an end and a name, and another codec or
  size. The position, the seeks, the chapters and the seek bar pictures run over all of them (#1686).
- `TrackInfo` says what a track is made for: `dynamicRange` (HDR10, HDR10+, HLG, Dolby Vision or standard), `bitDepth`,
  `channelLayout`, `objectAudio` (Dolby Atmos or DTS:X) and `codecProfileName`. `inspect` gives them without playback, and the
  track menus show what stands out, such as "English, 5.1, Dolby Atmos" (#1777).
- A file on the device that holds several recordings one after the other plays as one. The length is that of all parts, the
  position goes on over a join, and a seek reaches every part. It works for transport and program streams, FLAC and Ogg (#1824).
- `KitePlayer.framePosition` says which picture is on the screen, by its time, its number and its timecode, and
  `seekToFrame` and `seekToTimecode` go to exactly that picture (#1788).
- `KitePlayer.captureView` takes a still of what the screen shows, at a size of your choice: the view into a 360 degree video,
  or a flat picture with its zoom, its turn and its bars, with the picture controls and HDR brought down to standard range
  (#1658).
- Another camera of a stream can be chosen, such as the view behind the goal. `Tracks.angles` lists the cameras of an HLS or
  DASH stream and of a file with several video tracks, and `KitePlayer.selectAngle` shows one at the same position with the
  same sound. The player goes on choosing the quality within that camera (#1592).
- `setCutsBlackBars` finds the black bars that are part of a film's picture and cuts them, so that the film fills the
  screen as well as it can. `setPictureCrop` cuts the edges that an app names. A picture subtitle inside a bar moves into
  the picture, and `PlayerSnapshot.cutEdges` says what is cut now. A frame class of an app's own takes part once it
  implements `VideoFrame.cropTo` (#1649).
- `KitePlayer.pictureColors` gives the colours of the picture as a small grid some times a second, for a page or lamps that
  glow with the film. It reads a small copy and nothing at all while nobody listens. A frame of your own backend answers
  `VideoFrame.sampledRgba`, and a renderer whose frames cannot be read answers `VideoRenderer.sampleShown` (#1668).
- A DASH ad slot whose content is at another address (`xlink:href`) loads and plays. One marked `onLoad` loads with the
  manifest, and any other a few seconds before it plays. A slot that gives nothing is left out, and the film goes on (#1584).
- Podcast chapters keep their pictures and links. An MP3 file's chapters give the link in `Chapter.link`, and
  `KitePlayer.chapterPictureAt` gives the picture of a chapter, while `KitePlayer.chapterPicture` follows the playback.
  `MediaItem.chaptersUri` names a chapter list beside the item, such as the JSON file of a podcast feed, and a chapter that it
  hides still changes the picture. `PlaybackWarning.ChaptersUnreadable` tells of a list or a picture that cannot be read (#1730).
- `KitePlayerWaveformBar` is a seek bar that shows the shape of the sound, for songs, podcasts and voice messages. It takes
  taps, drags, the arrow keys and screen readers, marks chapters and markers, and can draw a few round bars. `Waveforms.filling`
  gives the waveform while the file is still read, so the bar shows at once and fills in (#1723).
- A poster stands over the video until the first picture is there: `KitePlayerPoster` in Compose, and `poster` on the views
  for Android, iOS and the desktop. The item's own cover can be the poster. `KitePlayer.pictureShown` says when the open
  item has shown a picture (#1728).
- The display stays awake while a film plays in a desktop window, on macOS, Windows and Linux. `keepDisplayAwake` did
  nothing there before (#1598).
- `NetworkConfig.cmcd` sends Common Media Client Data, CTA-5004 version 1, with each request of a stream, so a delivery
  network sees how playback goes. The app chooses the ids, the values and whether they go in headers or in the address. Off
  by default (#1578).
- `NetworkConfig.segmentStore` also keeps plain films and songs, such as one MP4 or FLAC file, up to the new
  `SegmentStore.maxFileBytes`. A second play loads only what is missing, and asks whether the file changed.
  `KiteDownloads.loadAhead` fills the store before the viewer asks (#1580).
- When Android or iOS warns that memory runs out, the player gives back what it read more than 5 seconds ahead, the bytes its
  reader kept and a next item that is far away, plays on, and reads further ahead again after a minute.
  `KitePlayer.releaseMemory()` does the same by hand, and the diagnostics say how many bytes went. On a device with about 2 GB
  of memory or less the default limits are lower. `PlayerConfig.savesMemory = false` turns both off (#1696).
- `PlayerConfig.meteredLimits` lowers the quality, the read-ahead and the preload of the next item on a network that costs by the
  amount (#1541), such as a mobile one or one in Low Data Mode, and follows a change while it plays. It is off by default.
  `NetworkStatus.isMetered` tells it for a status of the app's own.
- An app with its own network code plays its downloads: a player with a `NetworkConfig.ioResolver` and a `downloadStore`
  reads the store first and asks the app's reader only for the rest. `KiteDownloads.download` and `KiteDownloadManager`
  take a `reader` too, and then every byte comes through it (#1529).
- A stream moves to a quality that is easier to decode when the device loses many pictures while the data arrives in time,
  and the players of the app do not choose again what failed (#1791).
- A download gives way to the film that plays. While a player waits for bytes, the downloads of the app wait too, and they
  go on when its buffer is full. `KiteDownloads.givesWay` turns that off, and `KiteDownloads.maxBitsPerSecond` limits the
  rate of all downloads together (#1807).
- A stream whose addresses are signed anew at each start is found again in the segment store and among the downloads.
  `SegmentStore.addressRule` says which addresses mean the same file, and `StoredAddressRule.withoutQueryParts` leaves out
  named parts of the query. A download that stopped goes on with the new signature (#1761).
- A live channel over plain HTTP plays on when its server closes the connection. `MediaItem.isLive` says that an item is
  such a channel. The player then connects again after a break and after a long silence, and the position goes on even
  when the channel's clock starts again. `Playlists` sets it for the entries of a channel list that are a transport
  stream or have no file name. With false, an item ends where its connection ends, whatever its server looks like (#1893).
- A film on a web server that can send a file only from its start can be sought. The player keeps the bytes in memory, up
  to `IoCachePolicy.wholeFileBytes` (64 MiB), and asks for no byte twice. An MP4 with its index at the end opens from such
  a server too, and one that is too large says why it does not. A reader of your own that reads a file once, such as a
  pipe, gets the same with `MediaIo.isForwardOnlyFile` (#1800).
- An app can change the sound with its own code: `KitePlayer.attachAudioEffect` takes an `AudioEffect`, which gets blocks
  of samples with their format and time and gives samples back, before or after the player's own steps. An effect that
  looks ahead names its delay, and the sound stays with the picture and without a gap. One that fails is taken out with
  `PlaybackWarning.AudioEffectFailed`, and the sound goes on (#1673).
- The equalizer takes filters of your own: `EqualizerSettings.filters` holds peaks, shelves and cuts, each with its own
  frequency, width and gain. `EqualizerSettings.parse` reads the headphone profiles that Equalizer APO and AutoEq
  write, and `EqualizerSettings.graphic` draws a curve through any number of points. The preamp goes down to -40 dB (#1672).
- `KitePlayer.setVocalRemoval` takes the singer out of a stereo song for karaoke, and leaves the bass and the sides.
  `TrackInfo.isKaraoke` marks a sound track without the voice, and the player never picks one by itself while the
  song has another (#1735).
- `SmbFolder(address)` and `NfsFolder(address)` list a folder of a network share, the shares of a server and the exports of
  an NFS server, with sizes, dates and addresses that play. `MediaFolder.parts()` gives a long folder in parts, and
  `MediaFolderEntry` has `size` and `changedAtMillis` for a folder on the disk too (#1566).
- Songs of any sample rate and channel count fade into each other with `QueueConfig.crossfade`, and so do
  songs whose length is a guess, such as an MP3 without a length header (#1878). Before, only two songs of
  one format with a stated length did, and the others ended with a hard cut. The output stays open, and
  takes the new song's own format at the next pause or seek. `QueueConfig.gaplessAcrossFormats` lets such
  songs follow without a gap when there is no crossfade. A bit-perfect output keeps the cut.
- **A SOCKS5 proxy.** `NetworkProxy` takes `socks5://` and `socks5h://` addresses, and with the second the proxy looks up the names,
  as Tor needs. Web requests go through it, and so do RTMP, and RTSP over TCP, which no HTTP proxy carries (#1577).
- A subtitle track can be saved as a file (#1635). `KitePlayer.exportSubtitles` writes SubRip, WebVTT or ASS, keeps the
  format of the track when none is named, gives the fonts of an ASS track, writes the pictures of a Blu-ray as `.sup`,
  and works on an item that is not open.
- A download brings the small pictures of the seek bar, so `thumbnailAt` answers with no network (#1527).
  `DownloadSelection.thumbnails` leaves them out and `maxThumbnailHeight` picks the size. The next collection of a
  download from an older version adds them.
- The store of downloads keeps the title, cover and other details of each item, and downloads its cover, subtitle and sound
  files with it (#1725). `KiteDownloads.downloaded` lists complete items that play with no network, and
  `DownloadSelection.itemFiles` leaves the files out. A login in the address of an item is no longer stored,
  except in the list of a `KiteDownloadManager`, which keeps the address that a request gave it.
- A download can take the sound alone (#1886). `DownloadSelection.picture` leaves the picture of an HLS or DASH stream
  out, and `DownloadProgress.pictureLeftOut` says whether it could. A stream whose sound is only inside its picture
  comes with its smallest one, or is refused, as the app chooses.
- A film can have more than one address. `MediaItem.mirrors` lists other servers or other formats of it. When one does not open,
  or its connection breaks and stays broken, the next one goes on at the same place, and the viewer sees no error.
  `PlayerSnapshot.mirrorInUse` says which one plays. (#1743)
- The player can remember where each film was stopped, for a line such as "Continue at 42:10". `PlayerConfig.watchHistory`
  takes a `WatchHistory`, which notes the position, the length, the tracks and the speed of each item, and the item opens
  there the next time. `WatchHistoryStore` keeps the list in a file or in the settings of an app. It is off by default. (#1683)
- An album in one FLAC, WavPack or other file with its cue sheet in the tag `CUESHEET` plays as its songs.
  `openPlaylist` and `readPlaylist` take the address of the file, `MediaInspection.songs` lists the songs, and a file
  opened as one item has a chapter for each song. The lock screen gets the number of a song too, from the cue sheet in
  the file or from its tag. (#1882)
- The player can ask whether somebody still watches. `PlayerConfig.viewerCheck` takes a number of hours or of items
  without a touch, a key or a press on the lock screen. The ready made controls then show a button, and the player
  pauses when nobody answers. `KitePlayer.reportViewerAct` counts a press on controls of your own. (#1790)
- HTTP digest sign in, with MD5 and SHA-256. An address with a user name and a password now opens on cameras,
  recorders and WebDAV servers that refuse a plain login. (#1562)
- WebVTT `REGION` blocks. Live captions roll up in their rows: a new line comes in at the bottom and pushes the
  others up, and the oldest leaves at the top. The rows grow with the viewer's text size. A viewer who asked the
  system for less motion sees the lines jump, and `SubtitleConfig.reduceMotion` decides it by hand. (#1641)
- The `STYLE` blocks of WebVTT subtitles in HLS and DASH streams color the text, as they do in a file. (#1641)
- `KitePlayer.setLoudnessTarget` plays each item at one loudness in LUFS, with or without tags. The next song in the
  queue is measured while the one before it plays, and a stream is levelled slowly as it plays.
  `PlayerEvent.LoudnessMeasured` and `KitePlayer.measureLoudness` give the value for the app to keep in
  `MediaItem.loudness` (#1679).
- `VideoAdjustments.colors` puts a colour matrix on the picture. `VideoColorMatrix.forColorBlindness` corrects the colours for the three kinds of colour blindness, with a strength, and there are `Grey`, `Sepia` and `Inverted` (#1655).
- A player that the app dropped without a `close` now writes a line to `KiteLog` and closes itself, so the device gets its
  decoder back. `KiteLog.tracePlayers` adds the place that made it, and `KitePlayer.openPlayers` counts the open ones (#1816).
- `MediaFolder(path).items()` gives the films and songs of a folder in the order that a person expects, episode 2 before
  episode 10, and `player.addFolderToQueue()` puts the files beside an open one into the queue. Android's document trees
  work too, and an app can add a folder of its own kind (#1685).
- Full screen in one line on each platform: `ActivityFullScreen`, `SceneFullScreen`, `WindowFullScreen` and `PageFullScreen`,
  and `rememberKitePlayerFullScreen` for Compose. A phone hides its bars and turns for the film, the back gesture and
  Escape leave, and the film plays on (#1700).
- The controls have words in fourteen languages and follow the language of the application, with its plural forms and
  its numbers. `PlayerControlsStrings.of` gives them in one language, with an application's own phrases in place of
  some (#1697).
- `PATHWAY-CLONES` of a content steering file, for HLS and DASH: a service can move its viewers to a network that the
  playlist never listed (#1583).
- The time of day of an RTSP or RTP camera, by the camera's own clock, in `Progress.timeOfDayMillis` and `timeOfDayAt`.
  `timeOfDayClock` keeps two cameras at the same moment (#1305).
- The player names the output that the sound comes out of, with its kind, in `PlayerSnapshot.audioRoute`. After
  `setAudioDelays` it keeps a sound delay for each output, and a change of the output brings the right one with it (#1753).
- Karaoke: the words of a line light up as they are sung, from enhanced LRC, WebVTT, ASS and TTML lyrics, on every renderer.
  `StyledSpan.wordOffsetMicros` gives an app the time of each word, and `CueStyle.unsungColor` its colour before that. Lyrics
  in Apple's TTML form open too (#1639).
- The captions inside a TV picture have the language that the stream names, from an MPEG-TS caption service descriptor, the
  `CLOSED-CAPTIONS` renditions of HLS or the `Accessibility` elements of DASH, so the menu and the preferred languages know
  them. Other backends say the same with `PlayerMediaSource.captionServices` (#1643).
- Low-latency DASH keeps to the range and the speeds of its manifest: `Latency@min`, `Latency@max` and `PlaybackRate` of the
  `ServiceDescription` for this player. Too far behind, the player jumps to the target. Other backends say the same with
  `PlayerMediaSource.liveLimits` (#1582).
- `KitePlayer.recordStream` records an item with a reader of its own, so a seek, a pause or another channel leaves the
  recording alone. It needs no playback, starts and ends by the clock, cuts its files by length or size with no picture
  lost between them, opens a lost stream again, and says how many bytes it read. Backends take part with
  `RecordingCapable.splitRecording` (#1537).
- An item can say what the viewer may do, for a course that must be watched in full: `MediaItem.viewerRules` allows no jump
  past the furthest place seen, no jump at all, or no faster speed. It holds for the ready-made controls, the keys, the
  lock screen, a car and MPRIS, and never for the app's own calls. `Progress.furthest` says how far the viewer got,
  `KitePlayer.setFurthestPosition` sets it, and a memento keeps it (#1810).
- A download goes through a proxy, with its login: `KiteDownloads.download` and `KiteDownloadManager` take a
  `NetworkProxy` (#1528).
- `AudioConfig.dolbyCompression` sets how much of its own compression a Dolby Digital sound keeps, also while it plays. The
  night mode uses the late-hours gain of an AC-3 or E-AC-3 sound when it has one. A decoder of your own can follow both through
  `AudioDecoder.setDynamicRange` and `AudioBuffer.isNightCompressed` (#1820).
- `KitePlayer.setCrossfeed` lets each ear hear a little of the other side, for old stereo records on headphones. It can
  wait for headphones by itself on Android, iOS and macOS. `AudioSink.playsOnHeadphones` says what a sink knows (#1674).
- On the web, `SourceFailureReason.PageNotAllowed` says that a server works and does not allow the page to read from it
  (CORS), and `InsecureAddress` that an `https` page asks for an `http` address. The player does not repeat such a
  request (#1783).
- `AudioConfig.fades` lets the sound fade at a pause, a play and a seek. The picture stops with the sound at the end of
  the fade, and a play during it turns it round. `KitePlayer.setVolume(value, over)` moves the volume over a time (#1759).
- `setDialogueLevel` works for a stereo film too: the player finds the voices in the middle of the sound and moves
  them, and music at the sides stays nearly as it was. A recording in mono moves by half of the level, in the
  range of a voice. `PlayerSnapshot.dialogueSource` says which way is in use (#1789).
- A segment that an HLS playlist marks as missing with `EXT-X-GAP` is not asked for any more. It comes from
  another quality that has it, and when none has it the last picture stays and the sound is silent for that
  long. The new `PlaybackWarning.StreamGap` names it, and a `when` that lists every warning needs the new
  case. A media source of your own can say the same with `PlayerMediaSource.leavesOut` (#1708).
- `MediaItem.withFilesBeside()` finds the subtitle files, the sound files and the cover picture beside a local film, by
  its name and in a `Subs` or `Subtitles` folder. As the `itemResolver` of a player it looks beside every item as it
  opens (#1632).
- The ready-made controls skip by a double tap. Two taps of a finger on the left or right third of the picture go
  back or forward by ten seconds, and each further tap once more, while the first tap still shows the controls at
  once. Buttons beside play do the same where there is room. A finger that rests on the picture plays the film at
  double speed until it lifts. `PlayerControlsOptions` has `stepLength`, `showsStepButtons`, `doubleTapSteps` and
  `holdSpeed` to change or turn off each (#1621).
- With `PlayerControlsOptions.dragsLevels` a finger that goes up or down changes the brightness on the left half of the
  picture, and the volume on the right half, up to the new `KitePlayer.volumeCeiling`. The brightness is the window's
  on Android and the screen's on iOS, and goes back to what it was when the player leaves. It is off by default (#1622).
- The pointer of a mouse hides together with the ready-made controls while the film plays, and comes back at the first
  move. `PlayerControlsOptions.hidesPointer` turns it off. `Modifier.hidePointerWhilePlaying` does the same for a
  Compose player with controls of its own, and `PlayerControlsSnapshot.hidesPointer` for a native one (#1698).
- The wheel of a mouse and a trackpad change the volume over the picture, and move the position over the seek bar, on
  the desktop and on Android. The new value shows for a moment, also without the controls.
  `PlayerControlsOptions.wheel` gives the wheel another job or none. In a browser it is off until asked for, because
  it scrolls the page there (#1699).
- `QueueConfig.keepTrackChoice` keeps the sound and the subtitles that a viewer picked for the next items of the queue,
  also when their tracks come in another order, and keeps subtitles off once they were turned off.
  `PlayerSnapshot.keptTracks` tells the choice, and `KitePlayer.setKeptTracks` replaces or forgets it (#1727).
- A VobSub subtitle loads from a server, a network share or a resolver of the app, and not only from a local path.
  The player reads the second file of the pair through the same reader. `SubtitleFileParser.parseOther` has a form that
  hands this reader to a backend (#1269).
- `ReplayGainMode` uses the gain that LAME writes into the header of an MP3, so a library that no tagger went over
  plays at one level. A tag still wins. A backend hands it on in `PlayerStreamInfo.replayGain` (#1285).
- The ready-made controls show the numbers that a support person asks for: the formats, the decoder, the size of the
  view, the dropped pictures, the offset of picture and sound, and the last minute of the buffer and of the network. A
  button copies them as text, with no title and no address in it. `PlayerControlsOptions.showsStatistics` turns on the
  entry in the menu for more and the key D (#1623).
- The menu for more of the ready-made controls opens a panel for the sound: night mode, clearer speech, the delay, and
  the equalizer with four curves and its ten bands. Each part is off until `PlayerControlsOptions.soundParts` asks for
  it, and one that the sound cannot use now does not show. One entry sets everything back (#1744).
- The same menu opens a panel for the subtitles while a track is selected: the size, the height, the box behind the
  text, the delay with a button to press when a voice starts, and a second track, with an example line above them.
  `PlayerControlsOptions.subtitleParts` leaves parts out. `PlayerControlsModel.openPanel` opens either panel from an
  app's code, and `PlayerControlsSnapshot.rows` has its rows for an app that draws its own (#1626).
- The menu for more of the ready-made controls holds three new menus. The sleep timer offers 15 to 60 minutes and the
  end of the item or the chapter, says how long is left and gives more time with one press. The sound fades first, for
  as long as `PlayerControlsOptions.sleepFade` says, and `Progress.sleepTimeLeft` has the time left (#1627). The
  picture size offers fit, fill, stretch, 16:9, 4:3 and 21:9, and a pinch goes from fit to fill and then zooms
  (#1625). The chapters stand in a list, the seek bar has a gap where each begins and shows its name during a scrub,
  Page Up and Page Down go from one to the next, and a `Marker` with `showsOnSeekBar` is a dot on the bar (#1619).
- The ready-made controls have a row at the top with the title of the item and a second line, such as the artist. The
  text comes from the item, then from the tags of the file, then from its name, as in the notification. `onBack` adds
  a button that leaves the player, and `PlayerControlsOptions.showsTitle` turns the title off (#1771).
- The Compose controls know the letter keys of the native views, and both sets know more: J, K and L, the numbers for a
  tenth of the film, Home and End, V for the subtitles on or off, Shift with A or C for the next track, and the comma and
  the full stop for one picture back or ahead and, with Shift, for the speed. H lists the keys that do something now.
  `PlayerControlsOptions.shortcuts` changes them, adds keys of your own or turns them off. A phone or a tablet with a
  keyboard has them too. An own button of the native views now takes Shift with its number (#1624).
- The ready-made controls have a button that skips an intro, a recap or a preview by the kind of the chapter, and an ad
  that may be skipped. It shows while the other controls are hidden, and a remote and a keyboard reach it. In the credits
  of a queue item it opens the next one, by itself after `PlayerControlsOptions.nextCountdown` when an app sets that.
  `showsSkipButton` turns it off and `skipPlace` moves it. Give a film without such chapters its times with
  `KitePlayer.setItemChapters` (#1620).
- The menu for more of the ready-made controls locks them against touches. A touch then shows a small lock, which opens
  after a long press, and does nothing else. A screen reader finds the way out by its name, and on Android the way back
  asks once before it leaves. The media keys go on working unless `PlayerControlsOptions.lockKeepsMediaKeys` is false.
  `PlayerControlsModel.lock` and `ControlsVisibility.lock` do the same from an app's code, and
  `PlayerControlsStandardButton.Lock` leaves the entry out (#1552).
- The ready-made controls say why an item cannot play, such as `You are offline` or `This format does not play
  here`, where they said `This cannot be played` for each error. The button to try again shows only where
  that can help, and `PlayerControlsSnapshot.canRetry` and `PlaybackStatusState.canRetry` tell controls of
  your own (#1729).
- `KiteAds` reads the answers of ad servers, VAST 2 to 4 and VMAP 1, and gives the ads to a player as interstitials.
  It follows wrappers, plays pods with a stand-in for an ad that gives nothing, keeps the skip time of each ad, and
  tells the servers what played. `Interstitial.assetSkipAfter` gives each ad of a break a skip rule of its own, and
  `docs/ads.md` has the rest (#1593).
- `KiteDownloadManager` works through a list of downloads (#1526). It takes them in an order that can change, a few
  at a time, with pause, resume and remove for one or for all, and the list is there after a restart.
  `DownloadRules` hold downloads back on a metered network, without a charger or with too little space, a failure
  that may pass is tried again after longer and longer waits, and what was watched can go by itself.
- `PlayerEvent.InterstitialProgressed` says when 25, 50, 75 and 100 percent of an ad really played. An ad can be
  skipped after a time, with `Interstitial.skipAfter`, and `InterstitialPlayback.skippableFrom` says when.
  `Interstitial.links` gives each ad the address that a click on its picture opens (#1594).
- `PlayerConfig.variantPolicy` lets an app choose the quality of an adaptive stream by its own rule. The rule hears
  the variants, the measured network speed, the media that is ready, the view and the dropped pictures, and what
  the player itself would choose, which it can keep or change. `KiteTrace` shows each change of quality with its
  reason (#1579).
- `kiteplayer-test`, a new module for the tests of an app. `TestPlayer` is a real player on made-up media and on
  the virtual time of a test: the test says which tracks there are, how long the media is, and when it waits or
  fails. It needs no file, no sound device and no native library. In the preview of an IDE, `rememberKitePlayer`
  gives a player that stays idle, and the video composables draw a still placeholder (#1631).
- `PlayerEvent.ItemFinished` says how each item went, in one `PlaybackSummary`: the time to the first picture,
  the time played, paused and spent loading, the number of stops and seeks, the time in each quality, dropped
  pictures, bytes read, and why it ended. `playbackSummary()` reads it at any time, and `toJson()` writes it
  with no address in it (#1539).
- `PlaybackError.SourceUnavailable` says why with a typed `reason`: not found, not allowed, server busy, no
  network, unknown host, no answer, certificate not trusted, no right to the file, or other. `httpStatus` and
  `retryAfter` hold what the server answered. `PlaybackError.NotMedia.contentType` tells that a web page came
  in place of the film. The exceptions of an app's own reader give a reason with `SourceFailure`, and no
  sentence of the HTTP library is in a message any more (#1802).
- `AudioConfig.purpose` says what the sound is for: media, an alarm, a notification, a voice message, a game or
  spoken directions. On Android the track, the audio focus and the volume keys follow it, and on iOS the
  category of the audio session. `KitePlayer.setAudioPurpose` changes it while the player runs, which moves a
  voice message between the ear and the loudspeaker (#1808).
- An app adds its own buttons to the ready made controls. `KitePlayerControls` takes `buttons`, and the native views
  take `controlsButtons`: an icon, a name and an action, in the row at the top or at the bottom, on or off, and changed
  while the player plays. In a narrow player they move into the menu for more. `hiddenButtons` and
  `hiddenControlsButtons` leave out buttons of the player, and `topContent` and `bottomContent` put any Compose content
  into the rows (#1772).
- [What a web page must allow](docs/web-page-rules.md) lists the content security policy that the web player needs,
  what a frame has to allow, the headers of a media server, and how to compress and cache the modules. The browser
  tests play media, ASS subtitles and the visualiser under exactly that policy (#1785).
- `MediaItem.id` is the app's own name for an item, and `MediaItem.extras` holds more of its texts. Both
  come back in the state, in `PlayerEvent.Opened`, in a memento and from the web worker player. The media
  session gives the id to Android Auto and to a controller (#1559).
- `KitePlayer.setSubtitleLineFilter` gives each subtitle line to the app before it shows, to translate it, to
  change it, to add lines or to hide it. A late answer replaces the line on the screen. ASS lines keep their
  place and look, with libass too. `SubtitleCue.Text.mapText` and `withText` change the words only (#1638).
- `KitePlayer.addSubtitleTrack` adds a subtitle track whose lines the app gives, changes and removes while
  the film plays, for live captions or a translation. `SubtitleCue.Text` has a constructor for a plain line,
  and `voice` says who speaks: an ASS event's `Name`, a WebVTT `<v Name>`, or what the app gives (#1637).
- An app can read all lines of a subtitle track, for a transcript or a search. `KitePlayer.readSubtitleLines`
  reads a whole track without playing it, and `subtitleLines` gives the lines known so far and grows as
  the player reads (#1636).
- `PlayerConfig.itemResolver` looks up where an item plays from at the moment it opens, for a service whose
  addresses live for minutes. The queue holds the pages or the ids, and `MediaItemResolver` answers the item to
  open: the address, its headers, its subtitle files, and the title and cover it found. It is asked for each
  open, the next item's early one and an open after a lost network included. `validFor` says how long an
  address works, and a player paused for longer gets a new one when it plays on. Java makes one with
  `KitePlayerJava.itemResolver` (#1573).
- A marker can stop playback at its exact moment, for a question in a lesson or a sentence to repeat. The sound ends at
  the marker without a click, `play` goes on with nothing missing, and `Marker.resumeAfter` lets playback go on by
  itself. `PlayerSnapshot.stoppedAtMarker` says which marker it was (#1814).
- The lists of Windows Media Player (ASX, WAX, WVX, WPL and ZPL), the XML that iTunes exports, and JSPF open as
  playlists. An address that answers with an XSPF, JSPF, ASX or WPL list plays its stream, as a PLS address does (#1880).
- `readPlaylist` and `openPlaylist` find a file that a list on disk names another way: with percent escapes, by a
  path of another computer, in other letters, or in a cue sheet with the ending from before the album was compressed (#1879).
- Subtitles made for a version of the film with another picture rate can be fitted: `KitePlayer.setSubtitleStretch` and
  `setSecondarySubtitleStretch` multiply the times of the lines, `SubtitleRates` has the usual values,
  `SubtitleTiming.fromTwoLines` finds the stretch and the delay from two lines, and `SubtitleSource.timing` keeps both
  for one file (#1762).
- EBU STL files, the binary subtitles of European broadcasters, load as external subtitles with their colours, italics and
  places, in all five character tables (#1647).
- Caption files saved from YouTube load as external subtitles: `srv1`, `srv2`, `srv3` and `json3`, with their colours and
  places, and with the two rolling lines of captions made by speech recognition (#1835).
- `PlayerSnapshot.container` and `MediaInspection.container` name the kind of file or stream, read from its content, and
  `sizeBytes` beside each says how large the file is (#1776).
- `PlayerSnapshot.sessionData` lists what an HLS stream carries for the app, its `EXT-X-SESSION-DATA` entries, and
  `KitePlayer.loadSessionData` reads one that is only an address (#1590).
- `StreamVariant` has `supplementalCodecs`, `score` and `videoLayout` of an HLS variant. The score of the service decides
  among the variants that fit, a screen with HDR gets the version with Dolby Vision or HDR10+ on top, and a variant
  with a layout the player does not know is left out (#1709).
- `MediaItem.thumbnails` takes a BIF file, the seek pictures of Roku and Plex, and reads only its index and the
  pictures that are asked for (#1712).
- `Playlists.write` makes the text of a playlist file from a queue or from `PlaylistContents`, as M3U8, XSPF or PLS,
  with addresses relative to the place of the list. Headers and passwords are left out unless the app asks for them.
  An M3U list with VLC's `start-time` and `stop-time` lines now plays that part of the file (#1684).
- `PlayerSnapshot.pauseReason` says why the player is paused: the app, the viewer, a press from outside the app, a
  call, headphones that were pulled out, the background, the sleep timer, a marker, a loop or the end of an item.
  `resumesByItself` says whether it goes on by itself, and the ready made controls show the turning mark while it
  waits. `KitePlayer.pause(PauseReason.Viewer)` is for controls that an app draws itself, and the Media3 adapter
  hands the reason on (#1758).
- `LoopRounds` gives an A-B loop or a repeated item a number of rounds, a silent pause between two rounds, a speed
  that changes with each round up to an end value, and a pause after the last round. `setAbLoop` and `setLoop` take
  it, and `PlayerSnapshot.loopRound` says which round plays (#1763).
- `ShuffleRule.SpreadArtists` keeps two songs of one artist apart in a shuffled queue, and `QueueConfig.shuffleRule`
  also takes a rule of your own. `KitePlayer.setQueueOrder` plays the queue in an order that you give (#1724).
- `KitePlayer.readPlaylistContents` gives the length and the picture of each entry of a playlist file, and the title,
  the author, the picture and the TV guides of the list itself. `openPlaylist` shows the picture of the list until
  the file's own is read (#1881).
- `PlayerConfig.resumeRewind` goes back some seconds when playback goes on after a long pause, as podcast apps do.
  `ResumeRewind.Speech` has ready steps (#1809).
- `KitePlayer.setPauseAtItemEnd` stops the queue at the end of each item, for a viewer who does not want the next
  episode to start by itself. The last picture stays, and `play` starts the next item, which is open already
  (#1757).
- `MediaItem.stillDuration` says how long a photo stays on the screen before the queue goes on, and
  `Duration.INFINITE` keeps it until the viewer goes on. `PlayerConfig.stillDuration` is the default, five
  seconds as before. The time is the length of the item, so the seek bar moves through a photo, and a pause
  holds it (#1662).
- `MediaItem.chapters` gives an item chapters of the app's own, in place of the file's or beside them with
  `keepsFileChapters`. `KitePlayer.setItemChapters` gives them while the item plays. `Chapters.parse`
  reads a podcast chapters file, a WebVTT file and lines such as `02:15 The bridge`. `Chapter` can carry a
  picture and a link, and the media session of a browser and of Apple's platforms gets the list (#1682).
- `MediaItem.cover` gives an item a picture, by address or as bytes, for a radio station, a podcast or a
  file with none. It shows in `coverArt`, on the lock screen and in the media controls of every platform.
  `CoverSource.preferFile` lets the file's own win. `KitePlayer.setItemCover` changes the picture while
  the item plays, and `PlaybackWarning.CoverUnreadable` says that one could not be read (#1681).
- A camera that sends JPEG pictures over HTTP, as `multipart/x-mixed-replace`, shows each picture as it
  arrives, whatever its rate. It opens at the first picture, a slow camera is no longer shown as
  buffering, and after a pause it goes on with the newest picture. A custom `MediaSource` of that kind
  says so with `showsOnArrival` (#1803).
- `KitePlayer.previousOrRestart` does what a previous button does in a music player: it starts the item
  again, or near its start opens the one before (#1760).
- `PlayerSnapshot.hasNext` and `hasPrevious` say whether the queue has an item to go to (#1841).
- `PlaybackError.DownloadRefused` says why an address cannot be downloaded: it is a live stream, a list
  of items or Smooth Streaming (#1874).
- An MP4 file under Common Encryption plays when the app has its keys and sets them in
  `MediaItem.drm`, by key id. All four schemes work. A key that the file needs and the app did not
  give fails the item with `PlaybackError.DrmKeyMissing`, which names it (#1514).
- An HLS or DASH stream whose segments are fragmented MP4 under Common Encryption plays with the keys
  of `MediaItem.drm` too. Each quality and each sound can have its own key, and a quality without its key
  is not offered (#1514).
- An HLS or DASH stream that starts clear and goes on protected plays its clear part, where it failed at
  the open. `PlayerSnapshot.protectedFrom` says early where that part ends, and playback fails there.
  A main playlist with clear and protected qualities plays a clear one (#1522).
- A low-latency DASH stream plays with the delay that its manifest asks for in `Latency@target`. Its
  segments are read while the server still writes them (#1406).
- `kiteplayer-analysis`, a new module, gives an app without Compose the spectrum, the level and the
  beat of the sound that is heard now: `player.audioAnalysis().latest()?.level`. It also builds for
  tvOS, watchOS, Linux and Windows. `kiteplayer-audioviz` brings it in and keeps its names (#1325).
- A subtitle image can be a `CoverageMask`, one byte for each pixel and one colour, and
  `RgbaBitmap.coverage` gives it to a renderer that can tint an image. `RgbaBitmap.pixels` is still
  premultiplied RGBA for every image, so a renderer that reads only that needs no change (#1378).
- `KitePlayerJava` has `requestSeekBy`, `readPlaylistEntriesAsync` and `reconfigureAsync`, and Java
  can make an `Interstitial` with every setting and a `ProbeDepth.Custom` in milliseconds.
- `TimedMetadata`, a timed event for each ID3 tag inside an HLS segment or an MPEG transport stream.
  `texts` has the title and the other text frames, and `id3` has the whole tag (#1416).
- `PlaybackStats.transport` says how good the link of an SRT stream is: the packets that arrived,
  were lost, came back and were skipped, the round trip time and the agreed latency (#1372).
- `kiteplayer-media3`, a new Android module, gives a KitePlayer the `Player` interface of AndroidX
  Media3, for a `PlayerView`, a `MediaSession` or a `Player.Listener` (#1301).
- Java can attach the media session with `KitePlayerMediaSession.attach`, on Android and the
  desktop, and build the notification options with `MediaNotificationOptionsBuilder` (#1222).
- `systemCaptionsWanted` reads on Android and Apple whether the viewer turned captions on for every
  app, and `SubtitleConfig.withSystemCaptions` chooses subtitle tracks by it (#1333).
- On Android, `KitePlayerMediaButtonReceiver` lets the play button of a headset play what
  `KitePlayerResumption` saved after Android stopped the app (#1332).
- `VideoSurfaceKind.Texture` for `KitePlayerView` on Android, in the constructor or as
  `surfaceKind="texture"` in a layout, for a video that fades or turns with its view (#1445).
- `KitePlayerView.displayRateMatch` on Android. `DisplayRateMatch.Always` lets a television change
  its mode for a film, asked for at the open with the rate the file states, and `Off` never asks.
  Renderers hear that rate through `VideoRenderer.setContentFrameRate` (#1400).
- `AndroidPlayerViewRendererFactory.create` has a form with `onTransform`,
  `AndroidSurfaceVideoRenderer` has `onVideoTransform`, and `VideoRenderer` has `framesHeldPicture`,
  for a host that places the Surface itself (#1398).
- `VideoDecoder.setSpeed` tells a decoder the speed of the player. Android's hardware decoder plans
  for the pictures it must decode each second at that speed (#1413).
- `diagnosticsDump()` says why a video decoder was passed over, such as the direct decoder of the
  Android view, and Android logs each reason (#1409).
- `KitePlayer.reconfigure` changes the configuration of a player that plays, such as hardware
  decoding, the surround upmix or the crossfade, and opens the item again only where it must
  (#1246).
- `PlayerConfig.decoderTuning` opens video decoders with low delay or with option strings, and
  `PlaybackProfile.applyTo` sets it, so one call applies a whole profile (#1266).
- `thumbnailAt` answers for a film that carries no pictures of its own, from its keyframes. It does
  so for local files, and `MediaItem.thumbnailsFromVideo` changes that. `Thumbnails.at` takes `exact
  = false` for keyframes alone (#1274).
- `MediaItem.interstitials` plays advertisements or other media in the middle of any item, before it
  or after it, as an HLS stream could ask for before (#1296).
- `startRecording` takes a `RecordingSink`, for a place that has no path, such as a file the user
  picked on Android (#1328).
- `addExternalAudio` opens an audio file, such as a dub, while the media plays, and plays it with
  the picture going on (#1297).
- The Swift layer covers the tracks, subtitles, chapters, quality, queue, playlists, frame steps,
  captures and recording, and the guide says what it leaves out (#1085, #1252).
- On Apple TV, `player.attachMediaSession()` fills the Now Playing card, takes the buttons of the
  remote and follows interruptions (#1339).
- On Apple TV, `KitePlayerUIView` asks the television for the frame rate and the HDR mode of the
  video when the viewer allows it. `matchesDisplayMode = false` turns that off (#1446).
- A macOS app in Kotlin has `KitePlayerNSView`, a view that shows a player (#1268).
- On a Linux desktop with Java 16 or later, `attachMediaSession()` shows the player in the media
  controls of GNOME and KDE and connects the media keys (#1295).
- The web player in a worker has a media session, so media keys and the system's own controls reach
  it, and it gives the page the cover picture (#1337).
- On the web, `Thumbnails.at` works in a browser and `encodeImage` saves a screenshot, both through
  the browser's own image encoder (#1235).
- `VideoFrame.sourceIsHdr` says whether the source picture of a frame is HDR, also when its decoder
  already tone mapped it (#1507).
- HLS interstitials: requests for an ad carry `_HLS_primary_id` and `_HLS_start_offset`, so a server
  can decide for each session (#1481).
- The default controls show a wait, an error with a button to try again, and for a live stream with
  a window a seek bar over that window and a "Live" button (#1371, #1375).
- `PlaybackStats` counts the damaged packets each decoder skipped, so holes in a file look different
  from a slow device (#1335).
- `KitePlayerListener` has `onSubtitleCues`, `onCoverArt` and `onStats` for Java apps (#1334).
- `KitePlayer.inspect` can give the cover picture of a song, for a list of albums (#1330).
- `Chapter.skipType` says whether a chapter is the opening, the end credits or a recap, for a "Skip
  intro" button (#1294).
- `KitePlayer.requestSeekBy` moves by an offset, and quick presses add up, for skip buttons and
  media keys (#1279).
- `KitePlayer.readPlaylistEntries` gives the logo, the group and the attributes of each channel of
  an IPTV list, and headers written behind a bar are sent (#1258).
- `KitePlayer.setVariantLimits` caps the bit rate and the height of the player's own quality choice
  while a stream plays, for a phone that leaves the Wi-Fi (#1175).
- `supportBundle()` names the version of KitePlayer, of FFmpeg and of the system, and
  `MediaBackend.version` lets a backend tell its own (#1131).
- `MediaItem.withAudioFilter(audioFilters { ... })` in `kiteplayer-ffmpeg` sets an audio filter with
  no opt-in, as `withVideoFilter` does for the picture (#1273). A chain of the other kind does not
  compile.
- `KitePlayer.install(context)` on Android gives the player the application context in one line, in
  place of the content providers in the manifest. One provider is enough too:
  `KiteIoContextProvider` and `KiteNetworkContextProvider` now share what they keep (#1224).
- Times in milliseconds for Java and Swift apps on every builder and published value that had only a
  `Duration` (#1241): the config builders, `BufferPolicy`, `QueueConfig`, `SubtitleConfig`,
  `NetworkRecovery`, `Chapter`, `Marker`, `PlayerSnapshot`, `Progress.bufferedRangesMillis`,
  `DemuxPolicy`, `MediaItem`, `MediaClip`, `MediaEdition` and `ThumbnailSet`. `Marker.ofMillis` and
  `NetworkRecovery.ofMillis` build the two that Java could not make.
- `MediaItemBuilder` can set every open setting of `DemuxPolicy` (#1082): `maxBitrate`,
  `maxVideoHeight`, `variant`, `program`, `fit`, `edition`, `orderedEditions`, `liveStart` and
  `liveStartMillis`. A Java app had to call a constructor with all of them to cap the quality of one
  stream.
- `KitePlayer.setAudioOutputDevice` moves the sound to another device while media plays, on the
  desktop JVM and on macOS, and `KitePlayer.audioOutputDevices` keeps a menu of them up to date
  (#1182).
- `KitePlayer.setReplayGain`, `setBinauralDownmix` and `setOutputMode` change these settings while
  media plays. `PlayerSnapshot.audioSettings` shows them, and `MediaItem.replayGainDb` gives an item
  without tags its gain (#1267).
- `EncodedAudioFormat.bitrate`, the bit rate that the stream states, and
  `EncodedRenderCallback.NOT_STARTED`, with which a passthrough device says that it only fills its
  buffer (#1156).
- `AudioSinkEvent.FormatChangeRequested.replace`, with which an audio sink says that it will never
  play again (#1099).
- The fonts in `SubtitleConfig.fonts` draw SubRip, WebVTT, TTML and every other text subtitle, on
  Android, Apple, the desktop and the web. Name one by its family with
  `SubtitleStyleOverride(fontFamily = "Brand")`. They served ASS tracks only, and on Android there
  was no way at all (#1382).
- `setSubtitleStyle` and `SubtitleConfig.style` change the dialogue of an ASS track that libass
  draws. Signs that the script places keep their look (#1350).
- HLS and DASH content steering. The player reads the file with which a service names the delivery
  network its viewers use, starts there, and moves when the service changes it (#1426).
- `rememberAudioVizState` and `AudioVizState` take the drawings to use, so the director, the browser
  and further views show an application's own drawings, or fewer of the built-in ones.
  `AudioVizState.frame` gives the analysis behind the picture, and a new guide shows how to write a
  drawing (#1299).
- `AudioVizSettings` and `AudioVizBrowser` take their words from `AudioVizPanelLabels`, so an
  application can translate them. A screen reader reads the same words (#1318).
- `AudioVizState(player)` makes a visualiser state outside a composition, for example beside the
  player in a `ViewModel`. Close it before the player (#1460).
- `AudioTap.onContinuation(generation, sameItem)` tells a tap that the next blocks play right after
  the ones it has, as at a gapless join, and whether they are of the same item. The default calls `onDiscontinuity` as before (#1113).
- The public shape of passthrough to a receiver (#180): `AudioEncoding` (AC-3, E-AC-3, E-AC-3
  with Atmos, DTS, DTS-HD and TrueHD), `PassthroughConfig` with `Everything` and `Off`,
  `AudioConfig.passthrough`, which says which formats pass when `outputMode` is `Passthrough`, and
  `PlayerStreamInfo.codecProfile`. For output backends: `PassthroughAudioSink`,
  `EncodedAudioFormat`, `EncodedRenderCallback` and `EncodedSinkBuffer`.
- Passthrough on Android 10 and later (#180). With `outputMode = Passthrough`, a track whose format
  the route takes, as an HDMI or S/PDIF receiver does, reaches the receiver unchanged, one whole
  frame at a time, and `audioOutput.mode` reads `Passthrough` with the codec. A seek starts the
  receiver on a whole frame. A speed change is refused while the receiver plays, and the volume,
  equaliser and audio taps do not reach it. Not yet checked on a receiver.
- The Metal renderer composes Dolby Vision profile 5 and 10.0 in its shader (#459), so the decoder
  no longer composes each frame on the CPU for it. For renderers and decoders:
  `VideoRenderer.composesDolbyVision`, `VideoDecoder.composeDolbyVision`, `VideoFrame.dolbyVision`
  and `DolbyVisionReshaping`, which holds the reshaping and the matrices of one frame. A frame that a
  filter must see, or that a renderer without the flag draws, is still composed on the CPU. A swap
  between the two kinds of renderer builds the decoder again. Not yet timed at 4K.
- tvOS playback (#774). `kiteplayer`, `kiteplayer-ffmpeg`, `kiteplayer-libass` and
  `kiteplayer-output` build for `tvosArm64` and `tvosSimulatorArm64`, and `KitePlayer()` makes a
  player there. The CoreAudio output uses RemoteIO, as on iOS. The Metal and sample buffer renderers,
  `UIKitVideoRenderer` and the Core Text subtitles draw the picture, and `KitePlayerUIView` shows it with
  controls for the remote. tvOS has no picture in picture, and shows HDR as standard range. Not yet
  checked on an Apple TV.
- A Swift package (#393). An Xcode project adds `https://github.com/yuroyami/KitePlayer` and gets
  the player as the `KitePlayerKit` XCFramework for iOS, the iOS simulator and macOS, with a Swift
  layer: `async throws` calls that cancel the Kotlin call, `AsyncStream`s for the flows, `TimeInterval`
  for durations, Swift enums for the status, errors, warnings and events, and SwiftUI, UIKit and
  AppKit views. `docs/swift.md` describes it.
- Bit-perfect output to a USB audio device on Android 14 and later (#432).
  `AudioConfig.outputMode = AudioOutputMode.BitPerfect` makes the sink ask Android for the USB
  device's bit-perfect mixer at the file's own rate and channel count, in the deepest integer
  format the device lists (32-bit, then packed 24-bit, then 16-bit), and write the decoded samples
  with no dither, so they reach the device unchanged. `PlayerSnapshot.audioOutput.mode` then reads
  `BitPerfect`. Otherwise the player plays PCM as usual and `AudioOutputModeRefused` says why: no
  USB device, a rate or channel count the device does not list, Android 13 or older, a speed other
  than 1, or a sink made without a `Context`. The volume, equaliser, balance, ReplayGain, limiter,
  upmix and speed still change the samples if an app leaves them on.
- `AudioSink.outputModeRefusal` says in plain words why a device opened another mode than the
  one `setOutputMode` asked for (#432), and the player's `AudioOutputModeRefused` warning carries
  it. Null by default, so a sink written elsewhere compiles as it is.
- Low-latency HLS plays near its `PART-HOLD-BACK` (#458). A live media playlist with
  `EXT-X-PART-INF` and a blocking reload is read one part at a time: each part plays as soon as
  the playlist lists it, each reload asks for the next part with `_HLS_msn` and `_HLS_part`, the
  hinted part is requested early, and the open starts `PART-HOLD-BACK` behind the edge. The live
  catch-up holds that distance after a slow start or a stall, through the new
  `PlayerMediaSource.liveHoldBack`. With 333 ms parts the player plays about a second behind the
  edge instead of three segments. A playlist without those tags plays as before.
  `docs/streaming.md` has the details.
- The public shape of the timed events a stream announces (#702): `TimedEvent` with `HlsDateRange`,
  `DashEvent`, `Scte35Splice` and `PeriodStart`, `KitePlayer.timedEvents`,
  `PlayerEvent.TimedEventReached` and `PlayerPacket.newTimedEvents`. The player reads them from
  HLS `EXT-X-DATERANGE` tags, DASH `EventStream` elements and Period starts, the `emsg` boxes of
  DASH segments whose schemes the manifest declares, and the SCTE-35 sections of MPEG transport
  streams. `docs/timed-events.md` says how each is placed. `DashAdaptationSet.inbandEventSchemes`
  lists the declared schemes.
- The public shape of HLS interstitials (#1010): `PlayerConfig.interstitials`,
  `KitePlayer.interstitial` with `InterstitialPlayback`, `KitePlayer.skipInterstitial` (and
  `KitePlayerJava.skipInterstitialAsync` for Java), and `PlayerEvent.InterstitialStarted` and
  `InterstitialEnded` with `InterstitialEnd`.
  `docs/interstitials.md` gives the resume rule after an asset and the seek rule across one. The
  player plays an interstitial's assets, from `X-ASSET-URI` or an `X-ASSET-LIST`, at its start
  through the gapless handoff, with `X-RESUME-OFFSET`, `X-PLAYOUT-LIMIT`, `X-RESTRICT` (`SKIP` and
  `JUMP`) and `CUE` (`ONCE`, `PRE` and `POST`), and resumes the main content. What the handoff
  cannot carry plays by a new open.
- `KitePlayerWorker.start(canvas, options)` takes a `WorkerOptions`, which holds the three module
  addresses, the display wake and the `PlayerConfig` the worker builds its player on (#902). Every
  field of the config that is a plain value reaches the worker: the preferred audio and subtitle
  languages, `BufferPolicy`, `volumeCeiling`, ReplayGain, `NetworkRecovery.maxWait`, the proxy,
  `QueueConfig`, and the decode and deinterlace policies among them. A field that holds code cannot
  cross to a worker, so `start` refuses a config that sets `backends`, `network.ioResolver`,
  `network.segmentStore`, `network.recovery.status` or `audio.resampler` with
  `PlaybackError.ConfigurationInvalid`, naming the field. The two older `start` overloads stay.
  `KitePlayerWorker.memento()` and `restore()` take and restore a memento through the worker.
- The web worker protocol is now 76, up from 3 in 0.4.0. The page refuses a worker file of another
  protocol, so serve the worker file of this release.
- The desktop JVM on Linux decodes video in hardware (#695). It tries NVDEC first and VA-API
  second, for H.264, HEVC, VP8, VP9, MPEG-2, VC-1, WMV3 and AV1. When neither opens, the stream
  plays in software and the player warns `HardwareDecodeUnavailable` once for each route, naming it.
  `PlaybackStats.hardwareDecode` names the route that opened. The AWT and Compose renderers draw
  its frames from a copy in main memory. No Linux machine with a GPU has run either route yet.
- `AudioConfig.outputMode` asks for an `AudioOutputMode`: `Pcm`, `Passthrough` or `BitPerfect`
  (#1008). `PlayerSnapshot.audioOutput` gives an `AudioOutputState` with what the open output plays:
  the mode, the channels, the sample rate, the codec sent to a receiver and whether the system
  spatializes the sound. It is null until an audio output opens. An `AudioSink` gets the mode
  through the new `setOutputMode` before `open`, and reports what it opened through the new
  `outputState`. Both members have defaults, so an existing sink compiles as it is and plays PCM.
  The Android sink opens `Passthrough` and `BitPerfect` where the route allows. When a sink opens PCM
  instead, the player plays PCM and warns once with `PlaybackWarning.AudioOutputModeRefused`.
  The `audio { }` block of the configuration builder sets the mode as `outputMode`.
- `TrackInfo.rotationDegrees` and `TrackInfo.mirrored` give the turn and the mirror of the
  container's display matrix (#936). `PlayerSnapshot.shownAspect` gives the width over height of
  the picture as it is shown. It is the aspect override when one is set, because every renderer
  draws the override as the aspect after the turn. Otherwise it is the display aspect, inverted
  when the file's turn and the viewer's turn together make a quarter turn. It is null while there
  is no picture.
  `kiteplayer-view` adds `KitePlayer.pictureInPictureParams` and
  `KitePlayer.keepPictureInPictureParamsCurrent` for Android apps without a `KitePlayerView`, such
  as Compose screens. A portrait clip now gets a portrait picture-in-picture window there.
  `KitePlayerView.pictureInPictureParams` uses the same parameters.
- `PlaybackStats.lostFrames` counts the frames that the renderer handed to the display and the
  display never showed (#139). It reads null when the renderer cannot tell, which is not the same
  as 0. On Android 14 and later the native video view counts each MediaCodec frame with no rendered
  callback. It reads null for the rest of the view's life once the view shows a software frame,
  because that frame gets no such callback. Below Android 14, in the Compose video, on the web and
  on Apple it reads null. A renderer reports the count through the new `VideoRenderer.lostFrames`,
  which defaults to null.
- The closed captions inside a video picture list CC2, CC3 and CC4 as tracks beside CC1 (#892).
  Each track appears with the first picture that carries a control code of its channel, and shows
  only that channel. US broadcasts often carry Spanish on CC3. The title of a caption track names
  its channel, and the FFmpeg backend's decoder reads the channel from it.
- `BufferPolicy.liveDelay` sets how far the player stays behind a live sender (#809). Null, the
  default, keeps `readyDuration` there as before. When set, a stream of a real-time source is
  ready once it holds that much, and `readyPackets` does not end the wait. The catch-up after a
  stall aims at it too. `PlaybackProfile.LowLatency` sets 200 ms. `DemuxPolicy.lowLatency` does
  not change it. A delay the read-ahead cannot hold starts once the read-ahead is full. Live
  playlists do not use it yet.
- `VideoRenderer.playbackEnded` tells a renderer that playback ended and the last picture stays
  (#598). The engine calls it once the status settles at `Ended`, or at `Failed` while the picture
  is kept. It is not called on a pause, between the items of a queue, or on a stop. On Android,
  `AndroidSurfaceVideoRenderer` answers by withdrawing the frame rate it asked of the display, so
  the display can go back to its own rate. The member is defaulted to nothing, and a renderer that
  wraps another must forward it.
- VP9 decodes through VideoToolbox on native macOS only, when VideoToolbox reports that it can (#643). The
  player registers the supplemental VP9 decoder and then asks, as FFmpeg does. A MacBook Air M2
  answers yes. iOS and the desktop JVM decode VP9 in software.
- AV1 decodes through Direct3D 11 on Windows, on FFmpeg's own `av1` decoder, with dav1d as the
  fallback (#643). No Windows machine with AV1 decode has run it yet.
- `PlayerPacket.copyInto` copies a range of a packet's payload into an array of the caller's (#889).
  A source that can copy part of a packet directly overrides it, as `KiteFFmpegSource` does, and
  the default copies through `copyBytes`. On a hardware decoder of H.264 or HEVC, the caption scan
  now reads each packet into one array per video lane, and no longer allocates a copy per packet.
- `kiteplayer-libass` and `kiteplayer` build for `iosX64` (#983). The libass chain of iOS x64
  comes from KiteFFmpeg's `ass-chain-r3` release, which is now pinned for it.
- `MediaLibrary` describes the browse tree that a car shows, and `KitePlayerLibraryService` shows
  it in Android Auto and Android Automotive (#644). The driver browses the tree, and a pick plays
  through `MediaLibrary.pick`, unless the app's own `MediaRequest` handler takes it. The service
  answers the media resume card too, so it replaces a `KitePlayerResumptionService`. Only the app,
  the system, callers trusted for media control and the known car, voice and watch apps may
  browse. The values `LibraryNode`, `LibraryRequest`, `LibraryLoad` and `LibraryPick` are plain
  classes. Android Auto is not proven on hardware yet; `docs/media-library.md` lists what is.
- The new iOS module `kiteplayer-carplay` shows the same `MediaLibrary` in CarPlay through
  `KitePlayerCarPlay` (#1021). The app forwards its CarPlay scene delegate to it. `CarPlayLabels`
  holds the words it shows. CarPlay needs Apple's CarPlay audio entitlement and is not proven yet.

- A finished DASH manifest whose Periods change codec plays through (#706). Each stretch in
  one codec is a stream run, which plays in an open of its own as a run of the item, as the
  editions of a Matroska file do. The next stream run opens ahead and joins with no gap, the
  position runs on, a seek reaches any stream run, and `Ended` comes once. Before, the player
  skipped the Period with `SegmentSkipped`. A live manifest plays on into such a Period too. The
  stream run that plays ends once a refresh lists a segment of the next one. The player opens the
  next stream run ahead, at its first segment, and joins it with no gap.
- An fMP4 HLS stream whose codec changes at a part, as an inserted advertisement in another codec
  does, plays through as stream runs (#621). A part whose map cannot be written for the first map
  starts a new stream run, which plays in an open of its own. Every playlist that the stream plays
  is cut at the same discontinuity. Before, a finished stream ended where that part starts, and a
  live stream stopped there. A live stream plays on into the part that a reload adds: the stream
  run that plays ends once every playlist lists the part, and the player opens the next stream run
  at its first segment. Playlists that number their discontinuities differently are not cut: the
  stream ends at the part with `NotMedia`, which the player does not retry. A stream with one
  variant, or a media playlist opened with no master, is cut the same way (#1017).
- `PlayerMediaSource.streamRuns`, `SourceRun` and `SourceRuns` let a backend list the stream runs
  of a stream, and `DemuxPolicy.streamRun` opens one of them. `PlaybackWarning.StreamRunSkipped`
  says that a stream run could not play and was left out.
- `DashRepresentation.audioSamplingRate` gives the sample rate a manifest states (#1018).
- `MetalPictureReader.readRgba` takes an array to reuse (#1002). A read of the same size writes
  into it, so a caller that passes back its last array allocates again only when the size changes.
- `Thumbnails.at`, `Waveforms.of`, `AudioAnalysis.measureLoudness` and `KitePlayer.scanAudio`
  read every stream run of such a stream (#1019).
- The Metal renderer behind the native views of iOS and macOS draws a view into a 360 degree video
  (#586). It drew the picture flat and warned `ProjectionUnavailable`. The scale mode, the framing,
  linear-light scaling and the animation upscaler do not apply while a view is drawn. Android's
  native view draws the view too. Below Android 12 it plays an HDR one flat.
- `MetalPicture.SoftwarePlanes` takes an `onRelease` call, which runs once when the renderer stops
  reading the arrays (#840). `UploadPlanePool` and `uploadPlanesOrNull(pool)` reuse the arrays of
  software frames on that call, and `SoftwareConverter.toRgba` takes an array to reuse. The iOS
  native view uses them, so a software frame no longer makes new arrays.
- Smooth Streaming plays (#700). The automatic transport recognizes a client manifest by its type,
  by a path that ends in `.ism/Manifest` or `.isml/Manifest`, or by its root element, and plays it
  through the HLS path, as it plays DASH. H.264 and AAC quality levels play, each fragment takes its
  decode time from the manifest, a quality change happens in place, and a live manifest is fetched
  again as its window moves. A manifest with a `ProtectionHeader` fails with
  `PlaybackError.DrmUnsupported`.
- The video schedule paces frames against the display's refresh (#738). `VideoRenderer` has two
  new members with defaults. `vsyncAnchorNanos()` gives the time of one past refresh edge, and the
  schedule then puts each target on the refresh edge nearest the frame's ideal time, so film on a
  60 Hz display gets a steady 3:2 cadence. `presentLeadNanos` makes the schedule hand each frame
  over that long before its target. Android's surface renderer asks for two refreshes of lead
  while MediaCodec frames come, and `KitePlayerView` feeds it again when the display changes its
  mode. A renderer that keeps both defaults is paced as before.
  The Compose renderer on Android asks for a lead of two refreshes. Its bridge cannot aim a frame,
  so it holds up to three drawn images and hands Compose each one at the refresh nearest its target.
  The Metal renderer on macOS and iOS answers the refresh, an anchor and a lead of one refresh.
  It shows each drawable at its frame's target through `presentDrawable(atTime:)`, with the offset
  between the engine's clock and `CACurrentMediaTime` measured on each frame. While smooth motion
  is on, it gives no anchor and keeps drawing on each refresh edge.
- The new optional module `kiteplayer-nfs` plays a file from an NFS version 3 export at an
  `nfs://` address on Android, iOS, macOS and the desktop JVM (#1011). It sends `AUTH_SYS`
  requests from an ordinary port, so the export needs the `insecure` option, and an export without
  it fails the open with `SourceUnavailable` naming that option. A connection that drops is opened
  again at the same place, and a recording that grows plays on. It finds the ports through the port
  mapper unless the address names them, needs no native library and registers itself. Without the
  module, an `nfs` address fails with `SchemeUnsupported` naming it, and with `NetworkConfig.proxy`
  set, with `ConfigurationInvalid`.
- The new optional module `kiteplayer-smb` plays a file from an SMB share at an `smb://` address
  on Android, iOS, macOS and the desktop JVM (#704). It signs in with NTLMv2 or as a guest, speaks
  SMB 2.1 to 3.1.1, signs, and encrypts with AES-128-CCM, or AES-128-GCM on Android and the JVM. A
  sign-in with a password requires signing, checks the signature of every reply and refuses a guest
  session. On SMB 3.0 and 3.0.2 the reader asks the server to confirm the negotiation, and
  `?minversion=` in the address sets the lowest SMB version it accepts. A connection that drops is
  opened again at the same place, and a recording that grows plays on. It
  needs no native library and registers itself. A failed open is `SourceUnavailable` with the
  reason in words and no password in it. Without the module, an `smb` address fails with
  `SchemeUnsupported` naming it, and with `NetworkConfig.proxy` set, with `ConfigurationInvalid`.
- The new optional module `kiteplayer-srt` plays `srt://` addresses on Android, iOS, macOS and
  the desktop JVM (#1004). It calls a sender or waits for one to call, asks again for lost
  packets, and decrypts a stream that has a passphrase with the platform's own crypto. It needs
  no native library. The address takes FFmpeg's option names. The module registers itself, as
  `kiteplayer-network` does. Without it, an `srt` address still fails with `SchemeUnsupported`,
  and the reason now names `kiteplayer-srt` instead of libsrt. With `NetworkConfig.proxy` set, an
  `srt` item fails with `ConfigurationInvalid` and sends nothing.
- `NetworkConfig.proxy` names one HTTP proxy, as a `NetworkProxy` with optional credentials
  (#1005, #703). With a proxy set, the player never connects past it: an `rtmp`, `rtsp`, `rtp`,
  `udp`, `tcp`, `srt`, `smb` or `nfs` item fails with `ConfigurationInvalid`, and so does an item that a
  reader provider or FFmpeg's own protocols would read without the proxy. Local files and resource
  addresses still play. Every `http` and `https` request goes through the proxy: the automatic
  transport makes its OkHttp and Darwin clients with it, an `https` item goes through a CONNECT
  tunnel, and FFmpeg's own `http` reader takes it as its `http_proxy` option. A proxy that answers
  407 gets a Basic login, except from Darwin: NSURLSession cannot send one, so on Apple platforms
  an item of the automatic transport fails with `ConfigurationInvalid` while the proxy has a
  `username`. In a browser the setting changes nothing, and the player warns
  `ProxyIgnored` once. `NetworkProxy.toString` never prints the credentials.
- `PlaybackWarning.ProxyIgnored` says that `NetworkConfig.proxy` is set for a player in a browser,
  where the browser makes every connection and the setting changes nothing (#703).
- Backends and reader providers get the player's settings at each open through the new
  `OpenContext`: the stall timeout, the proxy and the segment store (#1005). The engine calls the
  new `MediaBackend.open(media, context)` and `MediaIoResolverProvider.createWith(context)`. Both
  have defaults, so an existing backend or provider works as before.
- `RenderQuality.smoothMotion` asks the renderer to mix two neighbouring frames on a refresh where
  the frame changes part way through, so a 24 fps film on a 60 Hz display moves evenly instead of
  in a 3:2 stutter (#696). It is off by default. A renderer that can mix frames answers true to the
  new `VideoRenderer.blendsFrames`, and `SmoothMotion` in the `spi` package gives it the mix of
  each refresh. `MetalVideoRenderer` mixes frames where the display reports its refresh rate. It
  asks for each frame one refresh early, draws on each refresh edge until the frame shows, and
  mixes the refresh of the change in linear light. With smooth motion off it draws each frame as
  before. The other built-in renderers do not mix frames, so each one warns
  `RenderQualityUnavailable` when smooth motion is on. The text of that warning now says the
  renderer does not apply all of the quality, because a renderer that applies the other passes
  can still lack this one.
  `AndroidGpuImageVideoRenderer`, the Compose renderer on Android, mixes frames the same way where
  the display's refresh is known. It draws each frame into a picture of its own, and gives the
  refresh of a change one mixed image and the next refresh the new picture alone.
- `kiteplayer-io` has a small blocking TCP and UDP socket layer for KitePlayer's own readers
  (#1007): `Connection`, `openTcp`, `openUdp` and `listenUdp`, behind `KitePlayerInternalApi`. It
  uses `java.nio` on the JVM and Android, and POSIX sockets on Apple and Linux. The other platforms
  throw `UnsupportedOperationException`. It adds no dependency.
- `PlayerMediaSource` gains `cancelRead()`, `recoversFromCancel` and `readState`, with the new
  enum `ReadState` (#1015). `cancelRead()` cuts a read in flight short, and a source that
  `recoversFromCancel` reads again after a seek, so the engine can seek during a slow read without
  opening the input again. The defaults keep today's behaviour, so a source of your own keeps
  compiling. `KiteFFmpegSource` forwards the three members to KiteFFmpeg, and a cut also ends a
  read that waits inside the item's own `MediaIo` reader.

- On the web, the canvas and the Compose renderers decode video through the browser's own decoder
  (WebCodecs) where they can, with FFmpeg's decoder as the fallback (#642). The browser decoder
  takes AV1 whenever the browser can decode it, and H.264, HEVC and VP9 only where the browser
  decodes them in hardware. `isConfigSupported` answers for each stream, and every other stream
  goes to FFmpeg. The browser's `VideoFrame` goes to the canvas or to the WebGL pass as it is, so
  its pixels never enter Kotlin memory. The diagnostics dump names the video decoder.
- A live HLS or DASH stream can seek back inside the window of segments that it lists (#677).
  `Progress.liveWindow` gives that window as a `LiveWindow`, with its start and its live edge on
  the item's timeline. A seek inside the window opens the stream again at the segment that holds
  the target and decodes forward to it. A seek at or past the edge, and `KitePlayer.seekToLiveEdge`,
  open the stream where a fresh open starts. A backend reports the window through
  `PlayerMediaSource.liveWindow`, and `DemuxPolicy.liveStart` tells it how far behind the edge an
  open starts. `docs/live-window.md` is the contract. `KitePlayerJava.seekToLiveEdgeAsync` and the
  web worker carry the call.
- `KiteDownloads` downloads one rendition of a finished HLS or DASH stream, or a plain media file,
  for offline playback (#680). `DownloadSelection` picks the rendition, and `DownloadProgress` reports how far the
  download came. It stores the rendition with every playlist, map, key and segment that it needs,
  in a store that `fileDownloadStore` makes and that never evicts. A stopped download resumes from
  what is stored. With `NetworkConfig.downloadStore` set, the automatic transport answers a stored
  resource with no request. With `NetworkConfig.offline` set, the player fails what is missing with
  `PlaybackError.NotDownloaded`. A player in a web worker takes `offline` but no download store.
  `docs/offline-downloads.md` shows how to schedule a download.
- The visualiser holds a whole composed frame to a budget (#682): 14 ms of a 60 Hz frame, and less
  on a faster display. Its `RenderQuality` measures the frame, with one drawing or two in a change,
  their echoes, their fronts and the finishing pass. When five of the last ten frames run over, it
  gives up detail in the order of `VizQualityStep`: the glow, the echo resolution, the caps of
  spawned pools, and the outgoing drawing's echo during a change. It takes them back in the reverse
  order once frames are quick again. Timing, the sharp front and the flash guard never change.
  `RenderStats` reports the frame's cost, the budget and what was given up.
- A stereo 3D or spatial video shows one eye, the one that the file names or else the left, where
  it showed two pictures side by side (#697). `TrackInfo.stereo3d` gives the layout as a
  `Stereo3dLayout` with a `Stereo3dArrangement`: side by side, top and bottom, multiview or other.
  `KitePlayer.setStereo3dMode` picks a `Stereo3dMode`: the primary eye, the left eye, the right
  eye, the frame as stored, or a red and cyan anaglyph. `KiteVideo` draws the anaglyph where
  Compose draws with Skia. Every other renderer shows the primary eye and warns
  `Stereo3dModeUnavailable` once. `docs/stereo-video.md` describes the shape.
- `AudioConfig.binauralDownmix`, off by default, folds a surround source into two channels for
  headphones (#1013). Each speaker of 2.1 to 7.1 passes through the head-related impulse responses
  of the SADIE II KU 100 dummy head from its direction, one per ear. The fold does not run when the
  output already places the sound around the listener. `NOTICE` records the response set and its
  license, the Apache License 2.0.
- On Android, the direct MediaCodec path of the native view plays a Dolby Vision stream whose base
  layer does not play alone, such as profile 5, through the device's own Dolby Vision decoder
  (#485). It takes a `video/dolby-vision` decoder that lists the stream's profile at its level or
  above, as Media3 does. Without one, the path refuses the stream as before, and the CPU composes
  it. The Compose bridge and the GL route of the native view still refuse it. No device with such
  a decoder has confirmed this yet.
- While the flash guard is on, the Android native view dims flashing video too (#562). MediaCodec
  then writes into a texture, and a GL pass of the view draws each picture into the view's Surface,
  measured and dimmed as the Android GL renderer does. With the guard off, the view keeps the
  direct path. A stream that the GL route cannot take, such as HDR below Android 12, stays on the
  direct path, and the log says why. `VideoRenderer.flashGuardChoosesDecoder`, false by default,
  lets a renderer say that the guard changes its decoder, so the engine builds the video decoder
  again when the guard changes.

### Changed

- A playlist from a web server names only what the web can. An entry, a picture or a guide at a file of the device or a
  network share is left out. A playlist on the device can name anything. An interstitial plays from an `http` or `https`
  address, or from the same kind of address as its item.
- A playlist has 300,000 entries at most, and a list of interstitial assets is read to 100.
- FFmpeg's own `http` reader, which an app without `kiteplayer-network` uses, refuses an HLS item with `MediaItem.headers`. It
  sent them to every server that the playlist named. With a proxy set, that reader takes media formats and HLS only.
- `PlayerMemento.asProperties(includeSecrets = false)` leaves `MediaItem.openOptions` out too.
- A `jar:` address plays from a jar on the device only.
- On the JVM, `kiteplayer-libass` loads an installed library only from an absolute folder of `java.library.path`.
- A `segmentStore` that you use already now fills with plain files too, up to half of its size for each. Pass
  `maxFileBytes = 0` to `fileSegmentStore` for segments only, as in 0.4.0 (#1580).
- Where a stream has the same picture in several codecs, the player takes the newest one that the device decodes in hardware,
  and a size that only the processor decodes just when nothing else fits (#1695). Before, the highest bitrate won, so a phone
  with a chip for HEVC got H.264, and one without could get AV1 in 4K. `PlayerConfig.videoCodecOrder` sets another order, and an
  empty list brings the old choice back. The steps up and down stay in the codec that plays. A `MediaBackend` answers through
  the new `decodesInHardware`, and `DownloadSelection.decodesInHardware` gives downloads the same rule.
- A stream from a server now starts in a quality that the network carries, not in the best one (#1694), so a slow network shows the first
  picture without a long wait. The player goes by the speed it measured before, and by 2 Mbit/s the first time.
  `PlayerConfig.startQuality` sets it, and null keeps the choice of 0.4.0. `KitePlayer.measuredStartQuality` gives the
  figures to store for the next run.
- Keep a reference to a player for as long as it plays. One that nothing refers to closes itself when the garbage
  collector takes it, and played on before (#1816).
- An application in one of the fourteen languages now gets controls in that language. Give the views
  `PlayerControlsStrings.Default`, or `KitePlayerControls` a `KitePlayerControlsLabels()`, to keep the English words (#1697).
- The web worker file is 81 KB smaller to download. On the web, the browser's own decoder now reads subtitles
  and song titles in Shift_JIS, EUC-JP, GBK, Big5 and EUC-KR, so the player no longer brings tables for
  them (#1923).
- The libraries are published in the Kotlin Archive format (KAR). One file holds the common code and every JS,
  Wasm and native platform of a module, instead of one artifact for each platform. An app needs the Kotlin
  Toolchain 0.15.0 or newer, or Gradle with Kotlin 2.5.0 or newer. An app for the JVM or Android alone can
  use an older Kotlin when it names the platform's own artifact, such as `kiteplayer-jvm` or
  `kiteplayer-android` (#1922).
- The previous button of the ready made controls, and its keys, starts the item again more than three
  seconds in, as the one of the lock screen does. A second press goes back, and the button works for the
  first item too. A live channel goes back at the first press. `KitePlayer.previous()` still opens the item before (#1760).
- Ogg damaged from some point to its end plays up to the damage and ends. It failed with an error
  there (#1897).
- `PlaybackWarning.SourceDamaged` also comes for pictures and sounds that FFmpeg could repair, and for
  packets that are missing from an MPEG-TS file or stream. `damagedVideoInputs` and `damagedAudioInputs`
  count them. The joint of two HLS segments, as at an advertisement or a change of quality, does not
  count (#1897).
- On the web, `KiteFFmpegResampler`, `audioFilter`, `videoFilter` and deinterlacing work for an item that
  the codec module of `KiteFFmpegWeb.load` reads. An item that the async codec modules read still
  fails to open with a filter (#1897).
- `MediaItem.withVideoFilter` and `withAudioFilter` take a `FilterChain<VideoStep>` and a
  `FilterChain<AudioStep>`, the types that `videoFilters` and `audioFilters` give now (#1897).
- The Bars drawing of the visualiser is new. Flat columns fill the screen from edge to edge on a dark
  ground, and each one leaves two darker copies that fall slower. Its controls Bar width, Peak marks
  and Dark paper are gone (#1896).
- The Ocean Mist drawing of the visualiser shows calm waves in a tall view, where they looked like
  jagged rock. Its moonlight is softer, a low hit lights its wave, and faint stars stand in the sky
  (#1900).
- The first subtitle line of a desktop app shows about as fast as later ones, because the player loads the fonts before a line is due. Turning subtitles off no longer waits for a line that is still being drawn (#1863).
- A drag on the seek bar shows many more pictures. A paused player showed about 3 a second with `Precise` or `KeyframeThenRefine`, and now shows 30 or more at 1080p. A seek goes on to its first picture for up to 300 ms before it gives way to a newer one (#1854).
- The loudness meter takes 30 to 40 percent less time, with the same results (#1876).
- A waveform of half an hour of sound takes 1.5 s instead of 2.4 on a desktop, because the place of each sample is no longer divided out (#1875).
- Moving along the seek bar of a film no longer decodes the same keyframe again at each step. On a 4K film a step takes 1 to 3 ms instead of 36 to 50, and a grid from `Thumbnails.at` with `exact = false` takes each keyframe once (#1871).
- A file with ASS subtitles opens sooner the first time, and picking an ASS track while a film plays no longer holds the player: libass loads on the subtitle drawing thread. On a desktop the first open took 27 ms instead of 67 (#1870).
- A change of the sound track in an HLS stream takes less time over a slow link. The headers of the
  sounds are asked for once, and the seek asks for the new sound's segments together with the picture's.
  With 100 ms before each answer the change takes 420 to 870 ms instead of 720 to 1,030 (#1869).
- A seek in an HLS or DASH stream with separate sound shows its picture sooner over a slow link. The
  player asks for the segments of the picture and the sound at the new place together. With 100 ms
  before each answer a seek takes about 220 ms instead of 460 in HLS and 350 in DASH (#1862).
- A seek in a DASH stream no longer asks for the header of every track again. With 100 ms before each
  answer a seek takes 350 ms instead of 590 (#1861).
- An HLS stream asks for each fMP4 header once. The player read it to learn its tracks, dropped it and
  asked for it again. With 100 ms before each answer a stream with an advertisement near its start
  opens in 595 ms instead of 1,040 (#1858).
- An on-demand DASH stream, one file per track, opens faster over a slow link. The headers and the
  indexes of its tracks are read together, and each header once. With 100 ms before each answer it
  opens in 410 ms instead of 890 (#1853).
- HLS and DASH streams open faster over a slow link. The player asks for a stream's playlists together,
  and for each header with its first segment, instead of one after another. With 100 ms before each
  answer a DASH stream with separate sound opens in 290 ms instead of 700, and an HLS one in 420
  instead of 700 (#1850).
- An MP4 with its index at the end of the file opens with two requests over HTTP instead of three. The
  reader holds the first response while it reads the index, and goes on with it (#1846).
- A film whose index is at the end of the file is no longer downloaded twice after the index is read. The
  byte cache keeps the window that a far seek leaves, inside the same budget. The first seek in a
  Matroska film over HTTP used to download 7 MB again (#1845).
- Playback takes less processor time, because a worker that waits no longer starts and cancels a
  coroutine for each wait. A 360p film on the JVM takes about 140 ms a second instead of 164 (#1837).
- A subtitle line that stays on screen keeps its picture while other lines come and go. Before, every
  line on screen was drawn again for each change. A film with 70,000 short lines takes about 530 ms of
  processor time a second on the JVM instead of 1,400, and all of its changes now reach the screen, where
  about one in five did (#1833).
- A paused player uses far less processor time. After two quiet seconds its main loop and its workers
  look around twice a second instead of twenty times, and any command wakes them at once. On the JVM a
  paused film takes about 16 ms of processor time a second instead of 75. A live stream keeps the old
  pace, because its sender expects to hear from the player (#1831).
- Playback moves on sooner after a seek and at the start of the next queue item, because the player no
  longer waits up to 50 ms before it starts again. After a seek to a keyframe in a local film it takes
  about 32 ms instead of 64 (#1819).
- A local file opens 30 to 50 ms sooner, because the player no longer sleeps 50 ms before it looks a
  second time whether there is enough to start with. A song opens in about 15 ms instead of 65
  (#1794).
- The player uses about 30 percent less processor time while a video plays, because its main loop no
  longer wakes 200 times a second. `position()` now reads the clock itself, so it is also exact for
  sound-only files, where it moved in steps of up to 50 ms (#1775).
- Software HDR video needs about a fifth of the processor time to become standard range: a 1080p PQ
  or HLG picture takes about 30 ms instead of 140 to 190 on the JVM (#1739).
- Software video needs about a third of the processor time to become RGBA: a 1080p picture takes
  about 8 ms instead of 30 on the JVM. The conversion works a row at a time in whole numbers, and it
  keeps its tables and row arrays between pictures (#1738).
- The sound analyser of the visualiser and of the song scan needs less than half the processor time,
  with the same readings. It no longer works out constant values again for every bin and every sample
  (#1692).
- The Fourier transform of the sound analyser takes about 40% less time at its usual size, because it
  works on four points at a time instead of two (#1693).
- The equalizer takes about a third of the processor time (#1512).
- A changed pitch, and a speed that does not keep the pitch, take about a fifth of the processor time at
  the usual speeds (#1511).
- Playing 44.1 kHz music on a 48 kHz device, and every other change of sample rate, takes about a third
  of the processor time (#1510).
- `AudioConfig.binauralDownmix` takes about a fifth of the processor time, with the same sound bit for
  bit. A 5.1 film took 8 percent of a desktop core and now takes 1.5 (#1509).
- The blooms of Twin Bloom spread out into a garden, where they piled up in the middle. Each has its own
  height, slant and number of petals, and a heart of seeds that lights up on a kick. Torn petals fall and lie
  on the ground (#1903).
- The land and the coast of Contour move with the music, where the map stood still. Islands grow, join
  and part, faster in a loud passage. Each stretch of coast lights for its own bands, and that light
  climbs inland (#1904).
- `Alchemy` draws a layer of bright ink on each beat. A stream carries the layer away, and it cools
  through the palette. The forms turn, grow with the bass and fit a tall screen (#1905).
- `Entropy` replaces `Alchemy 2`: a figure of blue lace that the music takes apart and a drop puts
  back in order. `Alchemy 1` is now `Alchemy`, and the old names still open both (#1906).
- The wall of `Pipe` is panes of glass with a lamp behind each. The bass sends a swell down the tube
  (#1907).
- The rings of `Thin Ice` light the ice around them, and the wells light veins in the frozen water
  (#1908).
- The scan fields of `Glitch` keep their shapes in loud music (#1909).
- `Odyssey` has curling belts, embers on the night side and an aurora that follows the bands
  (#1910).
- `Night Drive` has clouds that the bands light, rocky hills and swells on the sea (#1911).
- The scarf of `Silk` changes between six shapes and four sets of dyes, and it has a satin sheen
  (#1912).
- The ridges of `Lines` are lit from their crests, and a loud song keeps its peaks apart (#1913).
- `Honeycomb` is a hive of 127 colourful glass tiles again. It bends into a dome, a tunnel and a
  spiral, and a drop throws the tiles apart (#1914).
- The shards of `Fracture` are lit glass, and each keeps the hue of the moment it was heard (#1915).
- The fibres of `Iris` have a glowing sheet behind them and bend with the loudness. The eye fits a
  tall screen (#1917).
- `MediaSourceFactory` is deprecated. The engine never called it, and it opens every item through
  `MediaBackend.open` (#1287).
- On Android 14 and later, `WakeLockPolicy.Network` takes no Wi-Fi lock, because that lock works
  only with the screen on there (#1190).
- A software-decoded picture in `KitePlayerView` reaches its bitmap with one copy, without the pass
  over every pixel and the extra array of 8.3 MB for 1080p (#1415).
- `PlaybackProfile.Battery` also turns off debanding, sharper scaling, the animation upscaler and
  smooth motion, and keeps a hardware decoder that the caller requires (#1266).
- `InterstitialPlayback.dateRange` is null for an interstitial of the application (#1296).
- Swift reads the Kotlin player as `KitePlayerCore` and the Kotlin progress as `PlayerProgress`, so
  a file that imports both modules can name them (#1090). `KitePlayer.states` and `progress` give
  their times in seconds (#1106).
- On the web, AV1 without hardware decodes faster, as the browser may work on several pictures at once
  (#1447).
- The native controls and the Compose controls share their rules and their words, so an app
  translates each word once (#1272).
- In a narrow player the default controls move the buttons that have no room into a "More" menu
  instead of squeezing them (#1497).
- The quality menu starts with the best quality, and two tracks or qualities with one name get a
  detail that tells them apart (#1376).
- `RenderQuality`, `VideoTransform`, `SphericalView` and `VideoAdjustments` throw for a value out of
  range when they are built, not only in the setter. An app that builds one from a settings file has
  to catch that (#1260).
- `Thumbnails.at` takes all its pictures with one decoder (#1202).
- In the browser, the audio device rests when playback has ended or stopped, and the end of an item
  waits until its last sound is out (#1221).
- A volume above 100 percent no longer distorts. The boost is a plain gain, and the limiter turns
  the sound down only around peaks that would pass full scale (#1112).
- `AudioConfig.binauralDownmix` takes far less work for sources above 48 kHz, because they are
  brought down to that rate first (#1257).
- Each equalizer band gives exactly the gain on its slider at its centre. Neighbouring bands used to
  add up, so a preset with several raised bands now sounds softer than before (#1239).
- The opt-in marker `KitePlayerLowLevelApi` says what it guards: raw FFmpeg text, and the seams for
  authors of modules, which can change between minor versions. `KiteVideoUploadProfiler` and
  `KiteVideoUploadSamples` on the desktop now need the `KitePlayerInternalApi` opt-in (#1278).
- The outline, the shadow and the box of a subtitle grow with its text. They had the same few pixels
  on a phone and on a 4K television, so large text looked bare and small text drowned (#1492).
- Typeset subtitles use less time and memory while a line moves beside signs that stand still: only
  what changed is converted and uploaded. Their images take a quarter of the memory on the way to
  the screen on Android, in Compose, on the web and in the Metal renderer on Apple (#1378).
- `Dash.manifest` and `Dash.open` throw `KtorMediaIoException` with the status when the server
  refuses the manifest, in place of `IllegalArgumentException` (#1329).
- The visualiser does less work twice: a change of palette mixes only the colours that a drawing
  asks for, the table of strong colours fills as it is used instead of inside the first frame, and
  Night Drive, Silk, Honeycomb, Fracture and the sound analysis work out each value once. Thin Ice
  gives the memory of its copied picture back when the broken pieces are gone (#1308).
- A shader drawing of the visualiser sends only the readings that its program uses to the graphics
  card. That was about 196 KB on each frame that nothing read (#1311).
- The visualiser no longer has the unused public parts `CameraRig`, `Scene3D`, `WarpFields`,
  `LiveShader`, `Anticipator` and `headlight`, and it no longer depends on `kite3d` (#1299, #1311).
- The parts of the visualiser that a custom drawing uses have one name for each value (#1316). In
  `SpectrumFrame`, `bandsRel` is `bands`, `levelRel`, `energy` and `loudShort` are `level`,
  `bassRel` is `bass`, `midRel` is `mid` and `trebleRel` is `treble`; `bandPercentile`, `barPhase`
  and `phrasePhase` are gone. In `VizRenderState`, `ahead(s)` is `future?.at(s)`, `nextOnsetIn` is
  `future?.nextOnsetSeconds` and `calm` is `1f - mood`; `percentile`, `anticipation`, `texture` and
  `presence` are gone. In `Gestures`, `barSeconds` is `cycleSeconds`; `bar`, `phrase`, `bars`,
  `phrases`, `barPhase` and `phrasePhase` are gone, and so are the second `MusicClock.advance` and
  `VizDirector.nextChangeSeconds`. `SongMap`, `KeySegment` and the drives of a `VizMapping` are
  internal.
- A paused visualiser stops drawing after six seconds and starts again at once with the music or
  with a change of its settings. It redrew the same picture on every frame. A hidden one
  rests too (#1304).
- The web artifacts end in `-wasm-js` again, for example `kiteplayer-wasm-js`. Kotlin Toolchain
  0.15.0 builds this release and uses the names that the Kotlin Gradle plugin uses. Releases
  0.3.0 and 0.4.0 published them with `-wasmjs`. A dependency on the module itself, such as
  `io.github.yuroyami:kiteplayer`, does not change. A dependency that names a `-wasmjs` artifact
  directly gets no newer version, so move it to the `-wasm-js` name.
- Subtitle overlays and the software frames of the Compose video path go through the pixel
  hand-off of KiteCanvas, a sibling library. `kiteplayer-output` (on the JVM, Android, iOS and
  macOS) and `kiteplayer-view` (on Android) depend on `kitecanvas-pixels` 0.4.0.
  `kiteplayer-compose-video` and `kiteplayer-audioviz` depend on `kitecanvas-pixels-compose` 0.4.0.
- Breaking on the JVM: `KitePlayerAwtView` extends the `SurfaceCanvas` of KiteCanvas 0.4.0, where it
  extended `KiteSurfaceCanvas`. It has no `client` any more, which would have replaced the view's own.
  Code that uses the view as a `java.awt.Canvas` does not change.
- On Android, a surround source on headphones or the phone's speaker opens with its surround
  layout only when Android's spatialiser (API 32 and later) says it places that layout around the
  listener, and `PlayerSnapshot.audioOutput.spatialized` then reads true (#699). Otherwise the
  track opens in stereo and the player folds the mix itself, so the binaural downmix of #1013 can
  run there. Before, the track opened with six or eight channels and Android folded it. Spatial
  audio turned on or off while playing reopens the output. This needs an `AudioTrackSinkFactory`
  made with a `Context`; without one the track opens what the source has, as before.
- Every declaration marked `@KitePlayerInternalApi` now also carries `@HiddenFromObjC`, so it
  leaves the Objective-C header that an app builds from the klibs (#919). A marked function or
  property also carries `@JvmSynthetic`, so Java no longer sees it, `KitePlayer.setControlsInset`
  among them. A marked class stays visible on the JVM, because `@JvmSynthetic` cannot go on a
  class: Java callers must not use it. A declaration in a source folder that never builds for
  Apple, such as `src@wasmJs` or `src@mingw`, keeps only the marker. No Objective-C header comes
  from it, and on the web Kotlin refuses the annotation.
  `scripts/check-internal-api.py` fails any other marked declaration without `@HiddenFromObjC`, in
  the gate and in CI.
- `MediaIo.openRelated(uri, offset, length)` is plain public API now, no longer behind
  `@KitePlayerInternalApi` (#919). Every reader that wraps another, an application's own included,
  forwards it as it forwards `openRelated(uri)`.
- `BufferPolicy.stallTimeout` now sets how long the FFmpeg backend's own network protocols and the
  automatic HTTP reader wait for a quiet sender (#863). Both used a fixed 10 seconds before. The
  FFmpeg backend writes it into `rw_timeout` for http, tcp and rtmp, into `timeout` for udp and
  rtsp, and into the address for rtp. udp and rtp get one second more, because udp's timeout fails
  a read with a generic input error, so the player's stall watch must end the read first. An open
  that the timeout ends now fails with `SourceStalled`, where it failed with `SourceUnavailable`,
  and with `NotMedia` on rtsp. FFmpeg's rtsp reader reports its own timeout as invalid data, so on
  rtsp an invalid answer that comes only after the timeout counts as the timeout. A timeout in
  `MediaItem.openOptions` still wins. With `Duration.INFINITE` the backend sets no timeout. The
  default of 30 seconds therefore makes a silent live sender fail after 30 seconds, not 10. The
  automatic HTTP reader waits at most 10 seconds, and at most the stall timeout, for each answer.
  It keeps reconnecting until one more wait past the stall timeout, so the session ends as
  `SourceStalled` and not as `SourceUnavailable`. `HttpReaderPolicy.reconnectFor` is the new
  setting behind this. Above zero it replaces the count of `maxReconnects` with a time since the
  last byte.
- The live audio analyser fills the FFT bins, the stereo traces and the mono scope only when a
  drawing on screen reads them (#949). `VizNeed` gains `SpectrumBins`, `StereoTraces` and
  `MonoScope`, and every built-in drawing declares the ones it reads. A drawing that declares none
  of the three gets all three, so a drawing from outside the library keeps the same frame as
  before. An output that no drawing reads is a shared array of zeros. A change of drawing counts
  both drawings, and with no view on screen all three are filled. The band edges are now shared
  between frames. Each 10 ms analysis used to allocate about 13.2 KB on the analysis thread. It now
  allocates about 12.7 KB with all three outputs, 8.5 KB without the stereo traces, and 3.4 KB with
  none of them. A drawing that comes on screen reads zeros in the outputs it adds until the sound
  analysed after it came catches up, which is the depth of the audio output's buffer.
- Web picture in picture on a browser without Document Picture-in-Picture keeps an idle capture
  of the canvas until the window opens (#944). The prepared video used to play a live capture from
  creation to close, which cost about 8 CPU seconds a minute in headless Chrome. It now holds one
  frame of a capture at rate 0, paused. The click swaps a live track into the same stream before it
  asks for the window, and leaving the window swaps the idle track back. The video's source never
  changes. A real window with the swap has not been opened on headed Chrome or Safari yet.
- The network rate for a variant step up keeps measuring after the reader stalls (#861). A
  stall used to stop the measure for the rest of the response, and a byte-range stream is one
  response for the whole item. The measure now starts again after 1 s of copying with no wait for
  the reader, so the burst of bytes that piled up during the stall does not count as a faster link.
  A test with a 2 s stall and a steady 2 Mbit/s server keeps the estimate at or below 1.1 times the
  link and within 20 % of it 5 s after the stall, on OkHttp and on Darwin.
- A byte range HLS segment that FFmpeg opens through the item's reader asks for its range in the
  first request (#871). FFmpeg's nested open now hands over the range, and
  the reader opens with `openRelated(address, offset, length)`. Before, the first request started at
  byte 0 and was cancelled at FFmpeg's seek. The DASH reader opens the range at its server the same
  way.
- `SphericalLens` and `PicturePoint` in the `spi` package are public service interface API and need
  no opt-in (#848). A renderer outside this repository can use the 360 degree view law that the
  built-in renderers use. Breaking: the shared array `SphericalLens.rotation` is gone. Call
  `copyRotationInto(destination, destinationOffset)` to copy the turn into an array of your own.
- KitePlayer builds on KiteFFmpeg 0.10.2, with FFmpeg 9.1 (#1015, #1897, #1932). Its web module adds AV1
  decoding through dav1d, VP8, MPEG-1, MPEG-2, MPEG-4 Part 2, ALAC, MP2 and TrueHD decoding, filters and more small
  demuxers, which made `kite.wasm` and `kite.mjs` 2.27 MB after gzip against 1,616,146 bytes for 0.6.0, so the web size
  check's budget for them rose from 1.55 MiB to 2.17 MiB (#1931).
- Breaking: KitePlayer is now built with Kotlin 2.5.0 (#1003). Its klibs have ABI version 2.5.0, so
  a project that uses KitePlayer on iOS, macOS, tvOS, watchOS, Linux, Windows, Android Native, JS or
  Wasm needs Kotlin 2.5.0 too. The JVM and Android artifacts still work with Kotlin 2.4.
- Breaking: 82 public value types are now plain classes instead of data classes (#676). Among
  them are `PlayerSnapshot`, `Progress`, `PlaybackStats`, `PlayerMemento`, `MediaItem`, `Tracks`,
  `TrackInfo`, `PlayerConfig` and its parts such as `AudioConfig`, `BufferPolicy` and
  `NetworkConfig`, `HttpReaderPolicy`, the service interface types `PlayerStreamInfo`,
  `AudioFormat` and `ColorSpaceInfo`, the subtitle cues and the DASH model. `CONTRIBUTING.md` lists
  all of them under "Value types that grow". They keep their constructors and defaults, `copy`,
  `equals`, `hashCode` and `toString`, so code that builds, copies, compares or prints them still
  compiles, and compiled callers still link. They no longer destructure: `val (a, b) = value` does
  not compile, and the `componentN` functions are gone from the binary interface, so recompile code
  that destructured one. Read the properties by name instead. From now on, a new field in one of
  these types keeps compiled callers working. Sizes, points, records that a specification fixes,
  and the cases of the event, warning and error types stay data classes.
- `kiteplayer-libass` links the libass chain of KiteFFmpeg's `ass-chain-r3` release (#974): HarfBuzz
  15.2.0 instead of 14.5.0, FreeType 2.15.0 instead of 2.14.3 and FriBidi 1.0.18 instead of 1.0.17,
  with libass 0.17.5 as before. `NOTICE` names these versions, and the artifacts carry FriBidi's
  licence text as its 1.0.18 release ships it.
- The Compose artifacts depend on Compose Multiplatform 1.13.0 instead of 1.13.0-beta02 (#1003).
- The libass web module, `kiteass.mjs` and `kiteass.wasm`, is linked with emscripten 7.0.1 instead
  of 6.0.11 (#1003). Emscripten 7 raises its default browser floor to Chrome 93, Firefox 92 and
  Safari 15.4. KitePlayer's Kotlin/Wasm code already needs newer browsers than that.
- `kiteplayer-network` depends on Ktor 3.6.3 instead of 3.6.1 (#1003). Ktor 3.6.2 fixes, among
  others, a client that sent cookies and other sensitive headers to another host after a redirect
  (KTOR-9905), and a client that read an incomplete streamed response without failing (KTOR-6905).
- The FFmpeg backend reports a VideoToolbox or Direct3D 11 decoder as `HwdecStatus.HardwareZeroCopy`
  until a renderer first reads a frame's planes, and as `HardwareWithDownload` after that (#846).
  It said `HardwareWithDownload` from the open, which overstated the cost of the Metal and sample
  buffer renderers. They draw the decoder's own pixel buffer.
- A read that FFmpeg's own protocol timed out, as for tcp, udp or rtsp, ends the session with
  `PlaybackError.SourceStalled` (#863). It ended with a generic demuxer error.
- The flash guard of Apple's sample buffer renderer dims a flashing run one frame late, as the
  Metal renderer does (#847). It waited for the GPU on every picture to dim the first one.
- Apple's sample buffer renderer composes subtitles and dimmed pictures on a worker thread of its
  own (#847). `present` returns once the picture is handed over, so the video schedule no longer
  waits on the GPU. When a newer picture arrives before the worker takes one, the worker shows
  only the newer one. A frame that meets a failed layer now counts in `failedFrames` after the
  worker hands it to the layer, and `present` returns true for it.
- A stream that the backend's decoder options or low-delay decoding tune, as
  `PlaybackProfile.Scrubbing` and `PlaybackProfile.LowLatency` do, no longer decodes on a
  renderer's own decoder, such as the MediaCodec decoder of the Android views (#609). That decoder
  applied neither setting, so both profiles changed nothing about decoding there. The player warns
  `HardwareDecodeUnavailable`, and the backend's own decoders may still decode in hardware. A
  backend names such settings through the new `BackendSession.ownVideoDecodersReason`.
- On the web, a picture that libass typesets keeps its pixels in JavaScript (#898). The canvas
  and the Compose renderers read them there, and the picture no longer goes through Kotlin
  strings and arrays on each change. `RgbaBitmap.pixels` still answers the bytes, and builds them
  on the first read.
- The reader of HLS playlists moved from `kiteplayer-ffmpeg` to `kiteplayer-adaptive` (#1006), so
  `kiteplayer-network` can read a playlist too. `kiteplayer-ffmpeg` now depends on
  `kiteplayer-adaptive`. The moved code is internal API, and playback does not change.

- The sound of a DASH presentation with several audio bit rates now steps with the picture
  (#859). The player played the highest audio representation with every picture. Now each video
  representation pairs with an audio tier by rank, so the lowest picture plays the lowest sound.
  An HLS stream whose variants name other audio renditions changes its sound at the same segment
  as its picture, without a new open. When the new sound cannot join the old one, the stream opens
  again.

- An AES-128 fMP4 HLS stream with two variants or more is decrypted by FFmpeg as it streams
  (#866). The player decrypted every segment whole, in Kotlin, from the first segment on, even
  when the quality never changed. It now passes each segment on as the server sent it until the
  first change of variant. After a change, it decrypts a segment of the new variant, writes it
  again and encrypts it again under the key that the served playlist names. On the JVM and Android
  this uses `javax.crypto`, and on iOS and macOS it uses CommonCrypto.
- The Night Drive drawing eases its exposure, its crests and the kick of its glow, so it flashes
  saturated red less often (#972). In the flash survey's case, Night Drive under Prism at 200 bpm,
  the count of red flashes falls from 5 to 1.

### Removed

- `KiteFFmpegSourceFactory`. `KiteFFmpegMediaBackend().open(item, context)` answers a session with
  the same source, and it applies the stall timeout and the proxy (#1287).
- Breaking: the `watchosArm32` platform (#1003). Kotlin 2.5.0 no longer builds it. `kiteplayer-core`,
  `kiteplayer-rt`, `kiteplayer-io`, `kiteplayer-subtitles`, `kiteplayer-output`, `kiteplayer-view`,
  `kiteplayer-adaptive` and `kiteplayer-network` keep `watchosArm64`, `watchosDeviceArm64` and
  `watchosSimulatorArm64`.

### Fixed

- A server that goes quiet and cannot continue a response from the middle, such as a camera or a server without byte ranges,
  no longer ends playback after 10 seconds. The player waits as long as `BufferPolicy.stallTimeout` says and then fails with
  `SourceStalled` (#1939).
- Damaged or very large input costs little time and memory: playlists, subtitles in ASS, TTML, WebVTT, CEA-708 and as pictures, DASH and
  Smooth Streaming manifests and their events, fMP4 and WebM segments, edition chapters and passthrough sound.
- Printed items, errors and stack traces show a file name and no address. Before, the cause of an error could hold the address
  of a server with its query.
- A cover or a preview picture that is too large to draw is left out in the Compose controls and made smaller in the Android view.
- `AudioPlayback` can close while another coroutine waits to give it sound. That coroutine gets an `IllegalStateException`.
- The last picture of a film is shown before the player says that the film has ended. A very short film, or one without
  sound, could end one picture early (#1919).
- A jump in a Matroska film of slides shows the right slide when the file holds every slide after all of its sound, as
  FFmpeg 9 can write it. The first slide stayed on the screen (#1919).
- On Apple platforms, a request that a server refuses for its login is sent once. The system sent it a second time, so
  one wrong password counted as two attempts (#1562).
- An HLS film with an advertisement inside, in fragmented MP4 with its sound or its subtitles in playlists of their own, keeps picture, sound and lines together after the advertisement. The sound jumped back by the length of the advertisement, and the lines came too early. `readSubtitleLines` and `exportSubtitles` give the right times for such a film too, in MPEG-TS as well, and a live channel that is joined inside an advertisement shows its picture (#1937).
- A recorded TV channel in HLS keeps its position after a seek when the clock of the stream starts again inside the
  film. Before, the position fell to minus 26 hours, and a seek near that place ended the film (#1936).
- A seek back in a live HLS channel works after an advertisement or a restart of the encoder, where the stream
  counts its time anew. Before, the picture could stop for good, or the position could jump by minutes (#1935).
- The picture no longer stands still for up to ten seconds at the join of a queue when the next item still
  loads over a slow line. A seek also works while the server of the next item, or of a sound file beside a
  film, is slow or silent (#1934).
- A saved player of one stream no longer keeps the quality that the player chose by itself, so a film that was restored
  on a fast network could stay in the low quality of a slow one. A quality that the app named is kept as before, and so is
  the camera that showed (#1694, #1592).
- `KitePlayer.inspect` of an address that a server refuses fails with a `PlaybackException`, as it says, and no longer with
  the exception of the reader (#1633).
- A film opens on a computer without a sound device, and plays its picture with a warning. The open failed before (#1929).
- A recording of a stream with AAC sound into a `RecordingSink` that cannot seek works now, as from most live channels. It
  ended at its first packet (#1537).
- `DeinterlacePolicy.Auto` deinterlaces the files of a MiniDV camera and interlaced MPEG-4, ProRes and DNxHD, whose
  container does not say that they are interlaced (#1306).
- Subtitles in a stream look as they do in a file. TTML in DASH and HLS keeps its colours, backgrounds, sizes, fonts and
  regions, and WebVTT in MP4 segments keeps its settings, its identifiers and the style blocks of its track. A line
  that the segments cut is one line in `subtitleLines` (#1585, #1704).
- A thumbnail and a saved picture have the colours of the screen: the matrix and the range of the video count, and HDR is
  brought down to standard range. A film in ICtCp or in BT.2020 with constant luminance gives thumbnails too (#1142, #1197).
- A change of quality that opens the stream again keeps the audio track or the added file that the viewer chose, and so
  does the open after a wait for the network (#1926).
- An interstitial in the middle of a stream whose codec changes along it plays with gapless playback on too. The
  item played on without it (#1637).
- A subtitle track added during an interstitial belongs to the film: it is listed and shows when the film
  returns. It went onto the interstitial and was lost with it (#1637).
- An added subtitle track whose item leaves before it shows takes nothing from the next item. It could take
  out a subtitle file of that item (#1637).
- An `addExternalAudio` or `addExternalSubtitle` that a close cut short throws `IllegalStateException`, as its page
  says. It could throw a cancellation, which ended the coroutine of the caller with no word (#1839).
- An audio file added to a silent film plays while the picture is off. The add failed after ten seconds,
  because the player read nothing (#1839).
- A jump in a Matroska film of slides plays the sound of its place, where the file holds minutes of sound before the slide (#1921).
- A desktop app that ProGuard shrinks, as the release tasks of Compose Desktop do, can open `https`
  addresses and draw ASS subtitles with libass. The desktop jars carry their keep rules, and
  `docs/desktop-proguard.md` has the list to copy, because Compose Desktop reads no rules from a jar (#1740).
- In a browser, a file or a stream of another server opens when that server hides `Content-Range` from the
  page, and a server that answers with the whole file can be jumped in when it proves that it serves
  ranges. One that sends a file in parts is read to its end. Many servers send only `Access-Control-Allow-Origin` (#1782).
- An item or a subtitle file opens at a server that is busy for a moment. The open tries again after 408,
  429, any 5xx answer but 501 and 505, and a connection that the server dropped, and waits as long as `Retry-After` asks.
  `NetworkConfig.retryOpenFor` limits the time, 15 seconds by default, and `HttpReaderPolicy.retryOpenFor`
  does the same for a resolver of your own (#1801).
- An item whose network went away during an ad comes back when the network does, also without
  `NetworkConfig.recovery`. It failed for good when the ad ended before the network was back (#1877).
- An ad with a playout limit no longer stands in silence at the limit when the item behind it opens slowly or
  fails its first try (#1877).
- A film of slides that stay long plays with all of its sound. One in Matroska could lose minutes of it, because
  FFmpeg writes the sound before the slides. A jump into a slide could stop the sound for as long as the slide
  stays, and the open could take ten seconds (#1920).
- The sound plays on without a pause when the picture comes back with `setVideoEnabled(true)`, for example
  as an app returns from the background. It broke off for about 200 ms each time. A change to another video track of
  the same file took 400 ms of it and takes none now (#1859).
- The title, artist and other ID3v2 tags of an old song show their letters, such as Russian, Greek or Japanese ones, when a
  tagger wrote them in the code page of its computer and marked them as Latin-1. `DemuxPolicy.tagEncoding` names the
  encoding for an item, for a tag too short to tell. An ID3v1 tag, the INFO list of a WAV or AVI file and the tags of every
  other format that should be UTF-8 and are not are read the same way (#1822).
- `startRecording` records what the viewer watches, from the last keyframe before it to the picture on the
  screen at the stop. The file held a part up to 30 seconds later, and a film shorter than that gave an empty
  file. A recording that holds nothing leaves no file. A live stream records as before (#1842).
- An A-B loop over an FLV file has no pause between its rounds. Such a file rounds its times, so a round could
  seem to pass B a moment before its end. A hardware decoder that refused a film is not asked again at each round
  of its loop, which broke the sound for a moment on some computers (#1852).
- An ad whose server hangs no longer stops the film for a minute. An asset of an interstitial that keeps the viewer
  waiting for more than `PlayerConfig.interstitialWait`, 5 seconds, ends with `Failed`, and the next asset or the
  film plays. The status is `Buffering` meanwhile (#1877).
- The sound of an MP3, Opus, AAC or Vorbis song has its full level from the first sample after a jump. An MP3 of
  a low or a variable bit rate was silent for up to 190 ms. A round of an A-B loop holds all of its sound, also in
  a film with a keyframe exactly on A (#1849).
- The status is `Ended` only when nothing follows. Between two items of a queue it goes from `Playing` to
  `Opening` or `Buffering`, and around an ad it stays `Playing` or `Buffering`. The short `Ended` in between gave
  the audio focus back on Android and closed player pages after the first song (#1841).
- `SleepTimer.EndOfItem` stops a queue at the end of the item. The next item started at once (#1841).
- `captureFrame` answers at once with the picture on the screen while a film with few pictures plays, such
  as a recorded lecture. It waited for the next picture (#1836). A film whose sound goes on after its last
  picture answers with that picture, where the call failed.
- A seek in a film with no sound playing arrives while its picture is turned off, where it failed after
  ten seconds. `stepFrame` says then that the picture is off. A paused film gets the picture of its
  position when `setVideoEnabled` turns it on again (#1838).
- A recording keeps the title and the other tags of the media, and the text track of an MP4 file, which it
  writes as SubRip with its language, and the chapters of the part it holds. `PlaybackWarning.RecordingTrackLeftOut`
  names a subtitle track that a Matroska file cannot hold (#1843).
- An HLS or DASH stream in a folder plays as from a web server, from a path, a `file://` address or
  `MediaIo.ofPath`: with its qualities, its languages, `MediaItem.drm` and typed errors. DASH did not open
  at all. Such a stream reads only the files in its folder and below. `MediaIo.ofPath(path, folder)`
  allows a wider one (#1901).
- An HLS or DASH stream opens when the header of its best quality or of a sound is missing. The next
  quality or another sound plays, and a warning says what was left out (#1834).
- An added subtitle file stays with its item: it comes back after `next()` and `previous()`, and in a
  memento, and it is on again when it was on (#1847).
- A memento names the chosen picture track of a film with two pictures, and `restore` goes back to it
  (#1848).
- A `stop`, `open` or `openQueue` that comes during `restore` ends the restore. The new item was refused
  now and then (#1851).
- `position()` never steps back by some milliseconds while a film plays, and a subtitle line that just
  started no longer blinks (#1856).
- A sound or subtitle track whose playlist does not load no longer disappears without a word: the new
  `PlaybackWarning.TrackUnavailable` names its kind, language, address and the reason. A quality that does
  not load says `SourceUnavailable`, and no longer "internal error" (#1829).
- A live HLS stream goes on when its playlist answers 404 for a while, as when an encoder starts again. It
  ended at once. `PlaybackWarning.PlaylistMissing` says that the player asks again (#1892).
- A live HLS stream goes on when its encoder starts again and numbers its segments from the beginning. It
  stood still until the new numbers passed the old ones, for hours or for ever.
  `PlaybackWarning.LiveStreamRestarted` says when it happens. Low-latency playlists are not covered (#1890).
- `OpenContext.readsPackets` tells a backend whether the item plays after the open or is only looked at, as
  by `inspect` (#1889).
- A live DASH stream plays when its segments come later than its manifest says. A segment that answers 404
  at its time is asked for again, for up to ten seconds, and a stream that is late again and again is played
  that much further behind. The segments were skipped, and the stream stood still. A live stream whose
  playlist answers and whose segments never come ends after `BufferPolicy.stallTimeout` and three segments,
  where it waited for ever (#1895).
- The player no longer takes a wait at the edge of a live stream for a slow connection (#1895).
- `open`, `stop` and `closeAndAwait` answer when a reader of the application blocks its thread during an open.
  The open fails with `SourceStalled` after `BufferPolicy.stallTimeout`, the blocked thread is left behind
  with the warning `ResourcesNotReleased`, and the next item opens. All of them waited for ever (#1887).
- A live HLS, DASH or Smooth Streaming stream that ran dry gathers the distance from the edge that it asks for
  before it plays on, and a little more each time it runs dry again. It held one segment and stopped every
  two seconds for as long as it played (#1891).
- `Thumbnails.at` gives the cover of a song for each position, and reads a raw H.264 or HEVC file up to the
  position. Both failed (#1898).
- A reader that fails while an MP4 file opens gives `SourceUnavailable` with its own exception. The
  player said that the file is no media (#1888).
- An MP4 file with its index at the end, from a source that cannot seek, fails with the new
  `PlaybackError.SourceNotSeekable`, and no longer as a damaged file (#1889).
- The desktop reports no underrun at the end of each film. The last short block counted as one (#1864).
- The player controls can be read over a white picture: a shade lies behind the bottom row, and the
  track of the seek bar is stronger (#1865).
- Subtitles in the default style can be read over a white picture. `CueStyle.outlineWidthPx` is 5 by
  default, and it was 2 (#1866).
- A joined emoji in a subtitle, such as a family, is one sign on macOS and Windows, and a red heart is red. Each
  part was drawn alone in the font of the text (#1867).
- A playlist or manifest that names one or two segments more than the server has plays to its end. It
  ended with an error, and a short one did not open (#1827).
- What was read before a failure plays first when the failure comes while the item opens (#1827).
- A segment that is empty, a web page or no media gives `PlaybackWarning.SegmentSkipped`, and so does a
  bad first segment. The film jumped, and nothing said so (#1828).
- A bad MP4 segment of an HLS or DASH stream costs only itself. FFmpeg skipped everything after it, and
  the item ended early (#1832).
- A download keeps no web page, such as the login page of a hotel network, in place of media, and the
  playback cache keeps none either (#1872).
- A download with one missing segment finishes, and `DownloadProgress.resourcesMissing` counts the gap
  (#1873).
- A download finds `fra` and `fre` for `fr`, and it keeps the forced subtitles of each stored sound. The
  first progress says which wanted languages the stream does not have (#1883).
- A step forward from the last picture of a part of an ordered edition shows the first picture of the
  next part. It ended with a timeout (#1918).
- A drag on the seek bar shows pictures on a device that needs longer than 300 ms for one keyframe
  (#1902).
- `TrackInfo.frameRate` is null for a film whose rate is not known, and no longer 0.0. A film without an average
  rate, such as VP8 in an IVF file, states its base rate (#1899).
- An AES-128 HLS playlist opens by its path too, not only through a reader. A key file with a name
  such as `film.key` needs the open option `allowed_extensions` there (#1897).
- The open of an HLS stream whose segments the server does not give fails with `SourceUnavailable` and
  the server's answer, as with a file that is not there. It failed with `NotMedia` in MPEG-TS (#1897).
- An HLS stream in MPEG-TS with advertisements plays and seeks as one film. The position jumped at each
  advertisement, a seek behind one landed late, and playback could end there (#1143).
- A film whose container alone states the shape of its pixels, as an anamorphic DVD rip in MP4 or
  Matroska does, is shown in that shape. It was drawn too narrow (#1146).
- A keyframe seek in HLS lands on the keyframe it chose, also inside a segment. A skip forward could go
  back to the start of the segment (#1154).
- An MP4 that stores seconds of picture and then seconds of sound needs only a few requests over HTTP.
  The player jumped between the two, with a request for each jump (#1161).
- After `selectTrack`, the audio output has the format of the chosen track. A stereo or 5.1 track played in
  mono when the item started with a mono track. The output stays open where the format is the same. With
  passthrough, a change between a compressed and a decoded track ended playback. A chosen track no longer
  sends `AudioSourceFormatChanged` (#1857).
- A seek that the file refuses no longer ends playback. The call throws, playback goes on, and `seekable`
  is false from then on. A raw video stream with no container, such as `.h264`, says from the start that
  it cannot seek, and a picture file takes a seek and stays on its picture (#1796).
- A film written as one JPEG or PNG after the other in one file, as some cameras write `.mjpeg`, plays as
  a film. It shows every picture and ends after the last one. It ended after five seconds or lost its last
  pictures (#1818).
- `captureFrame` answers for a picture file, playing, paused or ended. A paused live stream or another
  source that cannot seek answers too: the player moves on by one picture and gives that one (#1797).
- A picture file whose picture is on the screen no longer warns that no picture came. The warning names
  the time that the player really waited (#1798).
- A mono or stereo file that names no speakers, as every plain WAV file, no longer warns about an
  unknown channel layout. Three channels and more still do (#1799).
- A screenshot or a new look of a paused picture leaves the sound where it was. In a slide show the sound
  went back to the start of the slide, and playback went on from there (#1825).
- A film whose picture starts seconds after its sound plays the sound of the place it jumps to. The
  position is that place, and the picture joins at its own time. The jump went to the first picture, the
  position ran back, and the sound before the picture was silent (#1830).
- A seek in a transport stream or a program stream shows the picture of its target. Between the start
  and the second keyframe it showed that keyframe, seconds later, and in a file with one keyframe the
  hardware decoder of macOS failed (#1795).
- A seek that lands too late and is tried again no longer plays a piece of sound from the first landing.
  The picture used to skip ahead to that sound, and the position read wrong for a moment (#1840).
- Fracture stays inside three flashes a second on a drop and on gated chords.
- On Apple platforms a playlist that its server sends compressed as a range arrives whole. It
  stopped after its first 16 KiB (#1104, #1916).
- The menus of the ready-made controls name each language in a Kotlin/JS app. They showed the bare
  tag, such as `en`.
- After a gapless join the visualiser starts the next song from its own loudness. A quiet song after
  a loud one stayed small and dim for about a minute (#1473).
- A seek in a Matroska file to a place that was never read shows the subtitle line that is running
  there, a moment after the picture. The player looks for it in up to 10 seconds, and at most 32
  MiB, of the file before the keyframe. A source of your own asks for this with
  `subtitlesStoredOnce` (#1387).
- An `AudioDecoder` may refuse a packet with nothing to give yet, and the player offers it again.
  Playback ended there (#1275).
- An audio output that stops taking sound without an error is opened again after ten seconds. The
  picture and the position stood still for ever (#1147).
- An item with `MediaItem.growth` at an `http` or `https` address plays on as the file grows, and a
  seek in a file that has grown works. Before, it ended where the file ended at the open.
  `MediaIo.followGrowth` tells a reader of your own about such an item (#1482).
- On Android, a car or a watch that reads the description of the media session shows the artist
  under the title (#1317).
- A library load that fails because the app cancelled its own request shows as failed in Android
  Auto and CarPlay, where it stayed at "Loading" for ever (#1469).
- On Android, an item that ends or is stopped during a navigation prompt no longer leaves the next
  items at a fifth of their volume (#1455).
- On Android, picture in picture opens by itself during a stall or a seek too, its transition starts
  from the picture after a turn, the parameters follow `view.player`, and a device without the
  feature gets no call (#1421).
- The subtitle layer of `KitePlayerView` on Android draws a subtitle picture whose array is longer
  than needed, and its bitmaps are ready before the draw, so the main thread no longer builds them
  (#1420).
- With the flash guard on, `KitePlayerView` on Android takes the standard range variant of a stream
  that has one, and a guard that cannot reach the pictures sends
  `PlaybackWarning.FlashGuardUnavailable` (#1402).
- A player set on a `KitePlayerView` that is on screen already knows the refresh rate and the HDR
  types of the display at its first open, and `KiteVideo` on Android follows a display that changes
  its refresh rate (#1418).
- A 360 degree view in `KitePlayerView` on Android fills the whole view in every scale mode, and a
  360 degree video that plays flat there now sends `ProjectionUnavailable` (#1399).
- `KitePlayerView` on Android applies the zoom, the pan and the forced aspect of `setVideoTransform`
  to a hardware-decoded picture too, by placing its Surface. Before, only a software picture
  followed them (#1398).
- In `KitePlayerView` with the flash guard on, a stream that changes its picture size is no longer
  stretched into the old shape, and a slow draw no longer loses a new Surface. Closing the renderer
  no longer waits without a limit (#1417).
- A software-decoded picture in `KitePlayerView` no longer starts a layout of the whole window with
  every frame, only when its shape changes (#1414).
- On Android 14 and later the reports of shown frames no longer pass through the app's main thread,
  so the frame counts and `FramePresented` keep up while that thread is busy (#1419).
- An HLS stream that climbs to a much larger variant stays on the hardware decoder on Android. The
  decoder plans its buffers for the largest variant, which `PlayerStreamInfo.largestVideoSize` now
  gives, and makes room when a keyframe is still larger (#1411).
- One damaged packet no longer ends hardware decoding for the whole file on Android and in the
  browser. The packet counts in `damagedVideoInputs` and the picture recovers (#1410).
- `HwdecPolicy.Prefer(listOf(HwdecKind.MediaCodec))` uses the direct decoder of the Android view, as
  `Auto` does. It took the route that copies each picture (#1412).
- On Android, a recording at 60.02 fps, a WebM file that states 1000 fps and a video with an odd
  width or height take the direct decoder of `KitePlayerView` instead of the route that copies each
  picture (#1407).
- On Android, H.264 and HEVC from transport streams, HLS with `.ts` segments, AVI and raw files
  decode straight to the screen in `KitePlayerView`, as the same video in MP4 does. HEVC in MP4
  files with an old or an incomplete record does too (#1506).
- On Android, VP9 video in WebM, Matroska and MP4 decodes straight to the screen in
  `KitePlayerView`, so HDR VP9 shows as HDR. Each picture was copied and drawn in software, because
  these files name no VP9 level (#1505).
- In Compose on Android, untagged PAL video, such as a DVD rip of 720x576, keeps its hardware
  decoder. It decoded in software or started late (#1422).
- On Android, PAL disc rips from HandBrake, recordings that OBS tags as sRGB and other standard
  range files with uncommon colour tags decode straight to the screen instead of being copied
  and drawn in software (#1408).
- On Android, a video that names no colours keeps the same colours on each renderer. 4K video of
  that kind showed with BT.2020 colours, so grass came out as pure green (#1401).
- On Android, `KitePlayerView` keeps its colours on phones that force a dark look on apps, so white
  subtitles and icons stay white (#1284).
- On Android, `KitePlayerView` shows software-decoded video with 8 bits for each colour channel, so
  skies and dark scenes have no bands (#1397).
- In a live HLS event that already runs, a seek back lands where it was asked for (#1453), and the
  time of day is right after joining (#1454).
- A VP9 variant with a short codec name counts as video (#1331).
- A quality step to a variant that does not open leaves the film playing. The player warns
  `VariantUnavailable` and leaves that variant out for a minute (#1459).
- A screenshot taken with its subtitles is saved with them (#1229).
- A drag along the seek bar shows its preview pictures on a slow network: one download runs to its
  end, and the newest place is asked for next (#1365).
- A station list opened with `open` keeps the headers of each entry, the names it gives and its text
  encoding, and works from a file on the disk too (#1312).
- In Swift, `play` and `setSpeed` throw a typed error (#1204).
- A slow Swift loop over the position gets the newest value and not a growing backlog (#1120).
- A Swift player that is freed stops playing, and a closed one says idle (#1095).
- A tap on Now Playing in CarPlay while a song loads no longer ends the app (#1098), and a change of
  the library's top level leaves the driver where they are (#1193).
- The iPhone lock screen no longer marks each song as live while it opens (#1319).
- On iOS and tvOS, the music of another app stays silent between two items of the queue (#1134).
- The Compose picture on the phone comes back after an external display is closed (#1435).
- A dropped set of default controls on iPhone and Apple TV gives its memory back (#1370).
- The Apple TV controls show each icon once, stay below the subtitles and keep left and right
  (#1369).
- VoiceOver finds the picture of `KitePlayerVideo` on iOS (#1368).
- The Metal renderer reports a lost surface once and not for each frame (#1434).
- An HDR picture that is opened paused on Apple gets its full brightness (#1433), and a small step
  of contrast no longer turns its dark scenes black (#1504).
- Apple renderers follow the display that shows the picture, for the pace of the frames (#1431) and
  for HDR on the Mac (#1432).
- A Mac stays awake during a film with the Metal renderer (#1429), and closing an `AppKitWindow`
  twice is safe (#1430).
- Each closed video view on Apple gives back its thread and its last picture (#1394), and closing
  the player before its view no longer ends the app (#1393).
- The Swift video views and Apple picture in picture show 10-bit software video (#1396), DVD video
  in its own shape (#1427), and fill, zoom, pan and a forced aspect (#1425), and report no tone
  mapping for a picture they show as HDR (#1428).
- On Apple devices, a song with a cover that the graphics chip cannot take no longer ends all video
  after it (#1392).
- Camera video in 4:2:2 shows its picture on a Mac and an iPhone (#1395), and so do bottom-up AVI
  files and the `vflip` filter (#1212).
- On Windows, MPEG-2, VC-1, WMV and AV1 keep decoding on the graphics chip, with a surface for each
  picture the player holds (#1219).
- On the JVM and Android, a reader or subtitle module that cannot load is said and left out, instead
  of stopping every item from opening (#1326).
- The desktop floating window takes the shape of each new video, clicks with a shaking hand, says
  "Pause" while the player opens, and closes when its view is released (#1437).
- On the desktop, a canvas that goes away in the middle of a paint, or a picture with no room in
  memory, costs one picture and not the film, and the log says why (#1436).
- A pinch on the desktop view no longer holds up play, pause and seek (#1438).
- The desktop view draws a 360 degree video with all the detail the picture has at the centre of the
  view (#1439).
- A paused picture in the desktop view stays after a resize, after the window comes back, and in the
  floating window (#1502).
- Video that the browser decodes keeps its pixel shape, and VP9 has its right colours in standard
  range and in HDR (#1405, #1503).
- HDR that the browser decodes is reported as tone mapped, and a picture larger than the texture
  limit of the GPU is drawn smaller instead of never (#1443, #1444).
- In Safari the picture in picture window follows a resume and a seek made on the page, and a stop
  and a start in a row keep the window that is still opening (#1448, #1449).
- A precise seek in a network video on the web no longer converts the pictures it skips (#1315).
- The web worker player keeps the page's own item when two items look alike, instead of a copy
  (#1321).
- On wasmJs, `KitePlayerSurface` says once in the log why it stays empty (#1383).
- A subtitle change no longer draws the picture a second time while video plays on Apple and the
  desktop (#1508).
- `videoDynamicRange` and the tone map warning follow the picture back to standard range when an HDR
  item, or an HDR part of one, ends (#1507).
- A video opened paused before its view is ready shows its first picture when the view becomes
  ready, and does not wait for play (#1501).
- The last picture leaves the screen when the player is closed or taken off its view (#1500).
- Video drawn at less than half its size, as in a list or a small window, no longer flickers in fine
  lines. Metal and Android average the texels that were skipped before, and the web canvas asks the
  browser to (#1441).
- The hidden rows and columns of a cropped picture no longer tint its edge when it is enlarged on
  Apple and Android (#1440).
- Standard range video in BT.2020, as many 4K broadcasts are, no longer looks pale on the desktop,
  on the web and in `KiteVideo` on Apple. Its colours are converted to the range of the display, as
  the Metal view already did (#1404).
- A video that starts while the app is in the background, such as the next one of a queue, no longer
  decodes a picture nobody sees, and an audio item after it is not touched (#1465).
- A podcast plays on after a phone call that began while a navigation prompt was speaking. The
  prompt's short loss of the sound hid the longer one that followed it (#1480).
- On Android, `KiteVideo` keeps the film's own pixels under `VideoScale.Fill` and zoom, where the
  picture was soft (#1403).
- `KiteVideo` holds a cover that is larger than the view at the size it is drawn, as one plain
  image. A cover of 3000x3000 pixels held about 194 MB (#1442).
- `PlayerConfig.frameEvents` gives an event for each frame in `KiteVideo`, on the web canvas and in
  the iOS views too (#1423).
- `VideoAdjustments.gamma` works in `KiteVideo` on every platform, and in `KitePlayerView` on
  Android for software pictures. Where a renderer cannot draw it, the player warns (#1424).
- One picture that fails to draw no longer takes the video off for good. The renderer stays, and
  `PlaybackWarning.FrameNotDrawn` says why (#1391).
- HLS interstitials: an empty ad list plays nothing and applies the resume offset, a live stream
  stays seekable during an ad, `seekToLiveEdge()` ends the ad, and an ad that must not be skipped
  plays at normal speed at most (#1481).
- A slow ad server no longer blocks pause, stop and seek. The list of an ad break is read ahead of
  the break, and a list that takes more than 5 seconds ends the break as failed (#1471).
- The default controls stay while a screen reader reads them, and one step of a screen reader on a
  slider is a small one everywhere (#1367, #1499).
- A finger that goes up or down over the picture scrolls the page instead of seeking, and Back on
  Android closes an open menu before the player (#1373, #1374).
- A drag of the seek bar to its end stays in the item, and the thumb waits where it was let go until
  the seek lands (#1494, #1498).
- The controls of a small player keep the play button clear of the seek bar, a mouse that moves
  brings them back, and media keys and shortcuts do what they say (#1377, #1493, #1496).
- The controls leave room only for the system bars the player really reaches into, also when they
  are built after the view is attached on Android (#1366, #1495).
- A list of videos on Android and iOS reuses the player views of its rows (#1390).
- A gapless move no longer gives the next item the quality state of the one before it, such as a
  change of a variant the caller pinned (#1467).
- `thumbnailAt` answers null for an HLS image playlist whose tile values are out of range, where it
  threw (#1310).
- A separate sound file that fails while the picture is off no longer ends the film (#1262).
- `openPlaylist` and `readPlaylist` read and parse the list on a worker thread, where a large one
  froze the screen (#1254).
- A renderer swap that times out can no longer leave the subtitles stopped for good (#1247).
- An offline player refuses SMB, NFS, SRT, RTMP, RTSP and UDP addresses too (#1215).
- A second `selectVariant` during the first one is taken in place, where it paused the stream or was
  refused (#1213).
- An HLS item plays through a custom `MediaIo` that leaves `location` null, and one that cannot open
  other addresses says so at once (#1211).
- A live 4K stream goes on with the software decoder when its hardware decoder dies (#1210).
- The waveform of a voice memo that states no length fills the whole drawing (#1208).
- An ad that fails halfway counts as played for as long as it played, so the film goes on after that
  much (#1206).
- `PlayerMemento.fromProperties` reads a queue of thousands of items at once, where the time grew
  with the square of its length (#1205).
- A pre-roll no longer plays again in the middle of a film after a reconnect or a track change
  (#1199).
- A film that opens again after an ad keeps the sound track, the subtitles and the quality it had
  (#1194).
- `captureFrame` answers for a song's cover and at the end of an item, where it waited for a picture
  that never came (#1192).
- A video whose stated frame rate is slightly off no longer drops up to a picture a second (#1187).
- A seek back in a low-latency live stream plays at the normal speed, where it ran at 1.1 times the
  speed back to the live edge (#1184).
- An MPEG-TS HLS stream with many ad breaks starts sooner, because the player reads its parts eight
  at a time (#1180).
- A signed address that expires a second time after a seek back is renewed again, where playback
  ended (#1177).
- `KitePlayerWorker` opens a live stream at `DemuxPolicy.liveStart` (#1174).
- A radio stream with several bit rates adapts to a slow link, which only streams with a picture did
  (#1173).
- One ad break is one event however often its SCTE-35 section is repeated (#1171).
- An automatic quality step down stops at the variant the link carries, where it went on to the
  lowest (#1168).
- An MPEG-TS ad without the timed metadata of its programme plays with no new open (#1167).
- `timedEvents` holds the SCTE-35 splices of the selected programme only, not of every channel of
  the transport stream (#1165).
- A gapless join shows the whole picture of a video whose sound ends first, and starts the next one
  at its first picture (#1162).
- A restored state plays the same sound and subtitle track among several of one language (#1160).
- `Thumbnails.at` answers the last picture for a position at the end of a film, where one such
  position threw and lost the others (#1158).
- A video with no sound stands still while its picture is turned off, where it raced to its end and
  moved the queue on (#1155).
- `KitePlayerWorker` no longer waits 4 ms for each packet it reads from the network, so exact seeks
  and fast playback keep up (#1153).
- Stop, close, pause and a newer seek are answered at once while a slow seek runs, where they waited
  up to 12 seconds (#1152).
- A recording starts at a keyframe of the video that plays, so one of a second video stream or of
  the sound alone is no longer empty (#1150).
- A cue sheet that names one file for each track opens all of its tracks (#1149).
- A hardware video decoder that hangs is replaced after `BufferPolicy.decoderTimeout`, five seconds
  by default, where the picture stood still for ever (#1147).
- A seek in an HLS stream no longer waits for a segment request the server does not answer (#1145).
- When a read fails for good, what is already in memory plays before the item fails (#1144).
- An ad with a relative address is looked for beside the media playlist that names it, not beside
  the master playlist (#1141).
- A file with a missing piece plays up to it and goes on after it, with the warning `SourceDamaged`,
  where playback ended up to 30 seconds before it (#1137).
- An item with a `startPosition` shows that place first, not a picture from up to ten seconds before
  it (#1133).
- `captureFrame` on a paused player returns the picture on screen and leaves it there, where it
  returned the next one (#1132).
- An exact seek over a slow link goes on while it still reads or decodes, where it was refused after
  ten seconds with the player already moved (#1128).
- An exact seek into a picture that stays for many seconds shows that picture and not the one after
  it (#1126).
- A seek while the network is away waits for it, with `NetworkConfig.recovery`, where it ended
  playback for many kinds of file (#1121).
- A reconnect, a new address or a decoder failure during an ad opens the ad again, not the film in
  its place (#1116).
- A film whose ad resumes at or after the end of the film ends, where it played again from its start
  or stood still (#1114).
- The position of a live stream goes on after an ad of its playlist, and the ads after the first one
  play (#1111).
- A preferred language no longer picks a commentary over the film's own sound, and `TrackInfo` has
  `isCommentary`, `isHearingImpaired` and `isVisualImpaired` for a track menu (#1109).
- A gapless queue goes on past an item whose sound track holds nothing, where it stood still for
  ever (#1107).
- A new title or an automatic quality step no longer makes the position of a live stream jump
  (#1102).
- An exact seek that decodes for longer than half a second no longer shows a picture from before its
  target (#1101).
- A seek in a song with a cover picture lands at once. The player waited ten seconds for a picture
  that comes only at the start of the file (#1091).
- A recording of an item with a data stream, such as a camera's timecode, keeps the picture and the
  sound instead of ending at its first packet (#1086).
- The guides list the formats that play on the web as the web module of this release has them
  (#1166). They said that image subtitles, the captions inside the picture, Ogg, WAV, AVI, AC-3 and
  AV1 do not work there, and they do. `docs/capabilities.md` has a table that the browser tests keep
  right.
- The diagnostics text marks the second subtitle track as selected too, and its heading `kd
  artifacts` is now `filters` (#1275).
- The names of warnings, errors and renderers in logs stay readable in a minified Android app
  (#1127). `kiteplayer-core` now ships an R8 rule, so `PlaybackWarning.fields["warning"]` is
  `FrameDropping` in a release build too, and an app needs no rule of its own. The Android archives now
  hold this rule and the ones of the other modules where the Android build looks for them (#1927).
- The warning for a VobSub `.idx` file that does not load names what is missing: its `.sub` file
  beside it on a local path (#1269). It blamed the build.
- On Android, the address of a bundled resource fails with an error that names the missing manifest
  provider, when the app has neither a provider nor a call of `KitePlayer.install(context)` (#1224).
  It failed as a missing file. A wait for the network writes one log line in that case.
- The message of `PlaybackWarning.FrameDropping` says that it counts since the last statistics,
  which is two seconds with `PlaybackProfile.Battery` (#1290). It always said one second.
- The desktop JVM artifact of `kiteplayer-libass` carries libass for Intel Macs too (#1172). Styled ASS
  subtitles used the simple Kotlin reader there. Nobody has run it on an Intel Mac yet.
- The framework of the Swift package carries `NOTICE` and the license texts of FFmpeg, LAME, FriBidi
  and the other libraries that it holds (#1136).
- The framework of the Swift package carries the KDoc, so Xcode shows help for each call (#1209).
  The Swift guide names the slices of the framework and the settings that an Intel build needs.
- The README names LAME among the LGPL libraries that an app ships, and `LICENSE` is the full Apache
  2.0 text (#1198). `kiteplayer-core` and the Android artifact of `kiteplayer` carry the license
  text for the data that they take from others.
- The README marks each part that no release holds yet, and the install lines name only artifacts
  that Maven Central has (#1088).
- The offline downloads guide and the segment store guide build their player with `KitePlayer { }`.
  They called `KitePlayer.create`, which throws without backends (#1138).
- The samples of the README, the KDoc and the Java sample catch a failed open. Without that, an
  exception that left the `LaunchedEffect` ended the app. The new page `docs/errors.md` lists each
  error, what to show for it and whether a new try can help (#1097).
- A subtitle, playlist or thumbnail file loads from every address a film plays from (#1250): a
  `file:` address, a Compose resource, `smb:` and `nfs:`, and a scheme that
  `NetworkConfig.ioResolver` serves. Only `http` and `https` went to a resolver before, and every
  other address was read as a path.
- A local file whose name holds `#` or `?` keeps its whole name in `MediaItem.label`, in a stored
  `PlayerMemento`, in the hints of a subtitle name and in a playlist inside a playlist (#1110). The
  cut meant for the query of a web address applied to paths too.
- Six small faults in the state of the player (#1248). `playRequested` stays true while the item
  after a removed one opens, and shows a `play()` made during an open. An external clock that
  answers below zero, before its start, is not followed and causes no seeks. A slow drag with
  `KeyframeChoice.InSeekDirection` no longer jumps back and forth. A backward step at the start of a
  part of an ordered edition shows the last picture of the part before. A subtitle track chosen
  while an added file loads stays chosen after a rebuild. `setAbLoop`, `setSleepTimer` and `restore`
  refuse infinite times.
- `PlayerMemento` keeps the 3D mode, and the text form keeps the external subtitles and the
  thumbnails of each item (#1217). `encodeToString` writes format 14; a text of an earlier format
  still reads. The KDoc names the settings of a player that a memento leaves behind.
- In Safari on an iPhone, a page has sound while the phone is on silent, as a page with a video
  element has. `WebAudioSession.managed = false` leaves the audio session to the page (#1096).
- In Safari on an iPhone, playback goes on after a call or a visit to another app, at the latest
  with the next tap (#1214).
- In the browser, a seek, a start and an end no longer report a false audio underrun (#1207).
- Decoded sound turns into samples with less work: the format is looked up once for each buffer, and
  one buffer is used again. Waveforms and loudness measurements also read 64-bit integer sound
  (#1313).
- On a Linux desktop, 5.0, 5.1 and 7.1 sound plays from the right speakers. The dialogue came from
  the rear left one (#1083).
- A DSD file or a file above 192 kHz opens on Android 15 and older, and on a desktop device without
  that rate. It plays at the nearest rate the output takes (#1117).
- Android plays 3.0, 4.0, 5.0, 6.1 and 7.0 sound in all its channels on an output that has them. It
  was turned into stereo (#1140).
- Android bit-perfect output picks the USB device that music plays on, and starts when a DAC is
  plugged in during playback (#1200).
- Android passthrough: closing the player while the output opens no longer leaves the output taken,
  and reading the audio delay during a close is safe (#1195).
- An item on an output with more than two seconds of delay, such as AirPlay, no longer ends with a
  false `AudioDrainIncomplete` warning, and `AudioPlayback.drain` no longer throws there (#1228).
- An error of the sound decoder no longer ends the film. The sound skips a moment, and when the
  decoder fails again at once, the picture goes on without it (#1139).
- Passthrough plays E-AC-3 as Blu-ray discs store it, and a track in a form that cannot pass
  through, such as 14-bit DTS, is decoded with one warning. Both played silence (#1178).
- With passthrough on, the film goes on with decoded sound when the receiver refuses the compressed
  sound or is turned off, and passes through again when it is back (#1148).
- Android passthrough starts soon after an open or a seek, the picture waits for the first sound,
  and the end of an item is no longer cut (#1156).
- A short loop takes a change of the audio output, for example to headphones, at its next turn. It
  kept the old channels for as long as it ran (#1103).
- The sound comes back after iOS resets its media services, and after a USB DAC is unplugged in
  bit-perfect mode. The player used to keep the dead output (#1099).
- Android passthrough: a pause no longer cuts a compressed unit in two, so the receiver goes on
  without a break after the resume (#1163).
- Passthrough wakes the player far less often, a short gap in the reading counts as one underrun
  instead of hundreds, and TrueHD reaches the receiver in whole groups (#1188).
- The position cannot fall back to its value before a seek for a moment while the audio device
  writes its clock (#1282).
- Passthrough: the DTS core of a 7.1 or 96 kHz DTS-HD track is offered in a form that a DTS receiver
  takes, and the sound of a DTS-HD track above 48 kHz keeps time with the picture (#1169).
- ReplayGain works for Matroska files that carry the tags of the Matroska standard,
  `REPLAYGAIN_GAIN` and `REPLAYGAIN_PEAK` (#1285).
- `AudioPlayback`: when the device refuses to start, the position stays where it stood, a dialogue
  level that is no number is refused, and every suspend function declares its exceptions, so a Swift
  caller can catch them (#1288).
- The night mode no longer distorts the start of a loud sound. It is turned down before it is heard
  (#1249).
- The loudness measurement takes sound with more than eight channels, such as 7.1.4, and finds the
  true peak with less work (#1270).
- `AudioConfig.binauralDownmix` now works for every layout of three channels or more, among them
  5.0, 3.0, 7.1.4 and what AC-3 calls quad. They got the plain downmix before (#1253).
- High-rate files, such as 352.8 kHz from a DSD file, no longer get false tones when they are
  converted to the rate of the output. The highest audible tones stay (#1129).
- A change of the equalizer, the balance, the dialogue level or ReplayGain during playback no longer
  clicks. The sound moves to the new setting over ten milliseconds (#1122).
- The lowest equalizer bands are exact at high sample rates, for example for a DSD file, where they
  were off and added noise (#1234).
- A 3.0 file on a 2.1 output, and other pairs with the same number of channels but other speakers,
  no longer loses the channels whose speaker the output does not have. They play from the nearest
  ones (#1092).
- One sample that is no number, from a damaged file or an app's own resampler, no longer silences
  the sound until the next seek. It plays as one sample of silence, and the loudness measurement
  passes over it (#1243).
- The external subtitle files of an item no longer hold the film back. The start waits only for a
  file with `selectImmediately` and for one in a preferred language, and those load side by side.
  Every other file is listed at once by its name and read while the film plays, so a subtitle server
  that never answers costs nothing. `addExternalSubtitle(source, select = false)` adds a file
  without showing it (#1386).
- An external subtitle file of pictures can be up to 128 MB, so the `.sup` file of a whole film
  loads, and its pictures take far less memory: they are kept packed, and only the ones on the
  screen are unpacked. Text files keep their limit of 16 MB (#1094).
- On native Windows, a recording and a local subtitle file work in a folder whose name has a letter
  outside ASCII, such as é (#1307).
- The subtitle menus of the two built-in control sets know the second subtitle track. They mark it,
  they switch it off when it is picked again, and Off ends both. A pick of that track did nothing
  before (#1385).
- The warning about a missing libass gives the real reason, such as the error of the operating
  system's loader or a system that this build has no library for, in place of one sentence that fits
  every case (#1186).
- On the desktop, libass loads in a second class loader of the same process, as with two plugins of
  one host, and for a Windows user whose name has letters outside the system's code page. When the
  path of the temporary folder is what stops it, the error says so and names the two settings that
  move it (#1176).
- On a web page, an ASS track with no font anywhere is drawn by the built-in styling, with a warning
  that says why. A browser gives libass no font, so such a track showed no subtitles at all, and
  nothing said so (#1363).
- On Apple platforms every caption style of the accessibility settings shows. The box of "Classic",
  the outline and the size of "Outline Text" and the window of "Transparent Background" were
  dropped, because the system says that they give way to the author. They now show wherever the
  subtitle names no colour, edge or box of its own, which SubRip never does (#1216).
- The caption settings of the system, followed with `followSystemCaptionStyle`, stay on the screen
  when an app restores a saved player, and are no longer saved as the app's own style. The app's own
  subtitle style and size come back when the handle closes (#1303).
- On a web page, a wrapped Arabic or Hebrew subtitle with styled or Latin words in it shows its
  words in the right order. A Latin title, a number or an italic word stood in the wrong place, and
  a second line that starts with a Latin word ran the wrong way (#1381).
- A subtitle looks the same on Android, Apple, the desktop and the web. Apple draws struck text with
  a line through it, a translucent box has one shade behind two lines, a placed line that must not
  wrap can reach the edges of the output, and the outline of a placed letter is no longer cut at the
  sides (#1354).
- The lines of a subtitle with two or more lines are centred on Apple platforms, or stand on the
  side that the subtitle names. The shorter line started at the left edge of the longer one (#1353).
- White subtitles stay white on Apple platforms. The black outline was drawn over the letters and
  covered half of its width inside them, which left small text dark (#1352).
- Text at the top of the picture no longer covers other text there. Two subtitles that show at the
  same time, such as a sign and a line of dialogue, move apart, as they already did at the bottom.
  Text that its author placed at a point stays there (#1489).
- A WebVTT cue stands where its settings say. A `line:` number counts rows of text from the top, or
  from the bottom when it is negative, where every such cue went to the bottom of the picture
  before. `position:`, `size:` and `align:start` place the cue and its box as the standard says,
  right-to-left text included (#1488).
- Subtitle text has a sensible size in an output that is taller than it is wide, such as a phone
  held upright. It is sized as in a 16:9 picture of the same width, and it was two to four times too
  large (#1490).
- Blu-ray, DVD and broadcast picture subtitles keep their shape and their place on the video. They
  were stretched over the whole output, so a 16:9 film on a phone held upright, or a wide film in a
  16:9 window, drew them tall and thin or in the wrong place. A custom `SubtitleRasterizer` can read
  where the video lies through the new `PictureArea` parameter of `rasterize` (#1491).
- A skip back inside a subtitle line keeps the line on screen in a Matroska file, and so do a
  screenshot while paused and a step one frame back (#1387).
- The text of a QuickTime movie, and of an MP4 whose default style is all zero, is white, where it
  was an outline with no fill (#1389).
- A subtitle language preference picks the full track before one with only the forced lines (#1380).
- A broadcast without captions lists no empty `CC1` track (#1348).
- Norwegian matches Norwegian: a `nb-NO` or `nn-NO` preference finds tracks tagged `nor`, and `fil`
  finds `tgl` (#1347).
- A screenshot with subtitles carries the lines of a styled ASS track as they look on the screen,
  where it drew them in a plain style (#1349).
- A new subtitle style reaches the second track at once when it shows beside a styled ASS track,
  also while paused (#1346).
- An ASS track without its header, which some tools drop from a Matroska file, shows its lines with
  libass's default style, where it showed nothing (#1345).
- ASS text over an anamorphic video, such as a DVD, has its right width, where it was about 30
  percent too narrow (#1344).
- Typeset ASS subtitles keep their shape and their place on the picture when the video fills the
  screen, where they were squashed or stretched (#1343).
- One property that the player cannot show, such as `text-shadow`, no longer turns off a whole
  WebVTT `::cue` rule, and all CSS colour names are read (#1487).
- CEA-708 captions clear old text after a lost packet, keep a caption's colours when its window is
  defined again, and show Korean characters (#1357).
- A MicroDVD file whose first line names its frame rate in another form, such as `{1}{1}23.976 fps`
  or `{0}{0}25`, plays at that rate and not at the film's (#1384).
- Hiding the notes of hearing-impaired subtitles also hides a note over two lines and a name after
  `>>`, and no longer cuts the hour from a time such as `7:30` in a line of capitals (#1379).
- A SubViewer 1 file shows its subtitles, which the player took for lyrics with no words, and a
  lyrics line keeps its translation below it and not above (#1360).
- A WebVTT cue whose first line is a space shows its text, a `STYLE` block goes on past such a line,
  and a file whose line ends are `\r\r\n` keeps its cues (#1486).
- CEA-708 captions stay inside the safe title area and off the edges of the picture, and stand where
  their broadcaster put them on a 4:3 channel, whose grid is 160 columns wide and not 210 (#1355).
- The built-in ASS styling follows libass in seven more points: the outline colour of old SSA files,
  style names with a star, lines with an unknown style, tags without a value, font weights and
  relative sizes, escaped braces, and `BorderStyle: 3`, which draws an opaque box (#1364).
- Serbian and Montenegrin teletext subtitles show č, ć, đ, š and ž, and Cyrillic pages show
  Cyrillic, when the broadcaster names no character region (#1361).
- SubRip files show as they do in FFmpeg where their markup or their shape is unusual: `<br>` breaks
  the line, MicroDVD tags such as `{Y:i}` are dropped, a closing tag closes its own tag, `<font>`
  takes a size, a face and every HTML colour name, a line of digits after an empty line stays, and
  line ends of `\r\r\n` count once (#1362).
- TTML text that its author hides with `visibility` or `display` is not shown, a region whose
  lengths start with a full stop such as `.5c` is placed, and an ideographic space (U+3000) or a
  no-break space at the ends of a TTML, WebVTT or SubRip line is kept (#1359).
- TTML files that count time in frames, as Final Cut Pro and Compressor write them
  (`ttp:timeBase="smpte"`), no longer drift 3.6 seconds an hour at 23.976 frames a second. Dropped
  frames and a frame rate multiplier written with a colon are read too (#1358).
- An ad break of a live HLS stream that two `EXT-X-DATERANGE` tags describe keeps what each one
  says. The second tag, which gives the real length and the end, was lost or replaced the first
  (#1201).
- A pause or a slow network leaves no hole in a low-latency HLS stream. A segment that the player
  knew by its first parts, and that the server then listed whole, now plays to its end (#1196).
- A low-latency HLS stream goes on reading its parts early after its server refused one that it had
  announced. Every later early request failed after that, so the picture could stop at each new part
  (#1089).
- A DASH or Smooth Streaming manifest that a busy server refuses is asked for again, and a refusal
  says the server's status. When the manifest of a live stream stays away, the player warns once for
  each outage (#1329).
- `KtorMediaIoResolver` says that it is closed when it is used after `close`, and a client that it
  makes while another thread closes it is closed too (#1336).
- A server that answers 429 or 408 is asked again, like one that answers 503, and the reader waits
  as long as `Retry-After` says. When the server asks for more time than the reader has left, the
  read fails at once and its message says so (#1170).
- A playlist, a manifest or a file that a server sends compressed is read whole. The reader took the
  compressed size for the size of the file and stopped in the middle. It now asks for plain bytes,
  and reads a compressed copy from its start when that is all the server has (#1104).
- A DASH manifest whose picture and sound are whole files with only a `BaseURL` plays. The files
  play by the index they hold. A track also states its channel count when the first element of
  several uses a scheme that the player does not know (#1327).
- A DASH film with a second picture, such as sign language or another camera, no longer takes that
  picture as one of its qualities. A ladder that a packager split over several sets stays whole
  (#1164).
- A DASH event in a segment is placed correctly when its `emsg` box counts in another timescale than
  the track (#1302).
- A live DASH stream that suggests a delay shorter than two segments no longer stops to buffer at
  every segment (#1298).
- A live DASH stream whose manifest names no `timeShiftBufferDepth` can be rewound to its start, for
  a day at most. It could be rewound for two minutes (#1189).
- The window of a live DASH stream no longer moves when the system sets the device's clock, and a
  `direct` time in the manifest no longer sets the stream back every five minutes (#1179).
- A DASH film whose every picture is encrypted is refused with `PlaybackError.DrmUnsupported`, also
  when its sound is clear. It played as sound over a black picture, with no error and no warning
  (#1157).
- A DASH Period that starts in the middle of a media file plays that part of the file. A film in one
  file that is split by an ad started again after the ad, for MP4 and for WebM, and a segment
  timeline could show pictures from before the Period (#1084).
- A live DASH stream that numbers its segments by a length that is no whole number of microseconds,
  such as 94 AAC frames, no longer asks for segments that do not exist yet. The count was a hundred
  segments too high for a stream that counts from 1970, and the channel did not play (#1135).
- Pipe, Thin Ice, Night Drive and Fracture stay within three flashes a second in every palette, on a
  phone, and while the palette changes. Before, they reached four to seven (#1105).
- A held chord, or notes that start and stop several times a second, no longer make a visualiser
  drawing flash more than three times a second. Ocean Mist, Pipe, Fracture, Alchemy 1, Lines and
  Night Drive limit their own fast changes, and the light that the flash guard takes away comes back
  slowly (#1456).
- Thin Ice and Odyssey keep their warm colours out of saturated red, as the other drawings already
  did, and all drawings now use one limit. A warm palette can look one step different in Silk,
  Fracture, Glitch and Night Drive (#1314).
- `VizDirector.startWith` ends a change that is running, so the drawing it puts on screen stays
  (#1316).
- A film no longer has its whole sound decoded and analysed for a visualiser that is not on screen
  (#1124).
- The visualiser's settings show only the finishing and detail controls that the drawing on screen
  uses, and they have a switch for reduced motion (#1181).
- Every button, switch, option and colour in the visualiser's settings is at least 48 dp large for a
  finger (#1322).
- A phone that turns keeps the drawing, the palette and the settings that the viewer chose for the
  visualiser (#1460).
- A second change of the visualiser's background inside a running one no longer jumps, the loudness
  of a five-channel song counts its back pair as a six-channel one does, and the frame-time bar
  shows one frame of the real display (#1251).
- A second view of one visualiser state shows the picture of the first, scaled to cover it. It drew
  a picture of its own, with other colours and shapes (#1203).
- The visualiser goes on with the same picture when its finishing pass is switched, when the picture
  is hidden for a moment, and when another view takes over. It started the drawing again each time
  (#1470).
- The visualiser follows a song to its last sample before a gapless join, a repeat, an A-B loop or a
  crossfade, and through a small hole in the timestamps. It went blank for at least 200 milliseconds
  before each of them (#1113).
- Every drawing of the visualiser starts over at a seek, a new song or another audio track. Nine of
  them kept rows, ink or a closed shape of the old sound for up to half a minute (#1119).
- The visualiser's director keeps `calmChanges` as the application set it, and a drop or a breakdown
  changes to a drawing only in a way that the drawing offers (#1478).
- The visualiser looks the same at every frame rate: Iris and Fracture settle at one speed, a
  lightning arc of Alchemy 1 and the hold of a drop last the same time, and `framesPerSecond`
  refuses 1 to 9, under which a drawing fell behind the music (#1230).
- A drawing of your own with the tear of a drop no longer freezes when the drop lands (#1461).
- Alchemy 1 draws both halves of its two-line forms sharp, and no longer stops the picture after
  many changes of form (#1245).
- Ocean Mist no longer mirrors its whole sea in one frame when its form changes (#1468).
- Fracture never lights its corridor in saturated red (#1457).
- The key of the music turns every drawing's colours once, slowly and by the same amount. Some
  drawings added a turn of their own, or turned at once (#1474).
- A change of palette fades in every drawing of the visualiser, also to and from the drawing's own
  look (#1463).
- The visualiser's colours no longer jump each time a walk along a palette comes round (#1223).
- `VizPalette.fromImage` reads a cover in about a hundred calls instead of thousands, and copies a
  hardware bitmap once (#1462).
- On a tall phone screen, the ink of Alchemy 1 and Twin Bloom shows where it was drawn (#1464).
- Contour's outlines follow its paper shapes where two hills meet at a corner (#1240).
- Magenta, red and cyan no longer come out as near black in the visualiser's vivid colours (#1466).
- With reduced motion, the visualiser no longer stays dim after a seek or a short silence. Its light
  comes back as a slow ramp (#1452).
- A still picture is shown for five seconds of playing, so a pause no longer uses its time up. A PNG
  or JPEG file is shown that long too, where it was gone after 0.04 s, and the sound of a song with
  a cover can no longer be turned off, as in a song without one (#1227).
- `selectProgram(null)` cancels a programme change that still waits (#1242). The last call wins now,
  as for a variant and an edition.
- A marker or a timed event at the start of an item fires after a gapless move and on each turn of a
  repeat (#1238).
- The sound comes back to its full level when a seek back, the next item or an ad leaves the fade of
  a sleep timer (#1237). A timer at a position also stands still during an ad.
- `Progress.bufferedAhead` leaves out a stream that has ended (#1233). It read zero for a song with
  a cover picture, and for a film whose picture or sound ends first.
- Skipping an ad while paused leaves the next ad paused, and a stop while an ad opens ends the break
  once, as stopped (#1232). It reported each ad of the break as failed and opened the film before it
  stopped.
- A closed player lets go of the cover picture and the timed events, and its last snapshot keeps the
  balance, the equaliser, the sleep timer and every other setting (#1225). Nine of them read as
  their defaults.
- Choosing a subtitle track that the player cannot decode leaves the subtitle file of the app
  showing (#1220). Its lines used to go although the choice was refused.
- A log sink of the app that throws no longer ends playback or fails an open (#1218). The one line
  it was given is lost.
- On Android the clock no longer runs ahead of the sound after a resume or a seek, until the
  device gives a timestamp (#821). Until then the sink dates each block from the play head, which
  leaves out the delay after the mixer. It now adds the delay it measured at the last timestamp
  before the pause. A new track starts from the delay last measured on the same output device in
  this process. A change of output device drops the kept delay.
- A live HLS stream whose subtitle or audio playlist never marks a discontinuity of the variant now
  ends with `NotMedia` at the part before it, where it waited in Buffering for ever (#1022). A
  playlist that lists a segment that starts at or after the discontinuity, by its program date,
  never marks it. Otherwise, a playlist that is short of the variant by more than three of the
  longest segments never marks it. A playlist that is only one reload behind is still waited for.
- A live HLS stream with a correct subtitle or audio playlist plays on into its first advertisement
  in another codec, where it waited in Buffering for ever (#1022). FFmpeg reloads such a playlist
  only as it reads it, and it does not read past the variant that waits at the advertisement. At
  each reload of the variant, the player now reads again each playlist that does not list the
  variant's last discontinuity yet.
- A seek during a slow network read lands, where it was refused after 2 seconds because the demux
  lane did not park (#713). When the read is still waiting 200 milliseconds into the seek, the
  engine cuts it short with `cancelRead()`, and the seek moves the reads. This works only on a
  source that `recoversFromCancel`, such as a seekable MP4, Matroska or MPEG-TS input on
  KiteFFmpeg. Any other source keeps the old wait. When another lane refuses the seek after the
  cut, the reads go back to where they were, so playback goes on without a jump.
- Video in a deep or uncommon YUV layout shows its picture (#740). The FFmpeg decoder converts a
  software frame to the nearest YUV layout the engine models with the same chroma. 4:2:0 and 4:2:2
  deeper than 8 bits go to their 10-bit layouts, such as `yuv420p12le` to `yuv420p10le`. 4:4:4 and
  4:4:0 go to `yuv444p`, which keeps 8 bits, because the engine models no deep 4:4:4. RGB layouts
  that the engine does not model, such as `bgr24` and `gbrp10le`, go to RGBA. The graph declares
  each frame's own matrix and range, so the colour does not shift. A conversion that drops bits
  warns `ColorApproximated` once. The step runs on the JVM, Android and native targets. The web
  builds no filter graph and its painter converts every layout itself, so the web decoder converts
  nothing, the palette and grey step included.
- A TTML subtitle of DASH or HLS shows in the place its region names, such as the top of the
  picture (#705). The player writes the region as WebVTT `line`, `position`, `size` and `align`
  settings when it serves the TTML as WebVTT. Paragraphs of one region that start and end together
  become one cue. A `wvtt` cue of DASH, and the region's background and clipping, are not placed
  yet.
- A live stream whose sender cannot pause, such as UDP, RTP or raw TCP, no longer loses a picture
  and a buffer of sound at each play after a pause (#800). Play now parks only the reading lane to
  check whether the sender took the pause, and the decode lanes keep running when it did not. A
  sender that refused a pause once is not asked again in that session.
- In a web worker, a byte range segment of an HLS stream is read from its own range (#546). Each
  segment of a large single-file stream asked for the first MiB of the file and then for its range,
  so every segment cost a request it did not need. The first request now starts at the range, with
  the usual first window.
- A song whose only picture is cover art plays on after `setVideoEnabled(false)` and
  `setVideoEnabled(true)` (#1024). The switch sought to bring the picture back, which cover art
  never answers, and the song stayed in Buffering. Cover art now counts as no picture there, so
  the switch neither seeks nor drops a preloaded next item.
- A WebVTT cue read through FFmpeg, from Matroska, an HLS stream or the DASH reader, keeps its
  `align`, `position`, `line` and `size` settings (#890). FFmpeg keeps them as packet side data,
  which the decoder now reads, so the cue sits where the same cue in a `.vtt` file sits. The new
  `WebVttTrackParser.parseCue` takes the settings and the cue identifier beside the body.
- The first player open no longer replaces an FFmpeg log sink that the app set with
  `FFmpeg.setLogSink` (#670). The player now adds its own KiteFFmpeg log listener, so the app's sink
  keeps its level and its lines, and the player's `ffmpeg` tag in `KiteLog` stays when the app sets
  a sink later.
- `KiteVideo` on iOS and macOS writes each frame's RGBA bytes into the array of the frame before
  (#1002). It made a new array for every frame, 8.3 MB at 1080p, through the Metal reader and
  through the CPU converter alike. Skia still copies the bytes into a new raster for each frame.
- The Metal renderer on iOS converts a standard range BT.2020 picture to BT.709 in its shader
  (#732). The iOS layer is untagged, so the system showed the picture as sRGB and it looked
  oversaturated. The conversion is checked on a Mac, and the look on an iPhone is not checked yet.
- `VideoScale.Fill` crops the picture to fill the window in the macOS AppKit renderer (#768). It
  letterboxed the picture as `Fit` does.
- The sample buffer renderer takes its pixel buffers from a pool for each format and size, and it
  copies each chroma row in one call (#842). It made a new pixel buffer for every software frame and
  wrote the chroma byte by byte.
- `KitePlayerView` on Android keeps the buffer behind its video Surface at the picture's size
  (#1001). A switch from `VideoScale.Fit` to `VideoScale.Fill` resized that buffer, and the last
  picture showed small in the top left corner, with black around it, until the next frame came.
  A new scale mode or view size now only moves and scales the Surface.
- An fMP4 HLS playlist with an `EXT-X-MAP` for each part plays every part in place (#621). This is
  how an inserted advertisement looks: a discontinuity, then the advertisement's own map and
  segments. The player writes each segment under a later map for the first map, and moves each
  part's times to where the part before it ends. A stream with such a playlist still changes
  variant in place. Before, a live reload that gained a second map was served only up to that map,
  and a finished playlist with two maps reached FFmpeg as it was, where the advertisement did not
  play. A map in another codec than the first starts a stream run (see above).
- A finished fMP4 HLS stream with a part in another codec than its first part ends where that
  part starts (#1016). The player served it as a live stream there, so it could not seek, and
  FFmpeg kept reading a playlist that never changed. It now plays up to that part and can seek.
  The part plays as a stream run of its own (#621).
- Paletted and grey video shows its picture (#740). The FFmpeg decoder converts a software frame
  in a palette, grey, grey with alpha or 1-bit layout to RGBA before a renderer sees it, on every
  target but the web. Before, these frames reached the engine as `Opaque`, and no renderer
  outside the web drew them. Grey deeper than 8 bits warns `ColorApproximated` once, because RGBA
  keeps 8 bits a channel.
- An HLS stream in MPEG-TS whose picture changes codec at a discontinuity, on the same PID, plays
  on as a new stream run (#1020). FFmpeg kept the first codec of the PID and fed the new packets
  to the old decoder, so the picture froze. The plan of the stream runs reads the program map at
  the start of each part, and again at each live reload.
- A song with embedded cover art keeps playing across trips away from the app under
  `BackgroundPolicy.ContinueAudio` (#1023). The cover counted as a picture, so the policy switched
  video off and on at each trip, and on Android that stopped the song at each return.
- A seek that aborts at the park step no longer loses one shown picture and the packet that the
  decoder refused (#1009). The video lane keeps both while the seek runs and places them again when
  the seek aborts. A frame that the lane kept no longer outlives its decoder when the picture is
  turned off or switched right after such a seek.
- CJK subtitles in a font that the script does not have draw again on Android builds that install
  the 32 MB variable Noto CJK collection, as some Android 15 builds do (#1035). The system font scan
  skipped that file, because it alone is over the 24 MB budget. The one East Asian face now counts
  as at most 20 MB against `KiteLibass.systemFontBudgetBytes`, so on such a device the typesetter
  holds about 11 MB more than the budget.

## [0.4.0] - 2026-11-21

### Added

- More platform variants, so each module now builds for every platform its dependencies support.
  `docs/capabilities.md` lists what plays on each one.
  - `kiteplayer-output`, `kiteplayer-view`, `kiteplayer-adaptive` and `kiteplayer-network` build for
    all 21 platforms of `kiteplayer-core` (#981, #982).
  - `kiteplayer-ffmpeg` and `kiteplayer-view-bindings` add `js`, `iosX64`, `androidNativeArm32`,
    `androidNativeArm64` and `androidNativeX64`. `kiteplayer-libass` and `kiteplayer` add the
    three Android Native platforms (#983).
  - `kiteplayer-compose`, `kiteplayer-compose-ui`, `kiteplayer-compose-video` and
    `kiteplayer-compose-interop` add `js` and native `macosArm64` (#980).
  - `kiteplayer-audioviz` adds `js`, `wasmJs` and native `macosArm64` (#775).
  - Not yet: KiteFFmpeg 0.6.0 publishes no tvOS, watchOS or `androidNativeX86` build, so the FFmpeg
    modules skip them. Compose Multiplatform has no `iosX64`, tvOS, watchOS, Linux, Windows or
    Android Native build. The libass chain release has no `iosX64` archive yet.
- `PlaybackWarning.RenderQualityUnavailable` and `VideoRenderer.appliesRenderQuality` (#769). A
  render quality set with `setRenderQuality` was stored, published and silently dropped by every
  renderer with no shader: the default Android view, the desktop canvas view, the web canvas, the
  macOS and iOS Core Graphics renderers and Apple's sample buffer layer. The player now warns once
  for such a renderer while a quality other than the neutral one is set. A renderer answers true by
  default, and the six named answer false. The web worker's protocol is now 3, so a page and a
  worker file of different releases refuse each other at the start.
- The desktop's native video view draws a view into a 360 degree video (#587), so a desktop app no
  longer has to switch `KitePlayerVideo` to `KiteRenderPath.ComposeCanvas` to look around in one.
  `AwtCanvasVideoRenderer` has no shader, so it remaps each picture on the processor through a map
  of the view built at each turn, with a bilinear blend, at the picture's own detail when that is
  less than the canvas's; `docs/spherical-video.md` has what it costs. A turn while paused redraws
  at once, and flat video draws exactly as before.
- The CEA-708 caption services inside broadcast video, read in Kotlin on every platform (#678).
  Each service that carries data is a subtitle track of its own, Service 1, Service 2 and so on,
  beside CC1, so a second language that a broadcast sends only in 708 shows. Each visible window is
  a cue at its anchor, with its pen's colours, background, italics, underline, size and edge. The
  FFmpeg backend lists the new `Cea708DecoderFactory` from `kiteplayer-subtitles`, and a custom
  backend can list it too; its tracks have the codec `CEA708_CAPTIONS_CODEC`. Pictures whose bytes
  carry CEA-708 and no CEA-608 no longer make a CC1 that never shows anything.
- `systemSubtitleStyle`, `systemSubtitleScale` and `KitePlayer.followSystemCaptionStyle` read the
  caption look the viewer set for every app, under Accessibility on Android and Apple (#679): the
  text, background and window colours, the edge, the typeface on Android and the text size. The
  follow handle applies them through `setSubtitleStyle` and `setSubtitleScale` and again at every
  change, from `CaptioningManager` on Android and MediaAccessibility on iOS and macOS, until it is
  closed. Nothing is followed unless the app asks, so `SubtitleConfig` is unchanged.
- A signed build provenance attestation for every file a release run of `publish.yml` hands out
  (#684): each jar, klib, AAR, POM and module metadata file on Maven Central, the web zips and the
  bill of materials on the release page. It names the workflow file, the commit and the run, so
  `gh attestation verify <file> --repo yuroyami/KitePlayer --signer-workflow
  yuroyami/KitePlayer/.github/workflows/publish.yml` checks who built a file as well as what it
  holds. Signatures are not attested, as each is made again for Central. The checksums and the bill
  of materials stay. A version published from the maintainer's machine carries no attestation, and
  0.3.0 and earlier carry none.
- `PlaybackWarning.PictureControlsUnavailable` and `VideoRenderer.appliesAdjustments` (#610). The
  picture controls of `setVideoAdjustments` were stored, published and silently dropped on the
  desktop canvas view, the web canvas and Apple's picture in picture layer. The player now warns
  once for such a renderer while controls other than the neutral ones are set. A renderer answers
  true by default; the three named answer false. Android's direct MediaCodec path does not
  answer yet.
- `PlaybackError.DrmUnsupported(uri, system)` refuses media protected by digital rights management
  before any of it decodes (#624). An HLS stream that names a Widevine, PlayReady or FairPlay key,
  in a master's `EXT-X-SESSION-KEY` or a media playlist's `EXT-X-KEY`, or uses `SAMPLE-AES-CTR`,
  used to play as noise or end with `SourceUnavailable`, because FFmpeg took the first bytes of a
  PSSH box as an AES key and read `SAMPLE-AES-CTR` as no encryption. A DASH manifest whose every
  picture and sound set is encrypted now fails with the same error in place of
  `DashUnsupportedException`, so code that caught that exception for encryption must catch
  `PlaybackException` instead. The error names the system, so an app can say that protected
  content is not supported, or hand the item to a platform player.
- `KitePlayerJava` has a future for every call that suspends again (#650): `setItemDetailsAsync`,
  `readPlaylistAsync`, `openPlaylistAsync`, `thumbnailAtAsync`, `seekToSubtitleLineAsync` and
  `stepSubtitleDelayAsync`, the last two in milliseconds. `KitePlayerJava.marker(positionMillis,
  id)` builds the `Marker` that `setMarkers` takes, which Java could not build. A test now fails
  when a suspending call of `KitePlayer` has no future.
- `TrackInfo.isLanguage(tag)` tells whether a track is in a language, in any spelling of it (#633).
  A container writes French as `fr`, `fra` or `fre`, so the README's old sample, which compared
  `language` with `==`, found no track in most MP4, MPEG-TS and Matroska files and threw. The
  sample now uses `isLanguage` and `firstOrNull`.
- 360 degree video (#460). A video track whose file states a projection lists it as
  `TrackInfo.projection`, and `KiteVideo` draws an equirectangular picture, or a tile of one, as a
  view into its sphere on the desktop JVM, iOS, Android 13 and later and the web.
  `setSphericalView` turns the view, widens it or shows the whole picture flat, and
  `PlayerSnapshot.sphericalView` publishes it. The memento keeps it, which raises its format
  version to 12, so a build older than this one refuses a memento that this one wrote. A renderer
  that cannot draw the view shows the whole picture flat and warns
  `PlaybackWarning.ProjectionUnavailable`. The native views behind `KitePlayerVideo`'s default are
  such renderers for now; the Metal renderer and Android's platform view follow in #586, and the
  desktop's native view in #587. A backend reports a stream's projection through the new
  defaulted `PlayerStreamInfo.projection`, and a renderer draws views through the new defaulted
  `VideoRenderer.projects` and `setProjection`.
  `TrackInfo`, `PlayerSnapshot`, `PlayerMemento` and `PlayerStreamInfo` each gain a field, which
  changes their generated data-class methods, so recompile.
- Matroska editions (#501). The snapshot lists a file's editions in `PlayerSnapshot.editions` and
  names the one that plays in `edition`; `selectEdition` plays another, keeping the scene when the
  new edition plays it, and `DemuxPolicy.edition` chooses one at open. An ordered edition plays as
  one timeline: its parts join with no gap in the sound, and the position, the length, the
  chapters, seeks and the start position all count along it. Its parts in other files, such as the
  opening and the ending a season shares, are found beside a local file or in the item's new
  `linkedFiles`, and a part whose file is missing is left out with the new warning
  `PlaybackWarning.EditionPartLeftOut`. `DemuxPolicy.orderedEditions = false` plays every edition
  plainly, as FFmpeg does. A backend reports editions through three new defaulted members of
  `PlayerMediaSource`: `segmentUid`, `editions` and `fromSegmentTime`. `MediaItem` and
  `DemuxPolicy` each gain a field, which changes their generated data-class methods, so recompile.
- Compose video on the web: `kiteplayer-compose-video`, `kiteplayer-compose-ui` and
  `kiteplayer-compose` publish a `wasmJs` variant, so a Compose Multiplatform app can keep them in
  `commonMain` (#125). `KiteVideo` draws the picture inside Compose's own WebGL2 context through
  the experimental WebGL render target of Compose 1.13, so Compose content sits over the picture
  and clipping and alpha apply to it. Each frame is converted to RGBA in the codec module and
  uploaded as one texture; its pixels never enter Kotlin memory. `KitePlayerVideo` runs that path
  for every request on the web, because the web has no native view.

### Changed

- `readPlaylist` and `openPlaylist` now fail with `PlaybackException`, as every other call does
  (#654). A list that cannot be read gives `PlaybackError.SourceUnavailable`, and one that is no
  playlist, names nothing or names itself gives `PlaybackError.NotMedia`, with the reason in its
  detail. They threw `PlaylistException` before, a plain exception that a `catch` of
  `PlaybackException` let through, so an app that followed the documented rule crashed on a 404.
  `PlaylistException` is deprecated and no call throws it, so code that catches it must catch
  `PlaybackException` instead.
- On Android the volume now applies after the AudioTrack's own buffer, so a change, mute and the
  sleep timer's fade are heard almost at once rather than about 170 ms late (#14). The sink passes
  the volume up to 1 to `AudioTrack.setVolume`, and the ring keeps only a boost above 1, so at a
  volume below 1 a sample past full scale is now limited before the track turns it down, as at
  full volume. A sink takes the volume after its own buffer through the new defaulted
  `AudioSink.setDeviceGain`; every sink but Android's answers false and keeps the whole volume in
  the ring, as before.
- The build moved from Gradle to the Kotlin Toolchain (`./kotlin`). The group, the artifact IDs and
  the klib names stay the same. A Gradle consumer still finds each platform through the published
  module metadata. These changes are visible to a consumer:
  - The Android archives carry no manifest entries. An Android app now declares `INTERNET`,
    `ACCESS_NETWORK_STATE` and the two context providers of `kiteplayer-io` and
    `kiteplayer-network` in its own manifest. `docs/module-contract.md` lists the lines. Without
    them, resource addresses need a context passed by hand and the network wait uses its timer.
  - On Android, `kiteplayer-libass` depends on the new artifact `kiteplayer-libass-android-natives`,
    which holds its JNI libraries. The Android archive of `kiteplayer-libass` has no `jni/` folder.
  - The web artifacts end in `-wasmjs` instead of `-wasm-js`. A dependency on the module itself,
    such as `io.github.yuroyami:kiteplayer`, does not change.
  - The two web zips, `kiteplayer-wasm-js-<version>-web.zip` and
    `kiteplayer-libass-wasm-js-<version>-web.zip`, are on the GitHub release page, not on Maven
    Central.
  - The `-javadoc.jar` of each artifact is empty. The API reference is on the documentation site.
  - The worker binary in `kiteplayer-wasm-js-<version>-web.zip` is 119,963 bytes larger after gzip.
    It now links `kiteplayer-network` and Ktor, because the build cannot leave out a dependency
    that `kiteplayer` brings on the web.
- Iris is rebuilt as an eye with petals and rings: Kaleidoscope's folded stereo curve grows round
  the fibres with the loudness, and rings of past waveforms spread outward and fade, after Wavy
  Spiral's dots. Its form changes with the music, and it publishes the form through
  `Visualization.forms`.
- Contour is a living map: its sea carries ink that kicks drop and point vortices comb, drawn as
  contour lines; its north scrolls from the last seconds of the spectrum; each coastline is the live
  waveform; its islands glide between four forms with the music. It publishes its form through
  `Visualization.forms`.
- Iris declares only the drives the declaration probe can see: it no longer lists the pulse's
  turn or the hat's sparkles, though the picture still answers both. Its petals turn two wedges a
  cycle and a snare throws four larger shards.
- Contour declares only the drives the declaration probe can see: it no longer lists the pulse,
  the mood or the snare's crack, though the picture still answers all three. A hat's flicker lasts
  a quarter second, an onset's ring is stronger, and a section's swap and a breakdown's tide start
  at once instead of easing in.
- Pipe flies forward: rings are born at the far point and stream toward the viewer, the tube bends
  with the stereo balance and the centroid, a section glides the lane instead of cutting, and the
  cells take their colour from the palette with the live waveform as rails along the floor. Its
  form changes with the music (Round, Square, Hex, Chamber, Throat, Fork), published through
  `Visualization.forms`.
- Lines is a road through sound: the stack bends with the stereo balance and dips with the level,
  the camera glides on the slow cycle, a kick runs as a wave through the stack, a snare raises the
  peaks, the fog takes a faint palette hue, and the stack takes the Flat, Tunnel, Mirror and Fan
  forms at the music's pace. The Flat form at rest is the port's picture.
- Honeycomb is a hive: its tiles read the whole spectrum by ring and angle in palette colour, it
  turns in notches on the beat, it grows with births and surges and shrinks on a breakdown, a kick
  opens its cells, and it takes the Disc, Dome, Tunnel and Shatter forms at the music's pace,
  published through `Visualization.forms`.
- Bars is a city: 64 rows of the spectrum's past recede behind the meter, a rail of the live
  waveform runs along the floor, a kick's wave runs back through the rows, and the camera cranes
  round it on the slow cycle. It takes the Hall, Canyon, Lake and Tower forms at the music's pace,
  published through `Visualization.forms`. Its bloom is 0.5, and the eleven controls that drove
  its ghost spectra, overlapping layers, stage motion and side meters are gone.
- Ocean Mist's sea is memory: 96 rows at a thirtieth of a second, with the spectrum as the width
  of the moon's path on each row and treble ripples on the swell. It takes the Glass, Swell, Storm
  and Tide forms with the music, published through `Visualization.forms`. The camera glides on
  the slow cycle, and the moon moves only with the walk.
- Odyssey's weather is the music: kicks breed storms in a cloud memory field that drift with the
  stripes, hats light an aurora, and the newest clouds face the camera. The camera orbits between
  its Day side, Ring plane, Night side and Shadow views instead of cutting, published through
  `Visualization.forms`, and a birth sends a comet across the sky. Its light follows the level,
  and its ring takes the palette's brightest end.
- Silk is a cloth of sound: fifty rows of the spectrum's past over Fluctus's stage, with Cloth,
  Tube, Veil and Strand forms at the music's pace, published through `Visualization.forms`. A
  kick sends a crest through the cloth, a snare pleats it and a hat makes it shimmer. The twist
  follows the energy, the camera orbits on the slow cycle, and the drawing hears the engine's
  bands.
- Twin Bloom is a garden: up to five blooms born where the mix puts them, petals at full range, a
  carpet of fallen petals as a memory field, and Bud, Bloom, Field and Storm forms published
  through `Visualization.forms`. The orbit and the fixed pair are gone.
- Thin Ice is a map of the mix: hits ring where the stereo balance and the band place put them,
  the wells sit on the loudest quarters of the bands, hats snow into a drifting memory field, and
  Lake, Frost, Shatter and Underwater forms are published through `Visualization.forms`. The
  camera glides and dives.
- Fracture is a shattered corridor: each strip shows its own time slice of the spectrum, the
  roll alternates with the beat and flips at each morph, Threads's dust flies over the cracks,
  and Corridor, Spiral, Shatter and Fuse forms are published through `Visualization.forms`. It
  hears the engine's bands, and the clear is no longer white.
- Glitch's signal is a scrolling spectrogram of blocks at least 24 px on each side, in place of
  the 64 stripes. A hat slips a row of blocks in place of the melt, the flash guard now reaches
  the static and the datamosh, and Broadcast, Tracking, Mosh and Dead air forms are published
  through `Visualization.forms`. A palette other than Prism now pulls its swatch hues toward the
  palette's colours, and the scan bar rolls only while the beat is known.
- Neon Lo-Fi's sun is a radial spectrum of 32 stripes, its terraces are the spectrum back in
  time and continuous, its towers are glass with heights from the bands, power lines carry the
  waveform between the lamp posts, the palms are gone, and the sky walks over the song. Its region
  is published through `Visualization.forms`, and its light follows the level.
- Neon Lo-Fi is shown as Night Drive. The old name and Terrain March resolve to it.

### Removed

- Nebula Field is gone from the audioviz catalogue. Alchemy carries its filament look in the Dots
  plus Drift form, and the name resolves to Alchemy.
- Kaleidoscope and Wavy Spiral are gone from the audioviz catalogue. Iris carries both: the folded
  stereo curve as its petals and the waveform dots as its rings. Both names resolve to Iris.
- Marble is gone from the audioviz catalogue. Contour carries its ink, its vortices, its drop and
  its lace as the sea of its map, and the name resolves to Contour.
- Fluctus is gone from the audioviz catalogue. Silk carries its stage, its shadow and its horizon,
  and the name resolves to Silk.
- Threads is gone from the audioviz catalogue. Fracture carries its dust, and the name resolves to
  Fracture.

### Fixed

- A decoder close that never returns at a gapless join no longer stops the player there (#992).
  The join to the next item and the join to the next pass of a repeat released the item before
  it on the player's own loop with no deadline. The next item then never became current, and a
  later `closeAndAwait()` waited for ever. Both joins now release under the close deadline, as
  every other teardown does since #590. Past it the player warns `ResourcesNotReleased`, plays
  on, and a close reports `RuntimeCompromised`.
- The picture now keeps step with the sound from the start of a playback and after every seek
  (#995). The picture schedule woke up to 50 ms after the sound started, and the sync rule
  corrects no offset under 40 ms. So the picture stayed up to 40 ms behind the sound for the
  whole playback, and each start gave a different offset. A picture file with a separate sound
  file measured 30 to 40 ms. The schedule now starts with the sound and moves onto the sound
  clock once after each start. The marker clip measures 0 to 3 ms, before and after a seek.
- While the player waits for the network to come back, `position` reports the place where the
  item opens again (#995). It reported the place of the last pass before the wait, which could
  be a little earlier.
- Play after a pause on a live RTSP stream no longer takes the position back near zero (#996).
  FFmpeg pairs RTSP replies with requests in order. When a keepalive reply was still on its way
  as the PAUSE went out, the PLAY after the pause took a keepalive reply with no Range and no
  RTP-Info, and FFmpeg dated the stream from zero again. The sound was live and correct. The
  FFmpeg source now moves such a stream on from its last timestamp before the pause, plus the
  time the pause took. A camera that answers PLAY without those two headers gets the same fix.
- A signed address that expires while a stream plays in `KitePlayerWorker` is renewed as on the
  other targets (#546, #453). The worker's reader threw a 401 or 403 as a plain failure and kept
  no refusal, so the player never opened the item again for a fresh address and warned nothing.
  It now hands the refusal over, and the player warns `AddressRenewed` and opens the item again.
- A seek whose reads a server refused for an expired address opens the item again and lands where
  it was going, on every target (#546). It failed the player instead, as `SourceUnavailable` when
  the container seek threw and as `Internal` when a later step did, because only a read during
  playback looked for a refusal.
- A picture the Apple sample buffer renderer composes, for subtitles, a turn, a crop or the flash
  guard, says what it holds (#489). The composed BGRA buffer carried no colour tags, so the layer
  guessed, and HDR rolled down to standard range was shown without its BT.709 and gamma 2.2 tags.
  Each composed buffer now carries the tags the Metal layer would get for the same picture, a
  pooled buffer drops those of its last use, and text drawn on black is tagged sRGB. The frame's
  HDR title and scene peaks now reach the composer, so it rolls off from the scene's peak as the
  plain Metal path does instead of from the assumed 1000 nits.
- A live AV1, VP9 or VP8 stream on Android decodes on the phone's hardware decoder (#643). The
  FFmpeg route, which a live stream takes, named MediaCodec only for H.264 and HEVC, so the others
  decoded on the CPU although KiteFFmpeg builds their MediaCodec decoders and the view's own path
  used them for files. A phone without such a decoder falls back to software as before. VP9 on
  macOS and AV1 on Windows wait for a measurement on a Mac and for KiteFFmpeg's hardware builds.
- A Metal renderer gives its layer back in standard range when it closes (#689). A view keeps one
  Metal layer across a detach or a change of player, and a renderer that closed while showing HDR
  left it half-float with its extended-range flag, so the next renderer inherited HDR state it
  never asked for, kept the half-float format as its standard one, and tone mapped to the
  display's headroom under `HdrPolicy.ToneMap`. Close now restores the format, colour space and
  flag the layer had, the saved colour space holds its own reference, and the composer gets a
  headroom only while the renderer asked for extended range.
- The sample buffer renderer, which picture in picture uses on iOS and macOS, recovers a failed
  layer (#597). A layer that failed after an interruption or a media services reset showed
  nothing more, while the sound played on and every frame counted as shown. Each frame now reads
  the layer's status first, flushes a failed layer, and on iOS 17 and macOS 14 one whose renderer
  asks for a flush, before it enqueues. The renderer says `SurfaceLost` once with the layer's
  error and `SurfaceAvailable` when a frame finds it rendering, and the frame that met the failure
  is not counted as shown.
- A native player view shows the picture of a player built on an FFmpeg backend the app made
  itself (#601). `KitePlayer(config)` gave the views their default renderer only when the config
  named no media backend, so `KiteFFmpegMediaBackend(decoderOptions = ...)`, as the
  `PlaybackProfile` example builds it, played sound only, and whether a view worked hung on what
  else the app had built first. It now gives it for any `KiteFFmpegMediaBackend`. `KitePlayer.create`
  still gives nothing, as its KDoc and the views' now say, and a view with a player and no renderer
  logs that once through `KiteLog`. The `PlaybackProfile` example builds with `KitePlayer(config)`.
- Broadcast H.264 and HEVC show their CC1 captions on Android's hardware video path (#611).
  MediaCodec, on the view's own route and on FFmpeg's, gives its pictures no caption data, so the
  track never existed there. A lane whose hardware decoder gives none now reads the A/53 captions
  from the SEI of each packet, framed with start codes or with lengths, and hands each picture the
  captions up to its time, so they keep the order they were written in. A software decoder, and a
  hardware one whose pictures carry their own, reads no packet.
- A `MediaItem.videoFilter` and the deinterlacer apply on the Android views too (#609). The engine
  asked the renderer's own decoders first, and they apply neither, so on Android the view's
  MediaCodec decoder played a cropped item uncropped and an interlaced one undeinterlaced, with no
  warning, and a filtered item under `HwdecPolicy.Require` played in hardware. A stream that needs
  a filter now decodes on the backend's decoder with a `HardwareDecodeUnavailable` warning that
  names the renderer's decoder, and under `Require` its video track is refused, as the KDoc of
  `videoFilter` and `deinterlace` say.
- A media session attached while the app is off screen applies its background policy at once
  (#690). The background handling assumed the app was on screen when it attached, so a player
  started from the resume card decoded video nobody saw until the app came to the screen and left
  it once. Android reads the activities and iOS the application state at attach, and
  `ContinueAudio` parks the video then. `PauseAll` leaves a player that already plays alone and
  pauses from the next time the app leaves, as the KDoc of `attachMediaSession` and of the policy
  now say.
- The Android video Surface's frame rate request follows a new item and a new speed (#598). It was
  measured once per Surface, from media time, so a 50 fps clip after a 23.976 fps film of the same
  aspect, or the film at 2x, kept the film's request, and a TV box that matches its mode to the
  request dropped about half the frames. A new stream is measured again, the speed counts, a steady
  run that disagrees asks again, and taking the picture off withdraws the request.
- The Metal renderer reads left-sited chroma half a luma pixel to the right, not the left (#604).
  The siting correction of #118 moved the read the wrong way, so the colour of almost every H.264,
  HEVC and AV1 frame sat a whole luma column right of its edge instead of half a column, and the
  top and bottom sitings were inverted the same way. The offset now follows libplacebo and mpv, and
  its test moved to the common tests, so every platform runs it.
- `InterruptionPolicy.duckOnTransient = false` and `duckVolume` work on Android 8 and later
  (#647). The focus request told Android the player would not pause when ducked, so the system
  ducked music and film itself, to a level of its own, and never told the player. The request now
  asks to hear the duckable loss, and the policy decides between its own duck and a pause. The
  default policy still ducks, now to its `duckVolume` of a fifth. Apple platforms duck in the
  system and ignore both options, which their KDoc now says.
- Dither on Android's GPU video path no longer draws a dot grid over smooth gradients (#605). Its
  Bayer formula left out the XOR of the two positions and put the coarse bits on top, so 56 of the
  64 thresholds differed from the Metal matrix and a value just above a level raised one block of
  pixels in the same corner of every 8 by 8 tile. The shader now computes the Metal matrix, and the
  device test checks it against that literal table rather than against the shader's own formula.
- A D-pad can reach the mute button of the default Compose controls on a screen 480 dp or wider
  (#666). The volume slider took every left and right press, even at silence or at full, so
  focus never left it sideways and a television remote could not reach mute. The slider and the
  seek bar now take a key only when it moves them, and leave it to focus at either end.
- One `AudioVizState` can be shown by several `KiteAudioViz` views (#674). Both views stepped the
  state's own drawings, so each drawing stepped twice a frame and restarted. The first view now
  draws the state's drawings, which the director and the controls act on, and each further view
  draws copies of its own that follow it, with the same settings. The warning a second view logged
  is gone.
- An adaptive stream opened before its view described an HDR display moves to its HDR rung once
  the display does, and back to SDR when it stops showing HDR (#600). The open took the SDR rung,
  and every later step kept the range that played. The step down to a view's size landed earlier.
- A finished HLS media playlist that names a start point with `EXT-X-START` starts there (#627).
  FFmpeg applies the tag only to a live playlist, so such a stream started at zero. A negative
  offset counts back from the end, and an item's own `startPosition` still wins.
  `PlayerMediaSource.suggestedStart` is new and answers null by default. A master playlist's media
  playlists are not read for the tag yet.
- The default controls of the native views stay up as long as the accessibility settings ask
  (#653). On Android they hid three seconds after the last touch whatever time to take action the
  user set, and now wait the time the accessibility manager recommends for controls; on iOS they
  stay while VoiceOver runs. The Compose controls already did this.
- A byte range segment of an HLS or DASH stream costs one HTTP request instead of two (#619). The
  Ktor reader probed every address from byte 0 and asked again from the segment's offset at the
  first read, so each segment of a byte range ladder, of a `SegmentBase` DASH item and of a ranged
  TTML subtitle segment cost a probe and, on HTTP/1.1, a new connection. `MediaIo` has a new
  `openRelated(uri, offset, length)`, behind `KitePlayerInternalApi`, whose default opens and
  seeks, and the Ktor reader answers it with one ranged request. `DashTransport.openRange` and the
  `openRange` parameter of `DashDoor.readerIfManifest` carry it for DASH. An address the segment
  store keeps still opens whole, because the store holds whole responses.
- On Android the peak limiter no longer squeezes loud passages at a lowered volume (#612). The
  track applies the volume after its buffer there, so the ring played at unity and limited every
  volume as full volume: a downmix peak of 1.6 at half volume was pulled down by about 4 dB,
  though the track would have halved it to 0.8. `AudioSink.deviceGainHeadroom` is new, and the
  ring now limits at the lower of what the device's volume brings back within full scale and what
  the device takes above it, about 3 dB for Android's float track and nothing for its 16-bit
  fallback, which clips on the way in. Both rings carry the same rule.
- An Android app no longer has to compile against SDK 37.2 to use KitePlayer (#613). Every
  Android artifact of 0.3.0 carried that floor in its AAR metadata, so an app on `compileSdk` 36
  failed its first build with no warning. The artifacts that the Kotlin Toolchain builds carry no
  AAR metadata, and an app on `compileSdk` 36 with AGP 9.5.0 compiles against them. The Compose
  modules still bring in Compose 1.13, which needs `compileSdk` 37 with minor API level 1, and the
  README's install section says so.
- The libass adapter libraries leave the chain's debug info out (#615). It was about a third of
  each published library, 1.1 MB for each Android ABI, and an app built without the NDK shipped
  it as it was. The symbol tables stay, so a native crash still names its functions.
- An untagged picture 1280 or more pixels wide is guessed to be BT.709 whatever its height (#606),
  as mpv and libplacebo guess. A 720p film in a scope ratio, 1280x536 with no colour tags, played
  with the BT.601 matrix, so reds lost about 9 percent and its ASS subtitle colours were matched to
  the same wrong matrix. `ColorSpaceInfo.guessFor(width, height)` is new, and `guessFor(height)` is
  deprecated. On Android a guessed matrix no longer reaches the hardware decoder as a declared
  colour standard, so the decoder keeps Android's own default for an untagged stream. Frames from
  the FFmpeg backend still arrive with KiteFFmpeg's own guess, which changes in that repository.
- The byte cache no longer allocates a whole chunk for every upstream read (#649). A network
  reader answers about 8 KiB a read, and the cache made a 256 KiB array for each one and walked
  thousands of small chunks on every read, so a 20 Mbit/s stream over https made about 82 MB of
  garbage a second. The window now fills whole chunks from one reused buffer and finds the
  cursor's chunk by arithmetic: reading 64 MiB in 8 KiB answers allocated 2,113 MiB before and
  64 MiB after. The Ktor reader also takes every byte its response has already buffered in one
  read, so the bridge to FFmpeg runs one round per buffer instead of one per 8 KiB.
- The default controls no longer save their subtitle lift into a memento (#648). They kept text
  above the control bar by moving the user's own subtitle position, so a memento taken while
  they showed, which is every pause, saved the lifted value, and after a restore the subtitles
  never came back down. The controls in Compose and in the native views now tell the engine how
  much of the output they cover, an inset kept apart from the application's own safe area and
  from the snapshot.
- An HLS or DASH stream with its picture off now moves to its cheapest variant, and back to the
  one before when the picture is on again (#595). With `setVideoEnabled(false)` or the media
  session's background policy the video lane only dropped what arrived, so the stream kept
  downloading its top rung and stepped up further. Where the sound is a download of its own, as
  in DASH and in HLS with audio renditions, the picture is now not read at all while it is off,
  and is read again as it comes back.
- A live fMP4 HLS stream with two or more variants no longer stops at its first advertisement
  (#621). A reload that gained a second `EXT-X-MAP`, as server-side ad insertion writes, threw in
  the variant switch, and FFmpeg dropped the playlist for good. The reload is now served up to
  that map, so the stream plays on the segments before it, holds its variant while the map stays
  in the window, and goes on once a reload reads whole again. The advertisement itself is not
  played; a switch that serves one map per discontinuity is the fuller fix.
- A clipped item no longer shows a picture from before its clip's start (#456). A keyframe seek
  to an unaligned start showed the keyframe before it, and a backward step at the clip's first
  picture showed the picture before the clip and reported success. Both now keep to the item: the
  keyframe seek shows the first picture inside it, and the backward step is refused.
- A cue sheet track with a pregap no longer leaves that pregap out of every item (#456). The
  track before ended at the pregap's start and the track ended at its own start, so the seconds
  between played in neither, and the two tracks no longer met for the gapless join of one file.
  The track before now ends where the next one starts, as the documented policy says.
- `captureFrame(withSubtitles = true)` now returns one moment: the frame's pixels with the
  subtitles, the subtitle look and the viewer's turn that went with that frame (#73). The pixels
  were copied as the frame was shown, but the rest was read when the caller resumed, so a caller
  that resumed late could get an earlier picture with a later moment's text and rotation. The
  engine now samples all of it as it copies the pixels.
- TTML subtitles keep their timing and their spaces (#492). A span with times of its own showed
  for its whole paragraph, a sequence of containers with no times of their own stopped after the
  first, and `xml:space="preserve"` was collapsed anyway and not inherited from the elements
  around a paragraph. A paragraph is now a cue for each stretch in which the same spans show, a
  container ends where its children end, and preserved spaces and line feeds stay as written. The
  same reader serves TTML in HLS and DASH.
- An external MicroDVD file in UTF-16 now loads (#492). FFmpeg's probe of its raw bytes threw,
  and the throw ended the read before the text the player had already decoded was tried.
- The XSPF playlist reader now reads the list as XML (#490). It searched the text with patterns,
  so a list whose elements carry a namespace prefix read as no list, a `</track>` inside CDATA or
  a comment cut its track short, `xml:base` was ignored, and a location beside a list on disk
  kept its `%20` escapes, though XSPF makes a location a URI reference. An M3U path is still
  read as the path it is.
- The segment store no longer renews a stored segment as fresh when the server's `304` says
  `no-store`, says `Vary: *`, or starts to vary by a request header (#547). The `304` renewed the
  old record whatever its headers said, so a server could not take caching back, and an entry
  stored before a `Vary` appeared was read by requests of every value. Such a `304` now serves the
  reader that asked and removes the entry, and a changed `Vary` moves the resource's list of
  varied headers.
- Cancelling the first seek bar preview of an HLS or DASH stream while its image playlist loads
  no longer leaves the stream with no previews (#433). The cancelled read marked the playlist as
  read, so every later request answered nothing. A playlist is now marked read only once its read
  returns.
- The start seek of an open, as a resume uses, and the seek of a rebuilt session now give up
  after 10 seconds with `SourceUnavailable`, as a user's seek does, and give way to a stop or a
  close at once (#591). They had no deadline, so a long scan, such as a Matroska file with no
  Cues read over the network, kept the player deaf to `stop()` and `close()` until it ended. The
  seek of the software recovery after a hardware decoder failure is bounded the same way.
- A device or decoder release that never returns during a stop, a failed worker or a rebuild no
  longer makes a later `closeAndAwait()` wait for ever (#590). Only the release that close starts
  had a deadline; every other release ran on the player's own loop with none, so the loop never
  read its next command. Each now runs on the release lane under the close deadline. Past it the
  player warns `ResourcesNotReleased`, goes on, and a close reports `RuntimeCompromised` at once.
- A `CancellationException` thrown by an app's own subtitle reader, or by a decoder factory, no
  longer closes the whole player (#589). An app's `withTimeout` around its HTTP call is an
  ordinary way to throw one, and the player read it as its own end, published
  `RuntimeCompromised` and refused every later call. The subtitle now fails as any unreadable
  file does, and a decoder factory's track is left out. A decoder that throws one while it plays has failed,
  and is recovered in software as any decoder failure is, where its lane used to end with
  nothing said and the picture stood still. A media source call of an open that throws one
  fails that open with a typed error, and anywhere else the player's loop takes it for a failure
  of what it called and stays open.
- A live HLS stream now starts where its `EXT-X-START` tag says, and a live DASH stream as far
  behind the live edge as its `suggestedPresentationDelay` asks (#627). FFmpeg obeys the tag only
  with its `prefer_x_start` option on, which the player never set, so every live stream started
  three segments from the end of its playlist. The HLS open now sets it, unless the item's own
  open options set it first, and the DASH stand-in writes the manifest's delay as the tag. A
  playlist that has ended still starts at its beginning, because FFmpeg applies the tag only to
  a live one.
- An HLS stream now opens on a variant whose codecs this build can decode (#625). The choice
  took the highest bitrate whatever its `CODECS` said, so on the web, which has no E-AC-3 or AV1
  decoder, a master that offered each quality with AAC and with E-AC-3 played the picture in
  silence. The open now asks FFmpeg for a decoder of each codec a variant names first, and the
  player's own steps up and down during playback pass over a variant that does not decode,
  through the new defaulted `PlayerMediaSource.decodesVariant`.
- The desktop JVM no longer leaves a 5 MB copy of the libass adapter in the temporary folder at
  every launch on Windows (#651). The loader copied the library into a new folder each time and
  left it to `deleteOnExit`, which cannot delete a loaded library on Windows. It now writes one
  folder per build, named for the library's contents, reuses it at every launch, and deletes the
  older folders once they are an hour old and no longer in use. KiteFFmpeg's own loader does the
  same as the old one, which yuroyami/KiteFFmpeg#208 tracks.
- `PlayerMemento.fromProperties` and `KitePlayer.thumbnailAt` now declare what they throw, so a
  Swift app catches the error instead of ending (#652). A memento written by a newer build, as
  after going back from a test build, ended the app at every launch. The Apple
  `KitePlayerMediaSession` constructor and `attachMediaSession` declare theirs too, so a skip
  interval of zero from an app's settings no longer ends a Swift app.
- `kiteplayer-compose-ui` now exports Compose Foundation (#614). The documented controls call,
  `KitePlayerVideo(player) { KitePlayerControls(player) }`, takes a `BoxScope` lambda, and the
  published POM gave Foundation the runtime scope only, so an app with no Foundation of its own
  could not compile it.
- The Web Worker player's canvas no longer draws the soft edges of subtitles too dark (#607). The
  overlay is premultiplied, and the canvas renderer handed those bytes to `putImageData`, which
  multiplies by the alpha again, so white text got a grey halo, a half-transparent box showed at
  a quarter of its light and a fade darkened as it went. The colours are now divided by their
  alpha as the overlay is packed.
- Thumbnails and encoded snapshots are now the picture as it is shown (#608). `Thumbnails.at` and
  `encode` wrote the stored picture, so a portrait phone recording came out on its side, an
  anamorphic DVD picture came out squeezed, and a snapshot kept the bars its container crops
  away. Both now apply the crop, square the pixels by their aspect, and mirror and turn the
  picture as its display matrix says, and a `Thumbnail` reports the size its image has.
- An HLS stream opened from a PLS or plain M3U station list changes quality in place again (#669).
  The copy that gave the stream the list's title left out the variant switch, so every quality
  change opened the station list again, with a gap and a jump to the live edge.
- A working hardware video decoder is no longer moved to software when a keyframe interval holds
  more than 16 MiB (#645). The decoder keeps a copy of the packets since the last keyframe so that
  software can take over if the hardware fails, and when that copy would pass its cap the player
  demoted the hardware decoder instead, so a 4K HEVC file stalled at its first long static scene
  and played in software from then on. The player now gives up the copy and keeps the hardware. A
  hardware failure before the next keyframe reopens the item in software at the current position.
- A file named with a `file:` URI now opens when its name holds a space or a non-ASCII letter, and
  on Windows when the URI names a drive (#655). Android's `Uri.fromFile`, Apple's `NSURL` and
  Java's `File.toURI` all write such a name percent-encoded, and only the playlist reader decoded
  it, so FFmpeg looked for `%20` in the name and the item failed with `SourceUnavailable`. The
  item, its external subtitle files, its linked Matroska files and a file still being written now
  share one decoder, which also keeps an emoji beside an escape whole.
- A stream opened before its view had a size no longer plays its top variant for good (#600). With
  no size the open took the highest rung, and the network steps only ever looked for more, so a
  phone could play 2160p into a small view. Once the view reports a size, a variant the player
  chose that is past it steps down to the largest one inside it. A stream opened on an SDR display
  that later moves to an HDR one still keeps its SDR rung.
- A Kotlin/Native executable for `androidNativeArm64` that uses `kiteplayer-core` now links. The C
  audio ring of `kiteplayer-rt` called an atomics helper, `__aarch64_ldadd8_relax`, that no
  Kotlin/Native link for Android provides. The ring now compiles its atomics inline on that target.
- `MediaItem.headers` no longer follow a redirect to another server. Ktor keeps every header on a
  redirect except `Authorization`, so a custom header that held a credential reached the other
  host. `KtorMediaIo` now drops the item's headers when a redirect changes the scheme, host or
  port. A redirect from `http` to `https` on the same host and the default ports keeps them. The
  headers of a `KtorMediaIoResolver` still go to every address, so a header that a redirect target
  needs belongs there.

## [0.3.0] - 2026-10-09

### Upgrading from 0.2.0

- `KitePlayer()` builds a player on the default stack (#383). It replaces
  `KitePlayerPlatform.createOrNull()`, which is deprecated with the other members of
  `KitePlayerPlatform`. `KitePlayer()` throws `PlaybackException` with `ConfigurationInvalid` where
  `createOrNull` returned null, so check `KitePlayer.isAvailable` first where that can happen. It
  also keeps a backend that `PlayerConfig.backends` names, which `createOrNull` replaced.
  `KitePlayer.availability`, `KitePlayer.isAvailable` and `KitePlayer.supportsPictureInPicture`
  replace the members of the same names. `rememberKitePlayer()` in `kiteplayer-compose` builds a
  player that closes when its composition leaves.
- A `KitePlayerView`, `KitePlayerUIView` or `KitePlayerAwtView` with no `rendererFactory` of its
  own now uses `PlayerViewDefaults.rendererFactory`, which `KitePlayer()` sets (#384). So
  `view.player = player` is the whole setup, and `installMobileRenderer()` or
  `installDesktopRenderer()` is needed only for a player built with `KitePlayer.create`. A view that
  relied on staying headless with no factory now shows the picture of a default player.
- Media may open before the view or the Compose video exists (#384). A player that decoded without
  a renderer moves to the renderer's own decoder when one arrives, once per item, by rebuilding the
  video path at the current position. Before, it kept the backend path, which copies every frame,
  for the whole item. A rebuild while paused now shows the picture at the current position also at
  the very start, where it used to show nothing until play.
- `player.attachMediaSession(...)` creates the media session and owns the rest of the system
  integration (#385). On Android it takes a `Context` and adds background handling and audio focus
  by default, and the media notification when `MediaNotificationOptions` are given. On iOS it adds
  background and interruption handling. Closing the session closes its parts in the right order,
  and the session closes itself when the player closes. `KitePlayerPlatform.attachMediaNotification`,
  `attachBackgroundHandling` and `attachInterruptionHandling` are deprecated. A session built with
  the `KitePlayerMediaSession` constructor behaves as before.
- `Dash.mediaItemFor` plays a manifest of fMP4 or MPEG-TS segments through the HLS path (#295).
  Separate video and audio sets now play together instead of being refused, the item seeks, and a
  live manifest plays. The item's reader therefore serves an HLS master playlist, not the segment
  bytes, so code that read `item.io` directly sees a playlist. The manifest model gains fields with
  defaults, so a constructor or `copy` call compiled against 0.2.0 must be compiled again.
- A DASH address plays through the default stack with no call to `Dash.mediaItemFor` (#400). The
  automatic transport, and `KtorMediaIoResolver`, recognise a manifest by its `application/dash+xml`
  type, by a path that ends in `.mpd`, or by its root element when the server sends it as text or
  bytes, and play it as `Dash.mediaItemFor` plays it, with `DashUrlPolicy.Default`. The item's
  headers reach the manifest and the segments of its origin. The reader these resolvers return for
  such an address serves an HLS master playlist, not the manifest.
- A WebM DASH manifest plays through the HLS path, as fragmented MP4 does (#401). Separate VP9 or
  AV1 and Opus or Vorbis sets now play together instead of being refused, the item seeks, a live
  WebM manifest plays, and a single WebM file plays as segments that its `Cues` name, read by byte
  range. The one-stream reader is left for containers other than fragmented MP4, MPEG-TS and WebM.
- A DASH subtitle set of TTML, or of TTML or WebVTT in MP4 segments (`stpp`, `wvtt`), plays as a
  subtitle rendition (#402). Such sets used to be left out. The DASH reader serves them to FFmpeg as
  WebVTT, with their text, line breaks, italic, bold and underline, on the picture's timeline.
- A DASH manifest of several Periods plays as one presentation, as ad insertion and chapters
  stitch them (#403). It used to be refused with `DashUnsupportedException`, which now happens only
  when its segments are in a container the HLS path does not take. Time runs on across each
  boundary although each Period's media time starts again, an fMP4 Period of another picture size
  decodes at its own, and a live manifest that a refresh gives a new Period plays on into it.
- A live DASH manifest counts its window on the time of day that its `UTCTiming` names, by
  `direct`, `http-xsdate`, `http-iso` or `http-head`, instead of the device's clock, which could be
  seconds off and ask for segments that did not exist yet (#404). With none that answers, the
  device's clock stands and the log says so. A refresh fetches the manifest from its `Location`,
  and a segment template stops at its `endNumber`.
- DASH audio and subtitle tracks carry their set's `Label` as their title, and their roles reach
  the player: `main` sound is the default, `forced-subtitle` is forced, and `caption` and
  `description` are marked as accessibility tracks (#404). An encrypted manifest is refused with
  `DashUnsupportedException` instead of decoding to noise, and an encrypted set beside clear ones
  is left out.
- KitePlayer builds on KiteFFmpeg 0.5.1. 0.5.0 gave its web module FFmpeg's HLS reader and the new
  readers beside it, from the Dolby Vision RPU to Matroska editions, which made `kite.wasm` and
  `kite.mjs` 49,039 bytes bigger after gzip than 0.4.0's, 1,536,396 bytes in all, so the web size
  check's budget for them rose from 1.42 MiB to 1.47 MiB (#523). 0.5.1 adds the WebVTT reader, so
  an HLS stream with WebVTT subtitles opens in the browser, and reads the segments an opener
  returns on demand in a Web Worker. Its two files are about 1.6 KB bigger after gzip and stay
  inside the same budget. KiteFFmpeg's own changelog lists its changes.
- A WebM DASH presentation that has been read to its end seeks again. FFmpeg's Matroska reader
  used to answer end of file for ever after, so a seek returned and no packet followed, with one
  Period or several. KiteFFmpeg 0.5.0 carries the FFmpeg fix.
- The first cue of a DASH or HLS subtitle set arrives. FFmpeg starts a subtitle rendition where
  the reading has got to and used to drop every cue that began before that moment, so the cue at
  zero was lost even while it was still on screen. KiteFFmpeg 0.5.0 carries the FFmpeg fix, which
  keeps a cue that is still showing.
- A length FFmpeg guessed from the bit rate, for an ADTS AAC file or an MP3 without its Xing
  header, no longer cuts seeks, start positions or the external clock, and once playback passes it
  or the item ends, the snapshot's length is what really played (#422). `PlayerSnapshot` gains
  `durationIsEstimate`, so a constructor or `copy` call compiled against 0.2.0 must be compiled
  again, and `PlayerMediaSource` gains `durationIsEstimate`, false unless a source says otherwise,
  so a source of your own keeps compiling. It needs KiteFFmpeg 0.5.0, which reads where the length
  came from.
- `PlaybackError` gains `SchemeUnsupported`, for an address whose scheme the build has no way to
  open, so a `when` that lists every error needs the new branch (#395). `PlayerMediaSource` gains
  `realTime`, which is false unless a source says otherwise, so a source of your own keeps
  compiling.
- An address plays live over `rtsp`, `rtmp`, `udp` and `rtp`, a `udp` or `rtp` multicast group
  included, and a `.sdp` file plays the RTP session it describes, on every platform but the web
  (#395). RTSP tries UDP and falls back to TCP, and `rtsp_transport` in `openOptions` chooses one.
  A sender that goes silent fails the open within ten seconds, and the playback within ten over UDP
  or twenty over a TCP connection, on which FFmpeg waits twice, instead of holding either for ever.
  An address whose scheme FFmpeg here has no protocol for, such as `srt`, `rtmps` or `rtsps`, and
  on the web every address with no reader, fails with `SchemeUnsupported` before anything goes
  over the network, where it used to fail inside FFmpeg.
- A live sender over `rtsp`, `rtmp`, `udp` or `rtp`, or a `.sdp` session, is followed at a bounded
  delay (#395). The open starts the player as far behind as FFmpeg's stream discovery took, about
  two seconds over RTSP, and a stall that the network later makes good leaves it that much
  further behind for good. Now, whenever the delay is more than half a second past the buffer
  policy's ready duration, the player plays 1.1 times faster, keeping the pitch, until it is
  within a tenth of a second of it, so each second of extra delay clears in ten. It never does so
  for a file or an HLS or DASH stream, at a speed the caller chose, with the pitch correction off,
  or while it follows an external clock.
- An HLS track with no title of its own takes its rendition's `NAME` as its title, unless the name
  only repeats its language (#404). FFmpeg files that name under the stream's `comment`, where
  `PlayerStreamInfo.metadata` still shows it.
- An HLS playlist that nothing marks is recognised by its first bytes (#400). A reader whose bytes
  start with `#EXTM3U` plays through the HLS path when no format hint, HLS content type or `.m3u8`
  address says so, which an address with no extension sent as text or bytes never did. A format
  hint still wins.
- An HLS playlist's variables play (#452). KiteFFmpeg 0.5.0 puts in what `EXT-X-DEFINE` gives by
  `NAME` and `VALUE`, by `IMPORT` from the master playlist and by `QUERYPARAM` from the playlist's
  own address, so a token in the master playlist's address reaches every address that names it.
  The player now tells FFmpeg where a redirected playlist came from instead of rewriting the
  playlist's addresses itself, which made a variable that holds a whole address resolve against
  the redirect too and left `QUERYPARAM` reading the address before the redirect. A redirected
  playlist therefore reaches FFmpeg exactly as its server sent it. A reference to a variable that
  nothing defined fails the open with `NotMedia`, and the error names it.
- An open that FFmpeg refuses as invalid data fails with `PlaybackError.NotMedia`, carrying FFmpeg's
  reason as its detail, instead of `SourceUnavailable`, which said the bytes could not be reached
  and invited a retry that fails the same way (#452). `NotMedia`'s message now ends with its detail.
  Thumbnails, waveforms and loudness still throw FFmpeg's own exception.
- The player tells the platform whether an item is music, speech or a film (#446), which some
  devices use to pick their equaliser, their virtual surround or their dialogue processing. Every
  item used to say film. `MediaItem.audioContent` is `AudioContent.Automatic` by default, which
  says film when the item shows a picture and music when it plays sound alone or under cover art,
  and `Music`, `Speech` or `Movie` says what the item is whatever it shows. On Android it is the
  content type of the audio track and of the audio focus request, and on iOS it is the audio
  session's mode: the default mode for music, `spokenAudio` for speech and `moviePlayback` for a
  film. It is fixed when the device opens, so it follows each item and a change of audio track.
  `PlayerSnapshot.audioContent` gives the answer, for an application that sets up its own audio
  session, and an `AudioSink` hears it through its new `setContent`, which does nothing by default.
- Opening or playing something silent leaves another app's music playing (#436). On Android an
  item with no audio track selected, such as a muted preview, asks for no audio focus, and gives
  back the focus an item before it held. On iOS the audio session is active from the open but
  mixes with other apps until something first plays, so opening a paused video no longer stops
  the Music app; the first play does. An item with no audio track already opened no device there.
- `AudioConfig.matchOutputChannels` chooses between two mixes of one language by the speakers
  that play them (#466). Off by default. When it is on, the track the usual rules choose gives way
  to one in the same language and of the same accessibility whose channel count is closer to the
  output's, so headphones get a film's stereo mix rather than its 5.1 folded down, and a 5.1
  receiver gets the 5.1. A commentary never takes the main mix's place. The output's count comes
  from the new `AudioSinkFactory.outputChannelCount`, null by default: iOS reads the route, the
  desktop the widest line its mixer opens, the web says stereo, and Android reads the media route
  once its backend has a `Context`, through `AndroidOutputBackend.withContext` or
  `AudioTrackSinkFactory(context)`. `PlayerStreamInfo.isCommentary` carries the container's
  commentary flag.
- Pausing, resuming, seeking and stopping no longer click on Apple, the desktop and the web (#486).
  The sound fades out over 5 ms before the device stops and fades in again after it starts, the way
  a volume change already walks, and the paused position is where the fade ended, so the resume
  carries on from the next sample. A volume or mute change made while paused is in place from the
  first resumed sample. A sink declares that it needs this through the new
  `AudioSink.cutsSoundOnStop`, false by default; Android's mixer fades a paused track itself.
- Sound past full scale is turned down smoothly instead of being clamped by the device (#504). A
  loud surround mix folded to stereo, or an equaliser boost, can add up past full scale, and the
  device then squares off each such peak, which is heard as crackle. The output now lowers the gain
  over 5 ms ahead of such a passage and gives it back gradually after it, reading ahead in the audio
  it already holds, so it adds no delay. Audio that never passes full scale is untouched, sample for
  sample. `PlaybackStats.audioLimitedFrames` counts the frames it lowered, and the diagnostics
  report shows it beside the underruns.
- A keyframe seek can land on the keyframe after its target, the nearer one, or the one in the
  seek's direction, not only the one before it (#496). In a file whose keyframes are far apart, such
  as a screen recording, a ten second skip forward used to land where it started or earlier.
  `KeyframeChoice` picks the rule, set with `PlayerConfig.keyframeChoice` or live with
  `KitePlayer.setKeyframeChoice`; `InSeekDirection` is what a skip button wants. The default stays
  the keyframe before, and the precise modes are unchanged. A source receives the choice
  through a new `seekToKeyframe` overload, whose default keeps the keyframe before.
- `KitePlayerWorker` runs the player in a web worker, so opening, decoding and drawing leave the
  page's thread free, and it plays `http`, `https` and `blob` addresses, which the page's own player
  cannot (#100). It is opt-in: the page's own `KitePlayer` is unchanged. The page serves a third
  module, the worker binary, whose `main` calls `runKitePlayerWorker()`. `kiteplayer-output` gains
  `WebWorkletAudio` and `workerOutputBackend`, the two halves of its sound.
- `KitePlayerWorker` has the rest of the player's calls now: the queue, frame steps, chapters,
  tracks, variants, external subtitles, every setter, `stats`, and the diagnostics dump, support
  bundle and warning history, which suspend there (#100). Each has the name and defaults of the
  `KitePlayer` member and throws what it throws. A setter is checked once, by the player in the
  worker, so a value it refuses arrives on `events` as `CommandRefused` instead of throwing at the
  call. An item crosses whole, filters, demux policy and external subtitles included, unless it or
  one of its subtitles has a reader of its own. `state.media` and `state.queue` hold the caller's
  own items.
- The worker player draws ASS subtitles with libass (#100). `KitePlayerWorker.start` gains
  `libassUrl`, `./kiteass.mjs` by default, which the worker starts loading at once without waiting
  for it, so the libass web zip a page unpacks beside `index.html` serves both players. A relative
  `codecUrl` is now read against the page's address, as `workerUrl` and `libassUrl` are, where it
  was read against the worker's. In `kiteplayer-libass`, a background load that lands after
  `KiteLibassWeb.load` has attached its module is set aside, where it used to send the tracks
  waiting for the module to the built-in styling.
- `KitePlayerWorker.pictureInPictureOrNull()` puts the canvas the worker draws on in a picture in
  picture window, with the two browser features `KitePlayerPictureInPicture` uses for the page's
  own player: the canvas moves into a document window, or a video element's window plays a live
  capture of it (#100). `KitePlayerPictureInPicture.createOrNull` gains an overload that takes the
  canvas with functions for its size, play and pause instead of a renderer and a player.
- A Java app on Android or the desktop can use the player without writing Kotlin (#394).
  `KitePlayerJava` in `kiteplayer` adds listeners called on an `Executor`, a `CompletableFuture`
  version of every suspending call, and millisecond versions of the calls that take a `Duration`.
  In `kiteplayer-core`, `KitePlayer.create` is static on the JVM, the config builders have public
  constructors and a public `build()`, and `Progress`, `PlayerSnapshot`, `PlayerEvent.SeekCompleted`
  and `Tracks` gain Java-readable `positionMillis`, `bufferedAheadMillis`, `durationMillis`,
  `landedAtMillis` and `selectedTrack(kind)`. `MediaItemBuilder`, the builder behind
  `mediaItem(uri) { }`, builds the item whose constructor Java cannot call: it has a public
  constructor and a public `build()`, each of its calls returns the builder so that Java can chain
  them, and it gains `headers(Map)`, `externalSubtitles(List)`, `startPositionMillis(Long)` and
  `demux(DemuxPolicy)`, while `title`, `artist`, `album` and `formatHint` take null. A
  `mediaItem { }` block compiles unchanged, but code compiled against 0.2.0 that calls the builder
  must be compiled again, because its calls returned nothing there (#420).
- The worker player's binary ships as `kiteplayer-wasm-js-<version>-web.zip` beside the wasmJs
  artifact, for a page to unpack beside `index.html` (#58). `KiteWebModules.codecModuleUrl` picks a
  multi-threaded codec module only on a cross-origin isolated page, before it is imported.
- `KitePlayer.awaitClose()` suspends until the player is asked to close, for helpers that go away
  with it (#385).
- `KitePlayer.requestSeek` replaces `seekLater`, which is deprecated (#386). It asks for a seek and
  returns at once, as `seekLater` did. The `KitePlayer` documentation now states which calls wait.
- `kiteplayer-compose-ui`, and so `kiteplayer-compose`, no longer puts `KitePlayerSurface`,
  `KiteVideo`, `rememberKiteVideoState` and `KiteVideoState` on an app's compile classpath (#387).
  `KitePlayerVideo` still uses both paths at runtime. An app that calls one of them directly adds
  `kiteplayer-compose-interop` or `kiteplayer-compose-video` to its dependencies.
- The deprecated `kiteplayer-phone` module is no longer built or published (#387). Its released
  versions stay on Maven Central. Depend on `kiteplayer` or `kiteplayer-compose` instead.
- `PlayerConfig { }` builds a config in a block, with nested `audio { }`, `subtitles { }`,
  `network { }`, `buffer { }` and `queue { }` blocks, so a nested setting does not need its type
  named (#388). `KitePlayer { }` builds a player from the same block. The data classes and their
  constructors stay as they were.
- HLS plays through the default stack (#209). An address that ends in `.m3u8`, an HLS content
  type, or `formatHint = "hls"` marks a playlist. A master playlist plays one variant, the one with
  the highest bitrate within the new `DemuxPolicy.maxBitrate` and `DemuxPolicy.maxVideoHeight`.
  The README's Network section lists what plays.
- `MediaIo` gains `location`, `contentType` and `openRelated`, each with a default that changes
  nothing. A reader that wraps another one by hand must pass the three on, or an HLS stream read
  through it cannot open its segments. Kotlin's `by` delegation passes them on already.
- `DemuxPolicy` gains `maxBitrate` and `maxVideoHeight`, which change its generated data-class
  methods, so recompile. `PlayerMemento.FORMAT_VERSION` is 5 because the memento stores them, and
  a build older than this one refuses a memento that this one wrote.
- `PlaybackWarning` gains `SegmentSkipped`, so a `when` that lists every warning needs the new
  branch.
- `Progress.bufferedRanges` is empty for an HLS stream, and `PlaybackStats.ioBytesTotal` counts the
  bytes of its segments and keys.
- `PlaybackWarning.HdrToneMapped` now fires on the Android GPU path of the Compose video, on the
  Android software surface and on the Compose canvas too (#23). A renderer repeats its report at
  most once a second, so every open of HDR media on the same renderer warns, not only the first.
  `AndroidSurfaceVideoRenderer` gains a `toneMapped` parameter, which changes its compiled
  constructor, so recompile.
- HDR10 and HLG show as HDR on a display that can show them (#68): through Metal on a Mac or an
  iPhone with extended range, and through `KitePlayerView` on an Android HDR display. Elsewhere they
  are tone mapped, as before. `HdrPolicy.ToneMap`, through `PlayerConfig.hdrPolicy` or
  `KitePlayer.setHdrPolicy`, keeps the old behaviour everywhere, and `PlayerSnapshot` gains
  `hdrPolicy` and `videoDynamicRange`, which says what the screen shows. `PlayerConfig`,
  `PlayerSnapshot` and `PlayerMemento` change their generated data-class methods, so recompile.
- `VideoRenderer` gains `setHdrPolicy`, with a default that does nothing, and `RendererEvent` gains
  `HdrShown`, so a `when` that lists every renderer event needs the new branch.
  `AndroidPlayerViewRenderer` gains `setDisplayHdr`, which `KitePlayerView` calls with what its
  display can show.
- A `setRenderQuality` call while media plays now reaches the renderer. Before, only the value in
  force when the renderer was attached arrived (#377).
- HDR tone mapping rolls off from the content's own peak: its MaxCLL, or its mastering display's
  peak, from the new `HdrStaticMetadata` on `PlayerStreamInfo.hdr` and `VideoFrame.hdr`. Before,
  every PQ picture was assumed to be mastered at 1000 nits, which flattened the highlights of a
  brighter master. On Android the stream's metadata also reaches MediaCodec as
  `KEY_HDR_STATIC_INFO` (#378). `PlayerStreamInfo` changes its generated data-class methods, so
  recompile.
- The Metal renderer turns a quarter-turned picture clockwise, as the display matrix says. Before,
  it turned 90 and 270 degrees the other way, so a portrait phone recording played upside down on
  macOS and iOS (#379).
- A mirrored video plays mirrored (#233). Before, a left-right mirror played upside down and an
  upside-down mirror played unflipped. `VideoFrame.mirrored` and `PlayerStreamInfo.mirrored` are
  new, and every renderer mirrors the picture left to right before it turns it. A renderer of your
  own that reads `rotationDegrees` should read `mirrored` too. MediaCodec cannot mirror what it
  writes to a Surface, so on the direct Surface a mirrored stream decodes in software.
  `AndroidGpuImageFrame` gains `mirrored`, which the Compose video applies.
- Picture in picture on Apple shows a turned or mirrored video the right way round, in a window of
  the turned shape. Before, `SampleBufferVideoRenderer` showed every picture as it is stored, so a
  portrait phone recording lay on its side in the small window. A turned or mirrored picture now
  takes one GPU pass for each frame, as text on screen already did (#380).
- On the desktop JVM, a player bound to one output mixer with `withAudioOutputDevice(id)` fails
  with `PlaybackError.AudioDeviceUnavailable` when that mixer disappears during playback, as on
  macOS. Before, it stayed Playing with no sound. The sink checks once a second that the mixer is
  still listed, so the failure comes within about a second. A player on the system default is
  unchanged (#308).
- A subtitle track whose decoder cannot open is dropped with `PlaybackWarning.TrackDeselected`, and
  the file plays without it. Before, the whole open failed. The web build has no subtitle decoders
  of the media library, so on the web a file whose default track was picture subtitles or captions
  did not open at all (#381).
- On macOS, when the last output device goes away, the `AudioDeviceChanged` warning says that no
  output is left. Before, it said that playback follows "device 0".
- A video decoder can declare its frames with `VideoDecoder.output`, a new `FrameShape`, and a
  renderer answers `VideoRenderer.accepts` (#102). At open the engine passes over a decoder whose
  frames the attached renderer cannot show. At attach it refuses a renderer that cannot show the
  running decoder's frames, keeps the renderer attached before, and warns `CommandRefused`.
  `KitePlayer.attachRendererAndAwait` returns once the attach is done and throws the new
  `PlaybackError.RendererIncompatible`, so a `when` that lists every error needs the new branch.
  Both new members have defaults, so existing decoders and renderers keep compiling and behave as
  before. The MediaCodec decoders of `kiteplayer-output` declare their frames.
- Playback can follow a clock the application owns (#91). `KitePlayer.setExternalClock` takes an
  `ExternalClock`, which answers the media position that should be audible at an instant. A small
  difference closes through a speed change of at most `PlayerConfig.externalClock.maxTrim`, 0.5
  percent by default, with the pitch kept. A jump is one precise seek. A clock that falls silent or
  stops moving leaves playback running on its own, and `PlaybackWarning.ExternalClockSilent` says so
  once. Play and pause stay with the commands. `KitePlayer.create` accepts `SyncMode.ExternalMaster`
  now. `PlayerConfig` gains `externalClock`, which changes its generated data-class methods, so
  recompile, and a `when` that lists every warning needs the new branch.
- The variants of an HLS master playlist are listed in `Tracks.variants`, as `StreamVariant`s with
  their bitrate, size, frame rate and codecs, and `Tracks.selectedVariant` says which one plays.
  `KitePlayer.selectVariant` plays another one from the current position, by opening the stream
  again on it, and keeps playing or stays paused. The choice is kept as the new
  `DemuxPolicy.variant`, which a memento stores too. `PlayerMediaSource` gains `variants` and
  `selectedVariant`, both with defaults. `Tracks` and `DemuxPolicy` change their generated
  data-class methods, so recompile (#376).
- An HLS stream changes its variant by itself (#376). It steps down when the stream reads slower
  than it plays, or when playback has waited 4 s for data, long before the 30 s stall timeout
  ends the session. It steps up when the network carries the next higher variant with half again
  to spare and the buffer is full. A step up waits 30 s after a step down, and twice as long after
  each step up that did not last. The new `PlaybackWarning.VariantLowered` reports a step down, so
  a `when` that lists every warning needs the new branch. A variant that the caller selected
  stays, and a step up never passes `DemuxPolicy.maxBitrate` or `maxVideoHeight`.
- A variant change happens in place where the variants share their segment boundaries and their
  codec (#464, #566). The stream stays open and the next segment comes from the new variant, so
  the picture changes quality with no pause. MPEG-TS segments, fMP4 segments in H.264, HEVC, AV1
  or VP9, and WebM segments change this way, and so does a DASH manifest, one of several Periods
  too. A change to another codec, profile, bit depth or dynamic range still opens the stream again.
- `MediaIo.networkBitsPerSecond` reports how fast the network delivers a reader's bytes. The
  default answers null. `KtorMediaIo` measures it on its downloads, with the time a response
  waits for the player left out, and the step up reads it (#376).
- A TTML subtitle document resolves each named style once (#408). A style that named other styles
  was followed nine levels deep for every element that used it, so a style naming itself ten times
  took six seconds for one cue, in 155 bytes of input. A loop of style names is now cut at its first
  repeat, as TTML2 counts it an error, and one document follows at most 100,000 style names.
- `openQueue` and `addToQueue` take a copy of the list they are given (#409). The player kept the
  caller's own list, so an edit to it afterwards changed the queue and every snapshot already
  published, and `next()` then read past the end of the shorter list and failed the session.
  `KitePlayerJava.openQueueAsync` and `addToQueueAsync` copy on the caller's thread, before the
  call runs on another one. A snapshot's `queue` now refuses an edit, also through the
  `java.util.List` a Java caller sees.
- A long or multi-Period DASH presentation keeps every segment its playlists list (#405). The
  reader dropped the oldest of its converted subtitle segments past 4,096 and of its joined-Period
  segments past 8,192, counting every track together, while the playlists still listed them, so
  two subtitle languages of 70 minutes lost the start of the first, and a one-hour two-Period
  presentation lost a whole video bitrate. A static presentation now keeps every address for the
  reader's life, and a live one keeps every address that a track's current or previous playlist
  lists, and lets the rest go.
- The DASH reader lets go of the initializations it read for joined Periods and MP4 subtitles
  (#407). It kept every one until the reader was gone, close included, so a live session that kept
  adding Periods grew without end. An initialization now goes once nothing still listed refers to
  it, the oldest go when all of them pass 32 MB, one that went is read again when it is asked for,
  and closing the reader lets go of all of them.
- `RenderQuality.animationUpscaler` enlarges animation with a network trained on line art and flat
  colour (#67): Anime4K v3.2's CNN x2 networks by bloc97, MIT, ported as two tiers. `Fast` runs the
  small network, for phones, and `Quality` the medium one, for tablets and desktops. The Android
  GPU renderer runs it when the picture is drawn at more than 1.2 times its own size, doubling the
  picture before the scaler takes it the rest of the way, and skips it, with one log line, on a GPU
  that cannot draw into half floats. It is off by default and costs memory, about 50 MB for a 720p
  film with `Fast`. `AnimationUpscaleDeviceTest` checks both tiers against a CPU reference and logs
  what a frame costs on the device.
- The Metal renderer runs `RenderQuality.animationUpscaler` (#421), so it works on Mac, iPhone and
  iPad as it does on Android: the picture is drawn at its own size, the network doubles it, and
  the scaler, linear light, the colour controls and the dither then run on the doubled picture. It
  runs only when the picture is drawn at more than 1.2 times its own size, and an HDR picture
  shown as HDR is scaled without it. On an Apple M2, doubling a 1280x720 picture to 2560x1440
  takes about 3 ms of GPU time a frame with `Fast` and 6 to 8 ms with `Quality`.
- `PlayerStreamInfo` and `TrackInfo` gain `dolbyVision`, null for a stream that is not Dolby
  Vision, so their constructors and `copy` change (#470). Its `DolbyVisionInfo` holds the profile,
  the level and what the base layer is on its own, so an application can show "Dolby Vision 8.1"
  and tell from `baseLayerPlaysAlone` whether every frame must be composed. `VideoFrame` gains
  `sceneMaxNits`, null by default, so a frame class of your own keeps compiling, and the
  `toneMapPeakNits` extension gives the peak a tone mapper should roll off from.
- A Dolby Vision profile 5 or 10.0 picture plays in its real colours instead of green and purple
  (#470). Its base layer is coded in Dolby's IPT colour space, so the FFmpeg decoder composes each
  frame with its RPU into HDR10 on the processor, in bands of rows across the converter's threads,
  before a filter or a renderer sees it, and every renderer that shows HDR10 shows it. That costs
  about 70 ms of one core for a 1080p frame, so 4K waits for composition on the GPU (#459). A frame
  decoded by VideoToolbox or D3D11VA is downloaded first. MediaCodec hands back the base layer
  without its RPU, so FFmpeg's MediaCodec route stands down for such a stream with a
  `HardwareDecodeUnavailable` warning and the direct MediaCodec decoder refuses it, and the
  software decoder plays it. A profile 8, 7 or 10 stream whose base layer plays alone plays it as
  before, hardware included. The HLS variant choice still prefers any other variant to profile 5.
  This needs KiteFFmpeg 0.5.0 (yuroyami/KiteFFmpeg#137).
- The software converter, which Compose's canvas and the desktop views draw through, and the Metal
  renderer tone map each Dolby Vision scene from its own peak, the RPU's level 1 metadata, held at
  most at the title's peak, instead of the title's peak alone, so a dark scene is not dimmed for
  highlights it does not have (#470). Profile 8 streams get this with no composition. A renderer
  that leaves HDR to the platform, such as Android's GPU renderer, is unchanged.
- A DASH Period whose initialization is `dvh1`, `dvhe`, `dva1` or `dvav` carries its parameter sets
  in band when Periods are joined, as `hvc1`, `hev1`, `avc1` and `avc3` already did (#470).
- A recording never costs the media it records (#471). `startRecording` used to empty the file
  at its path at once, so recording into the file playing, or into a link or another spelling of
  it, destroyed that file. A file already at the path is now left whole until the first packet is
  written, and the FFmpeg sink refuses to write over the file its source reads, so such a recording
  ends at its first packet with `RecordingStopped` and the file plays on. This needs KiteFFmpeg
  0.5.0 (yuroyami/KiteFFmpeg#146).
- `close` answers within its deadline even while a recording's file is still being written
  (#473). Finishing the recording, releasing a preloaded next item and waiting for preload builds
  still unwinding used to run on the player's own thread before the deadline started, each build
  with a deadline of its own, so a slow disk could hold `closeAndAwait` for as long as it took.
  They now run in the release the one deadline covers, after the session's workers are joined, and
  a close past the deadline reports `RuntimeCompromised` while the release goes on. A release step
  that refuses, such as a renderer that cannot take the subtitles down, is a `ResourcesNotReleased`
  warning and the rest of the session is still released (#472).
- The last closed caption of a file is shown (#480). FFmpeg's caption decoder gives a caption only
  when the screen next changes, so the caption on screen at the end of a stream stayed inside it.
  The engine now sends every subtitle decoder the null packet the SPI defines once its track has
  run out at the end of the stream, waits for what it gives before it ends the media, and offers it
  again after a seek; the FFmpeg backend's caption and image decoders pass it to KiteFFmpeg's new
  `SubtitleDecoder.drain` (yuroyami/KiteFFmpeg#149). A decoder that refuses it eight times running
  counts as drained, so it cannot hold the end of the media.
- A repeated item follows its own end with no gap (#467). Under `LoopMode.One`, or `LoopMode.All`
  with a queue of one, the item's next pass opens in the background as a gapless queue item does,
  with the tracks the viewer chose, and its first sample follows the last one on the same device.
  The status stays `Playing` and the device never stops, where each turn used to drain it, pass
  through `Ended` and `Buffering`, seek back and refill. `PlayerEvent.Ended` still fires at each
  turn, `Opened` does not, and the external subtitle files are not read again. A repeat that
  cannot take this road warns `GaplessFallback` with the item's own queue position, or -1 outside
  queue playback, and seeks back as before. An A-B loop takes the same road: each turn opens at A
  in the background and its first sample follows the last one before B in the ring, so the section
  repeats with no silence, no `Buffering` and nothing heard or shown from past B, and `Ended` fires
  only when a loop with no B wraps at the item's end. A seek inside the section, a new B or
  clearing the loop drops the waiting turn quietly, a turn that starts too near B for its next pass
  to open in time goes back to A by the seek once, and a loop that cannot take this road seeks back
  to A as before. `docs/gapless-queue.md` has the details.
- An item with video and no sound repeats, loops from A to B and joins the next silent queue item
  with no gap too (#524). With no ring to join, the picture times it: the next pass's first
  picture shows one frame period after the last picture of the one before, so a looping background
  video no longer stands still, passes through `Buffering` and seeks back at every turn. A silent
  item next to one with sound still falls back with `GaplessFallback`, as does a preload not ready
  when the pictures run out.
- A precise seek skips the frames nothing is predicted from on its way to the target, as mpv does
  (#468). They are decoded only to be thrown away, and in a stream with B-frames they are most of
  the run up from the keyframe: 12 s of H.264 with three B-frames between references decoded 78
  frames instead of 285 to reach 9.5 s, in 28 ms instead of 58. The picture at the target and every one
  after it are the same, byte for byte, and a backward step keeps decoding the frames near its
  target so its landing is still the frame before. A decoder takes the request through the new
  `VideoDecoder.skipNonReferenceFrames`, whose default skips nothing, so a platform codec decodes as
  before; the FFmpeg decoder honours it in software, and not while it decodes in hardware or runs a
  video filter.
- A transport stream with several channels, such as a DVB recording or an IPTV multiplex, plays
  one channel's picture, sound and subtitles together (#505). The player picks every track from one
  channel, the first with a picture unless the item's new `DemuxPolicy.program` names another, so
  a preferred language no longer pairs one channel's picture with another channel's sound.
  `Tracks.programs` lists the channels as `MediaProgram`s, with their number, their name, their
  provider and their tracks, `Tracks.selectedProgram` names the one that plays, and
  `KitePlayer.selectProgram` switches channel, choosing every track again from the new one. Media
  that can seek opens again at the same position, and a live sender, such as an IPTV multicast,
  joins the new channel where it is now. Media with one channel or none chooses as before. A
  `PlayerMediaSource` lists its channels through the new `programs`, empty by default, and a
  memento carries the item's channel, which raises its format version to 7.
- A `selectVariant` call that a stop or a failed recovery ended while the reopened stream refilled
  now ends with `IllegalStateException` instead of never returning (#525).
- A sound or subtitles that a transport stream starts carrying after the open join the tracks and
  play (#509), as on a UDP multicast, an IPTV channel joined between programmes or a tuner
  recording, and a channel that moves its sound to a new stream at a programme boundary keeps
  playing it. A picture does the same, as the next entry says. The new
  `PlayerEvent.TracksAdded` names the tracks that appeared. When nothing of its
  kind plays, the player chooses one by the open's rules, as mpv does, and it follows a sound that
  ran out to the stream that carries on, once the old one has played its last sample, so the
  switch cuts nothing. A viewer who turned the sound or the subtitles off keeps them off. The new
  `PlayerEvent.TrackChosenByPlayer` says each time the player chooses on its own. A
  `PlayerMediaSource` announces such a change through the new `PlayerPacket.newStreams` and
  `newPrograms`, null by default, so media whose streams never change plays exactly as before. A
  sound whose rate FFmpeg does not know yet, such as AAC listed before its first packet, opens
  instead of failing, and plays at the rate its decoder finds.
- A picture that a transport stream starts carrying after the open plays (#527), as when a radio
  service adds a slideshow or a channel joined during a break with no picture starts its programme,
  and a channel that moves its picture to a new stream at a programme boundary keeps showing it, as
  mpv does. The player chooses a picture by the open's rules when none plays, or when the one that
  plays has shown its last frame while another carries on, and plays it in place from its keyframe
  at the position, without opening the item again, so the sound and the subtitles play on untouched.
  A seek either way across such a move shows the picture that played there. A viewer who turned the
  picture off keeps it off, and choosing a picture that appeared after the open switches in place
  too. Turning the picture off while none plays now answers at once instead of opening the item
  again, so a live source, which refused it before, takes it as well.
- Turning the picture off while a sound plays happens in place too (#529), as in mpv and VLC: the
  item is not opened again, so the sound and the subtitles play on without a break, and a live
  source, which refused the choice because it cannot seek back to the position, takes it as well.
  The demux lane goes on reading the picture, so turning it back on also happens in place, from its
  keyframe at the position. The last picture leaves the screen (#530). A picture with no sound
  beside it carries the clock, so `selectTrack` now refuses to turn it off with `UnsupportedOperationException`, as it refuses to turn off the sound of a song; the
  reopen it ran before failed the player for want of a stream.
- The last picture leaves the screen when no picture plays any more (#530), as in mpv: when the
  picture is turned off while the sound plays, when an item with no picture follows one with a
  picture, when an open fails, when the player stops, and when a renderer is attached while no
  picture plays. The screen shows its background with the subtitles still drawn over it until the
  next picture arrives, and a picture that follows a picture replaces it with no blank between
  them. An item that ended, or failed while it played, keeps its last picture, as mpv does when it
  keeps a file open at its end. `VideoRenderer` gains `clearPicture`, which does nothing by
  default, so a renderer of your own keeps compiling and keeps its last picture as before; a
  renderer that throws from it is reported with `PlaybackWarning.RendererFailed` and stays
  attached.
- A file whose sound starts after its picture shows that picture, with silence, as mpv and VLC do
  (#526). Before, it opened on the picture and then jumped to the first sound sample on play, so a
  recording whose sound starts two seconds in lost its first two seconds of picture, and a seek into
  that stretch landed where the sound starts. The sound then plays in step with the picture. A sound
  that starts later than the point an in-place track change switches to is padded the same way, so
  the clock does not jump there either.
- A picture whose file says that some of its edges are not part of the image shows only the part
  that is left (#497). Matroska states this with its `PixelCrop` elements, most often to hide the
  eight padding rows of a 1088-line coded picture, and FFmpeg leaves applying it to the player, so
  such a file used to show those rows and report itself as 1920 by 1088 rather than 16:9. The
  snapshot's `videoSize`, the size event and the track list now report the size that is left, and
  every renderer draws only that part: the Android canvas, MediaCodec straight into the view's
  Surface, the GPU image path, the desktop, the web canvas, Compose, Metal, the sample buffer layer
  and the AppKit and UIKit images. The new `PictureCrop` names the hidden edges in stored pixels.
  `PlayerStreamInfo` gains `crop` and `visibleVideoSize`, so a constructor or `copy` call compiled
  against 0.2.0 must be compiled again, and `VideoFrame` gains `crop`, null by default, with
  `visibleSize` beside it, so a frame of your own keeps compiling and its picture is shown whole.
  A frame keeps its stored `size`. `KiteFFmpegVideoFrame` and `CapturedFrame` carry the crop, and a
  captured frame lays its burned-in text out for the part that was on screen. A crop that leaves
  nothing of the decoded picture is ignored with the new `PlaybackWarning.CropIgnored`, once each
  time the stream is opened. `AndroidPlayerViewRendererFactory.create` and the
  `AndroidSurfaceVideoRenderer` constructor take a geometry callback with a third parameter, the
  crop, because a decoder that writes into the Surface leaves only the view able to hide the edges,
  so a factory or callback of your own needs that parameter. This needs KiteFFmpeg 0.5.0, which
  reads the crop (yuroyami/KiteFFmpeg#147).
- The DASH reader moved from `kiteplayer-network` to the new `kiteplayer-adaptive` artifact, which
  has no HTTP client, so that `KitePlayerWorker` plays DASH in a browser with its own requests
  (#546). Every public name keeps its package, `io.github.yuroyami.kiteplayer.network.dash`, and
  `kiteplayer-network` brings the new artifact, so an application changes nothing. A build that
  names every KitePlayer artifact by hand, for a version alignment or an exclusion, needs the new
  name. `Dash.manifest` and `Dash.mediaItemFor` stay in `kiteplayer-network`.
- `KitePlayerWorker.close` ends a worker that has not answered within three seconds, and the
  commands still waiting on it fail. Before, a worker inside a read that never returned, such as
  one of a live stream that stopped growing, could not be closed (#568).
- On Android, a state change as the Activity ends no longer crashes the app from
  `keepPictureInPictureParamsCurrent`. An update for an Activity that is finishing or destroyed,
  or for a handle that was closed, does nothing (#569).

### Removed

- The Fireworks, Musical Spectrum and Muser drawings are gone from the audioviz catalogue, with
  their licences. The catalogue has 21 drawings. A name saved for one of them falls back to the first
  drawing (#390).

### Changed

- Alchemy is rebuilt as a memory field world: the waveform and the bands are written into a small
  grid that a changing flow carries, drawn sharp with iso-lines. Its drawer and flow change at a pace
  set by the music's activity (the new `Evolution` pacer), and it publishes its form through
  `Visualization.forms` (#391).
- Every shader can read a history of the waveform (`scopeHistory`) and the last hits with a place
  (`impulseA`, `impulseB`). A shader drawing that keeps a memory field also gets `fieldAt`,
  `fieldSlope` and `isoLine` (#389).

## [0.2.0] - 2026-09-29

### Upgrading from 0.0.27

- KitePlayer builds on KiteFFmpeg 0.4.0, which is not binary compatible with 0.3.0. Code that
  also calls KiteFFmpeg directly must be compiled against 0.4.0. KiteFFmpeg's own changelog lists
  its changes.
- `kiteplayer-libass` links the libass chain from KiteFFmpeg's `ass-chain-r2` release, which
  builds HarfBuzz 14.5.0 instead of 14.2.1. HarfBuzz's own notes for 14.4.0 and 14.5.0 list fixes
  for crashes and hangs with malformed fonts, which matters because a Matroska file can carry its
  own fonts. HarfBuzz 14.3.0 also changes where marks sit in some scripts, so a typeset ASS line
  can shift by a pixel from the previous release. The API is unchanged.
- Queue items now follow each other without a gap. The next item opens five seconds before the
  current one ends, and its sound follows the last sample on the same audio device, which is not
  stopped, paused or drained between the items. `PlayerEvent.Ended` and then `PlayerEvent.Opened`
  still fire per item, but the status stays Playing, with no Opening between the items.
  `PlayerConfig` gains `queue`, a `QueueConfig`: `QueueConfig(gapless = false)` keeps the old path.
  `PlayerSnapshot` gains `preloadedIndex`. Both change the generated data-class methods, so
  recompile. `PlaybackWarning` gains `GaplessFallback`, which says when an item opened the old way
  and why, so a `when` that lists every warning needs the new branch. On Android a video item
  follows too: its decoder starts at the join, so the picture holds its last frame for a moment
  (#304). `next()` near the end of an item, and the old path after a fallback for the audio
  format, play the preloaded item without opening it again (#306). `docs/gapless-queue.md` has
  the design (#75).
- A seek that was queued while an item reached its end now runs before the end is declared. The
  queue could move to the next item and drop the seek.
- On macOS, a player bound to one output device with `withAudioOutputDevice(id)` now fails with
  `PlaybackError.AudioDeviceUnavailable` when that device disappears during playback. Before, it
  went silent and stayed Playing. A bound player also no longer reports changes of the system
  default output, which it does not follow. `AudioSinkEvent` gains `Failed`, which a sink sends
  when it cannot play again, so a `when` that lists every event needs the new branch (#93).
- A screen reader now finds the video on the Compose canvas path of `KitePlayerVideo`: it says
  "Video", and its state reads as the platform views' state does, for example "Playing, 1:23 of
  4:56". `KitePlayerView` and `KitePlayerUIView` now update that state by themselves when the
  player's status or duration changes, while they are on screen. Before, the state stayed as it
  was when the player was set, unless the application called `updateAccessibilityState()`. None
  of them follows the position on every tick, so a screen reader does not speak continuously
  (#307).
- `KitePlayerVideo` and `KitePlayerSurface` gain `accessibilityVideoLabel` and
  `accessibilityStateFormat`, the same two settings the platform views have, so an app that is
  not in English can translate what a screen reader says about the video. Null keeps the English
  default. The new parameters change the compiled signatures of both composables, so recompile
  (#309).
- On the desktop JVM, `KitePlayerAwtView` now tells a screen reader that it is the video, as its
  accessible name, and what the player is doing, as its accessible description. It gains
  `accessibilityVideoLabel`, `accessibilityStateFormat` and `updateAccessibilityState()`, as the
  Android and iOS views have, and refreshes the state by itself while it is shown. Before, a
  screen reader found an unnamed canvas, and so did a Compose desktop app on the default path of
  `KitePlayerVideo` (#310).
- Swift and Objective-C: every `KitePlayer` call that can fail now declares `@Throws`, so a
  failure arrives as an error instead of ending the app (#204). The suspend calls convert any
  `Exception`. The setters, `play`, `pause`, `seekLater` and the renderer and tap calls throw on a
  closed player or a bad argument, so Swift now calls them with `try`. Java callers of
  `KitePlayer.create` handle the checked `PlaybackException`.
- `attachMediaNotification` no longer refuses a manifest without `android.permission.WAKE_LOCK`.
  It holds no wake lock then and says so through `KiteLog`, which is now public (#205).
- ReplayGain no longer raises the level of a track whose tags carry no peak, which includes
  every Opus file, and `AudioConfig.volumeCeiling` no longer widens the ReplayGain clamp. A tag
  can still lower the level. Raise the volume instead to make such a track louder (#203).
- `PlayerMemento` gains `queueOrder`, which changes the generated data-class methods. Recompile.
  `PlayerMemento.FORMAT_VERSION` is 4, and a build older than this one refuses a memento that this
  one wrote. The text form now also carries each item's title, artist and album (#214).
- `PlayerSnapshot` gains `playRequested`, which changes the generated data-class methods.
  Recompile. The media session guards now pause or duck a player that is buffering, or that is
  opening the next queue item while playing, as well as one that is playing (#226).
- A guard that paused for a call or for the screen going off no longer resumes a player that the
  listener or the application played, paused or moved on in the meantime. `KitePlayer.transportMark`
  is the count such a guard compares (#278).
- `InterruptionPolicy.duckVolume` is now a factor on the listener's volume rather than an absolute
  volume, and a duck no longer writes the volume: 0.2 plays at a fifth of whatever the listener
  set, so a duck can only make the sound quieter. `KitePlayer.setDuckLevel` is the new call behind
  it (#280).
- SubRip text in braces that starts with a backslash is now read as ASS override tags. The first
  `{\anN}` places the cue, `{\b}`, `{\i}`, `{\u}` and `{\s}` style it, and other such runs are
  no longer shown. `SubRipParser.parseCue` returns a cue with that placement, for a caller that
  used `parseCueBody` on container packets (#231).
- A WebVTT `line` percentage now anchors the cue's top edge unless its line alignment names the
  centre or the end, and a positioned cue is kept inside the picture (#229).
- `Dash.mediaItemFor` refuses a manifest whose audio sits in an adaptation set of its own with
  the new `DashUnsupportedException`, instead of playing its video silent. Live and multi-period
  manifests are refused with the same exception, which extends `IllegalArgumentException`. A
  representation that is one file now streams with range requests and seeks, and the segment
  ceiling no longer applies to it (#240).
- `RendererEvent` gains `ColorApproximated`, which a renderer publishes for colour it can only
  approximate. The engine turns it into `PlaybackWarning.ColorApproximated`. A `when` over
  `RendererEvent` that lists every case needs the new branch. The web canvas now uses it to say
  that it shows HDR without tone mapping and converts YCgCo and FCC with a guessed matrix (#228).
- `kiteplayer-ffmpeg` no longer exposes the media library's `Frame`: `KiteFFmpegVideoFrame.frame`
  and `AudioSamples` are internal. A web renderer that drew `frame` through `WebRgbaConverter`
  uses `KiteFFmpegWebPainter` instead (#97).
- `KitePlayer.create` refuses `SyncMode.ExternalMaster` with `ConfigurationInvalid`, because
  nothing follows an external clock yet. Members that nothing produced or called are removed:
  `MasterClock.External`, `PlaybackError.DecoderUnavailable`, `OutputBackend.videoRenderer` and
  `AudioSinkBuffer.writePlane`. A custom output backend or audio sink deletes its override of the
  last two, and a `when` deletes its branch for the other two. `PlaybackError.AudioDeviceUnavailable`
  was removed here too, and came back with `device` and `detail` for bound output devices (#218,
  #92).
- `setSleepTimer` throws `IllegalArgumentException` at the call for a negative fade or an `After`
  that is not in the future, and a refused A-B loop is published as `CommandRefused` (#217).
- `setAudioDelay` was documented the wrong way round. A positive value presents the picture
  earlier, which suits sound that reaches the ear early, as with mpv's `audio-delay`. Sound that
  arrives late, such as Bluetooth latency, needs a negative value. The behaviour is unchanged.
  Both delays, `SubtitleConfig.delay` and `restore` now refuse a value that is not finite or is
  more than `KitePlayer.DELAY_MAX`, one hour, either way (#219).
- `AudioPlayback.submit` is internal. It wrote straight into the ring and skipped the channel
  mix, the rate conversion, the tempo stage, the equaliser, the balance and the ReplayGain. Feed
  decoded audio through `submitDecoded`, which runs all of them (#220).
- `openQueue` now refuses to replace a session that is not Idle, Ended or Failed, with
  `IllegalStateException`, as `open` always did. Call `stop()` first. `restore` already does (#256).
- `Thumbnail` and `Waveform` compare their arrays by content, so two results with the same bytes
  or buckets are equal and hash the same (#264).
- Every JVM and Android class is Java 11 bytecode, where it was Java 21, and the JVM main code is
  checked against the Java 11 API. The API is unchanged. The KiteFFmpeg 0.4.0 jar is Java 11
  bytecode too, so the desktop JVM also runs on Java 11 (#268).
- The fixed English text an app could not change is now configurable, with the same English as
  the default. `MediaNotificationOptions.labels` names the notification buttons.
  `accessibilityVideoLabel` and `accessibilityStateFormat` on `KitePlayerView` and
  `KitePlayerUIView` build what a screen reader says. `FloatingWindowOptions.labels` names the
  desktop floating window's menu. Each options class changes its generated data-class methods, so
  recompile (#266).
- `XmlMini` and `XmlElement` in `kiteplayer-network` are internal. They are the DASH parser's own
  reader and were never meant as a general XML API. `XmlException` stays public, because
  `DashManifestParser.parse` throws it for a malformed manifest (#274).
- An external subtitle at an http or https address now gets the item's `headers` only when the
  address has the same scheme, host and port as the item's `uri`. A subtitle on another server
  gets no item header. To send headers to it, give its `SubtitleSource` its own `io`.
- The DASH door now applies `DashUrlPolicy` to every redirect before it follows it, and a request
  follows at most five redirects. Under `DashUrlPolicy.SameOrigin`, a redirect to another scheme,
  host or port fails with `DashUrlRefusedException`, and in a browser every redirect fails. Use
  `DashUrlPolicy.Default` for a CDN that redirects to another host.
- `PlaybackWarning` gains `SubtitlesNotDrawn`, so a `when` that lists every warning needs the new
  branch. The engine now holds every subtitle rasteriser to the limits in the `SubtitleRasterizer`
  companion object, such as 256 cues and four viewports of pixels in one overlay. Cues past a limit
  are not drawn, and the warning says so. When a rasteriser or a renderer throws, the subtitles are
  cleared, the warning names the failure, and playback continues. A custom rasteriser gets only
  what `SubtitleRasterizer.limitCues` keeps, and it can throw `SubtitleOverlayLimitException` to
  show part of an overlay.
- `AudioConfig` gains `upmix`, which changes the generated data-class methods, and `AudioPlayback`
  takes it as a new last constructor parameter. Recompile. `UpmixMode.Surround` plays a mono or
  stereo source from every speaker of a surround device, with the matrix its KDoc gives.
  `UpmixMode.Off`, the default, keeps the sound as it was (#181).
- `KitePlayerVideo`, `KitePlayerSurface`, `KitePlayerView` and `KitePlayerUIView` gain
  `keepDisplayAwake`, true by default: while the player plays video and the view is on screen,
  the display does not dim or lock. Android uses `keepScreenOn` and iOS the idle timer, with one
  count of holds for the app. `KitePlayerAwtView` accepts it and does nothing. The composables'
  signatures change, so recompile. Pass false to keep managing the display yourself (#238).
- Interlaced video is deinterlaced by default. `PlayerConfig` gains `deinterlace`, a
  `DeinterlacePolicy`: `Auto` runs FFmpeg's bwdif on a stream the container calls interlaced,
  `Always` on every stream and `Off` on none. A deinterlaced stream decodes in software, like any
  stream with a video filter, so under `Auto` an interlaced stream no longer takes a hardware
  decoder; pass `Off` to keep the old behaviour. `PlayerStreamInfo` gains `fieldOrder`, and both
  classes' generated methods change, so recompile. `VideoDecoderFactory` gains a `create` overload
  with the policy, which the engine calls and which defaults to the old `create`.
  `PlaybackWarning` gains `DeinterlaceUnavailable`, which the web build emits because it has no
  filters, so a `when` that lists every warning needs the new branch (#71).
- `MediaItem` gains `audioFilter`, an FFmpeg audio filter chain such as `volume=0.5` or
  `loudnorm` that every decoded audio buffer runs through, which changes the generated data-class
  methods, so recompile. It is low-level API, like `videoFilter`. The web build has no filter
  graphs, so there an item with one fails to open with `ConfigurationInvalid` (#239).
- `SoftwareReadableFrame` gains `planeFormat`, the pixel format of the planes that `copyPlane`
  reads. It defaults to `pixelFormat`, so a custom frame needs no change. A VideoToolbox frame
  reports the format of its downloaded copy there, so `captureFrame` and `encode` now work while
  VideoToolbox decodes, and such a capture holds NV12 or P010 planes (#299).
- On macOS the desktop JVM now decodes H.264 and HEVC with VideoToolbox under `HwdecPolicy.Auto`,
  as the Apple native targets do, and AV1 on a Mac with AV1 hardware. `PlaybackStats.hardwareDecode`
  names it. Such a frame reports `PlayerPixelFormat.Opaque` with a `CoreVideoPixelBuffer` surface,
  and the desktop renderers, `captureFrame` and `encode` read it through its downloaded copy. A
  custom renderer that reads planes itself uses `planeFormat`, or passes `HwdecPolicy.Off` to keep
  software frames (#237).
- `DesktopOutputBackend` and `AppleOutputBackend` gain `audioOutputDevices()`, which lists the
  devices a player can play through as `AudioOutputDevice` values, and `withAudioOutputDevice(id)`,
  which returns the backend bound to one of them. On the desktop JVM the id is the mixer name. On
  macOS it is CoreAudio's device UID, and the player stays on that device when the system default
  changes. A device that has gone away fails the open with the new
  `PlaybackError.AudioDeviceUnavailable` instead of falling back to the default. On iOS the audio
  session owns the route, so the list holds the current route and nothing else can be chosen.
  Android has no list for the same reason (#92).

## [0.0.27] - 2026-09-25

### Upgrading from 0.0.26

- On Android, replace your own content-resolver code with one call:
  `MediaItem.from(MediaIo.ofUri(contentResolver, uri), label)`. Each open gets a new descriptor
  and closes it. Bundled assets play through `MediaIo.ofAsset(assets, name)`. Both are in the new
  `kiteplayer-io` module, which comes with `kiteplayer`.
- Reading `MediaItem.openOptions`, or calling `openOption` in a `mediaItem { }` block, needs
  `@OptIn(KitePlayerLowLevelApi::class)`. Building an item with `openOptions = ...` does not. If
  the Android door replaces your raw `fd` option, you need neither.
- A raw option that a typed field also sets now refuses the open with
  `PlaybackError.ConfigurationInvalid`. Before, the raw key won without a word. The typed fields
  are `headers`, `formatHint` and the new `demux`. Set each option in one place.
- `MediaItem` gains `demux`, which changes the generated data-class methods. Recompile.
- `PlayerMemento.FORMAT_VERSION` is 3. A build older than this one refuses a memento that this one
  wrote.
- `KitePlayer.stepFrame` takes a `StepDirection`, which defaults to `Forward`. Calls in source
  compile unchanged, but the compiled signature changed. Recompile.
- `AudioConfig` gains `resampler`, which changes the generated data-class methods. The
  `AudioPlayback` constructor gains the same parameter. Calls in source compile unchanged.
  Recompile.
- `PlaybackWarning.SubtitleCharsetGuessed.detected` names one encoding, such as `Shift_JIS` or
  `EUC-KR`, where it used to say `Shift-JIS` or "a EUC or Big5 family encoding". If you match on
  it, match the new names. A custom backend can read these files by implementing the new
  `SubtitleFileParser.decode`; the FFmpeg backend already does.
- `HttpReaderPolicy` gains `maxReconnects`, `initialBackoff` and `maxBackoff`, which changes the
  generated data-class methods. Recompile. The HTTP reader now reconnects up to five times in one
  read when a connection drops. Set `maxReconnects = 0` to fail on the first drop, as before.
- `kiteplayer-audioviz` has no categories any more. `VizFamily`, `Visualization.family`,
  `VizCatalog.byFamily()` and the category argument of the drawing constructors are gone. Use
  `VizCatalog.create()`, which returns every drawing in one list. Twenty-six drawings were
  removed, so an app that saved the name of one of them finds no match and needs a fallback.

- `BufferPolicy` gains `stallTimeout`, 30 seconds by default, which changes the generated
  data-class methods. Recompile. A session whose source sends nothing for that long now ends with
  the new `PlaybackError.SourceStalled`, where it used to wait in Buffering until closed. Set
  `Duration.INFINITE` for the old wait, and handle `SourceStalled` in a `when` without `else`.
- `VideoAdjustments` gains `gamma`, which changes the generated data-class methods. Recompile.
- `MediaItem` gains `title`, `artist` and `album`, and each `KitePlayerMediaSession` gains
  `skipInterval`. Both change generated methods or signatures. Recompile.
- `attachMediaNotification` now holds wake locks while the player plays or buffers, and refuses a
  manifest without `android.permission.WAKE_LOCK`. Declare the permission, or pass
  `wakeLocks = WakeLockPolicy.None` to hold nothing, as before.
- `MediaItem.label` drops the query and the fragment, and `diagnosticsDump()` now redacts URIs and
  option values as `supportBundle()` does. A printed `PlaybackError`, `PlaybackWarning` or
  `MediaItem` shows no URL query and no header value. Read `uri` for the full URI.
- KitePlayer builds on KiteFFmpeg 0.3.0. Code that also calls KiteFFmpeg directly names a decoder
  with `DecoderId` and an encoder with `EncoderId`, apart from the format's `CodecId`.

### Added

- The `kiteplayer-io` module of input doors: files and streams on the JVM, file paths on Apple and
  Linux, content URIs and bundled assets on Android, and a bounded pipe for media that arrives by
  push.
- `MediaItem.demux`, typed settings for opening a container, and the `mediaItem { }` builder.
- `MediaItem.title`, `artist` and `album`, which the lock screen, the notification and the car show
  before the file's own tags.
- Background playback on Android with the library's own `KitePlayerMediaService` and media
  notification. The notification shows the session's custom actions, and holds the processor and
  Wi-Fi awake while the player plays or buffers (`WakeLockPolicy`).
- `skipInterval` on `KitePlayerMediaSession`, for the skip buttons on Android, iOS and the web.
- Picture in picture on the desktop JVM, in the browser and on macOS, in step with playback.
- `BufferPolicy.stallTimeout`, which ends a session whose source stops answering. Every network wait
  is bounded, and an interrupt ends a read that waits in a reader.
- `AudioConfig.resampler`, and `KiteFFmpegResampler`, which runs FFmpeg's libswresample.
- Japanese, Chinese and Korean subtitle files are read in their own encodings.
- Subtitles are placed over the whole output on every renderer, inside an optional safe area.
- `VideoAdjustments.gamma`, and stepping a paused player back one frame.
- Recording what the player reads into a Matroska file, and a timeline a profiler can open.
- Scaling in linear light on both GPU renderers, and each Metal frame's presented time.
- A warning when the default audio output changes on macOS.
- The HTTP reader reconnects a dropped read at the byte it reached, up to five times.
- 32-bit ARM Android phones get every native library KitePlayer needs, because KiteFFmpeg 0.3.0
  adds one to its Android AAR. Not yet run on a 32-bit device.
- The audio visualiser has one flat catalogue with Glitch, Fluctus, Twin Bloom and ten credited
  ports: Silk, Honeycomb, Fracture, Lines, Threads, Fireworks, Muser, Wavy Spiral, Musical Spectrum
  and Iris. A stills tool renders any drawing at chosen seconds of a real song.

### Fixed

- The position no longer jumps ahead by the paused time after a resume, and each forward step
  shows exactly the next frame.
- Video coded as RGB plays, and Identity video converts as its planes.
- A caller's descriptor is read by position, so no open moves its offset.
- VideoToolbox attaches to FFmpeg's own AV1 decoder on Apple.
- Every part of an FFmpeg source closes even when one part fails.
- A stop or a cancelled open ends an open whose reader hangs.
- The audio ring refuses to build where its counters would take a lock.
- The iOS audio session turns on again when playback resumes after a phone call.
- A signed URL's query and a request header's value no longer reach a label, a message, a
  printout or the diagnostics dump.
- The Android libass libraries are aligned for 16 KB pages whatever NDK builds them, and the
  newest NDK is picked by its version, not by its folder name.

### Changed

- KitePlayer builds on KiteFFmpeg 0.3.0, with FFmpeg 9.0.2.
- The visualiser drawings Kaleidoscope, Ocean Mist, Contour, Glitch, Nebula Field, Pipe, Alchemy,
  Neon Lo-Fi and Odyssey were rebuilt. Shatter and Ripple Well became Thin Ice, Reaction Diffusion
  and Smoke Rise became Marble, and Aurora and Aurora Field left the catalogue.
- CI builds and launches the iOS sample app, runs the tvOS, watchOS and Linux arm64 tests, and
  fails when a published artifact grows past its baseline or a hot path gets ten times slower. CI
  also has an Android emulator job for the device tests. Its emulator has not finished booting yet
  (#81), so no Android device test has run in CI.

## [0.0.26] - 2026-09-22

### Added

- `AudioVizState.framesPerSecond` caps how often the visualiser redraws; zero, the default, draws
  every display frame. Both surfaces and the director pace by it. Fixes #146.

- `KitePlayer.scanAudio` decodes an audio track a second time, without playing it, and hands
  the samples to an `AudioScanSink`. A range limits it to part of the track.
- `KitePlayer.audioClock` reports the audible position, its rate and its generation in one
  read, so a tap and a picture agree on what is playing now.
- The visualiser scans a song in the background, on half the cores and at most four, and builds
  a song map: sections, drops, breakdowns and the key. `SongMapStore.inDirectory` keeps a
  finished map between runs, so a song played before is mapped from its first note. `SongScanPolicy`
  turns the scan off. Fixes #140.
- Sections, drops and breakdowns are also detected live, and the key is estimated live, for a
  song with no map yet. Late confirmations and map events are delivered on time only.
- `VizDirector.maximumHoldSeconds` lets a long wait change the drawing on the next beat. Zero,
  the default, still waits for a musical boundary however long that takes.
- The sample carries five songs, arrows and a drag across the picture to change the drawing,
  and a random button. Fixes #141.
- `Odyssey` is one distance field made of districts. Each district is a recipe of eight fold
  steps, composed on the host from five templates and a seed drawn at launch, so two runs show
  two different worlds. The shader holds no trigonometry: the host passes cosine and sine pairs
  and unit normals. A Kotlin copy of the field screens every recipe before it is shown. See #147.
- `Neon Lo-Fi` replaces `Terrain March`: live spectrum terraces, a media-time musical horizon and
  four continuous regions. A caller that saved the name `Terrain March` still resolves to it, and
  the browser's search finds it under either name.
- `Bars`, `Mandala`, `Ocean Mist`, `Pipe`, `Plasma` and `Smoke Vortices` are rewritten as one
  drawing each, with their own controls. `Ocean Mist` keeps its live waveform outside the feedback
  buffer and owns the stereo traces `Scope` used to show.
- A control can be a switch or a named choice, and a control that does not apply is hidden.
- The browser's tiles follow the settings of the drawing they preview, and obey a lower
  `AudioVizState.framesPerSecond` cap.

### Fixed

- A flying drawing kept travelling while the player was paused, and drifted on through a
  silence. A frame now says how much is audible (`SpectrumFrame.audible`, zero while paused or
  silent), `motionRate` follows it, and every camera, ground and scrolling field moves by
  `VizRenderState.stepSeconds`, the audible share of the frame, instead of the wall clock.
  Fixes #144.
- A video track change answered before the snapshot showed the new selection, so a caller that
  read `KitePlayer.state` on return saw the track it had just turned off still selected. The
  snapshot is published before the reply, as the audio and subtitle changes already did.
  Fixes #142.
- Every drawing is driven from the music rather than from its own clock, the flash counter is
  calibrated, and quiet music stays visible.
- On Android, a hardware frame counts as presented only when the display showed it, frame
  releases are served as soon as the schedule hands them over, the Compose video view no longer
  redraws on every display refresh, and the display is asked for the stream's real frame rate.
  Fixes #137 and #138.
- The sample no longer crashes on the song buttons or on a drag off the seek bar's left edge.

### Changed

- The visualiser opens on a drawing chosen at random and the director walks a different sequence
  on every run. `VizDirector`'s seed is random unless one is given. Fixes #145.

- `VizDirector.current` is Compose snapshot state, so a control that names the drawing on
  screen follows the director. The signature is unchanged. Fixes #143.
- Breaking: `rememberAudioVizState` takes a `songScan` policy and a `songMapStore`, both with
  defaults, and `SpectrumAnalyzer.feed` and the `VisualizerSurface` composables are gone. The
  analysis runs on calibrated power with one shared gain and timed events; the numbers a
  drawing reads changed meaning, and a drawing written against 0.0.25 needs its thresholds read
  again.
- The catalogue is 46 drawings, down from 78. These 34 are gone: Acid Tunnel, Blackout,
  Cathedral, Dance of the Freq, Drain, Equaliser, Fire Storm, Hex Shaft, Hyperdrive, Implosion,
  Ionizer, Lock On, Mandelbox, Menger, Neon City, Piston, Plasma Field, Radar, Rainbow Bar, Riot,
  Ripple, Scope, Spikes, Stable Fluids, Starfield, Strands, Strobe Web, Terrain, Terrain March,
  Tunnel, Vortex, Wave, Wireframe and Wormhole. Only `Terrain March` has a replacement that
  answers to its old name. A caller that stored any other name finds nothing and must fall back
  to the first drawing in the catalogue. Every removed class was internal, so no published symbol
  changed.
- The sample opens on `Alchemy` or `Bars`, chosen at random, because `Menger` is gone.

## [0.0.25] - 2026-09-15

### Added

- On the web, `KitePlayerMediaSession` mirrors the player into the browser's media session, so the
  media keys, a headset and the system's media overlay can control playback. Browsers show it only
  while a page plays through an audio or video element, and KitePlayer plays through Web Audio.
- On the desktop JVM, `KitePlayerMediaSession` exists and reports `isAvailable` as false, so the
  same session code compiles on every platform.
- Both samples build the media session and attach the interruption and background handling. The
  Android sample keeps the song playing when the screen locks. Fixes #77.

### Fixed

- On Android 13 and newer, the audio visualiser crashed with "Software rendering doesn't support
  RuntimeShader" when a warp drawing or a shader drawing rendered into its echo buffer. On a
  bitmap canvas those drawings now take the path Android 12 and older take: the warp becomes a
  plain echo, and a shader drawing shows its fallback. Fixes #135.
- On Android, a stalled stream showed as paused on the lock screen. It now shows buffering, and
  the playback state is written only when the lock screen would otherwise be wrong.
- On iOS, the now playing card was rebuilt five times a second. Its text and artwork are written
  when they change, a live stream is marked live and gets no scrub bar, and a toggle while
  buffering pauses.
- Two CoreAudio sink tests failed in CI when the audio device started late. Fixes #133.

### Changed

- Breaking: `MediaSessionState` takes a `phase` (`Playing`, `Paused`, `Buffering` or `Stopped`)
  in place of its playing flag, plus a new `hasVideo`. Code that builds or copies one needs the
  new parameters. Reading `playing` works as before.
- Code comments explain what the old planning codes meant instead of citing them. Fixes #134.

## [0.0.24] - 2026-09-12

### Added

- `MediaIo.ofBytes(bytes)` opens media held in memory without copying the array. Each open gets
  an independent, seekable reader. `MediaItem.from(io, label)` builds the item in one call. Fixes #43.
- `kiteplayer-audioviz` is a new, optional audio visualiser for files with no picture: 78 drawings
  in 11 families, palettes, and a director that changes drawings on the song's phrases. Show
  `KiteAudioViz` in place of the video when `PlayerSnapshot.isAudioOnly` says so;
  `rememberAudioVizState(player)` feeds it from `KitePlayer.attachAudioTap`, so the picture follows
  the sound through seeks and track changes. `AudioVizBrowser` and `AudioVizSettings` are ready-made
  panels for picking and tuning drawings. It draws on Android, iOS and the desktop JVM, and the
  toolkit the drawings are written with is public behind `@AudioVizAuthoringApi`.
- `KitePlayer.attachAudioTap` hands every block of decoded audio to an `AudioTap` on its way to the
  speaker, with the time it plays at, so a level meter or a visualiser can show the sound that is
  actually playing. A seek, an audio track change or a new audio path arrives as
  `onDiscontinuity`, and a tap that throws is detached and reported as
  `PlaybackWarning.AudioTapFailed`; playback carries on.
- Playback now behaves when the platform takes the sound away. A call, another app, or the
  headphones coming out pauses or lowers the volume, and playback resumes afterwards only when
  this policy was the one that paused it. Attach it with
  `KitePlayerPlatform.attachInterruptionHandling`.
- Video decoding stops while the application is in the background, through
  `KitePlayerPlatform.attachBackgroundHandling`. Three policies: keep the sound and park the
  picture, pause everything, or do nothing.
- `KitePlayerMediaSession` mirrors the player into the platform's own media session, so the lock
  screen, the headset buttons, the car and the iOS now playing card all work. Android hands out a
  session token for the application's own notification.
- iOS picture in picture works. `SampleBufferVideoRenderer` draws into the layer a controller can
  take, and `KitePlayerPictureInPicture` drives the small window.
- On Android, `keepPictureInPictureParamsCurrent` keeps the window's parameters matching what is
  playing, and `enterPictureInPicture` opens it. Auto-enter used to stay off for a whole session
  when the parameters were built while paused.
- `inspect(media, backend)` reads a file's length, tracks, chapters and metadata without opening
  playback, and without an output device.
- `captureFrame(withSubtitles = true)` returns a screenshot carrying the subtitles that were on
  screen, laid out for the frame's own size. `SubtitleOverlay.drawOver` burns them in.
- A memento now carries balance, the equaliser, and every picture and subtitle setting. Its text
  form is version 2 and still reads version 1.
- The playback stats report the bit rate the container declares, beside the measured throughput.
- The player says when a container's header disagrees with its own decoder, naming the stream, the
  field, and both values.
- An external subtitle can be read from an http or https address, or through a reader the caller
  supplies as `SubtitleSource.io`. The parent item's headers travel with the request.

### Fixed

- Backward seeks initially ask FFmpeg to land within two seconds of the target. If the container
  refuses that window, one unrestricted retry preserves playback across sparse keyframes. Fixes #35.
- A stereo file played silent on a mono device, and 5.1 content lost its dialogue on a quad
  device. Every channel now reaches a speaker when folding to a smaller layout.
- YCgCo video was converted with the BT.709 matrix, so its colours were wrong on every path.
- On Metal, turning debanding on also moved the chroma planes, and turning it off applied no
  siting correction at all. Chroma is now placed from the container's declared siting.
- The last subtitle of a file is no longer cut off: the session waits for a cue that outlives the
  last frame, bounded at ten seconds.
- WebVTT `position`, `line` and `size` settings are honoured instead of being read and discarded.
- On Android, a playing `KitePlayerView` could freeze the app long enough for Android to report it
  as not responding when the view changed size, for example as the next file opened. A new or
  resized Surface no longer waits for the frame being drawn, and a destroyed one waits one second
  at most.
- On Android, `KitePlayerView` ignored brightness, contrast, saturation and hue when the video was
  decoded in software. They now apply to every frame it draws.

### Changed

- The audio visualiser reuses scene pixels, texture uploads and drawing buffers, and adapts trail
  resolution to frame cost. Bloom uses a filtered image pyramid. The measured desktop results and
  their limits are recorded in `kiteplayer-audioviz/PERFORMANCE.md`.
- Breaking: `kiteplayer-mobile` is gone. It held no code of its own and only re-exported
  `kiteplayer`, so two coordinates named one artifact. Depend on `kiteplayer` instead; the
  package `io.github.yuroyami.kiteplayer.mobile` and everything in it are unchanged and still
  resolve. The versions already on Maven Central stay there.

- The Compose artifacts depend on Compose Multiplatform 1.12.0 instead of 1.12.0-rc01. The
  build moves to Gradle 9.7.1 and the Android Gradle Plugin 9.4.0.

- Breaking: `MediaItem.io` is typed `MediaIoFactory` rather than a bare lambda. A lambda at the
  call site still converts, so existing code compiles unchanged.

- Breaking: an item carrying the `fflags=fastseek` or `usetoc` demuxer options is refused where it
  is built. Both break exact seeking on MP3, and the engine owns that strategy.

- An external subtitle that cannot be read now warns `SubtitleSourceUnreadable`, naming the
  address and the reason, instead of arriving as a track deselection with a sentence in it.

## [0.0.23] - 2026-09-06

The default playback packages now include HTTP/HTTPS transport and the libass subtitle
typesetter. Compose applications can use one complete dependency, while custom applications can
select presentation independently. KiteFFmpeg stays at 0.2.0.

ASS and SSA subtitles now render through libass on Android, iOS, macOS, Linux, Windows, the
desktop JVM and the web: moving signs, animated transforms, karaoke fills, clips and drawings all
draw as authored, and they re-render every video frame while they move. Fonts attached to a
Matroska file are loaded for the track, and an application can add its own. The built-in Kotlin
styling remains the fallback where no typesetter is installed.

### Upgrading from 0.0.22

- For complete Compose playback, use `io.github.yuroyami:kiteplayer-compose:0.0.23`.
  `kiteplayer-compose-ui` now supplies presentation only. Existing consumers that also use the
  default factory must switch to `kiteplayer-compose` or add `kiteplayer` alongside the UI module.
- `kiteplayer-mobile` remains a convenience alias. Default factory and renderer binding package
  names are preserved even though their implementations moved into dedicated modules.
- `NetworkConfig` gains `autoResolve`, default true, changing generated data-class method
  signatures. Recompile consumers. Set it false to preserve backend-only URI handling when no
  explicit resolver is configured.
- `AndroidPlayerViewRendererFactory.create` takes a third callback, `onScaleMode`, so a renderer
  adapter can tell the view which scale mode is ruling. A custom Android adapter must add the
  parameter; the bundled one already does.
- `MediaIoResolver` keeps its original abstract method and gains a default overload accepting
  per-item headers. Existing Kotlin implementations remain source compatible; recompile them.
- Installed transport providers are selected automatically by both default and direct core
  factories. Explicit byte sources and resolvers retain precedence. Native/web discovery depends
  on the pinned Kotlin toolchain and its initialisation behaviour.
- `kiteplayer-libass` is now published and included by `kiteplayer`, `kiteplayer-mobile` and
  `kiteplayer-compose`. An ASS or SSA track is typeset by libass when the module is present.
  `SubtitleConfig.typesetting = false` keeps the built-in styling. `SubtitleConfig` also gains
  `fonts`, and `PlayerSnapshot` gains `subtitleTypesetter`; both change generated data-class
  method signatures, so recompile consumers.
- `SubtitleStyleOverride` does not apply to a typeset ASS track. The authored typesetting is drawn
  as written; the viewer's size (`setSubtitleScale`) and position (`setSubtitlePosition`) still apply.
- The desktop JVM jar bundles the libass adapter for macOS arm64, Linux x64, Linux arm64 and
  Windows x64. On another desktop the player warns once with `TypesetterUnavailable` and keeps
  the built-in styling.
- On the web, libass is a separate module, `kiteass.mjs` beside `kiteass.wasm`, hosted by the
  page the way the codec module is. Both files come as the `web` zip attached to the wasmJs
  artifact (`kiteplayer-libass-wasm-js-0.0.23-web.zip`); unpack it beside `index.html`. The first
  ASS track loads `./kiteass.mjs` on its own; `KiteLibassWeb.load(url)` or
  `KiteLibassWeb.attach(module)` covers a page that hosts it elsewhere. There is no system font in
  a browser: supply fonts as container attachments or through `SubtitleConfig.fonts`.

### Added

- `kiteplayer`, the complete non-Compose playback entry point, and `kiteplayer-view-bindings`,
  which supplies renderer adapters without depending on playback construction or networking.
- Publishable `kiteplayer-network` artifacts and automatic HTTP/HTTPS provider registration.
- An opt-out for automatic transport discovery and per-item header forwarding to resolvers.
- `kiteplayer-libass`, published for Android (arm64-v8a, armeabi-v7a, x86_64), iOS, macOS,
  Linux, Windows, the desktop JVM and the web, with libass 0.17.4, HarfBuzz, FreeType and FriBidi
  linked in. Typeset ASS tracks re-render per video frame, so animated typesetting moves (#37,
  #38, #39, #124).
- `SubtitleTypesetter`, `SubtitleTypesetterProvider` and `SubtitleTypesetters` in the core
  service interfaces, so another typesetting engine can be installed the same way.
- `PlayerMediaSource.attachments` and `MediaAttachment`: the FFmpeg source exposes Matroska
  attachments, and attached fonts reach the typesetter before the track opens.
- `SubtitleConfig.typesetting`, `SubtitleConfig.fonts` and `SubtitleFont` for opting out of
  typesetting and for supplying fonts from the application.
- `PlayerSnapshot.subtitleTypesetter` names the engine drawing the selected subtitle track.
- A typesetting corpus test that renders each script whole and streamed and requires identical
  bytes, the exit criterion of the libass work (#40).

### Changed

- `kiteplayer-compose` is the recommended complete Compose entry point, including playback,
  networking, both renderers and their switcher. Android apps can still use XML views alongside it.
- `kiteplayer-compose-ui` no longer pulls in the default player factory or network stack.
- Automatic HTTP readers own their clients, including cleanup after a failed open.
- Installation examples identify alternative entry points and explain the subtitle dependency path.
- The libass module's C driver is shared by every binding, so the Kotlin/Native, JNI and web
  paths cannot disagree about a pixel; the change detection now also notices a picture that
  emptied or came back, which libass' own verdict does not report after a cleared track.
- The web renderer uploads a subtitle overlay in one crossing per image instead of one JavaScript
  call per byte, which is what makes per-frame typesetting affordable there.
- API documentation still builds on push; website deployment now requires an explicit workflow run.

### Fixed

- URLs without a path hide their hostname and embedded credentials in diagnostic output (#115).
- Replacing a sleep timer during its fade restores normal volume (#121).
- SRT/WebVTT files with many zero or reversed duration cues avoid quadratic processing while
  preserving their repaired cue timing (#120).
- Per-item HTTP headers reach the automatically selected HTTPS transport (#49).
- `setVideoScale` changes the picture on the Android `KitePlayerView`. The view sized its
  Surface from the video's own shape, so fill and stretch looked like fit, and with a hardware
  decoder writing straight into that Surface there was nothing else to change. The view now
  sizes the Surface from the mode and crops the overhang, and subtitles stay inside the view.

## [0.0.22] - 2026-09-04

The first release after the first one. Audio grew an equaliser, a loudness meter, balance and
ReplayGain. The queue can be edited while it plays. Subtitles gained a second track and a style
override. There is a sleep timer, chapter navigation, position markers, and a way to save where
playback was and put it back.

```kotlin
implementation("io.github.yuroyami:kiteplayer-mobile:0.0.22")
implementation("io.github.yuroyami:kiteplayer-compose-ui:0.0.22")
implementation("io.github.yuroyami:kiteplayer-core:0.0.22")
```

This release needs [KiteFFmpeg 0.2.0](https://github.com/yuroyami/KiteFFmpeg/releases). Gradle
pulls it in for you.

### Upgrading from 0.0.21

- **On desktop, the default render path is the native view, and Compose content drawn over the
  video does not receive clicks there.** This has been true since 0.0.21 and was never written
  down. macOS routes a click to the topmost native view, so a control that overlaps the picture is
  painted and never pressed. Either put those controls in a borderless window owned by the video
  window, or ask for `KiteRenderPath.ComposeCanvas` explicitly, which takes input normally at the
  cost of following the UI's frame rate. Controls beside the video are unaffected. Android and iOS
  are unaffected.
- **`AudioConfig`, `PlayerConfig` and `PlaybackStats` gained fields**, so their generated `copy()`
  signatures moved. Named arguments keep working. A positional `copy()` on any of the three needs
  a recompile, and probably an edit.
- **Nothing else asks anything of you.** KiteFFmpeg moves to 0.2.0 underneath, and nothing here
  calls the one API it broke.

### Added

Audio:

- **A ten band equaliser.** `EqualizerSettings` with per band gains and a preamp, set live through
  `player.equalizer` or up front in `AudioConfig`. A flat setting costs nothing: the stage is
  skipped entirely.
- **Stereo balance**, through `player.balance`, from full left to full right.
- **ReplayGain.** `AudioConfig.replayGain` honours the loudness the encoder already measured, with
  a preamp and a fallback for files that carry no tag. It cannot clip: the gain goes through the
  same limiter as the volume boost.
- **Volume above 1.0**, up to 2.0, through a limiter that lives with the gain rather than after it.
  `AudioConfig.volumeCeiling` sets the ceiling.
- **A loudness meter.** `LoudnessMeter` answers integrated loudness to ITU-R BS.1770-4, the same
  number EBU R128 and ReplayGain 2.0 are defined against, plus the sample peak and how many blocks
  survived the standard's two gates. `AudioAnalysis.measureLoudness(item)` measures a whole file in
  one call, for a normalise pass before playback starts.
- **The Android audio session id** reaches the application through `player.platformSessionId`, so
  the platform equaliser and visualiser APIs can attach to it.
- **A warning when a decoder changes format mid stream**, as
  `PlaybackWarning.AudioSourceFormatChanged`, carrying the old and new sample rate and channel
  count.

Playback and the queue:

- **Edit the queue while it plays.** `addToQueue`, `removeFromQueue`, `moveInQueue` and
  `clearQueue`, all safe against the item currently playing.
- **Shuffle**, as an order laid over the queue rather than a reorder of it, so turning it off puts
  the original order back. `setShuffle(enabled, seed)`.
- **Chapter navigation**, `nextChapter()` and `previousChapter()`.
- **Markers that fire on crossing.** `setMarkers(list)` and `PlayerEvent.MarkerReached`, for
  chapter art, ad breaks or anything else pinned to a position.
- **A sleep timer.** `SleepTimer.After`, `SleepTimer.At` or `SleepTimer.EndOfItem`. It fades the
  volume down, pauses, then gives the level back, so resuming is not silent.
- **Save and restore where playback was.** `player.memento()` returns a `PlayerMemento` with the
  item, position, tracks and speed; `player.restore(memento)` puts it all back. Serialise it and
  you have resume across app launches.
- **Turn video off without closing the file.** `setVideoEnabled(false)` parks video decoding in
  place and resumes it where it was, with no reopen and no seek. Use it for audio only playback of
  a video file, or when the window is hidden.
- **Two players in one process**, proven by a test rather than assumed.

Subtitles:

- **A second subtitle track**, drawn at the top of the frame, through
  `selectSecondarySubtitle(trackId)`. For a translation over the original, or dialogue over signs.
- **A style override**, `SubtitleStyleOverride`, with a background box, on all three rasterisers.
- **The cues showing right now**, published as `player.subtitleCues`, so an application can render
  them itself or show them somewhere other than over the video.

Snapshots and analysis, in `kiteplayer-ffmpeg`:

- **Encode a captured frame** to PNG or JPEG in one call: `frame.encode(SnapshotFormat.Png)`.
- **Thumbnails at positions**, scaled and encoded in one call, through `Thumbnails`. For a seek bar
  preview strip or a chapter grid.
- **A waveform of any item**, peaks and RMS per bucket, through `Waveforms`.
- **A typed filter chain** attaches to a media item without the low level opt in.

View and platform:

- **A secure surface flag** on the Android view, `KitePlayerView.secure`, which blocks screenshots
  and screen recording of the video.
- **Picture in picture parameters**, `KitePlayerView.pictureInPictureParams(...)`, and an honest
  capability answer from `KitePlayerPlatform.supportsPictureInPicture`.
- **The video announces itself to screen readers**, through `accessibilityStateText(...)` and
  `DEFAULT_VIDEO_ACCESSIBILITY_LABEL`.
- **Renderers report the display's refresh interval**, and the Android renderer asks the display to
  match the video's frame rate.
- **A frame presented event**, `PlayerEvent.FramePresented`, best effort on every platform that can
  observe one. Off by default; turn it on with `PlayerConfig.frameEvents`.

Diagnostics:

- **A structured log sink.** `KiteLog.installStructured(sink)` delivers events as a name and a map
  of fields instead of a formatted line, so they can go straight into an existing logger. URIs are
  redacted by default; `KiteLog.redactUris` turns that off.
- **Five new numbers on `PlaybackStats`**: `ioBytesTotal`, `ioBytesPerSecond`, `decodeTimeP50`,
  `decodeTimeP95` and `presentLatenessP95`.

### Changed

- **KiteFFmpeg 0.1.0 to 0.2.0.** The binary break in the three `copy()` signatures above is
  deliberate on a 0.x library.

### Fixed

- **Seeks are roughly twice as fast.** A paused seek used to spend almost all of its time waiting
  rather than reading: five workers parked one after another, each sleeping out its own 50 ms poll,
  and the landed frame was then noticed at another 50 ms interval. Now every worker is asked to
  park before any acknowledgement is awaited, and the waiters are woken rather than polled.
  Measured on real media, p50: keyframe seek 207 ms to 86, precise 257 to 102, keyframe then
  refine 425 to 199.
- **An idle worker wakes on the park request** instead of sleeping out its poll interval first.
- **A zero frame request silences the audio buffer** on Apple output. CoreAudio can ask for zero
  frames, and the buffer was handed back untouched, so a host that renders it anyway replayed the
  previous period of audio.
- **The cue lookup binary searches instead of scanning from the start.** Free on a film with a few
  hundred lines, not free on a dense typeset ASS track running to about seventy thousand cues,
  where every subtitle pass near the end cost seventy thousand comparisons.
- **The subtitle parsers survive two thousand mutations of every fixture.**

## [0.0.21] - 2026-08-31

KitePlayer's first public release.

KitePlayer is a media player for Kotlin Multiplatform, written in Kotlin from the ground up. It does not wrap ExoPlayer, AVPlayer or libmpv: the engine is pure Kotlin in `commonMain`, so seeking, A/V sync and state behave identically on every platform. Decoding is FFmpeg, through [KiteFFmpeg](https://github.com/yuroyami/KiteFFmpeg), and FFmpeg is compiled into the artifacts, so there is nothing to install and no build setup.

All coordinates are `io.github.yuroyami`, all at `0.0.21`, all added to `commonMain.dependencies`:

```kotlin
// Android + iOS, the default stack: player, decoders, audio, native video view.
implementation("io.github.yuroyami:kiteplayer-mobile:0.0.21")

// Building your UI in Compose? This adds the video composable, and lets you
// switch between native-surface and Compose-drawn rendering at runtime.
implementation("io.github.yuroyami:kiteplayer-compose-ui:0.0.21")

// Just the engine, bring your own decoder and output. Depends only on coroutines.
implementation("io.github.yuroyami:kiteplayer-core:0.0.21")
```

Twelve modules are published in total, two of them the deprecated umbrellas; the [README](https://github.com/yuroyami/KitePlayer#modules) maps each one to what it is for.

### Added

- Playback: open, play, pause, seek (exact, or keyframe-then-refine so scrubbing feels instant), frame stepping, A-B looping. Playlists with next and previous: each item opens as the last one ends; a gapless handoff is not there yet.
- Speed from 0.25x to 4x with pitch preserved, or unpreserved for the tape effect.
- Picture control: fit, fill, stretch, brightness, contrast, saturation, hue, forced aspect, zoom and pan, all live.
- Subtitles: SubRip, WebVTT and SubStation Alpha, styled, positioned and delayed live; external files loadable mid-playback.
- Tracks and chapters: selection, chapter navigation, container metadata.
- Screenshots, live renderer swapping, typed errors instead of silent failures, and four `Flow`s (`state`, `progress`, `stats`, `events`).
- Hardware decode where the platform has it: VideoToolbox on Apple, MediaCodec on Android, with software fallback proven on real files.

### Where it runs

Plays real media on Android, iOS, macOS arm64, desktop JVM (macOS arm64 host) and Linux. Windows x64 builds and links but has not been run.
