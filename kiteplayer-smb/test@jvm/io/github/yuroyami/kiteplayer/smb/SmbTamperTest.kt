package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A host between the reader and a real Samba server changes the traffic, and the reader must notice.
 * Each test puts [SmbRelay] in front of the server. Without Samba installed the tests say so and pass.
 */
class SmbTamperTest {

    private val clip: File = File(testMediaDirectory(), "sync1080p30.mp4")

    @Test
    fun aChangedReadReplyFailsTheReadOnSmb21() = changedReadFails("server max protocol = SMB2_10")

    @Test
    fun aChangedReadReplyFailsTheReadOnSmb302() = changedReadFails("server max protocol = SMB3_02")

    @Test
    fun aChangedReadReplyFailsTheReadOnSmb311() = changedReadFails()

    private fun changedReadFails(vararg extra: String) = withSamba(*extra) { server ->
        val relay = SmbRelay(server.port, toClient = { message ->
            if (SmbRelay.plain(message) && SmbRelay.command(message) == SmbClient.COMMAND_READ && SmbRelay.status(message) == 0) {
                val dataOffset = message.u8(SmbClient.HEADER_SIZE + 2)
                message[dataOffset + 100] = (message[dataOffset + 100].toInt() xor 0x01).toByte()
            }
            message
        })
        relay.use {
            val io = assertIs<RemoteFileMediaIo>(SmbMediaIoResolverProvider().create().resolve(relay.route(server.address(clip.name))))
            io.use {
                val failure = assertFailsWith<MediaIoException> { io.read(ByteArray(4096), 0, 4096) }
                assertContains(failure.message.orEmpty(), "signature")
            }
        }
    }

    /** A connection that breaks while a file plays is made again at the same place (#1244). */
    @Test
    fun aConnectionThatBreaksIsMadeAgain() = withSamba { server ->
        val reads = AtomicInteger(0)
        val relay = SmbRelay(server.port, toClient = { message ->
            if (SmbRelay.plain(message) && SmbRelay.command(message) == SmbClient.COMMAND_READ && reads.incrementAndGet() == 2) {
                throw IOException("the network went away")
            }
            message
        })
        relay.use {
            val io = assertIs<RemoteFileMediaIo>(SmbMediaIoResolverProvider().create().resolve(relay.route(server.address(clip.name))))
            val warnings = mutableListOf<PlaybackWarning>()
            io.setWarningSink { warnings += it }
            io.use {
                val head = ByteArray(400_000)
                var at = 0
                while (at < head.size) at += io.read(head, at, head.size - at).also { check(it > 0) }
                assertContentEquals(clip.readBytes().copyOf(head.size), head)
            }
            assertIs<PlaybackWarning.SourceReconnecting>(warnings.single())
        }
    }

    /** An answer that ends early says so, and names the step (#1323). */
    @Test
    fun anAnswerThatEndsEarlySaysWhichStepItWas() = withSamba { server ->
        for ((command, step) in listOf(SmbClient.COMMAND_NEGOTIATE to "negotiate", SmbClient.COMMAND_SESSION_SETUP to "sign-in")) {
            val relay = SmbRelay(server.port, toClient = { message ->
                if (SmbRelay.command(message) == command) message.copyOf(SmbClient.HEADER_SIZE + 2) else message
            })
            relay.use {
                assertEquals("the server's answer to the $step request is too short", openFails(relay.route(server.address(clip.name))))
            }
        }
    }

    /** A signed read of 1 MiB copies the bytes it needs and no more (#1342). */
    @Test
    fun aSignedReadAllocatesLessThanTwiceItsSize() = withSamba("server signing = mandatory") { server ->
        val address = checkNotNull(SmbAddress.parse(server.address(clip.name)))
        SmbClient.open(address).use { client ->
            repeat(3) { check(client.read(0, 1 shl 20) > 0) }
            val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val thread = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(thread)
            val count = client.read(0, 1 shl 20)
            val allocated = threads.getThreadAllocatedBytes(thread) - before
            assertTrue(allocated < 2 * count, "a read of $count bytes allocated $allocated")
        }
    }

