package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.TrackId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The stored form of a song map: what it keeps, and what it refuses.
 *
 * A stored map is read back into the analysis worker, so a file this release cannot trust has to
 * answer null rather than a map with wrong numbers in it. Every rejection below is a file that a
 * real cache directory produces: an older release's map, a half-written file, and a file that is
 * not a map at all.
 */
class SongMapCodecTest {

    private fun sample(): SongMap = SongMap(
        version = SongMap.VERSION,
        track = TrackId(3),
        coveredThroughMicros = 242_000_000L,
        complete = true,
        referencePower = 0.18407720014689583,
        structure = arrayOf(
            AudioDetection(AudioEventKind.SectionBoundary, 1_000_000L, 1_200_000L, 0.5f, 0.75f, 0.25f),
            AudioDetection(AudioEventKind.Drop, 60_000_000L, 60_100_000L, 0.9f, 0.6f, 0.8f),
        ),
        keys = arrayOf(
            KeySegment(0L, 60_000_000L, 9, KeyMode.Minor, 0.7f),
            KeySegment(60_000_000L, 242_000_000L, 2, KeyMode.Major, 0.55f),
        ),
        levelCurve = floatArrayOf(-30.5f, -28.25f, -70f, 0f, -12.125f),
        curveStartMicros = 100_000L,
    )

    @Test
    fun aMapSurvivesBeingStoredAndReadBack() {
        val original = sample()
        val copy = assertNotNull(decodeSongMap(encodeSongMap(original)), "a map this release wrote")
        assertEquals(original.version, copy.version)
        assertEquals(original.track, copy.track)
        assertEquals(original.coveredThroughMicros, copy.coveredThroughMicros)
        assertEquals(original.complete, copy.complete)
        assertEquals(original.referencePower, copy.referencePower)
        assertEquals(original.curveStartMicros, copy.curveStartMicros)
        assertTrue(original.levelCurve.contentEquals(copy.levelCurve), "the level curve changed")
        assertEquals(original.structureCount, copy.structureCount)
        for (index in 0 until original.structureCount) {
            val was = original.structure(index)
            val now = copy.structure(index)
            assertEquals(was.kind, now.kind)
            assertEquals(was.ptsMicros, now.ptsMicros)
            assertEquals(was.availableMicros, now.availableMicros)
            assertSameFloat(was.strength, now.strength)
            assertSameFloat(was.confidence, now.confidence)
            assertSameFloat(was.surprise, now.surprise)
        }
        assertEquals(original.keyCount, copy.keyCount)
        for (index in 0 until original.keyCount) {
            val was = original.key(index)
            val now = copy.key(index)
            assertEquals(was.startMicros, now.startMicros)
            assertEquals(was.endMicros, now.endMicros)
            assertEquals(was.tonic, now.tonic)
            assertEquals(was.mode, now.mode)
            assertSameFloat(was.confidence, now.confidence)
        }
        // The map is read back to decide what a picture does, so its readings must match exactly.
        assertEquals(original.levelAt(350_000L), copy.levelAt(350_000L))
    }

    private fun withReference(power: Double): SongMap = sample().let {
        SongMap(it.version, it.track, it.coveredThroughMicros, it.complete, power,
            arrayOf(it.structure(0)), arrayOf(it.key(0)), it.levelCurve, it.curveStartMicros)
    }

    @Test
    fun aStoredReferenceThatTheAnalysisCannotUseIsACacheMiss() {
        for (power in listOf(Double.NaN, 0.0, -1.0, Double.POSITIVE_INFINITY)) {
            assertNull(decodeSongMap(encodeSongMap(withReference(power))), "a stored reference of $power")
        }
        assertNotNull(decodeSongMap(encodeSongMap(withReference(0.25))))
    }

    @Test
    fun aStoredLevelThatIsNotANumberIsACacheMiss() {
        val map = sample().let {
            SongMap(it.version, it.track, it.coveredThroughMicros, it.complete, it.referencePower,
                arrayOf(it.structure(0)), arrayOf(it.key(0)), floatArrayOf(-30f, Float.NaN, -20f), it.curveStartMicros)
        }
        assertNull(decodeSongMap(encodeSongMap(map)))
    }

    @Test
    fun aMapWhoseCurveStartsBeforeZeroIsStillUsable() {
        // Media time can start below zero, for example with an encoder delay trimmed by the container.
        val map = sample().let {
            SongMap(it.version, it.track, it.coveredThroughMicros, it.complete, it.referencePower,
                arrayOf(it.structure(0)), arrayOf(it.key(0)), it.levelCurve, -100_000L)
        }
        val copy = assertNotNull(decodeSongMap(encodeSongMap(map)))
        assertEquals(-100_000L, copy.curveStartMicros)
    }

