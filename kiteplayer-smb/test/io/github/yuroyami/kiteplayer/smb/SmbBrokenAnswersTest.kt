package io.github.yuroyami.kiteplayer.smb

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
 * The reader against the answers of a real Samba server ([SmbSamples]) that something broke on the way:
 * cut at every length, changed at random, or without an end (#1781). Every run gives a value or one of
 * the reader's own errors.
 */
class SmbBrokenAnswersTest {

    /** Answers the n-th request with the n-th of [answers], and ends the stream after the last. */
    private class Recorded(private val answers: List<ByteArray>) : Connection {
        private var requests = 0
        private var waiting = ByteArray(0)
        private var at = 0

        /** The largest buffer the reader held out for an answer. */
        var largestBuffer = 0

        override fun write(from: ByteArray, offset: Int, length: Int) {
            waiting = waiting.copyOfRange(at, waiting.size) + (answers.getOrNull(requests++) ?: ByteArray(0))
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
    private suspend fun play(sample: SmbSample, connection: Connection): ByteArray {
        val client = SmbClient.open(sample.address, random = SmbSamples::random, connect = { _, _, _ -> connection })
        val count = client.read(0, FILE_SIZE)
        val file = if (count < 0) ByteArray(0) else client.data.copyOfRange(client.dataStart, client.dataStart + count)
        val _ = client.read(count.toLong().coerceAtLeast(0), FILE_SIZE)
        return file
    }

    /** Runs [answers], and answers whether the reader took them. Anything but its own errors fails the test. */
    private suspend fun survives(sample: SmbSample, answers: List<ByteArray>, what: () -> String): Boolean {
        val connection = Recorded(answers)
        val taken = try {
            val _ = play(sample, connection)
            true
        } catch (failure: Exception) {
            val typed = failure is SmbStatusException || failure is SmbRefusedException || failure is SmbProtocolException || failure is SmbTamperedException
            if (!typed) throw AssertionError("${sample.name}, ${what()}: $failure", failure)
            false
        }
        assertTrue(connection.largestBuffer <= 2 * 65_536, "${sample.name}, ${what()}: a buffer of ${connection.largestBuffer} bytes")
        return taken
    }

    /** [message] behind the length header of its size. */
    private fun framed(message: ByteArray): ByteArray =
        byteArrayOf(0, (message.size ushr 16).toByte(), (message.size ushr 8).toByte(), message.size.toByte()) + message

    private fun List<ByteArray>.with(index: Int, answer: ByteArray): List<ByteArray> = toMutableList().also { it[index] = answer }

    @Test
    fun theRecordedAnswersPlay() = runTest {
        for (sample in SmbSamples.all) {
            assertContentEquals(ByteArray(FILE_SIZE) { it.toByte() }, play(sample, Recorded(sample.answers)), sample.name)
        }
    }

    @Test
    fun anAnswerCutAtAnyLengthEndsInAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        var cuts = 0
        for (sample in SmbSamples.all) {
            for ((index, answer) in sample.answers.withIndex()) {
                for (size in 0 until answer.size) {
                    // The connection ends in the middle of the answer.
                    val _ = survives(sample, sample.answers.take(index) + answer.copyOf(size)) { "answer $index ends after $size bytes" }
                    cuts++
                    // The server says that this is all.
                    if (size < 4) continue
                    val short = sample.answers.with(index, framed(answer.copyOfRange(4, size)))
                    val _ = survives(sample, short) { "answer $index of $size bytes" }
                    cuts++
                }
            }
        }
        println("SMB: ${SmbSamples.all.sumOf { it.answers.size }} recorded answers in ${SmbSamples.all.size} sessions, $cuts cuts")
    }

    @Test
    fun anAnswerWithChangedBytesEndsInAValueOrAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        val random = Random(1781)
        var taken = 0
        for (sample in SmbSamples.all) {
            repeat(CHANGES) { run ->
                val index = random.nextInt(sample.answers.size)
                val answer = sample.answers[index].copyOf()
                val spots = List(random.nextInt(1, 5)) { random.nextInt(answer.size) }
                for (at in spots) answer[at] = EDGES.getOrElse(random.nextInt(EDGES.size * 2)) { random.nextInt() }.toByte()
                if (survives(sample, sample.answers.with(index, answer)) { "change $run, answer $index at $spots" }) taken++
            }
        }
        println("SMB: ${CHANGES * SmbSamples.all.size} changes of ${SmbSamples.all.size} sessions, the reader took $taken")
    }

    /** Each place of four bytes with the numbers that overflow a sum. */
    @Test
    fun aLengthAtTheEdgeOfItsRangeEndsInAValueOrAnErrorOfTheReader() = runTest(timeout = 5.minutes) {
        var changes = 0
        for (sample in SmbSamples.all) {
            for ((index, answer) in sample.answers.withIndex()) {
                for (at in 4..answer.size - 4) {
                    for (value in listOf(Int.MAX_VALUE, Int.MAX_VALUE - 7, Int.MIN_VALUE, -1, -8)) {
                        val changed = answer.copyOf().also { it.putU32(at, value) }
                        val _ = survives(sample, sample.answers.with(index, changed)) { "answer $index with $value at $at" }
                        changes++
                    }
                }
            }
        }
        println("SMB: $changes numbers at the edge of their range")
    }

    @Test
    fun aFrameThatPromisesMoreThanItSendsTakesNoMemory() = runTest {
        val sample = SmbSamples.all.first()
        val promise = byteArrayOf(0, 0x0F, 0xFF.toByte(), 0xFF.toByte()) + ByteArray(10)
        val connection = Recorded(listOf(promise))
        val _ = assertFailsWith<SmbProtocolException> { play(sample, connection) }
        assertTrue(connection.largestBuffer <= 2 * 65_536, "the reader made a buffer of ${connection.largestBuffer} bytes for 10")
    }

    @Test
    fun aFileOfANegativeSizeIsAnError() = runTest {
        val sample = SmbSamples.all.first()
        val index = sample.answers.size - 3
        val answer = sample.answers[index].copyOf().also { it.putU64(4 + SmbClient.HEADER_SIZE + 48, -5L) }
        val _ = assertFailsWith<SmbProtocolException> { play(sample, Recorded(sample.answers.with(index, answer))) }
    }

    /** A server that keeps saying "wait", or answers what nobody asked, for ever. */
    @Test
    fun anEndlessRowOfAnswersThatAreNoAnswerIsAnError() = runTest(timeout = 2.minutes) {
        val sample = SmbSamples.all.first()
        val pending = sample.answers[2].copyOf().also {
            it.putU32(4 + 8, SmbClient.STATUS_PENDING)
            it.putU32(4 + 16, SmbClient.FLAG_ASYNC)
        }
        val unasked = sample.answers[2].copyOf().also { it.putU64(4 + 24, -1L) }
        val late = sample.answers[2].copyOf().also { it.putU64(4 + 24, 777L) }
        for ((name, answer) in listOf("wait" to pending, "a broken lock" to unasked, "another request" to late)) {
            var sent = 0
            val endless = object : Connection {
                private val opening = Recorded(sample.answers.take(2))
                private var at = 0
                override fun write(from: ByteArray, offset: Int, length: Int) = opening.write(from, offset, length)
                override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
                    val got = opening.read(into, offset, length, timeout)
                    if (got > 0) return got
                    if (at == answer.size) at = 0
                    if (at == 0) sent++
                    if (sent > 100_000) throw AssertionError("the reader took 100000 answers of $name")
                    val count = minOf(length, answer.size - at)
                    answer.copyInto(into, offset, at, at + count)
                    at += count
                    return count
                }
                override fun cancel() = Unit
                override fun close() = Unit
            }
            val _ = assertFailsWith<SmbProtocolException>(name) { play(sample, endless) }
        }
    }

    private companion object {
        const val FILE_SIZE = 300
        const val CHANGES = 20_000

        /** The bytes that a length most often breaks on. A place past the end stands for any byte. */
        val EDGES = listOf(0, 1, 0x7F, 0x80, 0xFF)
    }
}

/** One recorded session: the server's answer to each request of the reader, in order. */
internal class SmbSample(val name: String, address: String, answers: String) {
    val address: SmbAddress = checkNotNull(SmbAddress.parse(address))
    val answers: List<ByteArray> = answers.trimIndent().lines().map { Base64.decode(it) }
}
