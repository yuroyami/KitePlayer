package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Scte35Splice
import io.github.yuroyami.kiteplayer.TimedEvent
import io.github.yuroyami.kiteplayer.TimedMetadata
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The SCTE-35 splices of an MPEG transport stream reach the player as timed events, at the time
 * each splice takes effect (#702). The ffmpeg command line cannot write a SCTE-35 stream, so the
 * test writes one into `tsoffset1400.ts`, whose clock starts 1400 s in: the programme table gains
 * the `CUEI` registration and a stream of type 0x86, and four sections go in two seconds into the
 * file, as an inserter sends them.
 */
class Scte35SpliceTest {

    @Test
    fun aLongRunOfSplicesIsReadToTheEnd() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val file = checkNotNull(readTestFile("$mediaDir/tsoffset1400.ts")) { "testmedia is missing; run scripts/testmedia.sh" }
        suspend fun packetsOf(bytes: ByteArray): Int {
            val source = openSource(MediaItem.from(MediaIo.ofBytes(bytes), label = "scte35.ts"))
            try {
                source.selectStreams(source.streams.map { it.index }.toSet())
                var count = 0
                while (true) {
                    (source.readPacket() ?: return count).close()
                    count++
                }
            } finally {
                source.close()
            }
        }
        assertEquals(packetsOf(Scte35Injection(file).bytes), packetsOf(Scte35Injection(file, heartbeats = 40_000).bytes))
    }

    @Test
    fun theSplicesOfATransportStreamComeAtTheirTimes() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val file = checkNotNull(readTestFile("$mediaDir/tsoffset1400.ts")) { "testmedia is missing; run scripts/testmedia.sh" }
        val injected = Scte35Injection(file)
        val source = openSource(MediaItem.from(MediaIo.ofBytes(injected.bytes), label = "scte35.ts"))
        try {
            assertTrue(source.streams.none { it.kind != TrackKind.Video && it.kind != TrackKind.Audio }, "the splice stream is shown: ${source.streams}")
            val video = source.streams.first { it.kind == TrackKind.Video }.index
            source.selectStreams(source.streams.map { it.index }.toSet())
            var firstVideo: Long? = null
            val events = mutableListOf<TimedEvent>()
            while (true) {
                val packet = source.readPacket() ?: break
                packet.use {
                    if (it.streamIndex == video && firstVideo == null) firstVideo = assertNotNull(it.pts).micros
                    it.newTimedEvents?.let(events::addAll)
                }
            }
            val start = assertNotNull(firstVideo)
            fun expected(ticks: Long): Long = start + (ticks - injected.firstVideoTicks) * 100 / 9
            val splices = events.map { it as Scte35Splice }
            assertEquals(
                listOf(Scte35Splice.SPLICE_INSERT, Scte35Splice.SPLICE_INSERT, Scte35Splice.TIME_SIGNAL),
                splices.map { it.commandType },
                "the heartbeat is left out and the rest come in order: $splices",
            )
            val (immediate, insert, signal) = splices
            for ((splice, ticks) in listOf(immediate to injected.arrivalTicks, insert to injected.insertTicks, signal to injected.signalTicks)) {
                val off = abs(splice.position.inWholeMicroseconds - expected(ticks))
                assertTrue(off <= 1_000, "$splice is $off us from where its section places it")
            }
            assertEquals(2_000L, insert.duration?.inWholeMilliseconds, "the break's length")
            assertEquals(null, signal.duration)
            assertEquals(null, immediate.duration)
            assertTrue(insert.section.contentEquals(injected.insertSection), "the whole section as the stream carried it")
        } finally {
            source.close()
        }
    }

    private suspend fun splicesOf(bytes: ByteArray): List<Scte35Splice> {
        val source = openSource(MediaItem.from(MediaIo.ofBytes(bytes), label = "scte35.ts"))
        val events = mutableListOf<TimedEvent>()
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            while (true) {
                val packet = source.readPacket() ?: break
                packet.use { it.newTimedEvents?.let(events::addAll) }
            }
        } finally {
            source.close()
        }
        return events.map { it as Scte35Splice }
    }

    /** The ID3 stream of a transport stream names the songs (#1416). */
    @Test
    fun theId3TagsOfATransportStreamComeAtTheirTimes() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val file = checkNotNull(readTestFile("$mediaDir/tsoffset1400.ts")) { "testmedia is missing; run scripts/testmedia.sh" }
        val injected = Scte35Injection(file, id3 = id3Tag("Song two"))
        val source = openSource(MediaItem.from(MediaIo.ofBytes(injected.bytes), label = "id3.ts"))
        val events = mutableListOf<TimedEvent>()
        var firstVideo: Long? = null
        try {
            assertTrue(source.streams.none { it.kind != TrackKind.Video && it.kind != TrackKind.Audio }, "the ID3 stream is shown: ${source.streams}")
            val video = source.streams.first { it.kind == TrackKind.Video }.index
            source.selectStreams(source.streams.map { it.index }.toSet())
            while (true) {
                val packet = source.readPacket() ?: break
                packet.use {
                    if (it.streamIndex == video && firstVideo == null) firstVideo = assertNotNull(it.pts).micros
                    it.newTimedEvents?.let(events::addAll)
                }
            }
        } finally {
            source.close()
        }
        val tag = events.single() as TimedMetadata
        assertEquals("Song two", tag.texts["TIT2"])
        val expected = assertNotNull(firstVideo) + (injected.insertTicks - injected.firstVideoTicks) * 100 / 9
        assertTrue(abs(tag.position.inWholeMicroseconds - expected) <= 1_000, "$tag instead of $expected us")
    }

    /** The breaks of another channel of the same transport stream are not this one's (#1165). */
    @Test
    fun theSplicesOfAnotherProgrammeAreLeftOut() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val file = checkNotNull(readTestFile("$mediaDir/tsoffset1400.ts")) { "testmedia is missing; run scripts/testmedia.sh" }
        assertEquals(emptyList(), splicesOf(Scte35Injection(file, otherProgramme = true).bytes))
    }

    /** A splice stream that the programme table gains while the stream plays is read from then on (#1165). */
    @Test
    fun aSpliceStreamThatStartsLateIsReadToo() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val file = checkNotNull(readTestFile("$mediaDir/tsoffset1400.ts")) { "testmedia is missing; run scripts/testmedia.sh" }
        assertEquals(
            listOf(Scte35Splice.SPLICE_INSERT, Scte35Splice.SPLICE_INSERT, Scte35Splice.TIME_SIGNAL),
            splicesOf(Scte35Injection(file, late = true).bytes).map { it.commandType },
        )
    }
}

