package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Decrypt
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.network.CommonEncryptionCiphers
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/**
 * A segment of one key put into a stream that began with another, as a quality change does it
 * (#1514). FFmpeg keeps the key of the first initialization, so the segment is made plain and
 * written again for it. The variants are those of the clear HLS ladder, under [Mp4Encryptor].
 */
class RewrittenProtectedStreamTest {

    private fun clip(name: String): ByteArray {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        val file = File(dir, name)
        requireTestMedia(file.isFile, "testmedia is missing $name; run scripts/testmedia.sh")
        return file.readBytes()
    }

    private val firstPicture = ContentKey("9eb4050de44b4802932e27d75083e266", "166634c675823c235a4a9446fad52e4d")
    private val firstSound = ContentKey("0c0a0fe1d2c3b4a5968778695a4b3c2d", "f0e1d2c3b4a5968778695a4b3c2d1e0f")
    private val otherPicture = ContentKey("11111111111111111111111111111111", "00112233445566778899aabbccddeeff")
    private val otherSound = ContentKey("22222222222222222222222222222222", "ffeeddccbbaa99887766554433221100")

    private fun raw(vararg keys: ContentKey): Map<String, ByteArray> =
        keys.associate { key -> key.id to key.key.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }

    private suspend fun decoded(bytes: ByteArray, vararg keys: ContentKey): DecodedItem = decodeItem(
        MediaItem("memory://stream.mp4", io = MediaIo.ofBytes(bytes), drm = if (keys.isEmpty()) null else DrmConfig(keys.associate { it.id to it.key })),
    )

    private fun plans(from: List<Fmp4.Track>, to: List<Fmp4.Track>) = from.map { source ->
        Fmp4Rewrite.Plan(source, to.single { it.handler == source.handler }, shiftMicros = 0, endMicros = null, joined = true)
    }

    @Test
    fun aSegmentOfAnotherKeyDecodesAsInTheClearStream() = runBlocking {
        val init = clip("hls/ladder-0-init.mp4")
        val segment = clip("hls/ladder-0-0.m4s")
        val otherInit = clip("hls/ladder-1-init.mp4")
        val otherSegment = clip("hls/ladder-1-1.m4s")
        val clear = decoded(init + segment + Fmp4Rewrite.rewrite(otherSegment, plans(Fmp4.tracks(otherInit), Fmp4.tracks(init))))
        assertEquals(2, clear.pictures.map { it.split(' ')[1] }.distinct().size, "the stream does not change its picture size")
        for (scheme in CencScheme.entries) {
            val first = Mp4Encryptor(scheme, mapOf("vide" to firstPicture, "soun" to firstSound))
            val firstInit = Fmp4.statingPatterns(first.encrypt(init))
            val began = firstInit + first.encryptFragments(segment, init)
            for (otherScheme in CencScheme.entries) {
                // The standard leaves the last bytes of sound clear under cens, and FFmpeg, which the encryptor follows, does not.
                val sound = if (otherScheme == CencScheme.cens) emptyMap() else mapOf("soun" to otherSound)
                val other = Mp4Encryptor(otherScheme, mapOf("vide" to otherPicture) + sound)
                val tracks = Fmp4.tracks(other.encrypt(otherInit))
                val encrypted = other.encryptFragments(otherSegment, otherInit)
                assertNotEquals(otherSegment.toList(), encrypted.toList())
                val plain = Fmp4Decrypt.decrypt(encrypted, tracks, raw(otherPicture, otherSound), CommonEncryptionCiphers)
                val written = Fmp4Rewrite.rewrite(plain, plans(tracks.map { it.unprotected() }, Fmp4.tracks(firstInit)))
                assertEquals(clear, decoded(began + written, firstPicture, firstSound), "$otherScheme in a stream of $scheme")
            }
        }
    }

    /** Clear segments play after a protected initialization without its key, once it is written as a clear one. */
    @Test
    fun aProtectedInitializationWrittenClearServesClearSegments() = runBlocking {
        val init = clip("hls/ladder-0-init.mp4")
        val segment = clip("hls/ladder-0-0.m4s")
        assertSame(init, Fmp4.withoutProtection(init), "a clear initialization is answered itself")
        for (scheme in CencScheme.entries) {
            val encrypted = Mp4Encryptor(scheme, mapOf("vide" to firstPicture, "soun" to firstSound)).encrypt(init)
            val clear = Fmp4.withoutProtection(encrypted)
            assertEquals(encrypted.size, clear.size)
            assertEquals(listOf(null, null), Fmp4.tracks(clear).map { it.protection })
            assertEquals(decoded(init + segment), decoded(clear + segment), "$scheme")
        }
    }

    /** The same way back for the fragments that the `ffmpeg` command line encrypts. */
    @Test
    fun fragmentsThatFFmpegEncryptedDecodeAsBefore() = runBlocking {
        val file = clip("protected-fragmented.mp4")
        val fragments = Fmp4.boxes(file, 0, file.size).first { it.type == "moof" }.start
        val init = file.copyOf(fragments)
        val tracks = Fmp4.tracks(init)
        val plain = Fmp4Decrypt.decrypt(file.copyOfRange(fragments, file.size), tracks, raw(firstPicture), CommonEncryptionCiphers)
        val written = Fmp4Rewrite.rewrite(plain, tracks.map { Fmp4Rewrite.Plan(it.unprotected(), it, 0, null) })
        assertEquals(decoded(file, firstPicture).pictures, decoded(init + written, firstPicture).pictures)
    }
}
