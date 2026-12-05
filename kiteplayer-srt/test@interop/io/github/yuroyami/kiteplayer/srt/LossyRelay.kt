@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.listenUdp
import io.github.yuroyami.kiteplayer.io.openUdp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds

/**
 * A UDP relay between an SRT caller and an SRT listener on loopback. It drops each data packet
 * whose sequence number ends in [dropEvery] at 7, the first time that packet passes in the
 * direction of the receiver. A packet sent again passes, so the stream recovers only by NAK.
 */
internal class LossyRelay(
    listenPort: Int,
    targetPort: Int,
    private val dropTowardCaller: Boolean,
    private val dropEvery: Int = 97,
) : AutoCloseable {
    private val callerSide: Connection = listenUdp(listenPort, 4 shl 20, "127.0.0.1")
    private val listenerSide: Connection = openUdp("127.0.0.1", targetPort, 4 shl 20)
    private val running = AtomicBoolean(true)
    private val droppedCount = AtomicInt(0)
    private val scope = CoroutineScope(SupervisorJob() + srtDispatcher)

    val dropped: Int get() = droppedCount.load()

    init {
        scope.launch { pump(callerSide, listenerSide, drop = !dropTowardCaller) }
        scope.launch { pump(listenerSide, callerSide, drop = dropTowardCaller) }
    }

    private fun pump(from: Connection, to: Connection, drop: Boolean) {
        val seen = HashSet<Int>()
        val packet = ByteArray(2048)
        while (running.load()) {
            val got = from.read(packet, 0, packet.size, 50.milliseconds)
            if (got < 0) return
            if (got < Srt.HEADER) continue
            if (drop && !Srt.isControl(packet)) {
                val sequence = Srt.sequence(packet)
                if (sequence % dropEvery == 7 && seen.add(sequence)) {
                    val _ = droppedCount.incrementAndFetch()
                    continue
                }
            }
            try {
                to.write(packet, 0, got)
            } catch (_: Exception) {
                // The receiver closed its side. The relay stops with the test.
            }
        }
    }

    override fun close() {
        running.store(false)
        callerSide.close()
        listenerSide.close()
        scope.cancel()
    }
}
