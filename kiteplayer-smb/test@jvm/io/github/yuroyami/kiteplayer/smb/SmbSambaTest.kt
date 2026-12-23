package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The SMB reader against a real Samba server on the loopback address (#704). Each test reads the
 * file through the reader, in order and at random positions, and compares every byte with the file
 * on disk. Without Samba installed the tests say so and pass, as the SRT interop tests do without
 * srt-live-transmit.
 */
class SmbSambaTest {

    private val clip: File = File(testMediaDirectory(), "sync1080p30.mp4")

    @Test
    fun aSignedInUserReadsTheWholeFileOnTheHighestDialect() = withSamba("server signing = mandatory") { server ->
        readAndCompare(server.address(clip.name))
    }

    @Test
    fun aGuestReadsTheWholeFile() = withSamba { server ->
        readAndCompare(server.address(clip.name, user = null))
    }

    @Test
    fun smb21SignsWithHmacSha256() = withSamba("server max protocol = SMB2_10", "server signing = mandatory") { server ->
        readAndCompare(server.address(clip.name), SmbDialects.SMB_2_1)
    }

    @Test
    fun smb30SignsWithAesCmac() = withSamba("server max protocol = SMB3_00", "server signing = mandatory") { server ->
        readAndCompare(server.address(clip.name), SmbDialects.SMB_3_0)
    }

    @Test
    fun smb302EncryptsWithAesCcm() = withSamba("server max protocol = SMB3_02", "server smb encrypt = required") { server ->
        readAndCompare(server.address(clip.name), SmbDialects.SMB_3_0_2, SmbClient.CIPHER_AES_128_CCM)
    }

    @Test
    fun smb311EncryptsWithAesCcm() =
        withSamba("server smb encrypt = required", "server smb3 encryption algorithms = aes-128-ccm") { server ->
            readAndCompare(server.address(clip.name), expectedCipher = SmbClient.CIPHER_AES_128_CCM)
        }

    @Test
    fun smb311EncryptsWithAesGcm() =
        withSamba("server smb encrypt = required", "server smb3 encryption algorithms = aes-128-gcm") { server ->
            readAndCompare(server.address(clip.name), expectedCipher = SmbClient.CIPHER_AES_128_GCM)
        }

    @Test
    fun aWrongPasswordFailsWithATypedErrorThatNeverShowsIt() = withSamba { server ->
        val wrong = "not-the-Password-42"
        val failure = assertFailsWith<PlaybackException> {
            SmbMediaIoResolverProvider().create().resolve(server.address(clip.name, password = wrong))
        }
        val error = assertIs<PlaybackError.SourceUnavailable>(failure.error)
        assertEquals("the server refused the user name or password", error.detail)
        for (text in listOf(failure.message.orEmpty(), failure.toString(), error.toString(), error.message, error.uri, failure.stackTraceToString())) {
            assertFalse(wrong in text, "the password is in: $text")
            assertFalse(SambaServer.PASSWORD in text, "the right password is in: $text")
        }
    }

    @Test
    fun aMissingFileAndAMissingShareSaySo() = withSamba { server ->
        val file = assertFailsWith<PlaybackException> { SmbMediaIoResolverProvider().create().resolve(server.address("nothing-here.mkv")) }
        assertEquals("the share has no file at that path", (file.error as PlaybackError.SourceUnavailable).detail)
        val share = assertFailsWith<PlaybackException> {
            SmbMediaIoResolverProvider().create().resolve(server.address(clip.name).replace("/media/", "/nope/"))
        }
        assertEquals("the server has no share of that name", (share.error as PlaybackError.SourceUnavailable).detail)
    }

    private suspend fun readAndCompare(uri: String, dialect: Int = SmbDialects.SMB_3_1_1, expectedCipher: Int? = null) {
        val expected = clip.readBytes()
        val io = assertIs<RemoteFileMediaIo>(SmbMediaIoResolverProvider().create().resolve(uri))
        io.use {
            assertEquals(dialect, io.smb?.dialect, "the wrong dialect")
            if (expectedCipher != null) assertEquals(expectedCipher, io.smb?.encryptionCipher, "the session did not encrypt as asked")
            assertEquals(expected.size.toLong(), io.size)
            // In order, in reads of the size FFmpeg asks for.
            val whole = ByteArray(expected.size)
            var at = 0
            while (true) {
                val count = io.read(whole, at, minOf(32_768, whole.size - at).coerceAtLeast(1))
                if (count < 0) break
                at += count
                if (at == whole.size) {
                    assertEquals(-1, io.read(ByteArray(1), 0, 1), "a read past the end must end the stream")
                    break
                }
            }
            assertEquals(expected.size, at)
            assertContentEquals(expected, whole)
            // Backward and forward, anywhere.
            val random = Random(704)
            repeat(40) {
                val position = random.nextLong(expected.size.toLong())
                io.seek(position)
                val buffer = ByteArray(random.nextInt(1, 200_000))
                val count = io.read(buffer, 0, buffer.size)
                assertTrue(count > 0, "nothing read at $position")
                assertContentEquals(expected.copyOfRange(position.toInt(), position.toInt() + count), buffer.copyOf(count), "wrong bytes at $position")
            }
        }
    }

    private fun withSamba(vararg extra: String, block: suspend (SambaServer) -> Unit) = runBlocking {
        SambaServer.requireHere("SmbSambaTest")
        check(clip.isFile) { "no ${clip.name}; run scripts/testmedia.sh" }
        SambaServer(clip.parentFile, extra.toList()).use { block(it) }
    }
}

internal fun testMediaDirectory(): String = System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia"
