# Network streams

HTTP and HTTPS work as soon as `kiteplayer-network` is on the classpath, and every standard entry
point includes it. You do not build a resolver or a Ktor client. This page describes how the player
reads HTTP, HLS, DASH, radio and SRT streams, and how it recovers when the network drops.

## HTTP

- Android and the JVM use OkHttp with the platform trust store, and Apple uses NSURLSession.
- `MediaItem.headers` reach whichever transport the player selects.
- `MediaItem.headers` stay on the item's own server when a request is redirected. A redirect on
  that server keeps them. A redirect from `http` to `https` on the same host and the default ports
  keeps them too. A redirect to any other scheme, host or port drops them, and they do not come
  back if the redirects return to the item's server. To send a header to every server, set it in
  the `headers` of a `KtorMediaIoResolver`. In a browser, the browser follows redirects and applies
  its own rules. FFmpeg's own `http` protocol, which reads plain `http` when no resolver answers,
  keeps the headers on a redirect. It would also send them to every server that an HLS playlist names,
  so an HLS item with headers fails there with `ConfigurationInvalid`. Add `kiteplayer-network` for it.
- An address can hold a login, `http://user:password@host/film.mkv`, with special characters written as `%XX`. The
  player sends it as a Basic login, and answers a server that wants HTTP digest, with MD5 or SHA-256. It then
  uses digest for each further request to that server. The first request still carries the Basic login, so use
  `https` where others can read the network. A login never goes to another server.
- Your app declares the `INTERNET` permission. Your app's own policy decides about cleartext
  HTTP. Also declare `ACCESS_NETWORK_STATE`, which Android grants at install, and the provider of
  `kiteplayer-network` that keeps the application context, or call `KitePlayer.install(context)`. The
  [module contract](module-contract.md) shows the manifest lines. With these, a player that waits
  for the network hears at once when the network comes back.
- When the network stays down longer than the reader's reconnects, the item fails. With
  `NetworkConfig.recovery = NetworkRecovery()`, the player waits for the network instead, for up to
  `maxWait`, and `PlayerSnapshot.reconnecting` says so. When the network comes back, the player
  opens the item again where it was, or at the live edge. `NetworkRecovery.status` tells the player
  that the network is back, and by default the network module watches the platform for it.
  Recovery is off by default.