    @Test
    fun aForgedGuestFlagFailsTheSignIn() = withSamba { server ->
        val relay = SmbRelay(server.port, toClient = { message ->
            if (SmbRelay.plain(message) && SmbRelay.command(message) == SmbClient.COMMAND_SESSION_SETUP && SmbRelay.status(message) == 0) {
                message[SmbClient.HEADER_SIZE + 2] = (message[SmbClient.HEADER_SIZE + 2].toInt() or SmbClient.SESSION_FLAG_IS_GUEST).toByte()
            }
            message
        })
        relay.use { assertContains(openFails(relay.route(server.address(clip.name))), "guest") }
    }

    @Test
    fun aClearedEncryptionFlagFailsTheSignatureCheck() = withSamba("server smb encrypt = required") { server ->
        val relay = SmbRelay(server.port, toClient = { message ->
            if (SmbRelay.plain(message) && SmbRelay.command(message) == SmbClient.COMMAND_SESSION_SETUP && SmbRelay.status(message) == 0) {
                message[SmbClient.HEADER_SIZE + 2] = (message[SmbClient.HEADER_SIZE + 2].toInt() and SmbClient.SESSION_FLAG_ENCRYPT_DATA.inv()).toByte()
            }
            message
        })
        relay.use { assertContains(openFails(relay.route(server.address(clip.name))), "signature") }
    }

    @Test
    fun aDialectDowngradeFrom311To302FailsTheOpen() = withSamba { server ->
        val relay = SmbRelay(server.port, toServer = { message ->
            if (SmbRelay.plain(message) && SmbRelay.command(message) == SmbClient.COMMAND_NEGOTIATE) {
                val b = SmbClient.HEADER_SIZE
                val count = message.u16(b + 2)
                if (message.u16(b + 36 + 2 * (count - 1)) == SmbDialects.SMB_3_1_1) {
                    // One dialect fewer, and no negotiate contexts, which only 3.1.1 reads.
                    message[b + 2] = (count - 1).toByte()
                    message.putU32(b + 28, 0)
                    message[b + 32] = 0
                    message[b + 33] = 0
                }
            }
            message
        })
        relay.use { openFails(relay.route(server.address(clip.name))) }
    }

    @Test
    fun anUnchangedRelayStillReads() = withSamba("server max protocol = SMB3_02") { server ->
        SmbRelay(server.port).use { relay ->
            val io = assertIs<RemoteFileMediaIo>(SmbMediaIoResolverProvider().create().resolve(relay.route(server.address(clip.name))))
            io.use {
                assertEquals(SmbDialects.SMB_3_0_2, io.smb?.dialect)
                val head = ByteArray(65_536)
                var at = 0
                while (at < head.size) at += io.read(head, at, head.size - at).also { check(it > 0) }
                assertContentEquals(clip.readBytes().copyOf(head.size), head)
            }
        }
    }

    @Test
    fun aServerThatMapsTheUserToAGuestIsRefused() = withSamba { server ->
        assertContains(openFails(server.address(clip.name, user = "no-such-user-704")), "guest")
    }

    @Test
    fun aServerBelowTheLowestVersionIsRefused() = withSamba("server max protocol = SMB2_10") { server ->
        assertContains(openFails(server.address(clip.name) + "?minversion=3.0"), "from 3.0 up")
    }

    @Test
    fun theLowestVersionIsKeptWhenTheServerHasIt() = withSamba { server ->
        val io = assertIs<RemoteFileMediaIo>(SmbMediaIoResolverProvider().create().resolve(server.address(clip.name) + "?minversion=3.1.1"))
        io.use { assertEquals(SmbDialects.SMB_3_1_1, io.smb?.dialect) }
    }

    /** Opens [uri], which must fail, and answers the reason the error gives. */
    private suspend fun openFails(uri: String): String {
        val failure = assertFailsWith<PlaybackException> { SmbMediaIoResolverProvider().create().resolve(uri) }
        return assertIs<PlaybackError.SourceUnavailable>(failure.error).detail.orEmpty()
    }

    private fun withSamba(vararg extra: String, block: suspend (SambaServer) -> Unit) = runBlocking {
        SambaServer.requireHere("SmbTamperTest")
        check(clip.isFile) { "no ${clip.name}; run scripts/testmedia.sh" }
        SambaServer(clip.parentFile, extra.toList()).use { block(it) }
    }
}
