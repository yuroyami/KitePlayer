@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.LevelRider
import io.github.yuroyami.kiteplayer.internal.LoudnessMeter
import io.github.yuroyami.kiteplayer.internal.isOnTheDevice
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Every item at one loudness, with tags or without (#1679). */
class LoudnessTargetTest {
    private fun format(rate: Int = 48_000, channels: Int = 2) = AudioFormat(rate, channels, SampleFormat.F32)

    /** A tone of [db] below full scale on each channel. */
    private fun tone(db: Double, seconds: Double, rate: Int = 48_000, channels: Int = 2, hz: Double = 997.0): FloatArray {
        val size = 10.0.pow(db / 20)
        return FloatArray((rate * seconds).toInt() * channels) { (size * sin(2 * PI * hz * (it / channels) / rate)).toFloat() }
    }

    private fun loudnessOf(samples: FloatArray, format: AudioFormat = format()): MeasuredLoudness? =
        LoudnessMeter().apply { feed(samples, samples.size / format.channels, format) }.result()

    /** EBU Tech 3341: a stereo tone of 1 kHz at -23 dBFS reads -23 LUFS, at any rate. */
    @Test
    fun theMeterReadsTheReferenceTone() {
        for (rate in listOf(22_050, 44_100, 48_000, 96_000)) {
            val read = assertNotNull(loudnessOf(tone(-23.0, 3.0, rate), format(rate)))
            assertEquals(-23f, read.lufs, 0.1f, "at $rate Hz")
            assertEquals(10f.pow(-23f / 20), read.peak, 0.001f)
        }
        assertEquals(-26f, assertNotNull(loudnessOf(tone(-23.0, 3.0, channels = 1), format(channels = 1))).lufs, 0.1f)
    }

    /** EBU Tech 3341, cases 3 and 4: what is far quieter than the programme, and silence, do not count. */
    @Test
    fun theMeterLeavesQuietPassagesOut() {
        val read = loudnessOf(tone(-72.0, 10.0) + tone(-36.0, 10.0) + tone(-23.0, 60.0) + tone(-36.0, 10.0) + tone(-72.0, 10.0))
        assertEquals(-23f, assertNotNull(read).lufs, 0.1f)
        assertNull(loudnessOf(FloatArray(96_000)))
        assertNull(loudnessOf(FloatArray(96_000) { Float.NaN }))
    }

    @Test
    fun aLoudPartOfAStreamMovesTheGainSlowly() {
        val rider = LevelRider("stream").apply { targetLufs = -18.0 }
        val block = 4_800
        fun play(db: Double, seconds: Double): List<Double> {
            val samples = tone(db, seconds)
            return (0 until samples.size / 2 / block).map { at ->
                rider.feed(samples.copyOfRange(at * block * 2, (at + 1) * block * 2), block, format())
                rider.gainDb
            }
        }
        val quiet = play(-24.0, 60.0)
        assertEquals(6.0, quiet.last(), 0.1, "the quiet part reached the target")
        val all = quiet + play(-3.0, 20.0) + play(-24.0, 60.0)
        val steps = all.zipWithNext { a, b -> b - a }
        assertTrue(steps.all { it <= 0.031 && it >= -0.151 }, "the gain moved by ${steps.min()} to ${steps.max()} in 100 ms")
        assertTrue(all[600 + 199] > 6.0 - 10.1, "20 loud seconds pulled the gain to ${all[799]}")
        val held = rider.gainDb
        play(-120.0, 20.0)
        assertEquals(held, rider.gainDb, "silence moves nothing")
    }

    @Test
    fun aBoostStaysUnderFullScale() {
        val rider = LevelRider("stream").apply { targetLufs = -10.0 }
        // Quiet, with a click to half of full scale each second.
        val samples = tone(-40.0, 60.0)
        for (at in samples.indices step 96_000) samples[at] = 0.5f
        rider.feed(samples, samples.size / 2, format())
        assertTrue(rider.gainDb in 5.0..6.5, "the gain is ${rider.gainDb} with peaks at -6 dB")
    }

    private fun song(level: Float, tags: Map<String, String> = emptyMap(), durationUs: Long = 4_000_000, video: Boolean = false) =
        MediaScript(durationUs = durationUs, hasVideo = video, audioToneHz = 997.0, audioMarker = level, containerTags = tags)

    private suspend fun TestScope.harnessOf(songs: Map<String, MediaScript>, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val harness = CoreHarness(this, script = songs.values.first(), config = config)
        harness.backend.scriptFor = { songs[it.uri] }
        harness.sink.recordsSamples = true
        KitePlayer(harness.core).setLoudnessTarget(-20f)
        return harness
    }

    private fun CoreHarness.gain() = core.snapshots.value.appliedReplayGainDb

    @Test
    fun tenSongsComeOutWithinOneLuOfTheTarget() = runTest {
        val levels = listOf(-40.0, -3.0, -35.0, -6.0, -30.0, -9.0, -26.0, -12.0, -22.0, -16.0)
        val one = 10.0
        val songs = levels.withIndex().associate { (at, db) -> "/music/$at.flac" to song((one.pow(db / 20)).toFloat()) }
        val harness = harnessOf(songs)
        harness.core.openQueue(songs.keys.map { MediaItem(it) }, 0)
        harness.core.play()
        val from = IntArray(levels.size)
        repeat(5_000) {
            harness.run(10.milliseconds)
            val at = harness.core.snapshots.value.queueIndex
            if (at in from.indices && from[at] == 0) from[at] = harness.sink.recorded.size
        }
        for (at in 1 until levels.size) {
            val start = from[at] + 24_000
            val both = FloatArray(48_000 * 4) { harness.sink.recorded[start + it / 2] }
            assertEquals(-20f, assertNotNull(loudnessOf(both)).lufs, 1f, "song $at of ${levels[at]} dB")
        }
        val told = harness.events.filterIsInstance<PlayerEvent.LoudnessMeasured>()
        assertEquals(songs.keys.drop(1), told.map { it.media.uri })
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    @Test
    fun aTagWinsAndMovesWithTheTarget() = runTest {
        val tagged = song(0.5f, mapOf("REPLAYGAIN_TRACK_GAIN" to "-6 dB"))
        val harness = harnessOf(mapOf("/a" to song(0.5f), "/b" to tagged))
        harness.core.openQueue(listOf(MediaItem("/a"), MediaItem("/b", loudness = MeasuredLoudness(-40f, 0.1f))), 0)
        harness.core.play()
        while (harness.core.snapshots.value.queueIndex == 0) harness.run(50.milliseconds)
        // The tag brings the song to -18 LUFS.
        assertEquals(-8f, assertNotNull(harness.gain()), 0.01f)
        assertEquals(emptyList(), harness.events.filterIsInstance<PlayerEvent.LoudnessMeasured>())
        KitePlayer(harness.core).setLoudnessTarget(null)
        harness.run(50.milliseconds)
        assertNull(harness.gain())
        harness.close()
    }

    @Test
    fun aKnownLoudnessStopsAtFullScale() = runTest {
        val harness = harnessOf(mapOf("/a" to song(0.5f)))
        harness.core.open(MediaItem("/a", loudness = MeasuredLoudness(-30f, 0.5f)))
        assertEquals(6.02f, assertNotNull(harness.gain()), 0.01f)
        harness.close()
    }

    @Test
    fun anAlbumKeepsItsOwnDifferences() = runTest {
        val album = mapOf("album" to "One")
        val songs = mapOf("/a" to song(0.5f, album), "/b" to song(0.05f, album), "/c" to song(0.05f, mapOf("album" to "Two")))
        val harness = harnessOf(songs)
        KitePlayer(harness.core).setReplayGain(ReplayGainMode.Album)
        harness.core.openQueue(listOf(MediaItem("/a", loudness = MeasuredLoudness(-9f, 0.5f)), MediaItem("/b"), MediaItem("/c")), 0)
        harness.core.play()
        val gains = mutableMapOf<Int, Float?>()
        repeat(1_000) {
            harness.run(10.milliseconds)
            gains[harness.core.snapshots.value.queueIndex] = harness.gain()
        }
        assertEquals(-11f, assertNotNull(gains[0]), 0.01f)
        assertEquals(-11f, assertNotNull(gains[1]), 0.01f, "the quiet song of the album stays quiet")
        assertTrue(assertNotNull(gains[2]) > 0f, "the next album has a level of its own: $gains")
        harness.close()
    }

    @Test
    fun aStreamIsLevelledWhileItPlaysAndNeverMeasuredAhead() = runTest {
        val songs = mapOf("https://a.example/1" to song(0.5f, durationUs = 30_000_000), "https://a.example/2" to song(0.5f))
        val harness = harnessOf(songs)
        harness.core.openQueue(songs.keys.map { MediaItem(it) }, 0)
        assertEquals(0f, assertNotNull(harness.gain()), 0.01f)
        harness.core.play()
        harness.run(20.seconds)
        KitePlayer(harness.core).setBalance(0.01f)
        harness.run(50.milliseconds)
        val lufs = assertNotNull(loudnessOf(tone(-6.02, 3.0))).lufs
        assertEquals(-20f - lufs, assertNotNull(harness.gain()), 0.3f)
        assertEquals(1, harness.backend.openCalls, "the second address was not read for its loudness")
        harness.close()
    }

    @Test
    fun aFilmIsNotMeasuredAhead() = runTest {
        val harness = harnessOf(mapOf("/a" to song(0.5f), "/b" to song(0.5f, video = true)))
        harness.core.openQueue(listOf(MediaItem("/a"), MediaItem("/b")), 0)
        harness.core.play()
        harness.run(2.seconds)
        assertEquals(emptyList(), harness.events.filterIsInstance<PlayerEvent.LoudnessMeasured>())
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    @Test
    fun measureLoudnessReadsAnItemThatDoesNotPlay() = runTest {
        val harness = harnessOf(mapOf("/a" to song(0.5f), "/silent" to song(1e-5f)))
        val player = KitePlayer(harness.core)
        assertEquals(-6f, assertNotNull(player.measureLoudness(MediaItem("/a"))).lufs, 0.1f)
        assertNull(player.measureLoudness(MediaItem("/silent")))
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
        harness.close()
    }

    @Test
    fun onlyAFileOfTheDeviceIsReadAhead() {
        for (uri in listOf("/music/a.flac", "a.flac", "C:\\Music\\a.flac", "file:///a.flac", "content://media/1", "/a/b:c.mp3")) {
            assertTrue(isOnTheDevice(uri), uri)
        }
        for (uri in listOf("https://a.example/a.flac", "HTTP://a", "smb://nas/a.flac", "rtsp://a", "blob:https://a/1")) {
            assertTrue(!isOnTheDevice(uri), uri)
        }
    }

    @Test
    fun aMementoCarriesTheLoudness() = runTest {
        val harness = harnessOf(mapOf("/a" to song(0.5f)))
        val player = KitePlayer(harness.core)
        player.open(MediaItem("/a", loudness = MeasuredLoudness(-9.5f, 0.75f)))
        val kept = assertNotNull(player.memento())
        assertEquals(MeasuredLoudness(-9.5f, 0.75f), PlayerMemento.fromProperties(kept.asProperties()).queue.single().loudness)
        harness.close()
    }
}
