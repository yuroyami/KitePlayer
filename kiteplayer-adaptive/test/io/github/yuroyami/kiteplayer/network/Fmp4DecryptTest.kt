package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Decrypt
import io.github.yuroyami.kiteplayer.mp4.Fmp4KeyMissingException
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.ProtectedSample
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Table
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Protected fragments made plain (#1514). The encrypted bytes are the AES-128 vectors of NIST SP
 * 800-38A, laid out by hand as each scheme of ISO/IEC 23001-7 puts them, so no cipher of ours made them.
 */
class Fmp4DecryptTest {

    private fun bytes(hex: String): ByteArray {
        val digits = hex.filter { !it.isWhitespace() }
        return ByteArray(digits.length / 2) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    private val key = bytes("2b7e151628aed2a6abf7158809cf4f3c")
    private val keyId = ByteArray(16) { (0xA0 + it).toByte() }
    private val keyName = "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"
    private val keys = mapOf(keyName to key)

    private val plain = bytes("6bc1bee22e409f96e93d7e117393172a ae2d8a571e03ac9c9eb76fac45af8e51 30c81c46a35ce411e5fbc1191a0a52ef f69f2445df4f9b17ad2b417be66c3710")
    private val counted = bytes("874d6191b620e3261bef6864990db6ce 9806f66b7970fdff8617187bb9fffdff 5ae4df3edbd5d35e5b4f09020db03eab 1e031dda2fbe03d1792170a0f3009cee")
    private val counter = bytes("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
    private val chained = bytes("7649abac8119b246cee98e9b12e9197d 5086cb9b507219ee95db113a917678b2 73bed6b8e3c1743b7116e69e22229516 3ff1caa1681fac09120eca307586e1a7")
    private val chainIv = bytes("000102030405060708090a0b0c0d0e0f")

    /** [count] bytes that stay clear, unlike any other in a sample. */
    private fun clear(count: Int, from: Int = 0) = ByteArray(count) { (0x30 + from + it).toByte() }

    /** A sample that is [layout] of the encrypted bytes, and of the plain bytes once decrypted. */
    private class Case(
        val name: String,
        val scheme: String,
        source: ByteArray,
        plain: ByteArray,
        val iv: ByteArray = ByteArray(0),
        val constantIv: ByteArray = ByteArray(0),
        val crypt: Int = 0,
        val skip: Int = 0,
        val subsamples: List<Pair<Int, Int>> = emptyList(),
        layout: (ByteArray) -> ByteArray,
    ) {
        val encrypted = layout(source)
        val expected = layout(plain)
    }

    private fun ByteArray.block(index: Int, count: Int = 1) = copyOfRange(16 * index, 16 * (index + count))

    private val cases = listOf(
        Case("the run goes on across subsamples", "cenc", counted, plain, iv = counter, subsamples = listOf(5 to 20, 3 to 44)) {
            clear(5) + it.copyOfRange(0, 20) + clear(3) + it.copyOfRange(20, 64)
        },
        Case("a whole sample", "cenc", counted, plain, iv = counter) { it.copyOf(50) },
        // openssl enc -aes-128-ctr with the IV 1011121314151617 and eight zero bytes.
        Case(
            "an IV of 8 bytes", "cenc", bytes("051cf8257e5a02bf37f91aaf8f5b6eb1 6c05309da7f6f9d3d646a21e1452b075 9e95b43a0ffdbd346621fd455f0aa55f 9f0a6ee8df381663eb6a02c9d93eb0b8"), plain,
            iv = bytes("1011121314151617"), subsamples = listOf(2 to 40),
        ) { clear(2) + it.copyOf(40) },
        Case("only the blocks of the pattern count", "cens", counted, plain, iv = counter, crypt = 1, skip = 1, subsamples = listOf(4 to 80, 2 to 23)) {
            clear(4) + it.block(0) + clear(16) + it.block(1) + clear(16) + it.block(2) + clear(2) + it.block(3) + clear(7)
        },
        Case("no pattern is every whole block", "cens", counted, plain, iv = counter) { it + clear(5) },
        Case("the chain goes on across subsamples", "cbc1", chained, plain, iv = chainIv, subsamples = listOf(5 to 35, 0 to 32)) {
            clear(5) + it.block(0, 2) + clear(3) + it.block(2, 2)
        },
        Case("a whole sample", "cbc1", chained, plain, iv = chainIv) { it + clear(5) },
        Case("the chain starts again in each subsample", "cbcs", chained, plain, constantIv = chainIv, crypt = 1, skip = 1, subsamples = listOf(4 to 112, 1 to 57)) {
            clear(4) + it.block(0) + clear(16) + it.block(1) + clear(16) + it.block(2) + clear(16) + it.block(3) +
                clear(1) + it.block(0) + clear(16) + it.block(1) + clear(9)
        },
        Case("a pattern cut short leaves its blocks clear", "cbcs", chained, plain, constantIv = chainIv, crypt = 2, skip = 1, subsamples = listOf(3 to 112)) {
            clear(3) + it.block(0, 2) + clear(16) + it.block(2, 2) + clear(16) + clear(16)
        },
        Case("a whole sample with no pattern", "cbcs", chained, plain, constantIv = chainIv) { it + clear(5) },
        Case("a whole sample in a pattern", "cbcs", chained, plain, constantIv = chainIv, crypt = 1, skip = 1) {
            it.block(0) + clear(16) + it.block(1) + clear(16)
        },
        Case("an IV of its own", "cbcs", chained, plain, iv = chainIv, crypt = 1, skip = 9, subsamples = listOf(7 to 16)) { clear(7) + it.block(0) },
    )

    private fun entry(case: Case) = Mp4Bytes.protectedEntry(
        Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1)), case.scheme, keyId, case.iv.size, case.constantIv, case.crypt, case.skip,
    )

    private fun track(entry: ByteArray, more: List<ByteArray> = emptyList(), id: Long = 1, defaultDescription: Long = 1) =
        Fmp4.tracks(Mp4Bytes.init(id, 1000, "vide", "encv", entry = entry, more = more, defaultDescription = defaultDescription)).single()

    private fun Case.sample() = ProtectedSample(encrypted, iv, subsamples)

    private fun decrypt(segment: ByteArray, vararg tracks: Fmp4.Track, keys: Map<String, ByteArray> = this.keys) =
        Fmp4Decrypt.decrypt(segment, tracks.toList(), keys, CommonEncryptionCiphers)

    private fun samples(segment: ByteArray, track: Fmp4.Track) = Fmp4.samples(segment, track).map { it.data.toList() }

    private fun trafTypes(segment: ByteArray): List<String> = Fmp4.boxes(segment, 0, segment.size).filter { it.type == "moof" }.flatMap { moof ->
        Fmp4.boxes(segment, moof.dataStart, moof.end).filter { it.type == "traf" }.flatMap { traf -> Fmp4.boxes(segment, traf.dataStart, traf.end).map { it.type } }
    }

    @Test
    fun everySchemeGivesThePlainSamples() {
        for (case in cases) {
            val track = track(entry(case))
            // Two samples, so an IV or a chain that ran on from the first would show in the second.
            val segment = Mp4Bytes.protectedSegment(1, listOf(case.sample(), case.sample()))
            val plain = decrypt(segment, track)
            val name = "${case.scheme}: ${case.name}"
            assertEquals(listOf(case.expected.toList(), case.expected.toList()), samples(plain, track), name)
            assertEquals(segment.size, plain.size, "$name moved a byte")
            assertEquals(listOf("tfhd", "tfdt", "trun", "free"), trafTypes(plain), name)
        }
    }

    @Test
    fun theSampleTableIsReadWhereverItLies() {
        for (case in cases) {
            val track = track(entry(case))
            for (table in listOf(Table.Piff, Table.Auxiliary, Table.AuxiliaryOfType)) {
                val segment = Mp4Bytes.protectedSegment(1, listOf(case.sample(), case.sample()), table, case.scheme)
                val plain = decrypt(segment, track)
                assertEquals(listOf(case.expected.toList(), case.expected.toList()), samples(plain, track), "${case.scheme}: ${case.name}, $table")
                assertTrue(trafTypes(plain).none { it in listOf("saiz", "saio", "uuid") }, "$table: ${trafTypes(plain)}")
            }
        }
    }

    @Test
    fun aConstantIvNeedsNoTable() {
        for (case in cases.filter { it.iv.isEmpty() && it.subsamples.isEmpty() }) {
            val track = track(entry(case))
            val plain = decrypt(Mp4Bytes.protectedSegment(1, listOf(case.sample()), Table.None), track)
            assertEquals(listOf(case.expected.toList()), samples(plain, track), case.name)
        }
    }

    @Test
    fun eachRunMayHaveAnOffsetOfItsOwn() {
        val case = cases.first()
        val track = track(entry(case))
        val segment = Mp4Bytes.protectedSegment(1, List(3) { case.sample() }, Table.AuxiliaryPerRun)
        assertEquals(List(3) { case.expected.toList() }, samples(decrypt(segment, track), track))
    }

    @Test
    fun aFragmentOfAClearDescriptionStaysAsItIs() {
        val case = cases.first()
        val clear = Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1))
        val named = Mp4Bytes.protectedSegment(1, listOf(ProtectedSample(byteArrayOf(1, 2, 3), ByteArray(0), emptyList())), Table.None, description = 2)
        assertContentEquals(named, decrypt(named, track(entry(case), more = listOf(clear))))
        val unnamed = Mp4Bytes.protectedSegment(1, listOf(ProtectedSample(byteArrayOf(1, 2, 3), ByteArray(0), emptyList())), Table.None)
        assertContentEquals(unnamed, decrypt(unnamed, track(entry(case), more = listOf(clear), defaultDescription = 2)))
        // The protected description may stand second, and its fragments are decrypted then.
        val second = track(clear, more = listOf(entry(case)))
        val protected = Mp4Bytes.protectedSegment(1, listOf(case.sample()), description = 2)
        assertEquals(listOf(case.expected.toList()), samples(decrypt(protected, second), second))
        assertFailsWith<Fmp4UnsupportedException> { decrypt(Mp4Bytes.protectedSegment(1, listOf(case.sample()), description = 3), second) }
    }

    @Test
    fun aClearTrackCostsNothing() {
        val segment = Mp4Bytes.segment(1, 0, listOf(Mp4Bytes.Sample(1, byteArrayOf(1))))
        assertSame(segment, decrypt(segment, track(Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1)))))
    }

    @Test
    fun eachTrackOfASegmentHasItsOwnKey() {
        val picture = cases.first { it.scheme == "cbcs" }
        val sound = cases.first { it.scheme == "cenc" }
        val otherId = ByteArray(16) { it.toByte() }
        val otherEntry = Mp4Bytes.protectedEntry(Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1)), "cenc", otherId, 16)
        val first = track(entry(picture))
        val second = track(otherEntry, id = 2)
        val segment = Mp4Bytes.protectedSegment(1, listOf(picture.sample())) + Mp4Bytes.protectedSegment(2, listOf(sound.sample()))
        val plain = decrypt(segment, first, second, keys = keys + ("000102030405060708090a0b0c0d0e0f" to key))
        assertEquals(listOf(picture.expected.toList()), samples(plain, first))
        assertEquals(listOf(sound.expected.toList()), samples(plain, second))
        val missing = assertFailsWith<Fmp4KeyMissingException> { decrypt(segment, first, second) }
        assertEquals("000102030405060708090a0b0c0d0e0f", missing.keyId)
    }

    @Test
    fun aMissingKeyIsNamedAndNoKeyIsSaid() {
        val case = cases.first()
        val segment = Mp4Bytes.protectedSegment(1, listOf(case.sample()))
        val missing = assertFailsWith<Fmp4KeyMissingException> { decrypt(segment, track(entry(case)), keys = mapOf("00" to key)) }
        assertEquals(keyName, missing.keyId)
        assertTrue(keyName in missing.toString() && "2b7e1516" !in missing.toString(), missing.toString())
    }

    @Test
    fun aSampleGroupChangesTheKeyOrLeavesSamplesClear() {
        val case = cases.first()
        val other = ByteArray(16) { it.toByte() }
        // The track names a key that nobody has. The group gives sample 1 the right one and leaves sample 2 clear.
        val track = track(Mp4Bytes.protectedEntry(Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1)), "cenc", other, 16))
        val turned = byteArrayOf(0, 0, 1, 16) + keyId
        val open = byteArrayOf(0, 0, 0, 0) + ByteArray(16)
        val samples = listOf(case.sample(), ProtectedSample(clear(9), ByteArray(0), listOf(9 to 0)))
        for (oneLength in listOf(true, false)) {
            val segment = Mp4Bytes.protectedSegment(1, samples, extra = Mp4Bytes.keyGroups(listOf(turned, open), listOf(1L to 0x10001L, 1L to 0x10002L), oneLength))
            val plain = decrypt(segment, track)
            assertEquals(listOf(case.expected.toList(), clear(9).toList()), samples(plain, track))
            assertTrue(trafTypes(plain).none { it == "sbgp" || it == "sgpd" }, "${trafTypes(plain)}")
        }
        // Samples past the groups keep the key of the track, and a group of the initialization is not read.
        val past = Mp4Bytes.protectedSegment(1, listOf(case.sample(), case.sample()), extra = Mp4Bytes.keyGroups(listOf(turned), listOf(1L to 0x10001L)))
        assertEquals("000102030405060708090a0b0c0d0e0f", assertFailsWith<Fmp4KeyMissingException> { decrypt(past, track) }.keyId)
        val far = Mp4Bytes.protectedSegment(1, listOf(case.sample()), extra = Mp4Bytes.keyGroups(listOf(turned), listOf(1L to 1L)))
        assertFailsWith<Fmp4UnsupportedException> { decrypt(far, track, keys = keys + ("000102030405060708090a0b0c0d0e0f" to key)) }
    }

    @Test
    fun whatCannotBeUndoneIsRefused() {
        val case = cases.first()
        val track = track(entry(case))
        fun refused(why: String, segment: ByteArray, track: Fmp4.Track) {
            val refusal = assertFailsWith<Fmp4UnsupportedException>(why) { decrypt(segment, track) }
            assertTrue(refusal !is Fmp4KeyMissingException, why)
        }
        refused("no table and no constant IV", Mp4Bytes.protectedSegment(1, listOf(case.sample()), Table.None), track)
        refused("subsamples that end before the sample", Mp4Bytes.protectedSegment(1, listOf(ProtectedSample(case.encrypted, case.iv, listOf(5 to 20)))), track)
        refused("subsamples that pass the sample", Mp4Bytes.protectedSegment(1, listOf(ProtectedSample(case.encrypted, case.iv, listOf(5 to 20, 3 to 45)))), track)
        val lessListed = Mp4Bytes.protectedSegment(1, listOf(case.sample(), case.sample()), listed = 1)
        refused("a table of fewer samples", lessListed, track)
        val unknown = Mp4Bytes.protectedEntry(Mp4Bytes.avc1(byteArrayOf(0x67, 1), byteArrayOf(0x68, 1)), "sve1", keyId, 16)
        refused("a scheme of another standard", Mp4Bytes.protectedSegment(1, listOf(case.sample())), track(unknown))
    }
}
