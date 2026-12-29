# Sound analysis without Compose

`kiteplayer-analysis` gives an app the spectrum, the level, the hits and the beat of the sound that a
player plays now. Use it for a level meter, a beat light or a picture of your own. It has no user
interface and needs no Compose, so it also works beside `KitePlayerView`, `KitePlayerUIView` and the
Swing view, and on tvOS. It is *not released yet*.

`kiteplayer-audioviz`, the visualiser, is built on this module and brings it in.

## Reading the sound

```kotlin
import io.github.yuroyami.kiteplayer.audioviz.audioAnalysis

val analysis = player.audioAnalysis()

// Once for each frame that you draw:
val now = analysis.latest()
val level = now?.level ?: 0f        // from 0 to 1
val bands = now?.bands              // the spectrum, low sounds first
val kick = (now?.kick ?: 0f) > 0f   // a bass drum hit since the last call

// Before the player closes:
analysis.close()
```

`latest()` answers for the sound that is heard at the moment of the call, not for the sound that was
decoded last. A pause, a seek, a change of speed and the join to the next song need no work in the
app. It answers null while there is nothing to report: before the first sound, and after a close.

From Java the call is `AudioAnalysisKt.audioAnalysis(player)`.

Three rules:

- Call `latest()` from one thread at a time, and at least five times a second while you want the hits.
  After more than 250 ms of media time between two calls, the hits in between are dropped.
- Each `AudioAnalysis` reports each hit once. Two views that both show hits need one each. They share
  the work, and a visualiser of the same player shares it too.
- Treat the arrays of a frame as read-only. Every listener gets the same ones.

## The song scan

A song on the device is also read once in the background, ahead of the sound, so that its key and its
sections are known from the first note. A plain level meter does not need that:

```kotlin
val analysis = player.audioAnalysis(songScan = SongScanPolicy.Off)
```

`songMapStore` keeps the results between runs of the app.
[Song scan and song map](audioviz-song-scan-api.md) has the details. In a browser and with
`SongMapStore.None`, the results live only as long as the app.

## Your own analysis

`SpectrumAnalyzer` takes plain samples and needs no player. It and the parts around it are marked
`@AudioVizAuthoringApi`, because they change more often than the calls above.
[Calibrated audio features](audioviz-feature-api.md) says how each number is measured.

## The sample

`kiteplayer-sample-level` is a console app for the desktop with no Compose in it:

```bash
./kotlin run -m kiteplayer-sample-level -- <media file> [seconds]
```

## A seek bar with the shape of the sound

`KitePlayerWaveformBar` in `kiteplayer-compose-ui` draws a song, a podcast or a voice message as bars, coloured as far as it has
played, and seeks as the ordinary seek bar does. `Waveforms.filling` in `kiteplayer-ffmpeg` reads the file and gives the shape while it
reads, so the bar is there at once and fills in.

```kotlin
val levels by produceState(FloatArray(0), item) {
    Waveforms.filling(item, buckets = 200).collect { value = it.peaks }
}
KitePlayerWaveformBar(player, levels, Modifier.height(56.dp))
```

For a voice message, ask for a few round bars with `bars = 40`. Pass null for the player to draw a message that does not play. Reading
the shape decodes the whole file, so keep the levels when you show the same recording often.