- In a browser, a player on the page's own thread plays network media once
  `KiteWebModules.loadAsyncCodec()` has loaded an async codec module, whose reads wait without
  blocking the page. `KitePlayerWorker` plays it from a web worker (see the
  [web setup](setup.md#web)). It reads a single file with range requests, and it plays
  HLS and DASH too. The worker reads through the async codec module as well, so a live stream that
  waits for its next segment leaves the worker free to decode and draw. `WorkerOptions.config` gives it a `PlayerConfig`, so the preferred
  languages, the buffering and the network recovery reach the worker's player. On the page's
  thread without an async codec module, fetch the file and play it from memory with
  `MediaItem.from(MediaIo.ofBytes(bytes), label = name)`.

## HLS

HLS plays through the same transport. An address that ends in `.m3u8`, an HLS content type from
the server, or `formatHint = "hls"` marks a playlist. When none of those does, the first bytes do:
a playlist starts with `#EXTM3U`, so one behind an address with no extension, sent as text or as
bytes, plays too.

An interstitial, a date range that asks for another asset in the middle of the main content, is
reported as a timed event, and the player plays its asset there and then resumes the main content,
as [Interstitials](interstitials.md) describes (#1010).

- A master playlist plays one variant: the one that `DemuxPolicy.variant` names, or else the one
  with the highest bitrate within `DemuxPolicy.maxBitrate` and `DemuxPolicy.maxVideoHeight`.
  `Tracks.variants` lists the variants, and `KitePlayer.selectVariant` plays another one from the
  current position.
- A stream from a server starts with the best of those that the network carries with a third of its speed to spare, or with the
  lowest one. The player goes by the speed that the players of the app measured last on this kind of network, free or paid by the
  amount, and by 2 Mbit/s before the first measure. A stream that started low then goes straight to the best quality that fits.
  `PlayerConfig.startQuality` sets this, null starts with the best quality at any price, and `KitePlayer.measuredStartQuality`
  gives the figures to store for the next run of the app. A server on the device itself has no network, so its streams start with the best.
- Where a size comes in several codecs, the player takes the newest one that the device decodes in hardware, which needs
  less data and little battery (#1695). A size that only the processor decodes plays just when nothing else fits, or when you
  select it. The player asks the device while the stream opens and keeps the answers: the decoder list on Android, VideoToolbox on
  Apple platforms, the browser, and the graphics driver on the desktop. Where it cannot tell, the bitrate decides as before.
  `PlayerConfig.videoCodecOrder`, such as `listOf("hevc", "avc")`, sets your own order, and an empty list leaves the codec out of
  the choice. A step to another quality stays in the codec that plays, unless only another codec has the bigger picture.
- The choice follows the screen. Under `HdrPolicy.Auto`, an HDR version plays on a display that
  shows HDR as HDR, and the SDR one plays elsewhere. The player does not choose a variant larger
  than the smallest one that fills the view, so a phone does not fetch 4K. The cap rises when the
  view grows. The player reads the display and the view from the attached renderer at each open
  and each step. Set `DemuxPolicy.fit` to choose the cap yourself, or `VariantFit()` for no cap.
  A DASH manifest's transfer characteristics property counts as HLS's `VIDEO-RANGE`.
- `PlayerSnapshot.sessionData` lists the `EXT-X-SESSION-DATA` entries of the master playlist: the id, the value, the language and the
  address of each, with the playlist's variables filled in. The player does not read an address by itself.
  `KitePlayer.loadSessionData` reads it as a segment of the stream is read: with the item's login and headers on the item's
  own server, and for a playlist on disk only from the folder of that playlist.
- Where every variant has a `SCORE`, the one that the service scores highest plays among those that fit, in place of
  the one with the highest bitrate. A screen that shows HDR gets the version with Dolby Vision or HDR10+ on top of
  the same picture (`SUPPLEMENTAL-CODECS`). A flat picture plays before a 3D or a 360 degree one, which
  `StreamVariant.isStereo3d` and `degrees` tell apart. A variant whose `REQ-VIDEO-LAYOUT` has a word the player does
  not know is left out.
- The player steps down when the stream reads slower than it plays, or when playback has waited
  4 s for data. `PlaybackWarning.VariantLowered` says so.
- The player also steps down when the device cannot decode the quality in time: when it loses one picture in five for
  4 s while the data is there, or when the pictures fall half a second behind the sound. It takes a smaller picture, fewer pictures in a second or an older codec. What failed is
  not chosen again by any player of the app until the app ends, and a quality that you selected stays.
- The player steps up when the network carries one and a half times the bitrate of the next higher
  variant and the buffer holds its target. The network reader measures that rate on its downloads,
  and reports it through `MediaIo.networkBitsPerSecond`. With a reader of your own that answers
  null, the player steps up once from a low start, by the speed of its reads, and never again.
- A step up waits 30 s after a step down, and twice as long after each step up that did not last,
  up to 5 minutes.
- A step to a variant that cannot be opened is not made: the variant that plays goes on, the player
  warns `VariantUnavailable`, and it leaves that variant out for 60 s. `selectVariant` throws then.
- A variant that you selected stays. A step up never passes `DemuxPolicy.maxBitrate`,
  `maxVideoHeight` or the fit, and never moves between SDR and HDR.
- `PlayerConfig.variantPolicy` puts a rule of your own in place of the player's, as below.
- MPEG-TS and fMP4 segments, byte ranges, AES-128 keys, separate audio and subtitle renditions, and
  live playlists play. A finished playlist can seek, and a live one seeks inside the window of
  segments it lists ([Seeking back in a live stream](live-window.md)). A rendition's `NAME` is its track's title,
  and its `DEFAULT`, `FORCED` and accessibility `CHARACTERISTICS` set the track's flags.
- The player downloads only the audio rendition that you hear, so a stream with six languages does
  not pay for five that nobody hears. A switch to another language reads it from the moment
  playing: the picture and the old language go on until the new one is there, usually within a
  second, and the reads go back once over what they had read ahead. A file switches instantly.
- A sound or subtitle track whose playlist does not load is not in the track list, and
  `PlaybackWarning.TrackUnavailable` says which one and why. The film plays on.
- A quality whose playlist or first header does not load gives way to the next one at the open, with
  `VariantUnavailable`. So does a quality whose every sound is missing, when another quality has a sound of its own.
  With no sound anywhere, the film plays silent and `TrackUnavailable` says why.
- A live playlist that the server had and then answers with 404 or 410 is asked for again, until
  `BufferPolicy.stallTimeout` is nearly over. `PlaybackWarning.PlaylistMissing` says so.
- A live stream that ran dry waits until it holds the distance from the edge that it asks for, its `HOLD-BACK`
  or three target durations. Each further stop within a minute adds a third of that, three times at most.
- A segment of a live DASH stream that is not there at its time is asked for again for up to ten seconds, or
  until the one after it is there.
- A live playlist that starts again from a lower number, as after a restart of its encoder, plays on from
  three segments before its new end, and `PlaybackWarning.LiveStreamRestarted` says so. A low-latency
  playlist does not do this yet. When the sound and the picture count their segments from different numbers and
  one of them ended earlier before the restart, the sound can jump back by that much at the restart.
- The player skips a segment that it cannot read, and `PlaybackWarning.SegmentSkipped` says so. A segment
  that is empty, that is a web page such as a login page, or that holds no media counts as one too.
  When the last segments of a stream fail, the stream ends with `PlaybackError.SourceUnavailable`, after
  everything that was read. One or two segments at the end that the server does not have, with an answer
  of 404 or 410, are skipped like any other, and the stream ends as usual.
- A segment that an HLS playlist marks as missing with `EXT-X-GAP` is never asked for. The player takes it from
  another quality that has it. When none has it, the last picture stays and the sound is silent for that long,
  the position goes on, and `PlaybackWarning.StreamGap` says so.
- `MediaItem.headers` go only to the scheme, host and port of the item's own address, because a
  playlist can name segments on any server.
- Your own `MediaIo` can serve HLS too: open the addresses the playlist names in `openRelated`, and
  report the address it read in `location` when it was redirected. Without a `location`, the item's
  own address is the base of relative addresses.

### Saving data on a mobile network

A 4K stream costs gigabytes an hour, which hurts on a network that is paid for by the amount. `meteredLimits` holds only
such a network back:

```kotlin
val config = PlayerConfig(
    meteredLimits = MeteredLimits(maxVideoHeight = 480, readAhead = 15.seconds, preloadNext = false),
)
```

The player asks the system at each open and every two seconds after that, and follows a change while it plays: down at once, and up again as
the network carries it. The stricter of these limits and those of the item and the player counts. A quality that the
viewer selected stays.

| Platform | What counts |
|---|---|
| Android | A metered network. The app needs the `ACCESS_NETWORK_STATE` permission in its manifest |
| Apple | An expensive path, such as a mobile one, and Low Data Mode |
| Web | A mobile connection and the data saver, in a browser that tells them, which is Chromium |
| Desktop | Nothing tells it. Give `NetworkRecovery.status` a `NetworkStatus` of your own with `isMetered` |

The system's answer comes from `kiteplayer-network`. `preloadNext = false` holds back only an `http` or `https` item, and there
is a short gap before it.

### Choosing the quality by your own rule

An app can know more than the measured speed: what the data costs, or what the viewer paid for. Set
`PlayerConfig.variantPolicy`, and the player asks it as a stream opens and about twice a second while it plays:

```kotlin
val config = PlayerConfig(
    variantPolicy = VariantPolicy { state ->
        val cheapest = state.variants.minBy { it.bitrate }
        when {
            onMobileData() -> VariantChoice(cheapest.index, "mobile data")
            state.droppedPictures > 20 -> VariantChoice(cheapest.index, "a slow device")
            else -> state.playerChoice
        }
    },
)
```

- `state.playerChoice` is what the player's own rule answers at that moment, with its reason, so a rule can
  change only the cases it cares about.
- The state also has the variant that plays, the measured speed of the network, the media that is ready, the
  playback speed, the size of the view and the pictures dropped in the last ten seconds. As a stream opens,
  the speed is the last one this player measured, in an earlier item too.
- `state.variants` leaves out what the device cannot decode, what passes `maxBitrate` or `maxVideoHeight`, and,
  while a picture is shown, a variant of sound alone.
- A stream whose variants differ in codec, sound or segment boundaries opens again for a change, which holds it for
  a moment. The player then waits ten seconds before it asks the rule again, so change such a stream rarely.
- The rule must answer at once, because playback waits for it. When it throws, or names a variant that is not
  offered, the player's own choice plays and it warns once.
- A variant that `selectVariant` or `DemuxPolicy.variant` named stays, and the rule is not asked.
- `KiteTrace` gets an instant event `variant` for each change, the player's own included, with the reason.
- A player in a web worker cannot take a rule, because code does not cross to the worker.

### How a stream changes variant

- A stream changes variant in place. The stream stays open, and the next segment that the player
  has not read yet comes from the new variant. The picture changes quality with no pause, once the
  media that the player already read has played. A live stream changes variant this way too. This
  needs variants that share their segment boundaries and their codec, as the HLS specification
  asks.
- MPEG-TS segments change as they are. fMP4 segments change when their pictures are H.264, HEVC,
  AV1 or VP9: the player writes each fragment again for the initialization the stream began with.
  H.264 and HEVC fragments get the variant's own parameter sets. AV1 and VP9 need nothing added,
  because their key frames state the picture size.
- Each variant of an AES-128 fMP4 stream may have its own key. FFmpeg decrypts every segment as it
  streams. Until the stream first changes variant, the player passes each segment on as the server
  sent it. After a change, the player decrypts a segment of the new variant, writes it again, and
  encrypts it again under the key that the stream began with.
- WebM segments in VP8, VP9 or AV1 change as they are when the variants' headers use the same
  timestamp scale, which packagers do. Where only the track numbers differ, the player writes the
  first header's numbers into each cluster.
- When the variants' `AUDIO` groups name other renditions, such as bit rate tiers of one sound,
  the sound changes with the picture, at the same segment. A rendition of the new group stands for
  the old one when both have the same `NAME` and `LANGUAGE`. Its fMP4 segments are written again
  for the sound's first initialization, which works when only the bit rate differs. A group with
  no such rendition, or a sound that the first decoder cannot take, such as another channel count,
  makes the stream open again for the new variant.
- A DASH manifest changes the same way, one of several Periods too.
- An fMP4 playlist may give a part its own `EXT-X-MAP` after a discontinuity, as an inserted
  advertisement does. Each part plays in place, and its pictures follow the part before it with no
  gap, even when the part counts its own time from zero. Its segments are written for the first
  map.
- In MPEG-TS each part after a discontinuity plays in place too, whatever its own clock says. The
  position goes on over it, and a seek lands in the part that holds the target (#1143).
- A part whose map cannot be written for the first one, such as a part in another codec, starts a
  new stream run. A stream run plays in an open of its own, as the stream
  runs of a DASH manifest do (see "DASH" below). The key of a stream run is `d` and the
  discontinuity sequence number of its first segment, such as `d1`. Every playlist that the stream
  plays is cut at the same discontinuity: the variant's, and each audio and subtitle rendition's.
  A map in an audio rendition can start a stream run too. In MPEG-TS, which has no map, a part
  whose first segment's program map lists other stream types than the run's first part, such as a
  picture that changes from H.264 to HEVC on the same PID, starts a new stream run the same way
  (#1020). The start of each part's first segment is read for it, decrypted under AES-128.
- Playlists that number their discontinuities differently are not cut. The stream plays up to the
  map that cannot be written, warns `PlaybackWarning.SegmentSkipped` once, and ends with
  `PlaybackError.NotMedia`, which the player does not retry.
- A live stream is cut again at each reload. A segment after a discontinuity is listed only once
  every playlist that the stream plays lists that discontinuity. The stream run that plays ends
  once the next stream run is listed, and the player opens the next one at its first segment. A
  live stream opens at the stream run at its live edge. A live rendition playlist that never marks
  the discontinuity holds the next stream run back, and the stream waits at the part.
- A stream with one variant, and a media playlist opened with no master, is cut into stream runs
  the same way (#1017). A playlist that defines variables with `EXT-X-DEFINE` is not.
- Any other change opens the stream again, so the picture holds for a moment: a variant of another
  codec, profile, bit depth or dynamic range, and variants that do not share their segment
  boundaries. An automatic step also opens the stream again where the stream cannot change in
  place.

### Low-latency HLS

A low-latency stream publishes each segment in parts of a fraction of a second as it is encoded,
and lets a player ask for the next playlist before it exists (#458). The player reads such a
stream when its media playlist has both `EXT-X-PART-INF` and `EXT-X-SERVER-CONTROL` with
`CAN-BLOCK-RELOAD=YES`. A playlist without them plays exactly as before.

- Each part of the newest segments plays as a segment of its own, so the player reads a part as
  soon as the playlist lists it rather than waiting for its whole segment. Older segments that
  the stream lists whole stay whole.
- The open starts `PART-HOLD-BACK` behind the live edge, or three part durations when the
  playlist gives none. With 333 ms parts and a `PART-HOLD-BACK` of 1 second, the player plays
  about a second behind the edge rather than three segments behind it.
- Each reload after the first asks the server with `_HLS_msn` and `_HLS_part` for the playlist
  that lists the next part, and the server answers once that part exists. The part that
  `EXT-X-PRELOAD-HINT` names is requested at once, and that response is the one the player reads,
  so no part is requested twice.
- A seek back in the window works as in any live stream, and counts the parts as segments.
- Delta playlists (`_HLS_skip`) and `EXT-X-RENDITION-REPORT` are not used. A hint with a byte
  range is not fetched early.
- The player holds that distance. When a slow start or a stall leaves it more than half a
  second further behind, it plays 1.1 times faster, keeping the pitch, until it is back within a
  tenth of a second, as it does behind a real-time sender. A backend asks for this through
  `PlayerMediaSource.liveHoldBack`.

### Low-latency DASH

A low-latency DASH stream offers each segment while it is still being written, and its manifest
states the delay that the service wants (#1406). The player reads `availabilityTimeOffset`,
`availabilityTimeComplete` and the `Latency@target` of `ServiceDescription`. A manifest with none
of the three plays exactly as before.

- A segment is asked for as early as its `availabilityTimeOffset` says, and its pictures and sound
  play as the bytes arrive. The offsets of the `BaseURL` levels and of the segment template add up.
- `Latency@target` is the distance behind the time of day that the player holds, as it holds the
  one of low-latency HLS: more than half a second further behind, it plays 1.1 times faster,
  keeping the pitch, until it is back within a tenth of a second. It slows down to get further
  behind only below a `Latency@min`. The open starts at the head of a segment, so a start can be up to a segment
  further behind, and each second of that takes ten seconds to win back.
- The time it takes to make a segment is not taken for a slow network when the player picks a
  variant, and a change of variant keeps the delay.
- The target holds as it is for a stream of one `Period` in fragmented MP4, whose template gives a
  `duration` or a `SegmentTimeline` whose last `S` repeats with `r="-1"`. In any other stream the
  delay is the target or two segments, whichever is longer.
- A segment that is still being written is listed only once it is complete in WebM, in MPEG-TS, in
  a stream of several `Period`s, for subtitles that the player converts, and in a player in a Web
  Worker that has no async codec module, whose requests give nothing before a response is whole. A
  segment that is complete early (`availabilityTimeComplete` is not `false`) is listed early in all
  of them.
- `Latency@min`, `Latency@max` and `PlaybackRate` limit this (#1582). Further behind than the maximum, the player jumps to
  the target, once in ten seconds at most. It does not jump after a pause, so a viewer goes on where they paused.
  Nearer than the minimum, it plays 0.9 times as fast until it is that far back. `PlaybackRate@max` and `@min` hold
  the two speeds nearer to 1, and never make them larger than 1.1 and smaller than 0.9.
- Of several `ServiceDescription`s, the one with the `Scope` `urn:dvb:dash:lowlatency:scope:2019` counts first, then
  one with no `Scope`. One with any other `Scope` is for other players and is left alone.

### Content steering

A service that sends one stream from several delivery networks can say which one its viewers use,
with a small file that the stream names (#1426). The player reads it for HLS
(`EXT-X-CONTENT-STEERING`) and for DASH (`ContentSteering`).

- The player asks for the file before the stream opens, and waits at most three seconds for it. The
  stream starts on the first network of the file's `PATHWAY-PRIORITY` that it has.
- The player asks again, at the `RELOAD-URI` when the file names one, once the file's `TTL` has
  passed and the stream needs its next segment. When the order changed, the next segments come from
  the new network, as after the switch to a backup. A paused player asks nothing.
- When the file cannot be read, the stream stays where it is. A network that fails is left for
  another one as before, whatever the file says.
- An HLS network is the `PATHWAY-ID` of a variant. `StreamVariant`s are those of one network, each
  quality once. A quality that another network lacks is read from the first one. A DASH network is
  the `serviceLocation` of a `BaseURL`, and `DashUrlPolicy` judges the address of the file.
- A download is made from one network, and its playback asks for no file.
- `PATHWAY-CLONES` adds networks that the playlist or the manifest does not list (#1583). Each one is made from a
  network of the stream, or from a clone before it, with another host and other query values. In HLS the file can also
  give whole addresses by `STABLE-VARIANT-ID` and `STABLE-RENDITION-ID`. A clone of an unknown network is ignored. The
  query values go on the playlists in HLS and on the segments in DASH.
- A file whose address holds a playlist variable is not read.

### Playlist variables and the time of day

- Playlist variables play: `EXT-X-DEFINE` by `NAME` and `VALUE`, by `IMPORT` from the master
  playlist, and by `QUERYPARAM` from the playlist's own address, so a token in the master
  playlist's address reaches every variant, segment and key that names it. A playlist behind a
  redirect takes its `QUERYPARAM` and its relative addresses from the address it was redirected
  to. A reference to a variable that nothing defined fails the open, and the error names it.
- `EXT-X-PROGRAM-DATE-TIME` gives each position the time of day it was broadcast, in milliseconds
  since 1970 UTC. `Progress.timeOfDayMillis` publishes it for the position, and
  `firstTimeOfDayMillis` and `lastTimeOfDayMillis` for the first and last moments that the
  playlist lists (the last of a live playlist is its edge). `KitePlayer.timeOfDayAt` and
  `positionAtTimeOfDay` map both ways, `seekToTimeOfDay` goes to one in a stream that can seek,
  and `timeOfDayClock` makes two players on one live stream follow the same broadcast moment. A
  DASH manifest's `availabilityStartTime` gives the same.

## Cameras

A match or a concert can offer several cameras in one stream. `Tracks.angles` lists them, each with its name, its language and
what the stream says it is for, and `Tracks.selectedAngle` is the one that shows. `KitePlayer.selectAngle` shows another one
(#1592):

```kotlin
val angles = player.state.value.tracks.angles
angles.firstOrNull { it.name == "Behind the goal" }?.let { player.selectAngle(it.index) }
```

- In HLS the cameras are the `EXT-X-MEDIA` tags of the type `VIDEO`. In DASH they are the video sets with another `Viewpoint` or
  another role than the film, named by their `Label` or their `Viewpoint`. In a file each video track is one.
- The film goes on at the same position. Where the cameras cut their segments at the same places and have the same codec, the
  sound plays on without a gap, and the picture changes as soon as the segment of the other camera is there. Else the stream
  opens again. A paused player shows the same moment from the other camera.
- `Tracks.variants` holds the qualities of the camera that shows. The player takes the one nearest to what played, and goes on
  changing the quality within that camera.
- An HLS camera whose playlist has only a picture, in a stream that keeps its sound inside the first camera, has no sound. A
  stream with its sound in a playlist of its own has it with every camera.
- A DASH Period that does not have the camera plays the film. A stream whose codec changes along the way goes back to the first
  camera there. A download holds the first camera only.

## Radio

### Song titles

A Shoutcast or Icecast station names each song as it starts, and the player shows it when it is
heard rather than when it is read, seconds ahead. The network reader asks for the titles, takes
the title blocks out of the bytes, and reads a title in windows-1251 or another legacy table as
the player reads a subtitle file. A chained Ogg's next song and the other tags a stream changes
while it plays arrive the same way.

- `PlayerSnapshot.metadata` holds the song as `StreamTitle`, beside the station's `icy-name`.
- The media session shows the song as the title and the station on the artist line.
- `setItemDetails` replaces the playing item's title, artist and album without opening it again,
  for a station that publishes its song list somewhere else. Each call and each new song from the
  station replaces the last one.
- `setItemCover` does the same for the picture, such as the sleeve of each song. See
  [the picture of an item](media-sources.md#the-picture-of-an-item).
- A reader of your own reports tags through `MediaIo.takeTags`.

### Lists of streams

A radio station's link is often a list that names its stream rather than the stream itself, and
it plays as it is. The player recognizes a PLS file by its `[playlist]` first line, an
`audio/x-scpls` type or a `.pls` address. It recognizes an M3U list by the same marks as an HLS
playlist, but with no `#EXT-X-` tag in it. XSPF, JSPF and the ASX and WPL lists of Windows Media Player are
recognized by how they begin.

- The first stream on the list that opens plays, so the backups a station lists after its main
  stream take over when that one is down. When none opens, the player reports the last failure.
- The stream's title is the one the list gives it, `TitleN` in a PLS file and the `#EXTINF` text
  in an M3U list, unless the stream names itself. The artist and the album that an M3U or XSPF
  list gives come with it, and a list in an old encoding reads as `openPlaylist` reads it.
- Each stream opens as an item of its own, with the headers its list gives it, such as the
  `User-Agent` of an `#EXTVLCOPT` line, so an entry may be a DASH manifest too. The item's own
  headers go to the streams on the list's server. A `MediaIo` of your own serves the streams
  through `openRelated`, as for HLS. The player follows a list that names another list, three
  levels deep at most.
- A list on the disk plays too, by a name that ends in `.pls`, `.m3u`, `.m3u8`, `.xspf`, `.jspf`, `.asx`, `.wax`, `.wvx`, `.wpl` or `.zpl`.
- A station's server closes a listener's connection now and then, after a long pause, when its
  encoder restarts or when a load balancer moves the listener. A stream with no length and no
  ranges that carries Shoutcast or Icecast `icy-` headers connects again and goes on from the live
  edge, with `PlaybackWarning.SourceReconnecting` each time. The stream ends only when the station
  still answers 404 or 410 after the last reconnect. Without those headers, the stream ends where
  the server stops, because a media server that encodes a song as it sends it answers the same
  way, and asking it again would play the song again.

## Live channels over plain HTTP

Many channel lists name an endless transport stream, which a server sends over one HTTP connection. Servers close such
a connection now and then. The player cannot know that the stream is live, because a server that converts a song as it
sends it looks the same, so the item says it:

```kotlin
player.open(MediaItem("http://tv.example.com/user/word/77", isLive = true))
```

- When the connection ends, the player connects again after half a second and plays on from where the channel is now.
  `PlaybackWarning.SourceReconnecting` tells each new connection.
- A silence is waited for as long as `BufferPolicy.stallTimeout` says. After that the player connects again.
- The clock of a transport stream may start anywhere on a new connection. The position runs on.
- A channel that stays gone for twice the stall timeout ends with an error, and `SourceUnavailable.reason` says why,
  such as `NotFound` for the answers 404 and 410.
- `Playlists` sets `isLive` for an entry of an M3U list with the length `-1` that is a transport stream by its name, or
  that has no file name in an entry with `tvg-` descriptions.
- With `isLive = false` the item ends where its connection ends, for a server that looks like a radio station and is none.
- HLS and DASH addresses need no such word, because their playlists say it.

## A server that sends no part of a file

A small web server, a camera or a script can answer every request with the whole file. The player then keeps the
bytes in memory as they arrive, up to `IoCachePolicy.wholeFileBytes`, 64 MiB unless you set another limit.

- The viewer can seek. A seek back reads from memory, and a seek ahead waits until the bytes are there. The player
  sends one request and reads each byte once.
- An MP4 with its index at the end opens once all of it has arrived. A larger one fails, and the error says that the
  server cannot send a part of the file.
- Any other file above the limit plays from its start with no seeking, and so does a stream whose length the server does
  not say, because that may be a live channel.
- A `MediaIo` of your own that reads a file once, such as a pipe, gets the same when `isForwardOnlyFile` answers true.

## DASH

A DASH address plays as it is, through the same transport, with no call to make. The player
recognizes a manifest by its `application/dash+xml` type, by a path that ends in `.mpd`, or, when
the server sends it as text, XML or bytes, by its root element.

- A manifest whose picture and sound are fragmented MP4, MPEG-TS or WebM plays through the HLS
  path: each video representation is a variant, each audio set an audio rendition, and each
  subtitle set a subtitle rendition. An audio set with several representations gives a tier for
  each. Of n variants ranked by bandwidth, the variant of rank i plays tier ⌈i·m/n⌉ of a set with m
  tiers, so the lowest picture plays the lowest sound and the top picture the top sound. A
  variant's `BANDWIDTH` counts its picture and its sound. FFmpeg's HLS reader reads WebM segments although the HLS
  specification names only the other two. Separate sets play together, a finished presentation
  seeks, and a live one plays from its live edge and fetches the manifest again after each update
  period.
- A live manifest counts its window on the time of day that its `UTCTiming` names, by `direct`,
  `http-xsdate`, `http-iso` or `http-head`. Without an answer, the player uses the device's clock
  and writes a line in the log. A refresh follows the manifest's `Location`. In a browser,
  `http-head` answers only from a server that exposes its `Date` header.
- A live stream can be rewound for the length of its `timeShiftBufferDepth`. A manifest that names
  none keeps every segment, so its stream can be rewound to its start, for a day at most (#1189).
- An audio or subtitle track takes its set's `Label` as its title, `main` sound is the default,
  `forced-subtitle` is a forced track, and the player marks `caption` and `description` as
  accessibility tracks.
- One picture plays: the first video set with the role `main`, or else the first with no role. Its
  qualities are its own representations and those of the sets that belong to it: a set that the
  `adaptation-set-switching` property joins to it, or one of the same `Viewpoint` with the role
  `main` or no role, such as the same film in another codec. Each other picture, such as sign language
  or a second camera, is a [camera](#cameras) of its own (#1164, #1592).
- Segment templates, numbered or with a timeline, segment lists, and single files all play: an
  MP4 file through its segment index (`sidx`), and a WebM file through its `Cues`.
- Subtitle sets of WebVTT play as they are. The player serves sets of TTML, and of TTML or WebVTT
  in MP4 segments (`stpp`, `wvtt`), as WebVTT, with their text, line breaks, italic, bold and
  underline. Each cue also keeps its colours, its sizes, its region and its place, so it looks as it
  does in a file. A cue that several samples or segments repeat is one line in `subtitleLines`.
- A manifest of several Periods, as ad insertion and chapters stitch them, plays as one
  presentation. Each Period gives each track the set with the same `id`, at the same place
  or in the same language, and the representation nearest its bandwidth. Time runs on across each
  boundary although each Period's media time starts again. An fMP4 Period of another picture size
  decodes at its own size, because its H.264 or HEVC parameter sets travel with its keyframes, and
  a live manifest that a refresh gives a new Period plays on into it.
- A finished manifest whose Periods change codec plays as stream runs of one item (#706). A
  stream run is the Periods that play in one open of the item. A Period starts a new stream run
  when its picture changes container or codec family, or its sound changes container, codec,
  sample rate or channels. H.264 and HEVC Periods of one family join in place, as above. The
  player opens the next stream run ahead and joins it with no gap, the position runs on, a seek
  reaches any stream run, and `PlayerEvent.Ended` comes once. Each stream run lists its own tracks
  and its own variants. A track the viewer chose comes back in each stream run that has it.
- A stream run lists the tracks and variants of its Period that offers the most, not only those
  of its first (#1018). A one-language pre-roll in the programme's codec joins the programme's
  stream run, which lists every language and rung of the programme; the pre-roll plays its own
  sound under each language and its nearest picture under each rung. A Period with no sound where
  the Periods around it have sound, or the other way round, is a stream run of its own, so the
  picture plays through it and the sound around it. Two Periods that each offer a language the
  other lacks are stream runs of their own too. A live manifest keeps its first Period's tracks
  for a stream run, so there a Period with a language the first lacks starts a new one.
- A scan of the sound (`scanAudio`) reads every stream run of a finished stream, each block at its
  run's place on the item's timeline (#1019), as thumbnails, waveforms and loudness do.
- An external subtitle file (`MediaItem.externalSubtitles`) is timed on the item's timeline in
  every stream run, so its cues follow the position across each join and seek (#1019).
- A finished manifest whose last stream run states no length, because neither the presentation
  nor its last Period gives one, still plays every run (#1019). The last run ends where its open
  ends, and the item's length is known once that run plays.
- A clip (`MediaItem.clip`) over a finished stream in runs is a stretch of the runs laid end to end
  (#1019): the item starts inside the run that holds the clip's start, plays on into the runs after
  it, and ends where the clip ends. A live stream in runs with a clip still plays only the run its
  open plays, and once it lists a run after that one the player says so with
  `PlaybackWarning.StreamRunSkipped`.
- An external audio file (`MediaItem.externalAudio`, or one added while the item plays with
  `addExternalAudio`) is timed on the item's timeline in every
  stream run of a finished stream (#1019): each run's open reads the file from the run's place on
  the timeline to the run's end. A live stream in runs with external audio still plays only the
  run its open plays, and says so as a clip does.
- The seek bar pictures of a stream in runs (`thumbnailAt`) stand for every run, each at its
  place on the item's timeline (#1019). A DASH presentation of several Periods joins the thumbnail
  set of each Period into one image playlist, up to the first Period that has none.
- An inspection (`inspect`) of a finished stream in runs lists each run in `MediaInspection.runs`
  (#1019): where it starts on the item's timeline, how long it is, and the tracks and chapters an
  open of it lists. The inspection's own tracks and chapters stay the first run's. With a clip,
  the runs the clip spans, cut to it. A run that cannot be opened is left out with
  `PlaybackWarning.StreamRunSkipped`.
- A stream run that fails to open with an error in its own content is left out, with
  `PlaybackWarning.StreamRunSkipped`, and the next stream run plays. A Period whose manifest
  states one codec while its media is another is still skipped, with
  `PlaybackWarning.SegmentSkipped`, which names both codecs.
- A live manifest whose Periods change codec plays on into the Period in the other codec. The
  stream run that plays ends once a refresh lists a segment of the next stream run. The player
  opens the next stream run ahead, at its first segment, and joins it with no gap, so no segment
  is lost, and the position runs on. A stream run listed too late to open ahead opens at the end
  of the one before it, and the picture holds for a moment. Such a stream, with a codec that
  changes along it, has no length and no seek, and `PlayerEvent.Ended` does not come at the join. An open again after a
  network failure starts at the live edge, in whichever stream run plays there.
- An encrypted set beside a clear one of the same kind is left out. A film whose every picture is
  encrypted is refused with `PlaybackError.DrmUnsupported`, also when its sound is clear (#1157).
  With the keys in `MediaItem.drm`, encrypted sets in fragmented MP4 play as clear ones do (#1514).
  [Protected media](protected-media.md) has the rules. Clear Periods before the first protected one
  play, and playback then fails (#1522).
- A Period whose content is at another address (`xlink:href`), as an ad slot often is, loads from there
  (#1584). With `xlink:actuate="onLoad"` it loads with the manifest, and a finished film grows or shrinks by the
  difference between the slot and what came. Otherwise it loads when the player prepares the next part, by default some
  seconds before the slot plays, and keeps to the length that the manifest gives the slot. That needs the length, so a slot
  without one loads with the manifest, as one at the very start does.
  - An answer may hold several Periods. A slot whose answer is empty, broken, an error or later than three seconds is left
    out, and the film goes straight on. For a slot loaded on request `PlaybackWarning.StreamRunSkipped` says so, and the
    position jumps over it. What the manifest itself holds for such a slot plays in its place.
  - The requests follow the rules of the segments for headers and other hosts. Each address is asked once while the film
    plays, also when the viewer goes back into the ad.
  - A film with a slot on request plays in parts, so a clip (`MediaItem.clip`) reaches only its first part.
  - In a live stream nothing moves. A slot on request loads ten seconds before it begins, and one that gives nothing shows
    nothing for its length.
  - A download holds no ads, so its slots are left out.
- Any other Period with no picture and no sound is left out: the Periods around it keep their place in time, and the
  presentation shows nothing for its length.
- `MediaItem.headers` go to the manifest and to the segments of its own scheme, host and port, as
  for HLS.
- `Dash.mediaItemFor` builds the item yourself, for a client of your own, a `DashUrlPolicy` other
  than the default, other size ceilings or other wait limits (`HttpReaderPolicy`). `Dash.manifest`
  reads a manifest without playing it.

## Smooth Streaming

A Smooth Streaming address plays as it is, through the same transport as DASH (#700). The player
recognizes a client manifest by its `application/vnd.ms-sstr+xml` type, by a path that ends in
`.ism/Manifest` or `.isml/Manifest`, or by its root element, `SmoothStreamingMedia`.

- The manifest plays through the HLS path, as a DASH manifest does. Each video quality level is a
  variant, and each audio stream is an audio rendition, named by its `Language`. A finished
  presentation seeks, and a quality change happens in place.
- Smooth Streaming fragments carry no initialization. The player writes one for each quality level
  from its `CodecPrivateData`. Levels in H.264 and AAC play. A level in another codec is left out,
  and so is a text stream.
- Each fragment takes its decode time from its start in the manifest, not from a box inside it.
- A live manifest is fetched again when the player loads a playlist and the length of the newest
  fragment has passed since the last fetch. Its window is the fragments it lists, within its
  `DVRWindowLength`. A manifest that is no longer live ends the stream.
- A manifest with a `ProtectionHeader`, such as PlayReady, fails with
  `PlaybackError.DrmUnsupported`, whose `system` names the protection.
- `MediaItem.headers` and the `DashUrlPolicy` of the transport apply as for DASH.

## SRT

`kiteplayer-srt` plays `srt://` addresses on Android, iOS, macOS and the desktop JVM. It is
optional, and no entry point includes it. Add the dependency to the source sets of those
platforms, and the module registers itself the way `kiteplayer-network` does. Without the module,
an `srt` address fails with `PlaybackError.SchemeUnsupported`, and the error names the module.

```kotlin
// Call a sender.
player.open(MediaItem("srt://encoder.example.com:9000?passphrase=correct-horse-9"))
// Wait on port 9000 for a sender to call.
player.open(MediaItem("srt://:9000?mode=listener"))
```

- The stream is live MPEG-TS. It has no duration and no seek, and the player treats it as a
  real-time source.
- The address takes FFmpeg's option names and units, so an address written for FFmpeg works here:
  - `mode`: `caller` or `listener`. With no mode, an address with no host listens and any other
    address calls.
  - `passphrase`: 10 to 79 characters. With a passphrase, the stream must be encrypted.
  - `pbkeylen`: the key length in bytes, 16, 24 or 32, for a caller. A listener takes the
    sender's.
  - `latency` or `rcvlatency`: how long a lost packet may take to come again, in microseconds.
    The default is 120 ms. The receiver uses the larger of its own latency and the sender's.
  - `streamid`: the stream to ask a server for, as a caller.
  - `connect_timeout`: how long a caller waits for an answer, in milliseconds. The default is 3 s.
- A lost packet is asked for again at once and then at intervals. A packet that has not come back
  within the latency is skipped, and the stream plays on.
- `KitePlayer.stats` says how good the link is in `PlaybackStats.transport`: the packets that
  arrived, were lost, came back and were skipped, the round trip time, and the latency that both
  sides agreed on. It is null for every other source.
- Decryption uses the platform's own crypto: `javax.crypto` on Android and the JVM, and CommonCrypto
  on Apple platforms. A wrong passphrase fails the open with a message that says so.
- After the connection, a sender that sends nothing for 5 seconds fails the stream with an error.
  A sender that ends the connection ends the stream.
- Not supported: rendezvous mode, sending, file mode, the packet filter for error correction, and
  connection groups. The web, Linux, Windows and Android Native targets have no `kiteplayer-srt`.

On Android, the app declares the `INTERNET` permission.

## Segments on disk

A player downloads the segments of an HLS or DASH presentation again at each open, unless it has a
segment store. [Segment store](segment-cache.md) describes what the store keeps and when the player
uses a stored segment.

## Which transport wins

The item's own `io` source wins, then a resolver that you set in `NetworkConfig.ioResolver`, then
the automatic provider. `NetworkConfig.autoResolve = false` turns the automatic provider off. No
HTTP client exists until network media opens, and the reader that created one closes it.

## Through a proxy

`NetworkConfig.proxy` names one HTTP or SOCKS5 proxy for the player:

```kotlin
val player = KitePlayer {
    network { proxy = NetworkProxy("http://proxy.example.com:3128", username = "ana", password = "...") }
}
```

With an HTTP proxy set, every `http` and `https` request goes through it:

- The automatic transport of `kiteplayer-network` makes each item's client with the proxy, on
  OkHttp (Android and the JVM) and on Darwin (Apple platforms). An `https` item goes through a
  CONNECT tunnel of the proxy. Playlists, manifests and segments use the same client.
- FFmpeg's own `http` reader, which reads plain `http` when `kiteplayer-network` is not there,
  takes the proxy as its `http_proxy` option. An HLS playlist hands that option on to each segment.
  FFmpeg reads media formats and HLS there, and no script or session description, because those open
  addresses past the proxy.
- A proxy that answers 407 gets the Basic login of `username` and `password`. OkHttp and FFmpeg
  send it only after the 407.
- Darwin cannot send a proxy login. NSURLSession hands the proxy's 407 back as the response and
  never asks for the login. On Apple platforms, a proxy with a `username` therefore makes each
  item of the automatic transport fail with `ConfigurationInvalid`. A proxy with no login works.

A SOCKS5 proxy, as SSH, Tor and many company networks give, has an address of its own kind:

```kotlin
NetworkProxy("socks5://127.0.0.1:1080")
NetworkProxy("socks5h://127.0.0.1:9050")   // the proxy looks up the names, as Tor needs
```

- With `socks5` the device looks up the address of each server and sends that to the proxy. With `socks5h` the proxy gets
  the name, and the device looks up nothing.
- The automatic transport sends every request through it, on OkHttp and on Darwin. On Darwin the system
  gives the proxy the names with both forms, and a login fails as it does with an HTTP proxy.
- `rtmp` items, `tcp` items, and `rtsp` items with their media over TCP go through it too, with the login on every
  platform. FFmpeg cannot speak to such a proxy, so it connects to a relay on the device itself, which does.
  The player turns `rtsp_transport` to `tcp` for them. A camera is asked for the address of the relay, which
  almost all of them ignore, and a camera that sends the player to another address fails.
- Plain `http` needs `kiteplayer-network`: FFmpeg's own `http` reader does not go through a SOCKS proxy.
- A native Windows build has no relay, so those items fail there.

The player never connects past the proxy. An item that the proxy cannot carry fails with
`PlaybackError.ConfigurationInvalid` before anything connects:

- an `rtmps`, `rtsps`, `rtp`, `udp`, `srt`, `smb` or `nfs` item, and with an HTTP proxy an `rtmp`, `rtsp` or `tcp` item too;
- an item that a reader provider would read, when that provider cannot carry the proxy, for
  example the automatic transport on Apple platforms with a proxy login;
- an item that FFmpeg would read over its other network protocols, and a local SDP file, which
  opens RTP;
- a plain `http` item for FFmpeg's reader that sets `http_proxy` in `MediaItem.openOptions` itself,
  or any such item while the `no_proxy` environment variable is set, because FFmpeg reads it to
  connect past the proxy;
- a plain `http` item for FFmpeg's reader that sets `format_whitelist` itself.

A local file, a resource address and a file that is still being written play as before. An item's
own `io` source and an explicit `ioResolver` are yours, and the player does not route them.

In a browser the setting changes nothing. The browser makes every connection and applies its own
proxy settings, so the player plays as it would with no proxy and warns
`PlaybackWarning.ProxyIgnored` once.

`NetworkProxy.toString` prints the host and the port only. The password is not in the player's
dump, its memento, or the FFmpeg log lines that the player forwards.

Without `NetworkConfig.proxy`, what reaches a proxy depends on the transport.

- **The automatic transport** follows the platform's proxy settings, because it uses each
  engine's defaults. On Android and the JVM that is OkHttp, which asks Java's default
  `ProxySelector`: Android fills it from the device's proxy, and a desktop JVM reads the
  `https.proxyHost` and `https.proxyPort` system properties, or the operating system's own
  settings with `-Djava.net.useSystemProxies=true`. On Apple platforms NSURLSession uses the
  system's proxy. A web worker's requests go through the browser, and so its proxy.
- **A client of your own** carries any proxy that its engine takes, a SOCKS proxy included. Hand
  it to the player through `KtorMediaIoResolver`:

  ```kotlin
  val client = HttpClient(OkHttp) {   // HttpClient(Darwin) on Apple platforms
      engine { proxy = ProxyBuilder.http("http://proxy.example.com:3128") }
  }
  val player = KitePlayer {
      network { ioResolver = KtorMediaIoResolver(client = client) }
  }
  ```

  The resolver serves HLS, DASH and plain files on that client, segments included. The client stays
  yours to close. A proxy that asks for credentials needs the engine's own authenticator, for
  OkHttp `engine { config { proxyAuthenticator(...) } }`. A segment store goes to the resolver's
  own `segmentStore` parameter, because an explicit resolver does not read the player's.
- **Addresses FFmpeg reads itself**, such as `rtmp`, `rtsp`, or plain `http` with the automatic
  transport off, never see that client. FFmpeg's `http` reader takes the `http_proxy` environment
  variable of the process, or the `http_proxy` option in `MediaItem.openOptions`, for one item. Its
  `rtmp` and `rtsp` readers take no proxy there, and go only through the SOCKS proxy of `NetworkConfig.proxy`.

## When the device runs out of memory

By default the player holds up to 32 MiB of packets and a window of 32 MiB of the file that it reads. When Android or iOS warns
that memory runs out, the player gives most of that back and plays on:

- What it read more than 5 seconds ahead goes. The player reads it again when it is needed.
- The reader keeps about 4 MiB for the next minute, and a next item that was opened early closes until its turn is near.
- After a minute the player reads as far ahead as before.

A stream that cannot be sought, and a live one, keeps what it has read ahead. `KitePlayer.releaseMemory()` starts the same step
from your app, for example on a desktop, where no system sends the warning. `diagnosticsDump()` has a `memory` line with the
bytes that went.

On a device with about 2 GB of memory or less the defaults are lower: 12 MiB of packets and a window of 8 MiB. A value of your
own in `BufferPolicy.totalBytes` or `IoCachePolicy` stays as it is. `PlayerConfig.savesMemory = false` turns all of this off.
On Android the player needs the application context for this, which it has with `kiteplayer-io`, with `kiteplayer-network` or
after `KitePlayer.install(context)`.

## Tell the delivery network how playback goes

Common Media Client Data, CTA-5004, is a standard for what a player tells a delivery network with each request. The network
joins it with its own logs, and some networks ask every player for it. It is off by default:

```kotlin
val player = KitePlayer {
    network { cmcd = CmcdConfig(contentId = "film-42") }
}
```

- With `itemIdIsContentId = true`, an item that has a `MediaItem.id` sends that as its content id.
- The session id is random and new for each item that opens, unless you give a `sessionId`.
- `placement` puts the values into four headers or into the parameter `CMCD` of the address. `Automatic` uses the address in a
  browser and headers elsewhere. An address whose signature covers its whole query needs `CmcdPlacement.Headers`.
- `keys` holds the values that may be sent. Take out what the network must not learn.

| Name | What it says | `CmcdKey` |
|---|---|---|
| `br`, `tb` | The bit rate of the segment, and the highest one that the stream offers | `BitRate`, `TopBitRate` |
| `d` | The length of the segment | `ObjectDuration` |
| `ot` | Playlist or manifest, picture, sound, text, key or initialization | `ObjectType` |
| `bl`, `dl` | How much is buffered, and how long that lasts at the present speed | `BufferLength`, `Deadline` |
| `mtp` | The throughput that the player measured | `MeasuredThroughput` |
| `nor`, `nrr` | The segment and the bytes that come next | `NextObject`, `NextRange` |
| `su`, `bs` | The player waits for the data, or stopped for data since the last request | `Startup`, `BufferStarvation` |
| `cid`, `sid` | The content id and the session id | `ContentId`, `SessionId` |
| `pr` | The speed, when it is not 1 | `PlaybackRate` |
| `sf`, `st` | HLS, DASH or Smooth Streaming, and live or on demand | `StreamingFormat`, `StreamType` |

A value that the player does not know is left out, such as the bit rate of an HLS sound track, which its playlist does not
state. `rtp`, a limit that the player asks the network to keep, is never sent, because the player has none. The requests of
downloads, of thumbnails and of ads carry no data, and neither do those of a `MediaItem.io` of your own.
