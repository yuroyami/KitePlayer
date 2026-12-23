package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.spi.BackendSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The SRT receiver against libsrt's own sender, `srt-live-transmit`, with a passphrase and with
 * packets lost on the way (#1004). FFmpeg sends an MPEG-TS clip over UDP to the sender. A relay
 * between the sender and the receiver drops chosen data packets once. The player opens the stream
 * through the FFmpeg backend and must read packets from both the video and the audio stream, with
 * every lost packet sent again and none given up.
 */
@OptIn(ExperimentalAtomicApi::class)
class SrtInteropTest {

    @Test
    fun aCallerReadsAnEncryptedStreamThroughPacketLoss() = interop(receiverListens = false)

    @Test
    fun aListenerReadsAnEncryptedStreamThroughPacketLoss() = interop(receiverListens = true)

    @Test
    fun aWrongPassphraseFailsTheCallWithAReason() = runTest(timeout = 60.seconds) {
        withContext(Dispatchers.Default) {
            val srtPort = freeUdpPort()
            val sender = startProcess(listOf("srt-live-transmit", "-q", "udp://:${freeUdpPort()}", "srt://:$srtPort?mode=listener&passphrase=$PASSPHRASE"))
            try {
                delay(500)
                val address = assertNotNull(SrtAddress.parse("srt://127.0.0.1:$srtPort?passphrase=another-passphrase"))
                val failure = assertFailsWith<MediaIoException> { SrtMediaIo.open(address).close() }
                assertTrue("passphrase" in failure.message.orEmpty(), failure.message)
            } finally {
                sender.stop()
            }
        }
    }

    /** A listener counts the sender's silence from the connection, not from the start of its wait. */
    @Test
    fun aListenerThatWaitedLongForItsCallerKeepsTheConnection() = runTest(timeout = 60.seconds) {
        withContext(Dispatchers.Default) {
            val srtPort = freeUdpPort()
            val address = assertNotNull(SrtAddress.parse("srt://:$srtPort"))
            val opening = async { SrtMediaIo.open(address) }
            delay(6.seconds)
            // This sender gets no input, so after the handshake it sends keepalives only.
            val sender = startProcess(listOf("srt-live-transmit", "-q", "udp://:${freeUdpPort()}", "srt://127.0.0.1:$srtPort?mode=caller"))
            try {
                opening.await().use { io ->
                    val read = withTimeoutOrNull(2.seconds) { io.read(ByteArray(1316), 0, 1316) }
                    assertNull(read, "the read should wait for data")
                }
            } finally {
                sender.stop()
            }
        }
    }

    private fun interop(receiverListens: Boolean) = runTest(timeout = 120.seconds) {
        withContext(Dispatchers.Default) {
            val media = "${testMediaDirectory()}/multitrack.mkv"
            val udpPort = freeUdpPort()
            val srtPort = freeUdpPort()
            val relayPort = freeUdpPort()
            val processes = ArrayList<TestProcess>()
            var relay: LossyRelay? = null
            var session: BackendSession? = null
            var reader: SrtMediaIo? = null
            val timedOut = AtomicBoolean(false)
            var watchdog: Job? = null
            try {
                processes += startProcess(
                    listOf(
                        "ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-stream_loop", "-1", "-i", media,
                        "-map", "0:v:0", "-map", "0:a:0", "-c", "copy", "-f", "mpegts", "udp://127.0.0.1:$udpPort?pkt_size=1316",
                    ),
                )
                val sender = "passphrase=$PASSPHRASE&latency=$LATENCY_MS"
                val uri = if (receiverListens) {
                    relay = LossyRelay(relayPort, srtPort, dropTowardCaller = false)
                    "srt://:$srtPort?mode=listener&passphrase=$PASSPHRASE&latency=${LATENCY_MS * 1000}"
                } else {
                    processes += startProcess(listOf("srt-live-transmit", "-q", "udp://:$udpPort", "srt://:$srtPort?mode=listener&$sender"))
                    relay = LossyRelay(relayPort, srtPort, dropTowardCaller = true)
                    delay(500)
                    "srt://127.0.0.1:$relayPort?passphrase=$PASSPHRASE&latency=${LATENCY_MS * 1000}"
                }
                val item = MediaItem(
                    uri,
                    io = MediaIoFactory {
                        val opened = SrtMediaIoResolverProvider().create().resolve(uri) as SrtMediaIo
                        reader = opened
                        opened
                    },
                )
                val opening = async { KiteFFmpegMediaBackend().open(item) }
                if (receiverListens) {
                    delay(300)
                    processes += startProcess(listOf("srt-live-transmit", "-q", "udp://:$udpPort", "srt://127.0.0.1:$relayPort?mode=caller&$sender"))
                }
                // A read that waits inside FFmpeg ignores cancellation, so a watchdog closes the reader.
                watchdog = launch {
                    delay(90.seconds)
                    timedOut.store(true)
                    reader?.close()
                }
                val opened = opening.await()
                session = opened
                val source = opened.source
                assertTrue(source.realTime, "an SRT stream is a live sender")
                val kinds = source.streams.associate { it.index to it.kind }
                source.selectStreams(kinds.keys)
                var video = 0
                var audio = 0
                try {
                    while (video < 60 || audio < 60 || relay.dropped < 5 || reader!!.stats().recovered < relay.dropped) {
                        val packet = source.readPacket() ?: break
                        when (kinds[packet.streamIndex]) {
                            TrackKind.Video -> video++
                            TrackKind.Audio -> audio++
                            else -> Unit
                        }
                        packet.close()
                    }
                } catch (failure: Exception) {
                    if (!timedOut.load()) throw failure
                }
                watchdog.cancel()
                val stats = reader!!.stats()
                val report = "video $video, audio $audio, dropped ${relay.dropped}, received ${stats.received}, " +
                    "lost ${stats.lost}, recovered ${stats.recovered}, skipped ${stats.skipped}, NAKs ${stats.naks}"
                println("SRT interop, receiver ${if (receiverListens) "listens" else "calls"}: $report")
                assertFalse(timedOut.load(), "the stream did not reach its counts in time: $report")
                assertTrue(video >= 60 && audio >= 60, report)
                assertTrue(relay.dropped >= 5, report)
                assertTrue(stats.recovered >= 5, report)
                assertEquals(0L, stats.skipped, report)
                assertEquals(0L, stats.undecryptable, report)
                // What an app reads through the player's statistics (#1372).
                val transport = reader!!.transportStats()
                assertTrue(transport.lostPackets >= 5 && transport.recoveredPackets >= 5, transport.toString())
                assertTrue(transport.receivedPackets > transport.lostPackets, transport.toString())
                assertTrue(transport.latency >= 120.milliseconds, transport.toString())
            } finally {
                watchdog?.cancel()
                session?.close()
                reader?.close()
                relay?.close()
                processes.forEach { it.stop() }
            }
        }
    }

    private companion object {
        const val PASSPHRASE = "kiteplayer-srt-test"
        const val LATENCY_MS = 300
    }
}
