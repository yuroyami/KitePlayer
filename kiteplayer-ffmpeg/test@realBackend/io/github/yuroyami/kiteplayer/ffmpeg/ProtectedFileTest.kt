package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * An MP4 under Common Encryption plays with the keys of its item (#1514). `protected.mp4` holds the
 * samples of `protected-clear.mp4` under one key, and `protected-fragmented.mp4` those of its picture
 * in fragments.
 */
class ProtectedFileTest {

    private val keyId = "9eb4050de44b4802932e27d75083e266"
    private val key = "166634c675823c235a4a9446fad52e4d"

    @Test
    fun theRightKeyGivesThePicturesAndTheSoundOfTheClearFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val clear = decodeItem(MediaItem("$mediaDir/protected-clear.mp4"))
        assertEquals(60, clear.pictures.size)
        // An id is taken as a UUID and in capitals too.
        val keys = DrmConfig(mapOf("9EB4050D-E44B-4802-932E-27D75083E266" to key.uppercase()))
        assertEquals(clear, decodeItem(MediaItem("$mediaDir/protected.mp4", drm = keys)), "from its path")
        val bytes = checkNotNull(readTestFile("$mediaDir/protected.mp4"))
        assertEquals(clear, decodeItem(MediaItem("memory://film.mp4", io = MediaIo.ofBytes(bytes), drm = keys)), "from a reader")
    }

    @Test
    fun aFragmentedFilePlaysToo() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = "$mediaDir/protected-fragmented.mp4"
        // ffmpeg 6.1 cannot write it, and testmedia/MANIFEST.txt says so.
        if (readTestFile(path) == null) return@runBlocking println("skipped: no $path")
        val clear = decodeItem(MediaItem("$mediaDir/protected-clear.mp4"))
        val fragmented = decodeItem(MediaItem(path, drm = DrmConfig(mapOf(keyId to key))))
        // The fragments count time in other units, so only the times differ, by a microsecond.
        assertEquals(clear.pictures.map { it.substringAfter(' ') }, fragmented.pictures.map { it.substringAfter(' ') })
    }

    @Test
    fun aKeyThatIsMissingIsNamed() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val other = DrmConfig(mapOf("00000000-0000-0000-0000-000000000001" to key))
        val failure = assertFailsWith<PlaybackException> { decodeItem(MediaItem("$mediaDir/protected.mp4", drm = other)) }
        assertEquals(PlaybackError.DrmKeyMissing("$mediaDir/protected.mp4", keyId), failure.error)
        assertFalse(key in failure.toString(), failure.toString())
    }

    @Test
    fun aClearFilePlaysAsBeforeWithKeysSet() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val keys = DrmConfig(mapOf(keyId to key))
        assertEquals(
            decodeItem(MediaItem("$mediaDir/protected-clear.mp4")),
            decodeItem(MediaItem("$mediaDir/protected-clear.mp4", drm = keys)),
        )
        // A Matroska file, whose reader does not know the option, must not warn of it either.
        for (name in listOf("protected-clear.mp4", "baseline.mkv")) {
            val warnings = mutableListOf<PlaybackWarning>()
            KiteFFmpegMediaBackend(onWarning = { warnings += it }).open(MediaItem("$mediaDir/$name", drm = keys)).close()
            assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.OptionsUnused>(), name)
        }
    }
}
