package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The answers a real NFS server gives now and then, from a server in memory. */
class NfsAnswersTest {

    private val film = ByteArray(700_000) { (it * 13).toByte() }

    private fun withServer(block: suspend CoroutineScope.(ScriptedNfsServer) -> Unit) = runBlocking {
        ScriptedNfsServer().use { server ->
            server.entries["films/film.mkv"] = film
            withTimeout(60.seconds) { this.block(server) }
        }
    }

    private suspend fun ScriptedNfsServer.open(path: String, stall: Duration = 5.seconds): RemoteFileMediaIo =
        NfsMediaIo.open(checkNotNull(NfsAddress.parse(address(path))), stall)

    private suspend fun ScriptedNfsServer.refusal(path: String, stall: Duration = 5.seconds): String =
        assertIs<PlaybackError.SourceUnavailable>(assertFailsWith<PlaybackException> { open(path, stall) }.error).detail.orEmpty()

    private suspend fun RemoteFileMediaIo.whole(): ByteArray {
        val into = ByteArray(film.size)
        var at = 0
        while (at < into.size) at += read(into, at, into.size - at).also { check(it > 0) { "the file ended at $at" } }
        return into
    }

    @Test
    fun aSymbolicLinkIsFollowed() = withServer { server ->
        server.entries["latest.mkv"] = "films/film.mkv"
        server.entries["shows"] = "films"
        server.entries["films/back.mkv"] = "../films/./film.mkv"
        server.entries["whole.mkv"] = "/media/films/film.mkv"
        for (path in listOf("latest.mkv", "shows/film.mkv", "films/back.mkv", "whole.mkv")) {
            server.open(path).use { assertContentEquals(film, it.whole(), path) }
        }
    }

    @Test
    fun aLinkThatLeavesTheExportOrRunsInACircleSaysSo() = withServer { server ->
        server.entries["out.mkv"] = "/home/film.mkv"
        server.entries["up.mkv"] = "../film.mkv"
        server.entries["circle.mkv"] = "circle.mkv"
        assertTrue("out of the export" in server.refusal("out.mkv"))
        assertTrue("out of the export" in server.refusal("up.mkv"))
        assertTrue("symbolic links" in server.refusal("circle.mkv"))
    }

    @Test
    fun aServerThatSaysTryAgainLaterIsAskedAgain() = withServer { server ->
        val left = AtomicInteger(2)
        server.refuse = { procedure, _ ->
            if (procedure == ScriptedNfsServer.READ && left.getAndDecrement() > 0) NfsStatus.JUKEBOX else null
        }
        server.open("films/film.mkv").use { assertContentEquals(film, it.whole()) }
        server.refuse = { _, _ -> NfsStatus.JUKEBOX }
        assertTrue("try again later" in server.refusal("films/film.mkv", stall = 1500.milliseconds))
    }

    @Test
    fun aStaleHandleIsLookedUpAgainOnce() = withServer { server ->
        val left = AtomicInteger(1)
        server.refuse = { procedure, _ ->
            if (procedure == ScriptedNfsServer.READ && left.getAndDecrement() > 0) NfsStatus.STALE else null
        }
        server.open("films/film.mkv").use { assertContentEquals(film, it.whole()) }
        assertEquals(4, server.connections, "two opens make four connections")
    }

    /** A break of the network in the middle of the film is healed and reported (#1244). */
    @Test
    fun aConnectionThatBreaksIsMadeAgain() = withServer { server ->
        val warnings = mutableListOf<PlaybackWarning>()
        server.open("films/film.mkv").use { io ->
            io.setWarningSink { warnings += it }
            assertTrue(io.read(ByteArray(65_536), 0, 65_536) > 0)
            server.cut()
            io.seek(0)
            io.seek(300_000)
            val into = ByteArray(1_000)
            assertEquals(1_000, io.read(into, 0, 1_000))
            assertContentEquals(film.copyOfRange(300_000, 301_000), into)
        }
        assertTrue(warnings.any { it is PlaybackWarning.SourceReconnecting }, "$warnings")
    }

    /** The answer of a read that was cut is taken off the connection, which stays in use (#1472). */
    @Test
    fun aCutReadKeepsItsConnection() = withServer { server ->
        server.open("films/film.mkv").use { io ->
            val connections = server.connections
            server.answer = { procedure, reply ->
                if (procedure == ScriptedNfsServer.READ) Thread.sleep(300)
                reply
            }
            val read = launch(nfsDispatcher) { io.read(ByteArray(10), 0, 10) }
            delay(100)
            read.cancelAndJoin()
            io.seek(200_000)
            val into = ByteArray(1_000)
            assertEquals(1_000, io.read(into, 0, 1_000))
            assertContentEquals(film.copyOfRange(200_000, 201_000), into)
            assertEquals(connections, server.connections)
        }
    }

    @Test
    fun aFileThatGrowsReadsOn() = withServer { server ->
        server.open("films/film.mkv").use { io ->
            io.whole()
            assertEquals(-1, io.read(ByteArray(10), 0, 10))
            server.entries["films/film.mkv"] = film + ByteArray(100) { 7 }
            val into = ByteArray(200)
            assertEquals(100, io.read(into, 0, 200))
            assertContentEquals(ByteArray(100) { 7 }, into.copyOf(100))
        }
    }

    /** A list of exports that never comes is not an empty one, so the open says what happened (#1323). */
    @Test
    fun aMountServiceThatStaysSilentIsNamedAsSuch() = withServer { server ->
        server.answer = { procedure, reply -> if (procedure == -5) null else reply }
        assertTrue("did not answer within" in server.refusal("films/film.mkv", stall = 1.seconds))
        server.answer = { procedure, reply -> if (procedure == -5) reply.copyOf(reply.size - 6) else reply }
        assertEquals("the server's reply ended early", server.refusal("films/film.mkv", stall = 1.seconds))
    }
}
