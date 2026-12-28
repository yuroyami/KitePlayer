# KitePlayer documentation

The [README](../README.md) shows how to install KitePlayer and play a first video. The guides under "Using
KitePlayer" cover everyday use, and the other guides describe contracts that the code implements
today. The API reference is the KDoc. `./kotlin do dokka` writes each module's pages, then
`./kotlin do dokkaSite` merges them into `build/dokka/html`.

## Using KitePlayer

- [Setup](setup.md): what an Android, iOS or web app needs beside the install line, and the optional
  modules.
- [Moving from ExoPlayer](from-exoplayer.md) and [moving from AVPlayer](from-avplayer.md): their calls beside
  ours, with examples and a list of what has no equal.
- [What a web page must allow](web-page-rules.md): the content security policy, the frame, the headers of a media
  server, and caching for the web player.
- [Platforms](platforms.md): what works on each platform, the oldest versions, and the limits.
- [Showing the video](video-on-screen.md): Compose, the native views, and the default controls.
- [Play without a view](without-a-view.md): a live wallpaper, a second screen, a Metal layer, a game
  engine, a Swing window, and plain pixels on a server.
- [Controlling the player](player-api.md): every call by area, the flows, seeking, audio devices
  and screen readers.
- [Errors](errors.md): what each error means, what to show for it, and whether a new try can help.
- [Opening media](media-sources.md): local files, bytes, picked files, files that are still
  growing, item settings, and a separate audio file that plays with the video.
- [Subtitles](subtitles.md): the formats, how the player chooses a track, and how it styles the
  text.
- [Network streams](streaming.md): HTTP, HLS, DASH and radio, variant changes, and recovery when
  the network drops.
- [Protected media](protected-media.md): playing an encrypted MP4 with keys that the app has, and what
  protected media does not play.
- [Seeking back in a live stream](live-window.md): the window of a live HLS or DASH stream, a
  seek inside it, and the return to the live edge.
- [Timed events](timed-events.md): the ad breaks, date ranges, DASH events, SCTE-35 splices and
  Period starts a stream announces, and when the player reports each one.
- [Interstitials](interstitials.md): how an asset that an app or an HLS stream asks for in the middle
  of the main content plays, where the main content resumes, and what a seek does across one.
- [Ads from an ad server](ads.md): how VAST and VMAP answers become interstitials, what is reported to
  the ad servers, and what happens when one fails.
- [Background playback](background-playback.md): the Android media notification, and what each
  other platform does in the background.
- [KitePlayer behind Media3](media3.md): `PlayerView`, a `MediaSession` and a `Player.Listener` of
  AndroidX Media3 on a KitePlayer, and what has no equal there.
- [The audio visualizer](audio-visualizer.md): pictures from the music of media with no video.
- [A desktop app that ProGuard shrinks](desktop-proguard.md): the keep rules for the release tasks of
  Compose Desktop.
- [KitePlayer from Java](java.md): the Java wrapper, with listeners and futures.
- [KitePlayer in Swift](swift.md): the Swift package for iOS and macOS, with no Kotlin in the app.
- [Media library for cars](media-library.md): one browse tree for Android Auto, Android
  Automotive and CarPlay, and how a pick from the car plays.

- [App size and licensing](app-size-and-licensing.md): what KitePlayer adds to an app, and what the
  LGPL asks of an app that ships it.
- [Sample apps](samples.md): how to run each one.

## Building on KitePlayer

- [Module contract](module-contract.md): which module to depend on, what each entry point brings
  in, and how the network transport and the libass typesetter are found.
- [SPI cookbook](spi-cookbook.md): a complete custom backend, from the media source to a decoder.
  The SPI is the service interface in `kiteplayer-core`'s `spi` package.
- [Cancellation and bounded waits](cancellation-and-bounded-waits.md): how a cancellation reaches a
  read, and which limit bounds each wait.
- [Subtitle placement](subtitle-placement.md): where subtitles land, on every renderer and with
  both subtitle engines.
- [TTML regions](subtitle-regions.md): how TTML and DFXP files are read, the regions their text
  flows in, and what is not drawn.
- [Gapless queue playback](gapless-queue.md): how a queue moves to its next item without a
  silence, and when it opens the item from scratch instead.
- [Offline downloads](offline-downloads.md): downloading one rendition of an HLS or DASH
  stream and playing it with no network.
- [Segment store](segment-cache.md): keeping HLS and DASH segments on disk between player
  lifetimes, what is stored, and when a stored segment is used.
- [Dimming flashing video](video-flash-guard.md): the flash guard, the rule it counts flashes by,
  and which renderers carry it so far.
- [Matroska editions and linked files](matroska-editions.md): how an ordered edition plays as one
  timeline, and how its parts in other files are found.
- [360 degree video](spherical-video.md): how a 360 degree video plays as a view the viewer turns,
  the call that turns it, and which renderers draw it.
- [Stereo 3D video](stereo-video.md): how a side by side or top and bottom video shows one eye, or
  both as an anaglyph.
- [Testing your app](testing.md): a real player on made-up media for the tests of your screens and view
  models, and what a Compose preview shows.
- [Capabilities](capabilities.md): the platforms of each module and what each renderer can do, built
  from the code.

## Audio visualiser

`kiteplayer-audioviz` draws pictures from the music of a file that has no video. The analysis of
the sound is a module of its own, `kiteplayer-analysis`, which needs no Compose. The standard
states the goals, and each contract below covers one part of it.

- [Sound analysis without Compose](audio-analysis.md): a level meter or a beat light in any app.

- [Audio visualiser standard](audioviz-standard.md): the goals and the requirements.
- [Held-out music corpus](audioviz-corpus.md): the music the detectors are scored on, and the
  scores.
- [Timing and ownership](audioviz-timing-api.md): the clocks and the workers.
- [Calibrated audio features](audioviz-feature-api.md): the spectrum and the level measurements.
- [Onset method](audioviz-onset-method.md): the maths of the onset detector.
- [Audio events](audioviz-events-api.md): how detected events reach the drawings.
- [Rhythm evidence and motion](audioviz-rhythm-api.md): the pulse tracker and what it does not
  claim.
- [Musical structure and key](audioviz-structure-api.md): section changes and the key estimate.
- [Song scan and song map](audioviz-song-scan-api.md): the background decode of the whole song.
- [Drawing mappings](audioviz-mapping-api.md): which audio values move which parts of a drawing.
- [Writing a drawing of your own](audioviz-custom-drawings.md): a whole drawing, how the director and
  the browser get it, and the rules it has to follow.
- [Rendering, motion and flash limits](audioviz-rendering-api.md): trails, the flash policy and
  the viewer's settings.

## Measurements

- [KitePlayer against other players](comparison.md): open, seek, dropped pictures, processor time
  and memory, measured against mpv and VLC on one clip, with the method and its limits.
- [KitePlayer against Media3 and AVPlayer](comparison-phones.md): the procedure for the same
  measurement on the two phones.
