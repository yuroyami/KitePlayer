package io.github.yuroyami.kiteplayer.nfs

import kotlinx.coroutines.runBlocking
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The record reader of [RpcConnection] against a server that splits its reply into tiny fragments (#1041). */
class RpcRecordTest {

    @Test
    fun aLargeReplyInTinyFragmentsIsJoinedInLinearTime() = runBlocking {
        val payload = ByteArray(2 * 1024 * 1024 - 64) { (it * 31).toByte() }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val serving = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val length = input.readInt() and 0x7FFFFFFF
                    val call = ByteArray(length).also { input.readFully(it) }
                    val xid = ((call[0].toInt() and 0xFF) shl 24) or ((call[1].toInt() and 0xFF) shl 16) or
                        ((call[2].toInt() and 0xFF) shl 8) or (call[3].toInt() and 0xFF)
                    val reply = XdrWriter()
                        .u32(xid).u32(1) // a reply
                        .u32(0) // accepted
                        .u32(0).opaque(ByteArray(0)) // no verifier
                        .u32(0) // success
                        .toByteArray() + payload
                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))
                    var at = 0
                    while (at < reply.size) {
                        // An empty fragment between each pair costs the old reader a whole copy too.
                        out.writeInt(0)
                        val size = minOf(4, reply.size - at)
                        val last = at + size == reply.size
                        out.writeInt(if (last) size or Int.MIN_VALUE else size)
                        out.write(reply, at, size)
                        at += size
                    }
                    out.flush()
                    input.read() // holds the socket open until the client closes it
                }
            }
            val started = System.nanoTime()
            RpcConnection.open("127.0.0.1", server.localPort, 0, 0, 5.seconds, 60.seconds).use { rpc ->
                val reader = rpc.call(100003, 3, 0, ByteArray(0))
                val read = ByteArray(payload.size)
                for (i in read.indices step 4) {
                    val word = reader.u32()
                    read[i] = (word ushr 24).toByte(); read[i + 1] = (word ushr 16).toByte()
                    read[i + 2] = (word ushr 8).toByte(); read[i + 3] = word.toByte()
                }
                assertTrue(read.contentEquals(payload), "the joined record differs from the reply")
            }
            val seconds = (System.nanoTime() - started) / 1e9
            assertTrue(seconds < 20, "joining the record took $seconds s")
            serving.join(5_000)
            assertEquals(false, serving.isAlive)
        }
    }
}
