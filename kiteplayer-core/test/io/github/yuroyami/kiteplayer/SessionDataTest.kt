package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

/** What an HLS stream carries for the app (#1590). */
class SessionDataTest {

    private val title = HlsSessionData("com.test.title", "A film", "en")
    private val lyrics = HlsSessionData("com.test.lyrics", uri = "https://cdn.test/lyrics.json")

    /** A reader of the item that has one file beside it, and says what it was asked for. */
    private class Beside(private val files: Map<String, ByteArray>) {
        val asked = mutableListOf<String>()
        val factory = MediaIoFactory {
            val root = MediaIo.ofBytes(ByteArray(4)).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo? {
                    asked += uri
                    return files[uri]?.let { MediaIo.ofBytes(it).open() }
                }
            }
        }
    }

    @Test
    fun theEntriesAreInTheStateAndAnAddressLoadsWhenAsked() = runTest {
        val files = Beside(mapOf("https://cdn.test/lyrics.json" to byteArrayOf(1, 2, 3)))
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(title, lyrics)))
        assertFailsWith<IllegalStateException> { harness.core.loadSessionData(lyrics) }
        harness.core.open(MediaItem("scripted://media", io = files.factory))
        assertEquals(listOf(title, lyrics), harness.core.snapshots.value.sessionData)
        assertEquals(emptyList(), files.asked, "nothing is loaded by itself")
        assertContentEquals(byteArrayOf(1, 2, 3), harness.core.loadSessionData(lyrics))
        assertFailsWith<IllegalArgumentException> { harness.core.loadSessionData(title) }
        val missing = assertFailsWith<PlaybackException> { harness.core.loadSessionData(lyrics.copy(uri = "https://cdn.test/gone")) }
        assertIs<PlaybackError.SourceUnavailable>(missing.error)
        harness.core.stop()
        assertEquals(emptyList(), harness.core.snapshots.value.sessionData)
        harness.close()
    }

    @Test
    fun aStreamFromAServerReadsNoFileOfThisDevice() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(title)))
        harness.core.open(MediaItem("https://cdn.test/master.m3u8"))
        for (address in listOf("file:///etc/hosts", "/etc/hosts")) {
            val refused = assertFailsWith<PlaybackException> { harness.core.loadSessionData(HlsSessionData("x", uri = address)) }
            assertEquals(true, "addresses on the web" in refused.message.orEmpty(), refused.message)
        }
        harness.close()
    }
}
