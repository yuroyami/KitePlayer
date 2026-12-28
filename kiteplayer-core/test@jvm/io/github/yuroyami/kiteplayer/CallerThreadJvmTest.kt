package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.PlaybackCore
import io.github.yuroyami.kiteplayer.internal.SharedLaneDispatchers
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What a call reads never holds the thread of its caller, which is the user interface as a rule. */
class CallerThreadJvmTest {

    private fun core(script: MediaScript, output: ScriptedOutput = ScriptedOutput(MonotonicClock.System, ScriptedSink())) = PlaybackCore(
        config = PlayerConfig(),
        backend = ScriptedBackend(script, LeakLedger()),
        output = output,
        dispatchers = SharedLaneDispatchers(Dispatchers.Default, Dispatchers.IO),
        closeDispatchers = false,
    )

    /** A reader of the app may block, and Android refuses the network on the main thread (#1590). */
    @Test
    fun sessionDataIsReadOnAnotherThread(): Unit = runBlocking {
        val threads = Collections.synchronizedSet(HashSet<Thread>())
        val factory = MediaIoFactory {
            threads += Thread.currentThread()
            val root = MediaIo.ofBytes(byteArrayOf(1, 2, 3)).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo = object : MediaIo by root {
                    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                        threads += Thread.currentThread()
                        return root.read(into, offset, length)
                    }
                }
            }
        }
        val entry = HlsSessionData("lyrics", uri = "https://cdn.test/lyrics.json")
        val core = core(MediaScript(durationUs = 10_000_000, sessionData = listOf(entry)))
        try {
            core.open(MediaItem("scripted://media", io = factory))
            threads.clear()
            assertContentEquals(byteArrayOf(1, 2, 3), core.loadSessionData(entry))
            assertTrue(threads.isNotEmpty())
            assertTrue(Thread.currentThread() !in threads, "read on the thread of the caller")
        } finally {
            core.closeAndAwait()
        }
    }

    /** The sound moves while a playlist or a file of subtitles is read from a slow disk (#1182). */
    @Test
    fun theOutputDeviceChangesWhileAFileIsRead(): Unit = runBlocking {
        val output = ScriptedOutput(MonotonicClock.System, ScriptedSink())
        output.deviceSinks = mutableMapOf("speakers" to ScriptedSink())
        val lanes = SharedLaneDispatchers(Dispatchers.Default, Dispatchers.IO)
        val core = PlaybackCore(PlayerConfig(), ScriptedBackend(MediaScript(durationUs = 10_000_000), LeakLedger()), output, lanes, closeDispatchers = false)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            // What a file on a disk that does not answer does to the lane where files are read.
            val reading = async(Dispatchers.IO) {
                withContext(lanes.parse) {
                    held.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
            check(held.await(10, TimeUnit.SECONDS))
            val changed = withTimeoutOrNull(3.seconds) { core.setAudioOutputDevice("speakers") }
            release.countDown()
            reading.await()
            assertTrue(changed != null, "the change waited for the file")
        } finally {
            release.countDown()
            core.closeAndAwait()
        }
    }
}
