# The SPI cookbook: a worked custom backend

KitePlayer's engine is pure Kotlin and knows no container format, no codec and no platform. Every
one of those arrives through the SPI in `kiteplayer-core`'s `spi` package, and the FFmpeg backend
in `kiteplayer-ffmpeg` is just one implementation of it. This page walks the complete, compiling
backend the engine's own test suite runs thousands of sessions against: `ScriptedBackend` in
`kiteplayer-core/test/io/github/yuroyami/kiteplayer/ScriptedBackend.kt`. It is
the reference implementation in the truest sense: if the engine's contracts and that file
disagree, the test suite fails, so they cannot drift apart.

Read this beside that file. Line references are avoided on purpose; the names are stable. A short renderer that gives
plain pixels is in [Play without a view](without-a-view.md#plain-pixels-on-a-server).

## The five things a backend is

```
MediaBackend.open(media) -> BackendSession
BackendSession.source    -> PlayerMediaSource        (the demuxer)
BackendSession.videoDecoders / audioDecoders / subtitleDecoders
                         -> factories, best first     (the codecs)
VideoDecoder / AudioDecoder / SubtitleDecoder         (send/receive pairs)
PlayerPacket / VideoFrame / AudioBuffer               (what flows through, each owned)
```

`MediaBackend` is one suspend function plus an optional `describeForDiagnostics()` line for the
dump. Throwing from `open` is how a backend refuses: the engine maps the failure to a typed
`PlaybackError` and the player reports it. Nothing else about your backend is called until open
succeeds.

The engine calls the form `open(media, context)`. Its `OpenContext` carries the player's settings
that an open needs: the stall timeout, the proxy and the segment store. The default ignores the
context and calls `open(media)`. A backend that opens network addresses itself overrides it. With
`context.proxy` set, it sends its requests through the proxy or refuses the item with
`PlaybackError.ConfigurationInvalid`, and never connects past the proxy.

## What `open` receives

`media.io` carries the bytes when the caller used a door: a function that turns a byte array, a
file, a stream or a content URI into a `MediaIoFactory`. `MediaIo` is the one byte contract. Call
the factory once in `open`, and close the reader it returns with the session. A backend that reads
through `MediaIo` plays what every door makes, and no door ever reaches it as a separate case.

`media.demux` is a `DemuxPolicy`: probe depth, damaged packets, timestamp generation, low latency
and bytes to skip. A backend that opens a container owes each field one of two answers. It applies
the field, or it refuses the open with a typed `PlaybackError`. It never ignores one, because a
caller cannot tell an ignored setting from an applied one. The FFmpeg backend turns each field into
FFmpeg options, and refuses a value that FFmpeg cannot take with `PlaybackError.ConfigurationInvalid`.

## The source: `ScriptedSource`

A `PlayerMediaSource` answers five questions and one command:

- `streams`: every stream with kind, codec name, timing and geometry. The scripted source builds
  its list from the script (`MediaScript`), which is exactly what a real demuxer does from a
  container header.
- `duration`, `seekable`, `metadata`, `chapters`, `timestampsMayJump`: facts, not promises. Say
  `seekable = false` and the engine refuses seeks with a typed error instead of trying.
- `selectStreams(indices)`: called once before the first read. The scripted source remembers the
  set and hands out only those streams' packets, which is the same contract libavformat's discard
  flags implement.
- `readPacket()`: the pump. Return packets in interleaved timestamp order; return null at end of
  stream. Every packet you return is OWNED by the caller from that moment: the engine closes it,
  exactly once, always. The scripted source allocates its packets against a `LeakLedger`, and the
  suite's teardown asserts `liveCount == 0`, which is how the ownership law stays true.
- `seekToKeyframe(target)`: move the cursor at or before the target. The engine handles discard
  and preroll; you only have to land on something decodable.
- `pauseReading()` and `resumeReading()`, for a source that says `realTime`: a paused player calls
  the first on the demux lane instead of reading, then again about once a second as the keepalive,
  and calls the second on play. Answer false when the sender has no notion of a pause, and the
  engine reads on as before. Answer true, and play drops what was buffered and plays the live edge;
  throw, and play opens the stream again. The scripted source models an RTSP camera with
  `livePause` and a session timeout.
- `interrupt()`: end a read or an open that is waiting, from another thread, and answer true. The
  engine calls it when `BufferPolicy.stallTimeout` passes, and only an interrupted read lets it end
  the stalled session. The default answers false, and then the engine keeps waiting past the stall
  limit and says so once with `PlaybackWarning.CommandRefused`, naming `BufferPolicy.stallTimeout`.
  A source over the network needs it.

## The decoders: `ScriptedVideoDecoder` and its audio sibling

The send/receive shape mirrors libavcodec, and the engine drives it exactly as documented on the
`VideoDecoder` SPI:

- `send(packet)` returns false when the decoder is full. The engine will drain with `receive()`
  and offer the SAME packet again; a backend must tolerate that retry.
- `send(null)` begins the drain. After it, `receive()` returns the buffered frames and then null,
  with `isDrained` true once everything is out. The engine retries `send(null)` until accepted,
  so a full decoder is never wedged by end of stream.
- `flush(newGeneration)` empties everything and stamps the generation. Frames of an old
  generation that escape a race are discarded by the engine at the last hop; stamping is what
  makes that safety net work.
- Every frame you emit is owned by whoever holds it last. The scripted decoder's `FakeVideoFrame`
  counts closes in the ledger; a real decoder returns pool slots or unrefs AVFrames.

The factory list is ordered best first. Return null from `create` to refuse a stream: the engine
tries the next factory and deselects the stream when every candidate refused, with a
`TrackDeselected` warning naming why.

A decoder can say what its frames will be before the first one exists, through `output`, a
`FrameShape`. The engine checks it against the attached renderer's `accepts`:

- At open, a decoder whose frames the renderer cannot show is closed, and the next candidate is
  tried.
- At attach, a renderer that cannot show the running decoder's frames is refused, and the renderer
  attached before stays. `KitePlayer.attachRendererAndAwait` throws `PlaybackError.RendererIncompatible`.

Declare `FrameShape.Surface` only for frames with no copy in main memory, such as a MediaCodec
buffer for a Surface. Leave `output` null when the frames can change, for example after a fallback
to software. Null keeps the old behaviour, where the renderer's refusal of the first frame is the
only answer.

## What the engine guarantees back

- One lane per role: your source is only ever touched from the demux worker, each decoder from
  its own decode worker, and `flush` from that same worker during seeks. A lane makes one call at a
  time and each call sees what the one before it wrote, so no backend object needs its own locking
  for engine calls. The one exception is a recording, below. A lane is not a fixed thread: on the
  threaded targets it runs over a shared pool, so two calls can arrive on two different threads, and
  nothing may depend on thread identity or thread-local state.
- Quiescence before mutation: seeks stop the sink, park the workers and flush the decoders in a
  fixed, tested order (the `ScriptTrace` assertions in the seek suite pin it).
- Ownership is absolute: anything you hand over is closed exactly once by the engine; anything
  handed to you is yours to close. The leak ledger pattern in the scripted backend is the
  cheapest way to prove your implementation holds the same line.

## Trying it

A backend in your own project is tested through the public API: build a player with it, play a
file to the end, and check that everything the engine was handed came back closed. On the desktop
JVM that looks like this:

```kotlin
@Test
fun myBackendPlaysAFileToTheEnd() = runBlocking {
    val backend = MyMediaBackend()
    KitePlayer.create(PlayerConfig(backends = Backends(backend, DesktopOutputBackend))).use { player ->
        player.open(MediaItem("my://five-seconds"))
        player.play()
        withTimeout(30.seconds) { player.state.first { it.status == PlaybackStatus.Ended } }
    }
    assertEquals(0, backend.openHandles, "the engine closes everything it was handed")
}
```

This runs in real time and needs an audio device when the file has sound. `openHandles` is your
own ledger: count each source, decoder and frame you hand over, and count them down in `close`.

The scripted backend and `CoreHarness` are this repository's own test fakes, in
`kiteplayer-core/test`. They are not published, so another project cannot use them or
the engine's suites, but they are the worked example of the rules above. Inside this repository
the harness runs a full session in milliseconds of virtual time:

```kotlin
val harness = CoreHarness(this)          // in a runTest block
harness.openWithRenderer()               // open scripted://media, first frame presented, Paused
harness.core.play()
harness.run(2.seconds)                   // virtual: the whole file plays in wall-microseconds
assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
```

## A recording source

`RecordingCapable` is an optional interface on the source. Implement it, and
`KitePlayer.startRecording` works with your backend. Without it, that call throws
`UnsupportedOperationException`.

- `startRecording(path)` starts copying the packets your source reads into a file.
- `startRecording(sink)` does the same into a `RecordingSink`, for a place with no path. Its default
  throws `UnsupportedOperationException`.
- `recordUpTo(position)` says what the viewer watched, so that the file holds that and not what is
  read ahead. The engine calls it on a source that can seek, and seeks back to read that part again,
  so a packet can come twice. Its default does nothing, and the file then holds what is read.
- `stopRecording()` finishes the file, and throws when it cannot or when the file holds nothing.
  Closing the source finishes the file too.
- `recordingPath` is null when no recording runs.

The engine calls these members from its own thread while the demux worker reads, so guard
the recording state with a lock. The engine ends a recording before it seeks or retires the
session, so a file never gets a jump in it. `ScriptedRecordingSource` logs the calls and writes
nothing. `SourceRecorder` in `kiteplayer-ffmpeg` is the real one, and it writes Matroska with no
re-encode.

## A subtitle typesetter

`SubtitleTypesetter` is another optional seam, and `kiteplayer-libass` is its one implementation.
Implement the interface, wrap it in a `SubtitleTypesetterProvider` with a stable id, and install
the provider the way the transport providers install: a `META-INF/services` entry on the JVM and
Android, an eagerly initialised `SubtitleTypesetters.register(...)` on native and the web. The
provider and the registry need an opt-in, because these types can change between minor versions, and
so do their counterparts for network readers:

```kotlin
@OptIn(KitePlayerLowLevelApi::class)
class MyTypesetterProvider : SubtitleTypesetterProvider {
    override val id: String = "com.example.typesetter"

    // Throw when the engine should be here and did not start. The warning carries the message.
    override fun create(): SubtitleTypesetter? = MyTypesetter()
}
```

The engine calls every member from one lane and never concurrently, so hold no lock. It opens a
track from the container header or a whole script, adds one event per packet in the Matroska
form, some of them again after a seek, and renders once per video frame while playing. Throw
`TypesetTrackRefused` for a track you cannot draw, and the built-in styling draws that one. Answer `null` from
`render` when the picture is what it was; the engine republishes nothing for that answer, which is
what keeps the cadence cheap. Answer an empty list when the picture became nothing. The images you
return are positioned in the output surface's pixels and are owned by the engine from then on, so
never reuse their byte arrays. Return the same `RgbaBitmap` for an image that did not change, and
the renderers keep their upload of it.

An image of one colour, such as a glyph or its outline, is best made from a `CoverageMask`: one byte
for each pixel and the colour, which is a quarter of the bytes. The renderers for Android, Compose,
Metal and WebGL upload the coverage as it is:

```kotlin
RgbaBitmap(width, height, CoverageMask(bytes = coverage, color = 0xFFFFCC00.toInt()))
```

A renderer of your own may ignore all this. `RgbaBitmap.pixels` gives every image as premultiplied
RGBA, whatever it was made from. To save the bytes, read `RgbaBitmap.coverage` first, and use
`pixels` when it is null.

## An audio resampler

The engine converts the decoder's sample rate to the rate that the audio device accepted. By
default it uses its own windowed-sinc filter, written in Kotlin. `AudioResampler` is the optional
seam that replaces that filter. Give the engine an `AudioResamplerFactory` in
`AudioConfig.resampler`. `KiteFFmpegResampler` in `kiteplayer-ffmpeg` is the one implementation,
and it runs FFmpeg's libswresample.

```kotlin
val player = KitePlayer { audio { resampler = KiteFFmpegResampler() } }
```

The engine calls `create(inputRate, outputRate, channels)` for each audio stream, and again after
a format change. It asks only when the two rates differ. The playback speed never changes the
rates: the tempo stage after the resampler applies it.

- The resampler runs after the channel mix, so `channels` is the device's channel count. Samples
  are interleaved floats.
- `outputCapacity(inputFrames)` is the most frames that the next `process` call can write, counting
  what the resampler holds from earlier calls. The engine sizes the output array from this answer.
  With zero input, it is the most frames that `flush` can write.
- `process` may answer zero while the filter fills. `flush` writes what is held at the end of the
  stream. `reset` drops everything held, for a seek.
- The engine never calls two members at the same time, so hold no lock. It closes a resampler when
  it makes a new one, and when the session closes.

When `create` throws, the engine keeps its own sinc for that stream and reports
`PlaybackWarning.ResamplerUnavailable` once per player. `KiteFFmpegResampler` throws on the web
while no codec module is loaded. An exception from any other member stops
the session with an error, the same as any other failure in the audio feeder.

## East Asian subtitle text

The engine decides the encoding of an external subtitle file from its bytes: a byte-order mark,
then UTF-8, then a set of single-byte tables. The multi-byte East Asian encodings need tables that
take about 110 KB of generated source, so they live above the core, and
`SubtitleFileParser.decode(bytes, encoding)` is the optional member that reads them. The default
answers null.

The engine names the encodings from the shape of the byte pairs, spelled as the WHATWG Encoding
Standard spells them: `Shift_JIS`, `EUC-JP`, `GBK`, `Big5` and `EUC-KR`. A file with two byte pairs
or more, or one under a track whose language is Chinese, Japanese or Korean, is read through `decode`
as each of the five, the likeliest first. A reading that leaves more than one character in fifty as
U+FFFD or as a private use character is set aside, so a table must turn every byte sequence it
cannot read into U+FFFD. Of the rest, the reading whose characters are likeliest in its language is
kept when it is also likelier than the best single-byte reading. On a line or two several tables
often read the bytes cleanly, as different characters, so being readable is not enough on its own.

The track's language counts against the readings in other languages, and the encodings it names
are taken as the likeliest: Japanese names `Shift_JIS` and `EUC-JP`, Korean `EUC-KR`, and Chinese
`GBK` and `Big5`, or only `Big5` for `zh-TW`, `zh-HK` or `zh-Hant` and only `GBK` for `zh-CN` or
`zh-Hans`.

- A reading in the likeliest encoding, with nothing left over and far likelier than every other
  reading, single-byte or East Asian, is certain, and the engine says nothing.
- Any other reading that is kept is shown, and `PlaybackWarning.SubtitleCharsetGuessed` names the
  encoding used. So is a single-byte reading that an East Asian one came close to.
- When every answer is null, or no reading passes, the file is read as single-byte text. When the
  track's language is Chinese, Japanese or Korean, or the file has many byte pairs and no
  single-byte table reads it as text, that text is windows-1252, and the same warning names the
  encoding that the bytes appear to be in. A `decode` that throws counts as one that answered null.

An application can also name the encoding itself, through `SubtitleSource.encoding`, through
`KitePlayer.reloadExternalSubtitle` once a file is loaded, or as a standing preference for files
that are not UTF-8, through `SubtitleConfig.fallbackEncoding`. A named East Asian encoding reaches
`decode` as the same WHATWG name, and is used as told with no warning. A source that names one to a
backend whose `decode` answers null fails to load, with an error that says so, rather than
falling back to a guess the application asked not to have.

`EastAsianText` in `kiteplayer-subtitles` is the one implementation, and the FFmpeg backend's
parser hands `decode` to it. It follows the standard's decoder algorithms, with tables that
`scripts/generate-east-asian-tables.py` writes from the standard's index files. On the web it asks
the browser's own decoder, which the standard describes, so the tables are not part of the download.
A file therefore reads the same on every target. Node is the exception: its decoders of Big5 and
EUC-KR lack some codes.

```kotlin
override fun decode(bytes: ByteArray, encoding: String): String? =
    EastAsianText.decode(bytes, encoding)
```

## Diagnostics

Implement `describeForDiagnostics()` to echo whatever configuration your backend carries; the
string lands verbatim in `KitePlayer.diagnosticsDump()`, which is what users paste into bug
reports. The FFmpeg backend echoes its decoder options exactly as configured, and yours should
echo whatever a report would need to reproduce a session.