/** An ID3 tag of version 2.4 with [title] in a `TIT2` frame. */
internal fun id3Tag(title: String): ByteArray {
    val text = byteArrayOf(3) + title.encodeToByteArray()
    fun size(value: Int) = byteArrayOf(0, 0, (value shr 7).toByte(), (value and 0x7F).toByte())
    val frame = "TIT2".encodeToByteArray() + size(text.size) + byteArrayOf(0, 0) + text
    return "ID3".encodeToByteArray() + byteArrayOf(4, 0, 0) + size(frame.size) + frame
}

/**
 * [file], an MPEG transport stream with one programme, with a SCTE-35 stream on PID 0x1F0 and four
 * sections in it: a `splice_null`, an immediate `splice_insert`, a `splice_insert` at 4 s from the
 * first picture with a break of 2 s, and a `time_signal` at 6 s, which states its time 10 s early
 * and adds the 10 s back in its `pts_adjustment`. With [late] the programme table names the stream
 * only from two seconds in. With [id3] the stream carries that tag instead, at 4 s from the first picture. With [otherProgramme] the stream belongs to a second programme.
 * [heartbeats] is how many times the `splice_null` goes in, one after the other.
 */
private class Scte35Injection(file: ByteArray, late: Boolean = false, otherProgramme: Boolean = false, id3: ByteArray? = null, heartbeats: Int = 1) {
    val firstVideoTicks: Long
    val arrivalTicks: Long
    val insertTicks: Long
    val signalTicks: Long
    val insertSection: ByteArray
    val bytes: ByteArray

