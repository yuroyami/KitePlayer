# Module contract

This page defines the public dependency and activation contract: which module a consumer depends
on, what each entry point brings in, and how the network transport and the libass typesetter are
found.

## Entry points

| Module | Contract |
|---|---|
| `kiteplayer` | Default playback assembly: core, FFmpeg, output, native view bindings and HTTP/HTTPS transport. No Compose dependency. |
| `kiteplayer-compose` | Complete playback, `KitePlayerVideo` with both Compose video paths and the runtime path switcher, and `rememberKitePlayer`. One dependency for a Compose app, including apps also using XML. |
| `kiteplayer-compose-ui` | `KitePlayerVideo`, which accepts an existing player, and `KitePlayerControls`, default controls drawn over it. Does not depend on the playback assembly or automatically add networking. It depends on the two path modules with `implementation`, so their composables are not on a consumer's compile classpath; an app that calls `KitePlayerSurface` or `KiteVideo` directly depends on that module itself. |
| `kiteplayer-analysis` | The sound analysis of a player: the spectrum, the level, the hits, the beat, the key and the song scan. Depends on `kiteplayer-core` only, with no Compose, and builds for the same platforms. `kiteplayer-audioviz` depends on it with `api` and keeps the public names it had, because the package is still `io.github.yuroyami.kiteplayer.audioviz`. |
| `kiteplayer-core` | Engine and service contracts. Does not depend on FFmpeg, Ktor or Compose. |
| `kiteplayer-test` | `TestPlayer`: the engine on made-up media and the time of a test, for the tests of an app. Depends on `kiteplayer-core` and `kotlinx-coroutines-test`, and belongs in the test dependencies of an app. |

The individual backend, network, view and Compose renderer modules remain available for custom
assemblies. Public signatures that expose core types keep `api(core)`; hiding that edge would
hide types while retaining the runtime dependency. Gradle resolves one core dependency.

Native view renderer bindings belong below both playback construction and Compose interop.
They may use FFmpeg frames, but backend-neutral view and output contracts must remain neutral.
The Compose pixel renderer still uses its current FFmpeg conversion adapters. Removing that
coupling is outside this change.

Keep supported target variants consistent along dependency edges. Existing unavailable targets
must continue to answer unavailable honestly; a resolving metadata variant is not playback proof.
Mobile artifacts are selected for a mobile application by Gradle, not bundled with desktop natives.

On macOS, `kiteplayer` depends on `kiteplayer-view` with `api`. The macOS target of
`kiteplayer-view` holds only `KitePlayerPictureInPicture`, the class that puts a player in the
system's small floating window. iOS uses the same class. macOS has no view bindings module, because
the application owns the window: `AppKitWindow` in `kiteplayer-output`, built with
`AppKitSurface.SampleBuffer`, hosts the layer that the class needs.

On the web, `kiteplayer` also depends on `kiteplayer-view` with `api`. The web part of
`kiteplayer-view` is `KitePlayerPictureInPicture`, which puts the page's player canvas in a small
browser window. The class uses the Document Picture-in-Picture window where the browser has one.
Otherwise it uses the picture in picture of a video element.

On the desktop JVM, `kiteplayer` reaches `kiteplayer-view` through `kiteplayer-view-bindings`.
There, `KitePlayerPictureInPicture` opens an always-on-top window for a `KitePlayerAwtView`.
Compose Desktop has no hook for it, because `KitePlayerSurface` does not expose the view that it
hosts. A Compose app that draws video with `KiteVideo`, from `kiteplayer-compose-video` which it
adds itself, can open a second `Window(alwaysOnTop = true, undecorated = true)` that draws the same
`KiteVideoState`.

## Apple offscreen frame ownership

`MetalPictureReader`, in `kiteplayer-output`, implements `AutoCloseable`. One worker
thread constructs, uses and closes a reader; the reader does not support concurrent calls.

The caller owns the reader and calls `close()` when finished. Close waits for submitted GPU work
and its completion cleanup before releasing the CoreVideo texture cache and cached frame
storage. A second close does nothing. `readRgba` after close throws `IllegalStateException`
before allocating or submitting more work. Native resources require explicit close.

The reader borrows the frame and picture for `readRgba`; it does not close either input. They must
remain valid until the call returns. The returned RGBA byte array belongs to the caller and
remains valid after the reader closes. A caller can pass that array back as `reuse`. The next read
of the same size writes into it, so the reader allocates again only when the frame size changes.