    @Test
    fun aStoredStrengthOrConfidenceOutsideZeroToOneIsACacheMiss() {
        fun withDetection(detection: AudioDetection, keyConfidence: Float = 0.5f) = sample().let {
            SongMap(it.version, it.track, it.coveredThroughMicros, it.complete, it.referencePower,
                arrayOf(detection), arrayOf(KeySegment(0L, 1_000_000L, 3, KeyMode.Major, keyConfidence)),
                it.levelCurve, it.curveStartMicros)
        }
        val kind = AudioEventKind.SectionBoundary
        assertNotNull(decodeSongMap(encodeSongMap(withDetection(AudioDetection(kind, 1L, 2L, 0.5f, 0.5f, 0.5f)))))
        assertNull(decodeSongMap(encodeSongMap(withDetection(AudioDetection(kind, 1L, 2L, 50f, 0.5f, 0.5f)))), "strength 50")
        assertNull(decodeSongMap(encodeSongMap(withDetection(AudioDetection(kind, 1L, 2L, 0.5f, -0.1f, 0.5f)))), "confidence below 0")
        assertNull(decodeSongMap(encodeSongMap(withDetection(AudioDetection(kind, 1L, 2L, 0.5f, 0.5f, 2f)))), "surprise 2")
        assertNull(decodeSongMap(encodeSongMap(withDetection(AudioDetection(kind, 1L, 2L, 0.5f, 0.5f, 0.5f), keyConfidence = 3f))), "key confidence 3")
    }

    @Test
    fun aStoredKeyOutsideTheOctaveIsACacheMiss() {
        val map = sample().let {
            SongMap(it.version, it.track, it.coveredThroughMicros, it.complete, it.referencePower,
                arrayOf(it.structure(0)), arrayOf(KeySegment(0L, 1_000_000L, 12, KeyMode.Major, 0.5f)),
                it.levelCurve, it.curveStartMicros)
        }
        assertNull(decodeSongMap(encodeSongMap(map)))
    }

    @Test
    fun aPartialMapKeepsItsMissingReference() {
        val partial = SongMap(SongMap.VERSION, TrackId(0), 30_000_000L, complete = false, referencePower = null,
            structure = emptyArray(), keys = emptyArray(), levelCurve = FloatArray(0), curveStartMicros = 0L)
        val copy = assertNotNull(decodeSongMap(encodeSongMap(partial)))
        assertNull(copy.referencePower, "a partial map must not gain a reference")
        assertEquals(false, copy.complete)
        assertEquals(0, copy.levelCurve.size)
    }

    @Test
    fun aFileFromAnotherAnalysisVersionIsRefused() {
        val bytes = encodeSongMap(sample())
        // The version is the second field, right after the magic.
        bytes[4] = (SongMap.VERSION + 1).toByte()
        assertNull(decodeSongMap(bytes), "a map from another analysis version was accepted")
        // Version 1 is what 0.0.26 and 0.0.27 wrote, before three fixes changed what a map holds (#659).
        bytes[4] = 1
        assertNull(decodeSongMap(bytes), "a map stored by 0.0.27 was accepted")
    }

    @Test
    fun aTruncatedOrForeignFileIsRefusedRatherThanCrashing() {
        val bytes = encodeSongMap(sample())
        for (size in listOf(0, 3, 8, 20, bytes.size - 1)) {
            assertNull(decodeSongMap(bytes.copyOf(size)), "$size bytes of a map were accepted")
        }
        assertNull(decodeSongMap(ByteArray(64) { 0x7F }), "a file that is not a map was accepted")
        assertNull(decodeSongMap("not a song map at all".encodeToByteArray()), "text was accepted")
    }

    @Test
    fun aCorruptLengthCannotAskForAnEnormousAllocation() {
        val bytes = encodeSongMap(sample())
        // The structure count sits after magic, version, track, covered, complete, hasReference, reference.
        val at = 4 + 4 + 4 + 8 + 1 + 1 + 8
        for (shift in 0 until 4) bytes[at + shift] = (Int.MAX_VALUE ushr (shift * 8)).toByte()
        assertNull(decodeSongMap(bytes), "a corrupt count was trusted")
    }

    /**
     * A count the bytes left cannot hold is a cache miss before anything is allocated: a file of
     * 64 KiB cannot declare 65,536 structure events of 32 bytes each (#955).
     */
    @Test
    fun aCountTheFileCannotHoldIsACacheMiss() {
        val bytes = ByteArray(64 * 1024)
        putInt(bytes, 0, 0x4B534D31)
        putInt(bytes, 4, SongMap.VERSION)
        putInt(bytes, COUNT_OFFSET, bytes.size)
        assertNull(decodeSongMap(bytes))
        // A real map still reads back.
        assertNotNull(decodeSongMap(encodeSongMap(sample())))
    }

    @Test
    fun aStoredMapPastTheSizeLimitIsACacheMiss() {
        val bytes = encodeSongMap(sample()).copyOf(MAX_SONG_MAP_BYTES + 1)
        assertNull(decodeSongMap(bytes))
    }

    private fun putInt(bytes: ByteArray, at: Int, value: Int) {
        for (shift in 0 until 4) bytes[at + shift] = (value ushr (shift * 8)).toByte()
    }

    private companion object {
        /** Where the structure count sits: magic, version, track, covered, two flags, reference. */
        const val COUNT_OFFSET = 4 + 4 + 4 + 8 + 1 + 1 + 8
    }
}