    init {
        require(file.size % 188 == 0)
        fun pid(at: Int) = ((file[at + 1].toInt() and 0x1F) shl 8) or (file[at + 2].toInt() and 0xFF)
        fun u8(at: Int) = file[at].toInt() and 0xFF
        fun payloadStart(at: Int): Int {
            val control = (u8(at + 3) shr 4) and 3
            return if (control and 2 != 0) at + 5 + u8(at + 4) else at + 4
        }
        val packets = file.size / 188
        // The programme table's PID, from the first association table.
        val pat = (0 until packets).map { it * 188 }.first { pid(it) == 0 }
        val patSection = payloadStart(pat) + 1 + u8(payloadStart(pat))
        val pmtPid = ((u8(patSection + 10) and 0x1F) shl 8) or u8(patSection + 11)
        val pmt = (0 until packets).map { it * 188 }.first { pid(it) == pmtPid }
        val section = payloadStart(pmt) + 1 + u8(payloadStart(pmt))
        val sectionLength = ((u8(section + 1) and 0x0F) shl 8) or u8(section + 2)
        val old = file.copyOfRange(section, section + 3 + sectionLength)
        val pcrPid = ((u8(section + 8) and 0x1F) shl 8) or u8(section + 9)
        val infoLength = ((u8(section + 10) and 0x0F) shl 8) or u8(section + 11)
        val spliceStreamPid = 0x1F0
        val info = old.copyOfRange(12, 12 + infoLength) + byteArrayOf(0x05, 0x04) + "CUEI".encodeToByteArray()
        val streams = old.copyOfRange(12 + infoLength, old.size - 4) +
            if (id3 == null) {
                byteArrayOf(0x86.toByte(), (0xE0 or (spliceStreamPid shr 8)).toByte(), spliceStreamPid.toByte(), 0xF0.toByte(), 0)
            } else {
                // A metadata descriptor that names the `ID3 ` format, as HLS asks for.
                byteArrayOf(0x15, (0xE0 or (spliceStreamPid shr 8)).toByte(), spliceStreamPid.toByte(), 0xF0.toByte(), 15) +
                    byteArrayOf(0x26, 13, -1, -1) + "ID3 ".encodeToByteArray() + byteArrayOf(-1) + "ID3 ".encodeToByteArray() + byteArrayOf(0, 0x0F)
            }
        val head = old.copyOfRange(0, 10) + byteArrayOf((0xF0 or (info.size shr 8)).toByte(), info.size.toByte())
        val newPmt = withLength(head + info + streams)

        // The first picture's time, and the first clock reference two seconds past the first one.
        var videoTicks: Long? = null
        var firstPcr: Long? = null
        var insertAfter = -1
        var pcrThere = 0L
        for (index in 0 until packets) {
            val at = index * 188
            val p = pid(at)
            if (p == pcrPid && (u8(at + 3) shr 4) and 2 != 0 && u8(at + 4) > 0 && u8(at + 5) and 0x10 != 0) {
                val base = (u8(at + 6).toLong() shl 25) or (u8(at + 7).toLong() shl 17) or (u8(at + 8).toLong() shl 9) or
                    (u8(at + 9).toLong() shl 1) or (u8(at + 10).toLong() shr 7)
                if (firstPcr == null) firstPcr = base
                if (insertAfter < 0 && base >= firstPcr + 2 * 90_000) {
                    insertAfter = index
                    pcrThere = base
                }
            }
            if (videoTicks == null && p == pcrPid && u8(at + 1) and 0x40 != 0) {
                val pes = payloadStart(at)
                if (u8(pes) == 0 && u8(pes + 1) == 0 && u8(pes + 2) == 1 && u8(pes + 7) and 0x80 != 0) {
                    videoTicks = ((u8(pes + 9).toLong() and 0x0E) shl 29) or (u8(pes + 10).toLong() shl 22) or
                        ((u8(pes + 11).toLong() and 0xFE) shl 14) or (u8(pes + 12).toLong() shl 7) or (u8(pes + 13).toLong() shr 1)
                }
            }
        }
        firstVideoTicks = checkNotNull(videoTicks)
        check(insertAfter >= 0)
        arrivalTicks = pcrThere
        insertTicks = firstVideoTicks + 4 * 90_000
        signalTicks = firstVideoTicks + 6 * 90_000
        val tenSeconds = 10L * 90_000
        val heartbeat = spliceSection(0, 0x00, ByteArray(0))
        val now = spliceSection(0, 0x05, u32(7) + byteArrayOf(0x7F, (0x80 or 0x40 or 0x10 or 0x0F).toByte()) + byteArrayOf(0, 7, 1, 1))
        insertSection = spliceSection(
            0, 0x05,
            u32(8) + byteArrayOf(0x7F, (0x80 or 0x40 or 0x20 or 0x0F).toByte()) + time33(0xFE, insertTicks) + time33(0xFE, 2 * 90_000L) + byteArrayOf(0, 8, 1, 1),
        )
        val signal = spliceSection(tenSeconds, 0x06, time33(0xFE, (signalTicks - tenSeconds).mod(1L shl 33)))

        // The second programme: its line in the association table, and its own programme table.
        val otherPmtPid = 0x1F1
        val oldPat = file.copyOfRange(patSection, patSection + 3 + (((u8(patSection + 1) and 0x0F) shl 8) or u8(patSection + 2)))
        val newPat = withLength(oldPat.copyOf(oldPat.size - 4) + byteArrayOf(0, 99, (0xE0 or (otherPmtPid shr 8)).toByte(), otherPmtPid.toByte()))
        val otherPmt = withLength(
            byteArrayOf(0x02, 0xB0.toByte(), 0, 0, 99, 0xC1.toByte(), 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xF0.toByte(), 6, 0x05, 0x04) +
                "CUEI".encodeToByteArray() +
                byteArrayOf(0x86.toByte(), (0xE0 or (spliceStreamPid shr 8)).toByte(), spliceStreamPid.toByte(), 0xF0.toByte(), 0),
        )
        // The sections follow the late table by some packets, as FFmpeg reports a new stream with the next one.
        val sectionsAfter = if (late) (insertAfter until packets).first { pid(it * 188) == pmtPid } + 100 else insertAfter

        val out = ByteArray(file.size + (3 + heartbeats + packets) * 188)
        var filled = 0
        fun write(from: ByteArray, start: Int = 0, end: Int = from.size) {
            from.copyInto(out, filled, start, end)
            filled += end - start
        }
        /** One PES packet of [data] at [ticks], in one packet of the stream. */
        fun pes(pid: Int, ticks: Long, data: ByteArray) {
            val time = byteArrayOf(
                (0x21 or ((ticks ushr 29).toInt() and 0x0E)).toByte(), (ticks ushr 22).toByte(), (1 or ((ticks ushr 14).toInt() and 0xFE)).toByte(),
                (ticks ushr 7).toByte(), (1 or ((ticks shl 1).toInt() and 0xFE)).toByte(),
            )
            val whole = byteArrayOf(0, 0, 1, 0xBD.toByte(), 0, (8 + data.size).toByte(), 0x84.toByte(), 0x80.toByte(), 5) + time + data
            write(byteArrayOf(0x47, (0x40 or (pid shr 8)).toByte(), pid.toByte(), 0x30, (183 - whole.size).toByte(), 0))
            write(ByteArray(182 - whole.size) { -1 })
            write(whole)
        }
        fun packet(pid: Int, cc: Int, section: ByteArray) {
            write(byteArrayOf(0x47, (0x40 or (pid shr 8)).toByte(), pid.toByte(), (0x10 or cc).toByte(), 0))
            write(section)
            write(ByteArray(183 - section.size) { -1 })
        }
        var counter = 0
        for (index in 0 until packets) {
            val at = index * 188
            when {
                otherProgramme && pid(at) == 0 -> packet(0, u8(at + 3) and 15, newPat)
                otherProgramme && pid(at) == pmtPid -> {
                    write(file, at, at + 188)
                    packet(otherPmtPid, u8(at + 3) and 15, otherPmt)
                }
                pid(at) == pmtPid && u8(at + 1) and 0x40 != 0 && (!late || index >= insertAfter) -> packet(pmtPid, u8(at + 3) and 15, newPmt)
                else -> write(file, at, at + 188)
            }
            if (index == sectionsAfter && id3 != null) {
                pes(spliceStreamPid, insertTicks, id3)
            } else if (index == sectionsAfter) {
                for (one in List(heartbeats) { heartbeat } + listOf(now, insertSection, signal)) {
                    packet(spliceStreamPid, counter, one)
                    counter = (counter + 1) and 15
                }
            }
        }
        bytes = out.copyOf(filled)
    }