Each Compose video converter on iOS and macOS keeps the RGBA array of its last frame. The Metal
reader and the CPU converter both write the next frame of the same size into that array (#1002).
The renderer builds its image from the bytes before it converts the next frame.

Each Compose video renderer owns its frame converter. On iOS, that converter creates its
Metal reader lazily on its worker when a hardware frame needs it. Separate renderers own separate
readers. Renderer close stops accepting frames, waits for an in-flight conversion to finish, then
closes the converter on that same worker before releasing the worker dispatcher. Closing a
renderer before its first conversion still completes its converter's lifecycle, and closing one
renderer does not retire another renderer's conversion state.

## Apple presentation color

The behavior contract of #489.

Apple SDR presentation keeps the source's encoding and names it to the system, which matches it to
the display. The name is the color space Core Video makes for the picture's primaries and transfer.
For BT.709 that is the space QuickTime Player and AVFoundation show it in. This was chosen over
sRGB so that the Metal renderer, the sample buffer renderer and picture in picture show one stream
alike.

- On macOS the Metal renderer sets that color space on its layer for each standard range picture.
  A Metal layer with no color space gets no color matching there. iOS treats such a layer as sRGB,
  and the renderer leaves it so.
- A software frame copied into a pixel buffer carries its matrix, primaries and transfer
  attachments. A hardware buffer keeps the attachments it came with.
- What the stream states wins. A field it leaves out follows the picture's size: BT.709 for high
  definition, and for standard definition the 601 matrix with EBU primaries at 576 lines and
  SMPTE C primaries at any other height.
- HDR that is tone mapped to standard range is named as what the shader writes: gamma 2.2 on
  BT.709 primaries. HDR shown as HDR stays extended linear BT.709.
- Subtitle pixels are sRGB and are blended in the picture's encoding with no conversion. Their
  primaries equal BT.709's, so only mid tones differ slightly.
- A standard range picture that reaches a half-float drawable during a change of the layer's
  format is drawn as linear light from its source curve. That lasts a frame or two.

## Automatic network transport

A consumer should gain HTTP/HTTPS transport by adding the network module, including when it
constructs a player directly through core. Standard playback umbrellas include that module.
Resolution order is the item's own byte source, an explicitly configured resolver, then an
installed automatic provider if automatic selection is enabled, then the backend's URI handling.
An explicit resolver returning no reader is an intentional choice, not permission to replace it.
Expose a way to disable automatic selection, and preserve per-item HTTP headers.

Discovery is platform-specific and registers lightweight providers. HTTP clients are created
only when network media is opened. Automatically created resources must have a close owner;
caller-supplied resources remain caller-owned. Do not silently share mutable player state through
an extension registry. Competing providers must have deterministic selection.

JVM and Android use service metadata; Native and web use target initialisation/registration.
The Android archives of KitePlayer carry no manifest entries, because the Kotlin Toolchain does not
put a library's manifest into its archive. Your app declares them in its own manifest:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<application>
    <provider
        android:name="io.github.yuroyami.kiteplayer.io.KiteIoContextProvider"
        android:authorities="${applicationId}.kiteplayer-io"
        android:exported="false" />
    <provider
        android:name="io.github.yuroyami.kiteplayer.network.KiteNetworkContextProvider"
        android:authorities="${applicationId}.kiteplayer-network"
        android:exported="false" />
</application>
```

`INTERNET` is for network playback. `ACCESS_NETWORK_STATE` and the network provider give the
network status a player waits on (#461). Both permissions are normal and granted at install.
Without them, the wait uses its timer only, and one log line says so. The `kiteplayer-io` provider
keeps the application context for resource addresses (#457).

Both providers keep the same application context, so one of them is enough (#1224). An app that
prefers a line of code declares neither and calls `KitePlayer.install(this)` in
`Application.onCreate`. With none of the three, a resource address fails to open with an error that
names the provider and the call.

Kotlin's eager initialisation is experimental/deprecated, so dependency-presence activation must
be verified against this pinned toolchain in optimised consumers before being claimed. A consumer
proof references only core APIs: touching a network symbol would hide a missing registration root.

The concrete core additions are `NetworkConfig.autoResolve` (default true), a default
`MediaIoResolver.resolve(uri, headers)` overload preserving existing resolver implementations,
and `MediaIoResolverProvider` / `MediaIoProviders.register` in the low-level provider surface.
Providers have stable identifiers; selection is sorted and registration is thread-safe.
The built-in automatic HTTP provider is stateless and gives each reader ownership of its own
lazy-created client, so reader close also releases the client.

At each open, a provider gets the player's settings through `createWith(OpenContext)`. A provider
that answers null while `OpenContext.proxy` is set cannot carry the proxy. The player then never
asks it through `create()`, and an item of a network scheme that no other provider reads fails with
`PlaybackError.ConfigurationInvalid`. `docs/streaming.md` has the whole proxy rule.

## Subtitles and compatibility

Default playback continues to include the Kotlin subtitle parsers through the FFmpeg backend,
with cue timing in core and text rasterisation in output. `kiteplayer-adaptive`, which holds
the DASH reader, depends on `kiteplayer-subtitles` for the bounded XML reader that DASH manifests
and TTML subtitles share (#492), through `KitePlayerInternalApi`, which is not for applications, and
for `TtmlParser`, which reads the TTML of DASH and HLS subtitles as it reads a TTML file. `kiteplayer-libass` joins the default
assembly the way the network module does: `kiteplayer` depends on it, so
`kiteplayer-compose` inherit it, and `kiteplayer-compose-ui` does not. Discovery mirrors the
transport providers exactly: `SubtitleTypesetterProvider` through service metadata on the JVM and
Android, eager registration on native, and `SubtitleTypesetters.register` for anyone else. The
engine routes the primary ASS or SSA track to the installed typesetter, on the raster lane, at
video frame cadence; `SubtitleConfig.typesetting` turns that off, and a provider that cannot start
warns once and leaves the Kotlin tier in charge. On the web the engine is a separate wasm module
the page hosts, delivered as the `web` zip on the wasmJs publication and loaded on first use; the
js variant resolves and installs nothing.

The existing broad `kiteplayer-compose` coordinate becomes the recommended complete Compose
entry point. A `kiteplayer-compose-ui` consumer that also needs default construction switches to
`kiteplayer-compose`, or adds `kiteplayer` explicitly. The deprecated `kiteplayer-phone` module is
no longer built; its published versions stay on Maven Central.

## Verification

A change to these modules verifies that each documented dependency resolves by itself where
promised, that required modules appear in published metadata, that presentation does not pull in
playback construction or networking, and that network discovery survives release optimisation. It
checks a normal HTTP and HTTPS open, seeks, headers, explicit overrides, disabled discovery,
missing providers and cleanup on success and on failure.

## In-memory media input

`MediaIo.ofBytes(bytes)` returns a `MediaIoFactory` in `kiteplayer-core`. Each open owns
an independent cursor and close state over the original array. No copy is made; the caller
must keep the bytes unchanged while a reader is open. The reader is seekable, reports its
size, accepts positions from zero through size, and rejects reads and seeks after close.
Invalid destination slices and seek positions throw `IllegalArgumentException` without
moving the cursor. Empty reads return zero, including at EOF; other EOF reads return -1.

`MediaItem.from(io, label)` constructs an item using that factory, with the label as its
URI for probing and display. Both functions are companion extensions in the core package,
so future platform input factories can use the same entry point without platform dependencies
in core. Existing constructors and custom reader factories remain source compatible.

## Platform input doors

`kiteplayer-io` holds the doors that need a platform type. On the JVM and Android these are
`MediaIo.ofFile`, `MediaIo.ofPath`, `MediaIo.ofChannel` and `MediaIo.ofStream`, in the package
`io.github.yuroyami.kiteplayer.io`. Each returns a `MediaIoFactory`, so the engine and the
backends never see a door. The module depends on `kiteplayer-core` only and declares the same
targets as `kiteplayer-subtitles`.

`kiteplayer` depends on it with `api`, so `kiteplayer-compose` gets the doors too, and
`kiteplayer-compose-ui` does not. A plain local path still goes to FFmpeg by name and needs no
door. The one exception is an item marked as still being written (`MediaItem.growth`): the module
registers a provider that serves local files, which automatic resolution never asks, and the engine
asks it for that item alone, because FFmpeg's own reader ends a growing file at the open's size. Each file door opens its own channel per open and reads it by position. `ofChannel` reads
a channel the caller owns and never closes it or moves its position.

On Apple and Linux, `MediaIo.ofPath(String)` opens the file for each open and reads it with
`pread`. On Apple, `MediaIo.ofUrl(NSURL)` does the same for a file URL. It also starts the URL's
security scope when it opens and stops it when it closes, so a file from the document picker needs
no cleanup from the caller. A door that cannot open its file throws `MediaIoException`, which names
the file. Android native and Windows have no path door: `pread` takes a 32-bit offset on the two
32-bit Android native targets, and Windows has no `pread`.

On Android, `MediaIo.ofUri(ContentResolver, Uri)` plays what a content provider serves, such as a
file from the system picker, and `MediaIo.ofAsset(AssetManager, String)` plays a file from the
app's `assets` directory. Each open gets a new descriptor from the provider or the asset manager
and reads it by position, so a reopen never moves a descriptor that the caller holds. An asset is
a window inside the app package, and the door reads only that window. A provider that answers
with a pipe plays forward only. An asset must be stored uncompressed; the Android build already
stores common media extensions that way.

## Display wake entry-point compatibility

Display wake is enabled by default. Its opt-out must preserve the original public entry points
as delegating overloads, so existing callers keep their constructor and startup signatures:

- `WebCanvasVideoRenderer(canvas, painter)` and `WebCanvasVideoRendererFactory(canvas, painter)`
  in `kiteplayer-output`, including a trailing `WebFramePainter` lambda.
- `AppKitVideoRenderer(window, convert, toneMapped = { false })` in `kiteplayer-output`, including
  a trailing tone-map lambda and the existing default callback.
- `WebCanvasRendererFactory(canvas)` in `kiteplayer`.
- `KitePlayerWorker.start(canvas, workerUrl = "./kiteplayer-web-worker.mjs", codecUrl = "./kite.mjs",
  libassUrl = "./kiteass.mjs")` in `kiteplayer`, including the original parameter defaults.

Each delegates with `keepDisplayAwake = true`. The newer forms that explicitly accept the wake
option remain available with their existing parameters and defaults; callers can still pass false.
Compatibility verification checks the restored exact symbols in compiler-generated ABI output and
compiles old and new source call forms. This is not a claim that every combination of published
Kotlin compiler, library and already-linked application versions is binary compatible.


## Native Apple media sessions

The `kiteplayer` Apple API declares `KitePlayerMediaSession(player, skipInterval = 15.seconds)`
and `KitePlayer.attachMediaSession(background = ContinueAudio, interruptions = InterruptionPolicy(),
pictureInPicture = null, skipInterval = 15.seconds)` for macOS and iOS. On tvOS the call is the same
without `pictureInPicture`, which that platform's player does not have. The iOS and tvOS actual
keeps the existing `setArtwork(UIImage?)` member and constructor signature. The macOS actual adds
`setArtwork(NSImage?)`. Both expose `platformToken: Any?` as null, `isAvailable: Boolean` as true,
and idempotent `close()`. Construction, artwork updates and close belong to the main thread.
An invalid nonpositive skip interval is refused before registering a system handler.

One process has one Now Playing owner. A new successfully registered session takes ownership,
retires the previous owner's command targets, and leaves the previous player's transport alone.
The previous session keeps its policy subscriptions until it closes: its player can still make
sound, so it must still pause when its headphones leave. Late callbacks and subsequent closes from a retired session cannot
control or clear the new owner's card. A setup failure removes every handler acquired so far.
The session returned by `attachMediaSession` closes with its player. Artwork supplied by the
application wins over the item's embedded artwork; null restores the embedded picture.

The shared controller uses MediaPlayer for metadata, position, buttons and command forwarding.
The macOS adapter also writes `MPNowPlayingInfoCenter.playbackState`: Playing, Paused and Stopped
map directly. Opening and Buffering map to Playing with a zero playback rate when a play was
asked for, and to Paused when it was not. macOS sends the media keys to
the application that says it plays, and the listener asked for sound, so a stalled stream must
keep the keys; the zero rate stops the card walking its position on. mpv and VLC report a stall
the same way. The iOS audio-session and application-background adapters
remain iOS-only. A macOS application losing focus can still have a visible window, so the mobile
background argument has no effect there; picture in picture retains its own lifetime. The desktop
JVM stub is unchanged. Sharing the existing view-module edge at `appleMain` makes the established
picture-in-picture parameter available to both native Apple callers without a new external library.

A noisy route is observed by the audio sink that actually owns the output binding. A default-bound
sink follows that output; a pinned sink ignores unrelated default changes and retains its existing
unavailable-device failure if its device disappears. A headphone-to-speaker transition pauses when
`InterruptionPolicy.pauseWhenBecomingNoisy` is enabled. This includes a selected data-source change
within the same built-in output ID. An unclassified Bluetooth or Bluetooth LE route becoming proven
built-in speakers also pauses conservatively; an explicit speaker terminal overrides that fallback.
Transport type alone does not label a device as headphones. Initial inspection, speaker-to-speaker
changes, unknown non-Bluetooth endpoints and reconnection cause no transport action.

The general output SPI gains `AudioSinkEvent.BecameNoisy(atNanos: Long)`. Its timestamp is captured
when the route notice is received, in the owning output clock's domain, before any owner-queue
refresh or asynchronous delivery. It describes the observed notice, not the unknowable exact physical
unplug time. The latest pending occurrence is retained independently of lossy diagnostic notices,
including across the engine's first subscription. Several undelivered noisy notices may coalesce to
the newest because one pause suffices. No real-time render callback performs this work.

The core gains `PlayerEvent.AudioOutputBecameNoisy(transportMark: Long)`. It forwards only a current
session's current audio sink occurrence newer than the last explicit transport request. A tied
monotonic tick favors the explicit request. The existing transport counter keeps its exact
increment-before-validation behavior, including rejected requests. A session collects
`losslessEvents` before attachment returns and compares the event's mark again when applying policy
on the main lane. Thus an occurrence retained before a later play cannot be dated as a fresh
interruption after that play, and a later request also supersedes an already-forwarded occurrence.
Reconnection does not resume sound. Other backends may implement the typed SPI without Apple types.

Both event subtypes are public sealed-hierarchy additions: callers with exhaustive `when` expressions
must account for the new case when rebuilding. Existing event constructors and the existing iOS
session signatures remain. The web worker encodes the transport mark as an exact decimal long and
round-trips the new event; it does not invent a web noisy-route implementation. Compiler-generated
ABI output is regenerated for affected published modules in the implementation commit. Native
source/API checks, fake-HAL route tests, media-key behavior and physical headphone trials are
separate evidence; none stands in for another.

## Android media requests and playback resumption

The API contract of #431, which the tree implements and the Android ABI dump records. All of it is
Android-only, in `kiteplayer`'s `session` package, and with none of it set nothing changes.

**Requests for specific media.** `KitePlayerMediaSession.setMediaRequestHandler(kinds:
Set<MediaRequestKind>, handler: ((MediaRequest) -> Unit)?)` takes the requests the application
answers. `MediaRequestKind` is `Search`, `MediaId`, `Address` and `Prepare`. The session offers the
system exactly the matching actions: play and prepare from a search for `Search`, from an id for
`MediaId`, from an address for `Address`, and plain prepare for `Prepare`. A null handler or an
empty set offers none, as today. A later call replaces the earlier one.

`MediaRequest` is a sealed class whose cases have internal constructors: `Search(query)`,
`MediaId(mediaId)`, `Address(uri)` and `Prepare`. Each carries `play: Boolean`, false for a prepare,
and `extras: Bundle`, empty when the system sent none. A search the system sends without words, for
"play something", arrives as an empty query. The handler runs on the main thread and decides what to
open; the session opens and plays nothing by itself, because only the application knows its
catalogue. A request whose kind is not offered, which a stale controller can still send, is ignored.

**Media keys first.** `setMediaButtonHandler(handler: ((KeyEvent) -> Boolean)?)` sees each key event
of a media button intent on the main thread before the session's own rule from #437. True means the
application handled it and the session does nothing more; false, or no handler, leaves today's
behaviour, including play-pause acting at once and the headset's double press.

**The resume card.** Android 11 and later show a media resume card after a reboot or after the
application closed, for an application with an exported browser service that answers the recent
root. `KitePlayerResumptionService` is an abstract `MediaBrowserService` the application subclasses
and declares, exported, with the `android.media.browse.MediaBrowserService` intent filter.
`KitePlayerMediaService` stays unexported.

- `KitePlayerResumption.save(context, memento, title, subtitle = null)` keeps the state to resume
  in the application's private preferences, as `PlayerMemento.asProperties()` text, and `clear`
  removes it. The application decides when to save, for example at a pause and when the player
  closes.
- The service answers a root only for the recent hint, only when something is saved, and only to a
  caller the media session manager trusts for media control, which is the system interface and
  holders of the media control permission. Any other caller gets no root, so an exported service
  hands nothing to an arbitrary application. Its one child is the saved item, playable, with the
  saved title and subtitle.
- The service owns a session of its own, whose token it publishes. A play on it, which is what
  pressing the card sends, calls the abstract `onResume(memento: PlayerMemento)` on the main thread.
  The application builds its player there, restores the memento, attaches its own session and
  plays; the service then releases its own session, so the application's session is the only one.
  A memento that cannot be read clears the saved state and offers no root.

Tests: host tests of the offered actions for each kind set, of the request each callback turns into,
of a media button handler that consumes a key and one that declines, and of the root answer for the
recent hint, no hint, nothing saved and an untrusted caller. The device check, owed to the ASUS, is
the resume card appearing after the application is closed and playing the saved item at its saved
position.

**The car library (#644).** `KitePlayerLibraryService` extends `KitePlayerResumptionService` and
shows a common `MediaLibrary` in Android Auto and Android Automotive. [Media library for
cars](media-library.md) is the full contract.

- `createLibrary(): MediaLibrary` and `player(): KitePlayer` are abstract. `acceptsClient(packageName,
  uid)` and `onResume(memento)` are open. `onGetRoot`, `onLoadChildren` and `onLoadItem` are final.
- The recent root answers exactly as the resumption service answers it.
- While the service runs, it holds one framework session, and every `KitePlayerMediaSession` borrows
  it. A resumption service used alone keeps its own session and releases it after a resume, as
  before.
- A pick or a search goes to the application's `MediaRequest` handler first. Without one, the
  library's `pick` plays on the newest session's player.

Tests: host tests of the session lease rules, the picks and the idle state, the caller check, the
root answer, the mapping of nodes to framework items and the sample's tree. The device test
`LibraryBrowseTest` in the Android sample browses the service and picks a song.

**CarPlay (#1021).** `kiteplayer-carplay` is an iOS-only module that exports `kiteplayer`.
`KitePlayerCarPlay(library, player, labels = CarPlayLabels())` shows the same `MediaLibrary` in
CarPlay. The app forwards `connect(interfaceController)` and `disconnect()` from its CarPlay scene
delegate, declares the CarPlay scene in `Info.plist`, and holds Apple's CarPlay audio entitlement.
The module has a klib dump only and no API pages.

**AndroidX Media3 (#1301).** `kiteplayer-media3` is an Android-only module that exports `kiteplayer` and
`media3-common`. `KitePlayer.asMedia3Player(looper, toMediaItem)` answers a `Player` for a `PlayerView`, a
`MediaSession` or a `Player.Listener`, and `kiteMediaItem` is the default mapping of an item. No other
module depends on androidx for it. [KitePlayer behind Media3](media3.md) lists what has no equal.

## Default player controls

The contract for #469. Everything lives in `kiteplayer-compose-ui`, in the
`io.github.yuroyami.kiteplayer.compose` package, beside `KitePlayerVideo`. The module exports
Compose Foundation, because the controls overload of `KitePlayerVideo` takes a `BoxScope` lambda,
so an application that writes `KitePlayerVideo(player) { KitePlayerControls(player) }` needs it on
its own compile classpath (#614); it was a runtime dependency only, and an application with no
Foundation of its own could not compile that call. The module brings in no Material artifact, so
an application of another look does not ship one.

**State holders.** Each is created with a `remember...State(player)` composable, reads the
player's `state` and `progress`, and calls the player's own commands. An application that wants
its own look builds it from these; the default controls use nothing else.

- `TransportState`: `showsPlay`, `canGoPrevious`, `canGoNext`, `togglePlay()`, `previous()` and
  `next()`. `showsPlay` is true unless the player was asked to play, so a buffering player shows
  pause, the answer to the listener's own request.
- `SeekBarState`: `position`, `duration`, `seekable`, `fraction` and `buffered`, the buffered
  ranges as fractions of the duration. When `Progress.bufferedRanges` is empty, which it is for
  HLS and with the byte cache off, one range runs from the position to `Progress.bufferedAhead`.
  `startScrub(fraction)`, `scrubTo(fraction)`, `endScrub()` and `cancelScrub()` move a scrub
  target, which the bar shows in place of the position while the scrub lasts. Each step calls
  `requestSeek` with `KeyframeThenRefine`, and the engine merges the steps and refines the last
  one, so the end asks for nothing more; a cancel seeks back to where the scrub started.
  `stepBy(delta)` jumps from the position. `preview` is `KitePlayer.thumbnailAt` for the scrub
  target, or null. A scrub ends by itself when the player goes to another item, and with a next
  item in the queue it stops a second short of the end, or a held finger would skip through the
  queue (#1494). A live stream with a window has a seek bar over that window (#1371): `behindLive`
  is the distance to the live edge, `isLive` is true within 30 seconds of it, because a player
  holds a few segments between itself and the edge, and `goLive()` goes there.
- `PlaybackStatusState`: `loading`, true once the player has opened or buffered for half a second,
  `error`, the reason of a failed item, and `retry()`, which plays it again from where it stopped
  (#1375).
- `TrackMenuState`: a list of `TrackMenuOption`s, each with a `label` and `selected`, and
  `select(option)`. Made by `rememberTrackMenuState(player, kind)` for audio or subtitles, where
  subtitles have an off option first; by `rememberQualityMenuState(player)`, with an automatic
  option first and the variants after it; and by `rememberSpeedMenuState(player, speeds)`. Every
  track is listed with its title and its language, in the words of the device, never cycled one
  per press. Two equal names get a detail that tells them apart, such as the channels or the
  bitrate, and a pick goes by the track and not by its place in the list (#1374, #1376).
- `VolumeState`: `level` in 0..1, `muted`, `setLevel(level)` and `toggleMute()`. The level
  follows hearing through a cube, as mpv's volume does: the amplitude is the level cubed, so half
  the slider is an eighth of the amplitude, about 18 dB down. A volume above 1 shows as a full
  slider and is left alone until the slider moves. Moving the slider above 0 takes the mute off.
- `ControlsVisibility`: `visible`, `show()`, `hide()` and `toggle()`, from
  `rememberControlsVisibility(player, timeout = 3.seconds)`. The controls hide after the timeout
  only while the player was asked to play, and any interaction, a key press or a scrub starts the
  timeout again; a scrub or an open menu holds them up. A tap on the picture toggles them, and a
  tap and the timeout both hide them the same way. A mouse that moves shows them (#1496). Under
  TalkBack and VoiceOver they stay (#1367).

**The default controls.** `KitePlayerControls(player, modifier, visibility, style, labels,
onFullScreen, onPictureInPicture, windowInsets, isFullScreen, buttons, hiddenButtons, topContent,
bottomContent)` draws play and pause, previous and next for a queue, the seek
bar with its buffered ranges and the times, the volume, menus for audio, subtitles, quality and
speed, a button to the live edge of a live stream, a mark while the player waits, the reason of a
failure with a button that tries again, and full screen and picture-in-picture buttons when their
callbacks are given. `isFullScreen` turns the full screen button into the way back. It is made
only from the state holders above, from Compose Foundation and `compose.ui`.

- Look: `KitePlayerControlsStyle`, with colours and sizes and a default, in place of a theme.
- Words: `KitePlayerControlsLabels`, in the language of the application (#1697). Every string a listener or a screen
  reader meets comes from it, the time and track names included, so an application can
  translate it whole, or take one of the languages of `PlayerControlsStrings.languages`.
- Icons are our own vectors. Play, previous, next and the seek bar are never mirrored: the whole
  transport row and the seek bar lay out left to right in a right-to-left layout too, as Media3
  learned in androidx/media issue 227. Text still follows the layout direction.
- Every control is focusable and reached by a D-pad and by the keyboard. Space toggles
  playback from whichever control has focus, and each media key does what it says, once for as long
  as it is held (#1377). A key with Ctrl, Alt or Cmd is left to the application. The arrow keys step the
  focused seek bar by 10 seconds and the focused volume by a tenth, and Escape closes a menu and
  gives focus back to its button. While the controls are hidden, the first arrow, D-pad centre
  or Enter only shows them and focuses play, as a television player does. Focus draws a ring in
  the style's focus colour.
- A menu button shows only when there is something to choose: two audio tracks, one subtitle
  track, two qualities. Below 480 dp of width the volume shows as its mute button alone.
- Every button keeps its size. In a narrow player the ones with no place go into one more menu:
  full screen keeps its place longest, then the subtitles, the audio, the quality, the speed,
  picture in picture and the mute button (#1497). The application's own `buttons` stand between the
  audio and the quality in that order (#1772). The play button stands above the bar, and in a
  player with too little height for that, in the row of buttons (#1493).
- Every control has a role and a label. The seek bar and the volume, which Compose has no slider
  role for, carry `progressBarRangeInfo` and a `setProgress` action, as the visualiser's panel
  does (#326), and state the position and duration in words.
- While the controls show, subtitles stay above them through the engine's controls inset, how much
  of the output the bar covers, and use the output again when they hide (#648). The engine raises
  the bottom of the application's own safe area to that inset, so neither replaces the other, and
  the user's subtitle position, the snapshot and a memento never see the lift. It used to move the
  subtitle position, which a memento taken during a pause then saved for good.
- On a touch screen, a horizontal drag over the picture scrubs, showing the target time, and
  seeks where the finger lifts. The width of the picture stands for the whole item, or for ten
  minutes of a longer one. A mouse drag does not scrub, and a finger that goes up or down is left
  to the page around the player (#1373).
- An inset of the window counts only where the player meets that edge, and subtitles are lifted by
  the place the bar really has (#1495).

**The option on `KitePlayerVideo`.** A new overload takes a required
`controls: @Composable BoxScope.() -> Unit` after the existing parameters and draws it over the
video, for example `controls = { KitePlayerControls(player) }`. The existing signature stays as it
is, so no existing screen or compiled caller changes. On the desktop, a native view takes every
click, so controls drawn over `KiteRenderPath.NativeView` receive none; such an application asks
for `KiteRenderPath.ComposeCanvas` or places the controls beside the video, as the class already
documents.

Out of scope here: a volume above 100 percent in the default controls. The controls of the native
views are the next section.

Tests: the state holders against a scripted player, including the scrub calls and their seek mode,
the buffered fractions, the volume curve's ends and middle, and the visibility timeout. Compose UI
tests on the JVM: every control's role and label, `setProgress` moving the player, Tab and the
arrow keys reaching every control, a tap and the timeout hiding the controls alike, the
unmirrored transport row in a right-to-left layout, and `KitePlayerVideo` without controls drawing
exactly what it drew before.

## Default controls for the native views

The second half of #469, for an application without Compose. Everything lives in
`kiteplayer-view`, in the `io.github.yuroyami.kiteplayer.view` package. No module gains a
dependency.

**The switch.** `KitePlayerView`, `KitePlayerUIView` and `KitePlayerAwtView` each have the same ten
members, and the controls are off until the application asks:

- `showsControls: Boolean`, false by default. Android has no XML attribute for it.
- `controlsStrings: PlayerControlsStrings`, the words, in the language of the application by default.
- `onFullScreen: (() -> Unit)?` and `onPictureInPicture: (() -> Unit)?`. Each button exists only
  while its callback is set, because the window belongs to the application.
- `isFullScreen: Boolean`, which the application sets while it shows the player full screen (`KitePlayerFullScreen` helps
  with the window, #1700), so the
  button offers the way back.
- `controlsButtons: List<PlayerControlsButton>`, buttons of the application's own, and
  `hiddenControlsButtons: Set<PlayerControlsStandardButton>`, buttons of the player to leave out (#1772).
- `controlsOptions: PlayerControlsOptions`, what the controls do beyond buttons and words, such as
  `sleepFade`, how long the sound fades before the sleep timer pauses (#1627), and `showsTitle`, for an application that draws its own title.
- `onBack: (() -> Unit)?`, the button at the start of the top row that leaves the player (#1771).
- `controls: PlayerControlsModel?`, the model behind the controls, or null while they are off or
  the view has no player.

**The model.** `PlayerControlsModel(player, scope, strings, hideAfter = 3.seconds)` has no toolkit
in it. Its `state` is a `StateFlow` of `PlayerControlsSnapshot`, one immutable value with all a
set of controls draws: `visible`, `showsPlay`, the queue flags, `position`, `duration`,
`seekable`, `scrubTarget`, `fraction`, `buffered`, the texts of the times, `volumeLevel`,
`muted`, `behindLive`, `loading`, `errorText`, `canRetry`, `fullScreen`, `buttons`, `hiddenButtons`, `chapterText`, `chapterMarks`, `markerDots`,
`title`, `subtitle`, `canGoBack`,
and the choices of the menus of `PlayerControlsMenu` as `PlayerControlsOption` values. Its commands are `togglePlay`, `play`,
`pause`, `retry`, `previous`, `next`, `goLive`, `beginScrub`, `moveScrub`, `endScrub`,
`cancelScrub`, `stepBy`, `setVolumeLevel`, `toggleMute`, `select(menu, option)`, `press(button)`, `toggleFullScreen`,
`enterPictureInPicture`, `poke`, `wake`, `hide`, `toggleVisible`, `hold` and `close`. An
application that draws its own controls in a native toolkit builds them from this model.

The model follows the rules of the Compose controls: the play button shows play unless the player
was asked to play, the controls hide after the timeout only while the player plays, a drag of the
seek bar asks for `SeekMode.KeyframeThenRefine` seeks, the volume slider follows the cube of its
position, and subtitles stay above the controls through the engine's controls inset while they show.
Both sets take their rules from `ControlsRules.kt` in this module, so a rule is written once
(#1272); each keeps its own state on top of them. `PlayerControlsStrings` has the same keys and the same English words as
`KitePlayerControlsLabels`.

**What each view draws.** All three show play and pause, previous and next for a queue, the seek
bar with its buffered ranges, the position and the duration, a mute button, and menus for the
audio tracks, the subtitle tracks, the qualities and the speeds. A tap or a click on the picture
shows or hides them. The menu for more always holds a list of the chapters, the ways the picture
fills the player and a sleep timer, as far as the item has them (#1619, #1625, #1627). The row at
the top shows the title and a second line from the item, from the tags of the file or from its name, as
the notification does. A player lower than 240 points shows it only beside a button (#1771). The seek bar
has a gap where a chapter begins and a dot at each `Marker` with `showsOnSeekBar`, and the name of
the chapter shows with the time of a scrub. When chapters stand too close to tell apart, the bar
shows no gaps. A pinch on Android, on iOS and in Compose goes from the whole picture to one that fills
the player, and past that it zooms. Page Up goes to the next chapter and Page Down back. An
application that wants to keep the picture size reads `videoScale` and `videoTransform` of the
snapshot. The transport buttons and the seek bar keep their order in a right-to-left
layout, and the icons are never mirrored.

- Android: plain `android.view` and `android.widget` classes that draw on a `Canvas`, with
  `PopupMenu` for the menus. A horizontal drag over the picture scrubs and shows the target time.
  The seek bar reports a range to TalkBack and takes its set-progress and scroll actions. The
  D-pad reaches every control, and the first key press while the controls are hidden only shows
  them. An open menu keeps the controls up. Every media key does what it says.
- iOS: `UIButton` objects with path icons, a `UISlider` over the buffered ranges, and `UIMenu` for
  the menus. A sideways drag over the picture scrubs. VoiceOver reads every button by its label
  and moves the seek bar by ten seconds a step. The slider is made when the view first enters a
  window. The keys of a hardware keyboard are those of the desktop, once the player was tapped.
- Desktop: the controls are painted with Java2D into each frame the renderer shows, because the
  view is a heavyweight `Canvas` and nothing a toolkit draws shows above it. The renderer must be
  an `AwtControlsCanvas`, as the default renderer is; with another renderer the view paints the
  controls itself. A volume slider shows from 480 pixels of width. The left and right arrows move ten
  seconds, the up and down arrows change the volume, and the letters are those of the next section.
  Each control is an accessible child of the view with a name,
  a role and an action, and a bar has one action for a step up and one for a step down (#1499).

**Skip.** While a chapter with a `skipType` plays, a button above the bar goes to its end, and it shows
while the bar is hidden (#1620). In the credits of an item with another one behind it, the button opens the next
item, and `PlayerControlsOptions.nextCountdown` lets it open by itself, with a second button to stay. The
countdown runs with the film, so a pause stops it. During an ad the button is there once the ad may be
skipped. A press leaves hidden controls hidden, and so does Enter, or the middle key of a remote.

**Panels.** The menu for more opens a panel of the sound for the parts that `PlayerControlsOptions.soundParts` lists,
none by default, and one of the subtitles for `subtitleParts`, all by default. A panel stays open and keeps the controls
up while its rows change the player, and follows changes that the application makes. While the player follows the caption
look of the system, leave `Size` and `Background` out, because the look of the system stands above them. The values are
those of the player, so they stay with it and not with the item. A part shows only where it has an effect: a receiver
that decodes the sound itself leaves only the delay, and clearer speech needs a sound with more than two channels.

**Fingers on the picture.** A tap shows or hides the controls at once. A second tap within 300 ms on the same outer
third takes that back and skips by `PlayerControlsOptions.stepLength`, and each further tap skips once more. Right is
always forward, as the seek bar runs the same way in every language. A finger that rests for half a second plays the
film at `holdSpeed`, and the old speed comes back when it lifts. With `dragsLevels` a steep drag changes the brightness
on the left half and the volume on the right half, where the height of the picture is all of the level. One that begins
within 32 dp of an edge belongs to the system. The volume goes on to `AudioConfig.volumeCeiling`, with a mark on its
bar at full volume. A mouse does none of this, and the television views have none of it.

**Mouse.** While the film plays, the pointer hides together with the controls, and a move brings both back. It stays
over an open menu, during a pause and outside the picture. The wheel changes the volume by a twentieth of the slider for
each notch, and by five seconds of film over the seek bar. `PlayerControlsOptions.hidesPointer` and `wheel` change both.
In a browser the wheel is left to the page unless `wheel` names a job. An iPad hides a resting pointer by itself, and
the iOS and tvOS views take no wheel.

**Statistics.** `PlayerControlsOptions.showsStatistics` adds a third panel to the menu for more and to the key D. It
reads `KitePlayer.stats` once a second while it is open and never while it is closed. The copied text holds codecs,
sizes and numbers only. tvOS has no clipboard, so its panel has no button to copy.

**Lock.** `PlayerControlsModel.lock` and `ControlsVisibility.lock`, or the entry in the menu for more, lock the
controls against touches (#1552). The bar and the button to skip hide, and a touch, a drag or a key only shows a
small lock with a line of text. A long press on it opens the controls, and so does a held Enter or space, or
on iOS a second Return. Under a screen reader one press on the picture does, which is named after that. The
countdown to the next item runs on. An application that leaves the player itself reads `locked` first.

**Keys.** `PlayerControlsOptions.shortcuts` holds the keys and what each does, for the native views and
for the Compose controls (#1624). `PlayerControlsShortcut.Default` lists them, and H shows the ones that
do something now. An application adds keys of its own, takes some out, or gives an empty list. A key
that has nothing to do is left to the application, and so is one with Ctrl, Alt or Cmd. Shift with 1 to 9
presses one of the application's own buttons. The keys work while the player has the focus, and a text
field in the content of the Compose controls keeps every letter. The arrows, Enter and the media keys are
not in the list.

For the desktop, `AwtCanvasVideoRenderer` in `kiteplayer-output` gains `setDecoration` and
`repaint`, with the `AwtCanvasDecoration` interface, and `DesktopAwtPlayerViewRenderer` in
`kiteplayer-view-bindings` implements `AwtControlsCanvas` on top of them.

Not in these controls: a volume slider on Android and iOS, where the device buttons set the
volume, a preview picture over the seek bar, and a volume above 100 percent. On iOS and the
desktop an open menu does not keep the controls up, because UIKit and AWT do not say when their
menus close.

Tests: the model against a scripted player in `commonTest`, on every target. The AWT controls on
the JVM: the layout, the mouse, the keys, the paint and the accessible children. The UIKit
controls in the simulator: the buttons, the menus, the scrub calls, the buffered ranges and the
layout. On Android the host tests cover the key map and the seek bar arithmetic only, because a
host test cannot build a view; the views themselves need a device run.

## Time of day for live streams

The contract for #444 and #1305. A playlist that names its segments through variables, `EXT-X-DEFINE`,
gives no time of day yet, because the addresses FFmpeg opens are matched against the playlist's
text as written.

**Where the times come from.**

- HLS: each media playlist's `EXT-X-PROGRAM-DATE-TIME`. FFmpeg's HLS reader ignores the tag, so
  the player reads it from every media playlist its own reader hands FFmpeg: the one opened, and
  each reload of a live one. A segment without a tag of its own takes the date of the segment
  before it plus that segment's length. After `EXT-X-DISCONTINUITY`, a segment with no tag of its
  own has no date. Where FFmpeg takes no opener and reads the segments with its own protocols, the
  playlist opened gives its dates and no reload does.
- DASH: the HLS playlists the player writes for FFmpeg carry the same tag, the manifest's
  `availabilityStartTime` plus the Period's start plus the segment's time, whenever the manifest
  states `availabilityStartTime`.
- RTSP and RTP: the reports in which the sender says which of its timestamps belongs to which time of
  day. A camera sends the first one some seconds into the stream, and until then the answer is null.
  The clock is the camera's own and can be wrong. The player corrects nothing. Such a stream
  lists no window, so `Progress.firstTimeOfDayMillis` and `Progress.lastTimeOfDayMillis` stay null.
- A stream that states none of these publishes nothing, and every call below answers null.

**How a position gets its time.** The first segment FFmpeg opens starts the position timeline,
because FFmpeg's start time is the first timestamp it reads. Each later segment of the same
playlist starts where the one before it ends; across a gap in the sequence numbers, which a late
reload of a live playlist leaves, it starts as far after the last known one as their dates say. A
position's time of day is its segment's date plus the offset into the segment. For a camera it is the
time that the newest packet read carries, plus the distance from that packet to the position.

**Type.** A time of day is milliseconds since 1970 UTC, in a `Long`. `kotlin.time.Instant` still
needs an opt-in in this Kotlin, which every application calling the API would inherit, and a
`Long` reads the same from Java.

**API.**

- `Progress.timeOfDayMillis: Long?`: the time of day of `Progress.position`.
- `Progress.firstTimeOfDayMillis` and `Progress.lastTimeOfDayMillis`, both `Long?`: the earliest
  and the latest moment the stream lists, the start and the end of the latest playlist. For a
  recording they are the edges of its seekable range. For a live
  stream they are the edges of the window that the playlist lists, and the last one is the live edge.
  A seek inside that window works, as [Seeking back in a live stream](live-window.md) says.
- `KitePlayer.timeOfDayAt(position: Duration): Long?`, for any position.
- `KitePlayer.positionAtTimeOfDay(epochMillis: Long): Duration?`, its inverse.
- `suspend KitePlayer.seekToTimeOfDay(epochMillis: Long, mode: SeekMode = SeekMode.Precise)`. It
  throws `IllegalArgumentException` for a moment the stream gives no position for, and otherwise
  what `seek` throws, `UnsupportedOperationException` for a source with no seek and no live window included.
- `KitePlayer.timeOfDayClock(moment: (atNanos: Long) -> Long?): ExternalClock`, a clock that
  answers the position whose time of day `moment` names for each question. Two players on one live
  stream that follow it with the same `moment`, such as a shared wall clock less a fixed delay, line
  up on the same broadcast moment rather than on media time, which differs between two joins of
  one stream. On a stream that cannot seek, the clock's speed trim closes a difference up to 150 ms,
  and a larger one stays, because the seek it would take is refused.
- `KitePlayerJava`: `timeOfDayAtMillis(positionMillis)`, `positionAtTimeOfDayMillis(epochMillis)`
  and `seekToTimeOfDayAsync(epochMillis, mode)`.
- The SPI: `PlayerMediaSource.timeOfDayAt(position: Pts): Long?`,
  `PlayerMediaSource.positionAtTimeOfDay(epochMillis: Long): Pts?` and
  `PlayerMediaSource.timeOfDaySpan: LongRange?`, defaulted to null so an existing source keeps
  compiling. The engine calls them from its own thread and from the callers' threads, while the
  demux lane reads, so a source keeps what they answer behind a lock.

Tests: a local HLS event playlist with `EXT-X-PROGRAM-DATE-TIME` on its segments, served by the
test HTTP server: the published time of day equals the tag of the segment that plays plus the
offset into it, and a seek to a time of day lands in the segment that holds it. A live DASH
manifest gives its segments' dates through `availabilityStartTime`. A stream without dates
publishes none. The playlist reading and the time map have their own tests: the carried dates,
the discontinuity, the gap of a late reload, and both directions of the map.
