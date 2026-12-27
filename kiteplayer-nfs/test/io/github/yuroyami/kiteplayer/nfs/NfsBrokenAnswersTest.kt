package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.io.Connection
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The reader against the answers of a real NFS-Ganesha server ([NfsSamples]) that something broke on
 * the way: cut at every length, changed at random, or without an end (#1781). Every run gives a value
 * or one of the reader's own errors.
 */
class NfsBrokenAnswersTest {

    /**
     * Answers the n-th call with the n-th of [answers] under the call's own number, unless [answers]
     * changed that number, and ends the stream after the last. It stands for each connection in turn.
     */
    private class Recorded(private val answers: List<ByteArray>) : Connection {
        private var calls = 0
        private var waiting = ByteArray(0)
        private var at = 0

        /** The largest buffer the reader held out for an answer. */
        var largestBuffer = 0

        override fun write(from: ByteArray, offset: Int, length: Int) {
            val answer = (answers.getOrNull(calls++) ?: ByteArray(0)).copyOf()
            for (i in 4 until minOf(8, answer.size)) answer[i] = (answer[i].toInt() xor from[offset + i].toInt()).toByte()
            waiting = waiting.copyOfRange(at, waiting.size) + answer
            at = 0
        }

        override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
            largestBuffer = maxOf(largestBuffer, into.size)
            val count = minOf(length, waiting.size - at)
            if (count == 0) return -1
            waiting.copyInto(into, offset, at, at + count)
            at += count
            return count
        }

        override fun cancel() = Unit
        override fun close() = Unit
    }

    /** Opens the recorded file and reads it to its end. */
    private suspend fun play(connection: Connection): ByteArray {
        val client = NfsClient.open(NfsSamples.address, patience = Duration.ZERO, dial = { _, _, _ -> connection })
        val count = client.read(0, FILE_SIZE)
        val file = if (count < 0) ByteArray(0) else client.data.copyOfRange(client.dataStart, client.dataStart + count)
        val _ = client.read(count.toLong().coerceAtLeast(0), FILE_SIZE)
        return file
    }

    /** Runs [answers], and answers whether the reader took them. Anything but its own errors fails the test. */
    private suspend fun survives(answers: List<ByteArray>, what: () -> String): Boolean {
        val connection = Recorded(answers)
        val taken = try {
            val _ = play(connection)
            true
        } catch (failure: Exception) {
            val typed = failure is NfsStatusException || failure is NfsRefusedException || failure is NfsProtocolException
            if (!typed) throw AssertionError("${what()}: $failure", failure)
            false
        }
        assertTrue(connection.largestBuffer <= 2 * 65_536, "${what()}: a buffer of ${connection.largestBuffer} bytes")
        return taken
    }

    /** [message] behind the record mark of its size. */
    private fun marked(message: ByteArray): ByteArray = XdrWriter().u32(message.size or Int.MIN_VALUE).toByteArray() + message

    private fun List<ByteArray>.with(index: Int, answer: ByteArray): List<ByteArray> = toMutableList().also { it[index] = answer }

    @Test
    fun theRecordedAnswersPlay() = runTest {
        assertContentEquals(ByteArray(FILE_SIZE) { it.toByte() }, play(Recorded(NfsSamples.answers)))
    }

    @Test
    fun anAnswerCutAtAnyLengthEndsInAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        var cuts = 0
        val answers = NfsSamples.answers
        for ((index, answer) in answers.withIndex()) {
            for (size in 0 until answer.size) {
                // The connection ends in the middle of the answer.
                val _ = survives(answers.take(index) + answer.copyOf(size)) { "answer $index ends after $size bytes" }
                cuts++
                // The server says that this is all.
                if (size < 4) continue
                val _ = survives(answers.with(index, marked(answer.copyOfRange(4, size)))) { "answer $index of $size bytes" }
                cuts++
            }
        }
        println("NFS: ${answers.size} recorded answers, $cuts cuts")
    }

    @Test
    fun anAnswerWithChangedBytesEndsInAValueOrAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        val random = Random(1781)
        val answers = NfsSamples.answers
        var taken = 0
        repeat(CHANGES) { run ->
            val index = random.nextInt(answers.size)
            val answer = answers[index].copyOf()
            val spots = List(random.nextInt(1, 5)) { random.nextInt(answer.size) }
            for (at in spots) answer[at] = EDGES.getOrElse(random.nextInt(EDGES.size * 2)) { random.nextInt() }.toByte()
            if (survives(answers.with(index, answer)) { "change $run, answer $index at $spots" }) taken++
        }
        println("NFS: $CHANGES changes of ${answers.size} answers, the reader took $taken")
    }

    /** Each word with the numbers that overflow a sum. */
    @Test
    fun aLengthAtTheEdgeOfItsRangeEndsInAValueOrAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        var changes = 0
        val answers = NfsSamples.answers
        for ((index, answer) in answers.withIndex()) {
            for (at in 0..answer.size - 4 step 4) {
                for (value in listOf(Int.MAX_VALUE, Int.MAX_VALUE - 7, Int.MIN_VALUE, -1, -8, 3)) {
                    val changed = answer.copyOf().also { XdrWriter().u32(value).toByteArray().copyInto(it, at) }
                    val _ = survives(answers.with(index, changed)) { "answer $index with $value at $at" }
                    changes++
                }
            }
        }
        println("NFS: $changes numbers at the edge of their range")
    }

    @Test
    fun aRecordThatPromisesMoreThanItSendsTakesNoMemory() = runTest {
        val connection = Recorded(listOf(XdrWriter().u32((3 shl 20) or Int.MIN_VALUE).u32(0).u32(1).toByteArray()))
        val _ = assertFailsWith<NfsProtocolException> { play(connection) }
        assertTrue(connection.largestBuffer <= 2 * 65_536, "the reader made a buffer of ${connection.largestBuffer} bytes for 8")
    }

    @Test
    fun aFileOfANegativeSizeIsAnError() = runTest {
        // GETATTR of the file is the call before FSINFO and the two reads.
        val index = NfsSamples.answers.size - 4
        val answer = NfsSamples.answers[index].copyOf()
        XdrWriter().u64(-5L).toByteArray().copyInto(answer, 4 + 24 + 4 + 20)
        val _ = assertFailsWith<NfsProtocolException> { play(Recorded(NfsSamples.answers.with(index, answer))) }
    }

    /** A server that sends pieces of a record, or answers what nobody asked, for ever. */
    @Test
    fun anEndlessRowOfAnswersThatAreNoAnswerIsAnError() = runTest(timeout = 2.minutes) {
        val empty = XdrWriter().u32(0).toByteArray()
        val late = marked(XdrWriter().u32(777).u32(1).u32(0).toByteArray())
        for ((name, piece) in listOf("empty pieces" to empty, "another call" to late)) {
            var sent = 0
            val endless = object : Connection {
                private var at = 0
                override fun write(from: ByteArray, offset: Int, length: Int) = Unit
                override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
                    if (at == piece.size) at = 0
                    if (at == 0) sent++
                    if (sent > 1_000_000) throw AssertionError("the reader took a million of $name")
                    val count = minOf(length, piece.size - at)
                    piece.copyInto(into, offset, at, at + count)
                    at += count
                    return count
                }
                override fun cancel() = Unit
                override fun close() = Unit
            }
            val _ = assertFailsWith<NfsProtocolException>(name) { play(endless) }
        }
    }

    private companion object {
        const val FILE_SIZE = 300
        const val CHANGES = 40_000

        /** The bytes that a length most often breaks on. A place past the end stands for any byte. */
        val EDGES = listOf(0, 1, 0x7F, 0x80, 0xFF)
    }
}

/** The recorded answers of [text], one in each line. */
internal fun nfsAnswers(text: String): List<ByteArray> = text.trimIndent().lines().map { Base64.decode(it) }