    private fun u32(value: Long) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    /** A `splice_time()` or `break_duration()`: [flags] in the high bits of the first byte, then 33 bits of [ticks]. */
    private fun time33(flags: Int, ticks: Long) = byteArrayOf((flags or (ticks ushr 32).toInt()).toByte()) + u32(ticks and 0xFFFF_FFFFL)

    /** A whole `splice_info_section` with [adjustment] as its `pts_adjustment`, its CRC included. */
    private fun spliceSection(adjustment: Long, type: Int, command: ByteArray): ByteArray {
        val body = byteArrayOf(0, ((adjustment ushr 32).toInt() and 1).toByte()) + u32(adjustment and 0xFFFF_FFFFL) +
            byteArrayOf(0, 0xFF.toByte(), (0xF0 or (command.size shr 8)).toByte(), command.size.toByte(), type.toByte()) + command +
            byteArrayOf(0, 0)
        return withLength(byteArrayOf(0xFC.toByte(), 0x30, 0) + body)
    }

    /** [section] without its CRC, its length filled in and its CRC added. */
    private fun withLength(section: ByteArray): ByteArray {
        val length = section.size - 3 + 4
        section[1] = ((section[1].toInt() and 0xF0) or (length shr 8)).toByte()
        section[2] = length.toByte()
        var crc = 0xFFFFFFFFL
        for (byte in section) {
            crc = crc xor ((byte.toLong() and 0xFF) shl 24)
            repeat(8) { crc = (if (crc and 0x80000000L != 0L) (crc shl 1) xor 0x04C11DB7L else crc shl 1) and 0xFFFFFFFFL }
        }
        return section + u32(crc)
    }
}
