package io.github.yuroyami.kiteplayer.srt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The wire format and the address options, without a socket. */
class SrtPacketTest {

    @Test
    fun sequenceNumbersWrapAt31Bits() {
        assertEquals(1, Srt.seqDiff(0, Srt.SEQ_MASK))
        assertEquals(-1, Srt.seqDiff(Srt.SEQ_MASK, 0))
        assertEquals(0, Srt.seqNext(Srt.SEQ_MASK))
        assertEquals(Srt.SEQ_MASK, Srt.seqNext(0, -1))
    }

    @Test
    fun aLossReportPacksRunsAndSingles() {
        val body = Srt.lossReport(listOf(5, 7, 8, 9, 20))
        assertEquals(4 * 4, body.size)
        assertEquals(5, body.word(0))
        assertEquals(7 or (1 shl 31), body.word(4))
        assertEquals(9, body.word(8))
        assertEquals(20, body.word(12))
    }

    @Test
    fun aLossReportRunsAcrossTheWrap() {
        val body = Srt.lossReport(listOf(Srt.SEQ_MASK, 0, 1))
        assertEquals(Srt.SEQ_MASK or (1 shl 31), body.word(0))
        assertEquals(1, body.word(4))
    }

    @Test
    fun aHandshakeRoundTripsWithItsExtensions() {
        val options = Handshake.srtOptions(120, 80)
        val sent = Handshake(5, 2, Srt.FLAG_HS or Srt.FLAG_CONFIG, 77, Srt.HS_CONCLUSION, 42, 99,
            listOf(Srt.EXT_HSREQ to options, Srt.EXT_SID to Handshake.streamIdExtension("live/kite")))
        val packet = Srt.control(Srt.HANDSHAKE, 0, 0, 1000, 0, sent.encode())
        assertTrue(Srt.isControl(packet))
        assertEquals(Srt.HANDSHAKE, Srt.controlType(packet))
        val read = assertNotNull(Handshake.decode(packet, packet.size))
        assertEquals(5, read.version)
        assertEquals(2, read.encryption)
        assertEquals(Srt.HS_CONCLUSION, read.type)
        assertEquals(77, read.initialSequence)
        assertEquals(42, read.socketId)
        assertEquals(99, read.cookie)
        assertEquals((120 shl 16) or 80, read.extension(Srt.EXT_HSREQ)!!.word(8))
        assertEquals("live/kite", Handshake.streamIdText(read.extension(Srt.EXT_SID)!!))
    }

    @Test
    fun aStreamIdReversesTheBytesOfEachWord() {
        assertEquals("00006261", Handshake.streamIdExtension("ab").hex())
        assertEquals("64636261", Handshake.streamIdExtension("abcd").hex())
    }

    @Test
    fun dataFlagsReadFromTheSecondWord() {
        val packet = ByteArray(Srt.HEADER)
        packet.putWord(0, 99)
        packet.putWord(4, (2 shl 27) or (1 shl 26))
        assertFalse(Srt.isControl(packet))
        assertEquals(99, Srt.sequence(packet))
        assertEquals(2, Srt.keyFlags(packet))
        assertTrue(Srt.retransmitted(packet))
    }

    @Test
    fun anAddressReadsTheOptionsOfFfmpeg() {
        val caller = assertNotNull(SrtAddress.parse("srt://example.com:9000?passphrase=kite%20secret1&pbkeylen=32&latency=200000&streamid=a%2Fb&connect_timeout=5000"))
        assertEquals("example.com", caller.host)
        assertEquals(9000, caller.port)
        assertFalse(caller.listener)
        assertEquals("kite secret1", caller.passphrase)
        assertEquals(32, caller.keyLength)
        assertEquals(200.milliseconds, caller.latency)
        assertEquals("a/b", caller.streamId)
        assertEquals(5.seconds, caller.connectTimeout)
    }

    @Test
    fun anAddressWithNoHostListens() {
        val listener = assertNotNull(SrtAddress.parse("srt://:9000"))
        assertTrue(listener.listener)
        assertEquals("", listener.host)
        assertEquals(SrtAddress.DEFAULT_LATENCY, listener.latency)
        assertTrue(assertNotNull(SrtAddress.parse("srt://127.0.0.1:9000?mode=listener")).listener)
        assertEquals("::1", assertNotNull(SrtAddress.parse("srt://[::1]:9000")).host)
    }

    @Test
    fun anAddressRefusesBadOptions() {
        assertNull(SrtAddress.parse("udp://127.0.0.1:9000"))
        assertFailsWith<IllegalArgumentException> { SrtAddress.parse("srt://127.0.0.1:9000?passphrase=short") }
        assertFailsWith<IllegalArgumentException> { SrtAddress.parse("srt://127.0.0.1:9000?pbkeylen=20") }
        assertFailsWith<IllegalArgumentException> { SrtAddress.parse("srt://127.0.0.1:9000?mode=rendezvous") }
        assertFailsWith<IllegalArgumentException> { SrtAddress.parse("srt://127.0.0.1") }
        assertFailsWith<IllegalArgumentException> { SrtAddress.parse("srt://:9000?mode=caller") }
    }
}
