package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The NFS reader against a real NFS-Ganesha server on the loopback address (#1011). The reads
 * compare every byte with the file on disk, in order and at random positions. Without a server
 * that this account can run, the tests say so and pass, as the Samba tests do.
 */
class NfsServerTest {

    private val clip: File = File(testMediaDirectory(), "sync1080p30.mp4")

    @Test
    fun theReaderFindsThePortsAndReadsTheWholeFile() = withServer { server ->
        readAndCompare(server.address(clip.name))
    }

    @Test
    fun theAddressCanNameBothPorts() = withServer { server ->
        readAndCompare(server.address(clip.name, direct = true))
    }

    @Test
    fun anExportThatTakesOnlyPrivilegedPortsFailsWithATypedErrorAndNoWait() = withServer { server ->
        val started = System.nanoTime()
        val failure = assertFailsWith<PlaybackException> {
            withTimeout(20.seconds) { NfsMediaIoResolverProvider().create().resolve(server.secureAddress()) }
        }
        val error = assertIs<PlaybackError.SourceUnavailable>(failure.error)
        assertTrue("insecure" in error.detail.orEmpty(), "the reason does not name the insecure option: ${error.detail}")
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(seconds < 5, "the refusal took $seconds s")
    }

    @Test
    fun aMissingFileAndAFolderSaySo() = withServer { server ->
        val missing = assertFailsWith<PlaybackException> { NfsMediaIoResolverProvider().create().resolve(server.address("nothing-here.mkv")) }
        assertEquals("the export has no file at that path", (missing.error as PlaybackError.SourceUnavailable).detail)
        val folder = assertFailsWith<PlaybackException> {
            NfsMediaIoResolverProvider().create().resolve("nfs://127.0.0.1${server.mediaDir.canonicalPath}")
        }
        assertEquals("the path names a folder, not a file", (folder.error as PlaybackError.SourceUnavailable).detail)
    }

    @Test
    fun aPathOutsideEveryExportFails() = withServer { _ ->
        val failure = assertFailsWith<PlaybackException> {
            withTimeout(20.seconds) { NfsMediaIoResolverProvider().create().resolve("nfs://127.0.0.1/no/such/export/film.mkv") }
        }
        assertIs<PlaybackError.SourceUnavailable>(failure.error)
    }

    private suspend fun readAndCompare(uri: String) {
        val expected = clip.readBytes()
        val io = assertIs<RemoteFileMediaIo>(NfsMediaIoResolverProvider().create().resolve(uri))
        io.use {
            assertEquals(expected.size.toLong(), io.size)
            assertTrue(checkNotNull(io.nfs).readChunk >= 32_768, "reads of ${checkNotNull(io.nfs).readChunk} bytes")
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
            val random = Random(1011)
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

    private fun withServer(block: suspend (NfsServer) -> Unit) = runBlocking {
        NfsServer.requireHere("NfsServerTest")
        check(clip.isFile) { "no ${clip.name}; run scripts/testmedia.sh" }
        block(NfsServer.shared)
    }
}

internal fun testMediaDirectory(): String = System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia"
