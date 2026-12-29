@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusPath
import io.github.yuroyami.kiteplayer.view.DBusWire
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ByteChannel
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The reader of the desktop's messages against what a real bus sent, broken on the way: cut at every
 * length and changed at random (#1781). Every run gives a message or an [IOException], which is what
 * [MprisServer.run] ends on.
 */
class DBusBrokenMessagesTest {

    private class Recorded(bytes: ByteArray) : ByteChannel {
        private val left = ByteBuffer.wrap(bytes)
        override fun read(into: ByteBuffer): Int {
            if (!left.hasRemaining()) return -1
            val count = minOf(into.remaining(), left.remaining())
            repeat(count) { into.put(left.get()) }
            return count
        }
        override fun write(from: ByteBuffer): Int = from.remaining().also { from.position(from.limit()) }
        override fun isOpen(): Boolean = true
        override fun close() = Unit
    }

    /** Reads [message], and answers whether the reader took it. Anything but an [IOException] fails the test. */
    private fun survives(message: ByteArray, what: () -> String): Boolean = try {
        val _ = DBusWire.read(Recorded(message))
        true
    } catch (_: IOException) {
        false
    } catch (failure: Throwable) {
        throw AssertionError("${what()}: $failure", failure)
    }

    private fun ByteArray.number(at: Int): Int = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(at)

    private fun ByteArray.withNumber(at: Int, value: Int): ByteArray =
        copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value) }

    /** A message whose body has the type [signature] and the bytes [body]. */
    private fun message(signature: String, body: ByteArray): ByteArray {
        val field = byteArrayOf(8, 1, 'g'.code.toByte(), 0, signature.length.toByte()) + signature.toByteArray() + 0
        val head = byteArrayOf('l'.code.toByte(), 4, 0, 1) + ByteArray(12)
        return head.withNumber(4, body.size).withNumber(8, 1).withNumber(12, field.size) + field.copyOf((field.size + 7) / 8 * 8) + body
    }

    @Test
    fun theRecordedMessagesAreRead() {
        val read = messages.map { DBusWire.read(Recorded(it)) }
        assertEquals(listOf(null, "NameAcquired", "NameAcquired", null, "GetAll", "Seek", "Every"), read.map { it.member })
        assertEquals(listOf<Any?>(5_000_000L), read[5].body)
        assertEquals(
            listOf(7, true, -2, 9, 1.5, DBusPath("/a/b"), listOf("one", "two"), mapOf("a" to 1, "b" to 2), "held"),
            read[6].body,
        )
    }

    @Test
    fun aMessageCutAtAnyLengthEndsInAnError() {
        var cuts = 0
        for ((index, message) in messages.withIndex()) {
            for (size in message.indices) {
                assertEquals(false, survives(message.copyOf(size)) { "message $index ends after $size bytes" })
                cuts++
            }
            // The bus says that this is all.
            val body = message.number(4)
            for (size in 0 until body) {
                val _ = survives(message.copyOf(message.size - body + size).withNumber(4, size)) { "message $index with $size bytes of body" }
                cuts++
            }
            for (size in 0 until message.number(12)) {
                val _ = survives(message.withNumber(12, size)) { "message $index with $size bytes of fields" }
                cuts++
            }
        }
        println("D-Bus: ${messages.size} recorded messages, $cuts cuts")
    }

    @Test
    fun aMessageWithChangedBytesEndsInAMessageOrAnError() {
        val random = Random(1781)
        var taken = 0
        repeat(CHANGES) { run ->
            val index = random.nextInt(messages.size)
            val message = messages[index].copyOf()
            val spots = List(random.nextInt(1, 5)) { random.nextInt(message.size) }
            for (at in spots) message[at] = EDGES.getOrElse(random.nextInt(EDGES.size * 2)) { random.nextInt() }.toByte()
            if (survives(message) { "change $run, message $index at $spots" }) taken++
        }
        println("D-Bus: $CHANGES changes of ${messages.size} messages, the reader took $taken")
    }

    @Test
    fun aNumberAtTheEdgeOfItsRangeEndsInAMessageOrAnError() {
        var changes = 0
        for ((index, message) in messages.withIndex()) {
            for (at in 0..message.size - 4) {
                for (value in listOf(Int.MAX_VALUE, Int.MAX_VALUE - 7, Int.MIN_VALUE, -1, 0)) {
                    val _ = survives(message.withNumber(at, value)) { "message $index with $value at $at" }
                    changes++
                }
            }
        }
        println("D-Bus: $changes numbers at the edge of their range")
    }

    @Test
    fun anArrayOfNothingIsAnError() {
        val _ = assertFailsWith<IOException> { DBusWire.read(Recorded(message("a()", ByteArray(16).withNumber(0, 8)))) }
    }

    /** The specification allows 64 levels. */
    @Test
    fun variantsInsideVariantsWithoutAnEndAreAnError() {
        fun nested(levels: Int): ByteArray {
            val step = byteArrayOf(1, 'v'.code.toByte(), 0)
            return ByteArray(levels * 3) { step[it % 3] } + byteArrayOf(1, 'y'.code.toByte(), 0, 7)
        }
        assertEquals(listOf<Any?>(7), DBusWire.read(Recorded(message("v", nested(20)))).body)
        val _ = assertFailsWith<IOException> { DBusWire.read(Recorded(message("v", nested(300_000)))) }
    }

    private companion object {
        const val CHANGES = 200_000

        /** The bytes that a length most often breaks on. A place past the end stands for any byte. */
        val EDGES = listOf(0, 1, 0x7F, 0x80, 0xFF)

        /**
         * What dbus-daemon 1.14.10 sent to a [MprisServer]: the answers to its greeting, two calls of
         * `dbus-send` as a desktop makes them, and one call with every type that `dbus-send` writes.
         */
        val messages: List<ByteArray> = """
            bAIBAQkAAAABAAAAPQAAAAYBcwAEAAAAOjEuMAAAAAAFAXUAAQAAAAgBZwABcwAABwFzABQAAABvcmcuZnJlZWRlc2t0b3AuREJ1cwAAAAAEAAAAOjEuMAA=
            bAQBAQkAAAACAAAAjQAAAAEBbwAVAAAAL29yZy9mcmVlZGVza3RvcC9EQnVzAAAAAgFzABQAAABvcmcuZnJlZWRlc2t0b3AuREJ1cwAAAAADAXMADAAAAE5hbWVBY3F1aXJlZAAAAAAGAXMABAAAADoxLjAAAAAACAFnAAFzAAAHAXMAFAAAAG9yZy5mcmVlZGVza3RvcC5EQnVzAAAAAAQAAAA6MS4wAA==
            bAQBATYAAAADAAAAjQAAAAEBbwAVAAAAL29yZy9mcmVlZGVza3RvcC9EQnVzAAAAAgFzABQAAABvcmcuZnJlZWRlc2t0b3AuREJ1cwAAAAADAXMADAAAAE5hbWVBY3F1aXJlZAAAAAAGAXMABAAAADoxLjAAAAAACAFnAAFzAAAHAXMAFAAAAG9yZy5mcmVlZGVza3RvcC5EQnVzAAAAADEAAABvcmcubXByaXMuTWVkaWFQbGF5ZXIyLmtpdGVwbGF5ZXIuaW5zdGFuY2UxNzk1Ml82AA==
            bAIBAQQAAAAEAAAAPQAAAAYBcwAEAAAAOjEuMAAAAAAFAXUAAgAAAAgBZwABdQAABwFzABQAAABvcmcuZnJlZWRlc2t0b3AuREJ1cwAAAAABAAAA
            bAEAASIAAAACAAAArQAAAAEBbwAXAAAAL29yZy9tcHJpcy9NZWRpYVBsYXllcjIAAgFzAB8AAABvcmcuZnJlZWRlc2t0b3AuREJ1cy5Qcm9wZXJ0aWVzAAMBcwAGAAAAR2V0QWxsAAAGAXMAMQAAAG9yZy5tcHJpcy5NZWRpYVBsYXllcjIua2l0ZXBsYXllci5pbnN0YW5jZTE3OTUyXzYAAAAAAAAACAFnAAFzAAAHAXMABAAAADoxLjIAAAAAHQAAAG9yZy5tcHJpcy5NZWRpYVBsYXllcjIuUGxheWVyAA==
            bAEAAQgAAAACAAAArQAAAAEBbwAXAAAAL29yZy9tcHJpcy9NZWRpYVBsYXllcjIAAgFzAB0AAABvcmcubXByaXMuTWVkaWFQbGF5ZXIyLlBsYXllcgAAAAMBcwAEAAAAU2VlawAAAAAGAXMAMQAAAG9yZy5tcHJpcy5NZWRpYVBsYXllcjIua2l0ZXBsYXllci5pbnN0YW5jZTE3OTUyXzYAAAAAAAAACAFnAAF4AAAHAXMABAAAADoxLjMAAAAAQEtMAAAAAAA=
            bAEAAWkAAAACAAAAtQAAAAEBbwAXAAAAL29yZy9tcHJpcy9NZWRpYVBsYXllcjIAAgFzABMAAABvcmcua2l0ZXBsYXllci5UZXN0AAAAAAADAXMABQAAAEV2ZXJ5AAAABgFzADEAAABvcmcubXByaXMuTWVkaWFQbGF5ZXIyLmtpdGVwbGF5ZXIuaW5zdGFuY2UxNzk1Ml82AAAAAAAAAAgBZwAOeWJudWRvYXNhe3NpfXYAAAAAAAcBcwAEAAAAOjEuNAAAAAAHAAAAAQAAAP7/AAAJAAAAAAAAAAAA+D8EAAAAL2EvYgAAAAAQAAAAAwAAAG9uZQADAAAAdHdvABwAAAAAAAAAAQAAAGEAAAABAAAAAAAAAAEAAABiAAAAAgAAAAFzAAAEAAAAaGVsZAA=
        """.trimIndent().lines().map { Base64.getDecoder().decode(it) }
    }
}
