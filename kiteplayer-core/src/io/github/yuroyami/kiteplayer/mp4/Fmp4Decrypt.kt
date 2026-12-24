@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.mp4

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.mp4.Fmp4.refuseUnless
import io.github.yuroyami.kiteplayer.mp4.Fmp4.u16
import io.github.yuroyami.kiteplayer.mp4.Fmp4.u24
import io.github.yuroyami.kiteplayer.mp4.Fmp4.u32
import io.github.yuroyami.kiteplayer.mp4.Fmp4.u64
import io.github.yuroyami.kiteplayer.mp4.Fmp4.u8
import kotlin.native.HiddenFromObjC

/**
 * A protected fragment whose key the app did not give. It names the id of the key and never a key.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class Fmp4KeyMissingException(
    /** The id of the missing key, as 32 lower case hexadecimal digits. */
    public val keyId: String,
) : Fmp4UnsupportedException("there is no key for the key id $keyId")

/**
 * Takes Common Encryption (ISO/IEC 23001-7) off the fragments of an MP4 segment.
 *
 * FFmpeg decrypts a protected stream with the key of the initialization it read first. A fragment
 * that [Fmp4Rewrite] writes for that initialization can come from another one with another key, so
 * its samples must be plain before it is written.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public object Fmp4Decrypt {

    /** AES-128 as the schemes use it. This module has no cipher of its own. */
    public interface Ciphers {
        /** [data] in counter mode from the counter block [counter] on, whose last 8 bytes count without a carry. */
        public fun ctr(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray

        /** [data], whole blocks chained from [iv], decrypted with no padding taken off. */
        public fun cbc(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray
    }

    /**
     * [segment], one or more whole fragments, with the samples of [tracks] plain. [keys] holds each
     * key of 16 bytes by its id in 32 lower case hexadecimal digits.
     *
     * Every byte stays in its place: the samples are decrypted where they lie, and the boxes that say
     * how they were encrypted become `free` boxes. A fragment of a clear sample description stays as
     * it is. A segment whose [tracks] are all clear is answered itself. Give a segment only once,
     * because nothing in a fragment with a constant IV shows that it was decrypted before.
     *
     * @throws Fmp4KeyMissingException when [keys] lacks a key that a sample needs
     * @throws Fmp4UnsupportedException when a box is malformed or describes an encryption that this cannot undo
     */
    public fun decrypt(segment: ByteArray, tracks: List<Fmp4.Track>, keys: Map<String, ByteArray>, ciphers: Ciphers): ByteArray {
        val protected = tracks.filter { track -> track.protections.any { it != null } }
        if (protected.isEmpty()) return segment
        val run = Run(segment, segment.copyOf(), keys, ciphers)
        for (track in protected) {
            for (part in parts(segment, track)) run.decrypt(part, track)
        }
        return run.out
    }

    /** One `traf` of a track: where its data offsets count from, its sample description, and where each sample lies. */
    private class Part(val traf: Fmp4.Box, val base: Long, val description: Long) {
        private var places = IntArray(64)
        var count = 0
            private set

        /** The index of the first sample of each `trun`. */
        val runs = ArrayList<Int>()

        fun add(start: Int, size: Int) {
            if (2 * count == places.size) places = places.copyOf(2 * places.size)
            places[2 * count] = start
            places[2 * count + 1] = size
            count++
        }

        fun start(sample: Int): Int = places[2 * sample]
        fun size(sample: Int): Int = places[2 * sample + 1]
    }

    private fun parts(segment: ByteArray, track: Fmp4.Track): List<Part> {
        val parts = ArrayList<Part>()
        Fmp4.walk(segment, track, Fmp4.MAX_SAMPLES_PER_SEGMENT, object : Fmp4.Walker() {
            override fun trackFragment(traf: Fmp4.Box, base: Long, description: Long) {
                parts += Part(traf, base, description)
            }

            override fun run() {
                parts.last().let { it.runs += it.count }
            }

            override fun sample(time: Long, duration: Long, compositionOffset: Long, flags: Long, start: Int, size: Int) =
                parts.last().add(start, size)
        })
        return parts
    }

    /** How one sample is encrypted: its IV, then the clear and the protected bytes of each subsample in turn, or none of these. */
    private class Entry(val iv: ByteArray, val subsamples: IntArray)

    private class Run(val segment: ByteArray, val out: ByteArray, val keys: Map<String, ByteArray>, val ciphers: Ciphers) {
        private var decrypted = 0L

        fun decrypt(part: Part, track: Fmp4.Track) {
            val index = part.description - 1
            refuseUnless(index in track.protections.indices) { "a fragment names a sample description that its track lacks" }
            val protection = track.protections[index.toInt()] ?: return
            val own = Fmp4.ProtectionTerms(
                protection.isProtected, protection.keyId, protection.ivSize, protection.constantIv, protection.cryptBlocks, protection.skipBlocks,
            )
            val boxes = Fmp4.boxes(segment, part.traf.dataStart, part.traf.end)
            val groups = groups(boxes, part.count)
            val terms = List(part.count) { groups?.get(it) ?: own }
            if (terms.any { it.isProtected }) {
                refuseUnless(protection.scheme in SCHEMES) { "samples are protected with the scheme '${protection.scheme}'" }
                val table = sampleEncryption(boxes, terms) ?: auxiliary(boxes, part, protection.scheme, terms)
                for (sample in 0 until part.count) {
                    val entry = table?.invoke(sample) ?: wholeSample(terms[sample])
                    if (terms[sample].isProtected) decryptSample(part.start(sample), part.size(sample), protection.scheme, terms[sample], entry)
                }
            }
            for (box in boxes) if (saysEncryption(box, protection.scheme)) FREE.copyInto(out, box.start + 4)
        }

        /** The terms of a sample that no table lists: every byte protected, from the constant IV. */
        private fun wholeSample(terms: Fmp4.ProtectionTerms): Entry {
            refuseUnless(!terms.isProtected || terms.constantIv != null) { "a protected fragment lacks the IVs of its samples" }
            return Entry(terms.constantIv?.copyOf(BLOCK) ?: ByteArray(BLOCK), IntArray(0))
        }

        private fun saysEncryption(box: Fmp4.Box, scheme: String): Boolean = when (box.type) {
            "senc" -> true
            "uuid" -> isPiff(box)
            "saiz", "saio" -> describes(box, scheme)
            "sbgp", "sgpd" -> isKeyGroup(box)
            else -> false
        }

        private fun isPiff(box: Fmp4.Box): Boolean = box.end - box.dataStart >= BLOCK && Fmp4.hex(segment, box.dataStart, BLOCK) == PIFF_SAMPLE_ENCRYPTION

        /** Whether the `saiz` or `saio` [box] is about encryption: it names no type, or the scheme's own. */
        private fun describes(box: Fmp4.Box, scheme: String): Boolean =
            u24(segment, box.dataStart + 1) and 1 == 0 ||
                Fmp4.type(segment, box.dataStart + 4) == scheme && u32(segment, box.dataStart + 8) == 0L

        private fun isKeyGroup(box: Fmp4.Box): Boolean = Fmp4.type(segment, box.dataStart + 4) == "seig"

        /**
         * What the sample group `seig` says of each of [count] samples, with null for a sample that
         * keeps the terms of its track, or null when the fragment has no such group.
         */
        private fun groups(boxes: List<Fmp4.Box>, count: Int): List<Fmp4.ProtectionTerms?>? {
            refuseUnless(boxes.none { it.type == "csgp" && isKeyGroup(it) }) { "a fragment changes its key in a compact sample group" }
            val sbgp = boxes.firstOrNull { it.type == "sbgp" && isKeyGroup(it) } ?: return null
            val sgpd = boxes.firstOrNull { it.type == "sgpd" && isKeyGroup(it) }
            val described = sgpd?.let(::keyGroups).orEmpty()
            val out = ArrayList<Fmp4.ProtectionTerms?>()
            val at = sbgp.dataStart + if (u8(segment, sbgp.dataStart) == 1) 12 else 8
            val runs = u32(segment, at)
            refuseUnless(at + 4 + 8 * runs <= sbgp.end) { "a sample group runs past its box" }
            for (i in 0 until runs.toInt()) {
                val samples = u32(segment, at + 4 + 8 * i)
                val group = u32(segment, at + 8 + 8 * i)
                refuseUnless(samples <= count - out.size) { "a sample group has more samples than its fragment" }
                // An index above 0x10000 is of the fragment's own descriptions, and a lower one of the initialization's.
                val terms = if (group == 0L) null else described.getOrNull((group - FRAGMENT_GROUPS - 1).coerceIn(-1L, Int.MAX_VALUE.toLong()).toInt())
                refuseUnless(group == 0L || terms != null) { "a fragment takes a key from a sample group that it does not describe" }
                repeat(samples.toInt()) { out += terms }
            }
            while (out.size < count) out += null
            return out
        }

        private fun keyGroups(sgpd: Fmp4.Box): List<Fmp4.ProtectionTerms> {
            refuseUnless(u8(segment, sgpd.dataStart) == 1) { "a sample group description of a version that this reader does not know" }
            val length = u32(segment, sgpd.dataStart + 8)
            val count = u32(segment, sgpd.dataStart + 12)
            refuseUnless(count <= sgpd.end - sgpd.dataStart) { "a sample group description runs past its box" }
            var at = sgpd.dataStart + 16
            return List(count.toInt()) {
                val size = if (length != 0L) length else u32(segment, at).also { at += 4 }
                refuseUnless(size <= sgpd.end - at) { "a sample group description runs past its box" }
                Fmp4.protectionTerms(segment, at, at + size.toInt(), patterned = true).also { at += size.toInt() }
            }
        }

        /** Reads the entries of the `senc` box, or of the PIFF box that holds the same table, one after another, or null when there is none. */
        private fun sampleEncryption(boxes: List<Fmp4.Box>, terms: List<Fmp4.ProtectionTerms>): ((Int) -> Entry)? {
            val box = boxes.firstOrNull { it.type == "senc" } ?: boxes.firstOrNull { it.type == "uuid" && isPiff(it) } ?: return null
            val from = if (box.type == "uuid") box.dataStart + BLOCK else box.dataStart
            val flags = u24(segment, from + 1)
            refuseUnless(u8(segment, from) == 0 && flags and 1 == 0) { "a sample encryption table of a kind that this reader does not know" }
            val count = u32(segment, from + 4)
            if (count == 0L) return null
            refuseUnless(count == terms.size.toLong()) { "a sample encryption table of $count samples for a fragment of ${terms.size}" }
            var at = from + 8
            return { sample -> entry(at, box.end, terms[sample], flags and 2 != 0) { at = it } }
        }

        /** Reads the same entries through the `saiz` and `saio` boxes, which say how long they are and where, or null when there are none. */
        private fun auxiliary(boxes: List<Fmp4.Box>, part: Part, scheme: String, terms: List<Fmp4.ProtectionTerms>): ((Int) -> Entry)? {
            val saiz = boxes.firstOrNull { it.type == "saiz" && describes(it, scheme) } ?: return null
            val saio = boxes.firstOrNull { it.type == "saio" && describes(it, scheme) } ?: return null
            val sizes = saiz.dataStart + if (u24(segment, saiz.dataStart + 1) and 1 != 0) 12 else 4
            val oneSize = u8(segment, sizes)
            val count = u32(segment, sizes + 1)
            refuseUnless(count == part.count.toLong()) { "a table of $count sample encryption sizes for a fragment of ${part.count} samples" }
            refuseUnless(oneSize != 0 || sizes + 5 + count <= saiz.end) { "a table of sample encryption sizes runs past its box" }
            val offsets = saio.dataStart + if (u24(segment, saio.dataStart + 1) and 1 != 0) 12 else 4
            val chunks = u32(segment, offsets)
            val long = u8(segment, saio.dataStart) == 1
            refuseUnless(offsets + 4 + chunks * (if (long) 8 else 4) <= saio.end) { "a table of sample encryption offsets runs past its box" }
            refuseUnless(chunks == 1L || chunks == part.runs.size.toLong()) { "$chunks sample encryption offsets for ${part.runs.size} runs" }
            fun place(chunk: Int): Int {
                val offset = part.base + if (long) u64(segment, offsets + 4 + 8 * chunk) else u32(segment, offsets + 4 + 4 * chunk)
                refuseUnless(offset in 0..segment.size) { "the sample encryption table lies outside its segment" }
                return offset.toInt()
            }
            var at = place(0)
            var chunk = 1
            return { sample ->
                // With an offset for each run, the run that holds this sample starts at its own.
                while (chunk < chunks && part.runs[chunk] <= sample) at = place(chunk++)
                val size = if (oneSize != 0) oneSize else u8(segment, sizes + 5 + sample)
                refuseUnless(size <= segment.size - at) { "the sample encryption table lies outside its segment" }
                val end = at + size
                entry(at, end, terms[sample], subsamples = size > terms[sample].ivSize) {}.also { at = end }
            }
        }

        /** The entry at [at], which ends by [limit]. [reached] is told where it ends. */
        private inline fun entry(at: Int, limit: Int, terms: Fmp4.ProtectionTerms, subsamples: Boolean, reached: (Int) -> Unit): Entry {
            refuseUnless(terms.ivSize + (if (subsamples) 2 else 0) <= limit - at) { "a sample encryption table runs past its box" }
            val iv = if (terms.ivSize > 0) segment.copyOfRange(at, at + terms.ivSize) else terms.constantIv ?: ByteArray(0)
            var next = at + terms.ivSize
            var parts = IntArray(0)
            if (subsamples) {
                val count = u16(segment, next)
                next += 2
                refuseUnless(6 * count <= limit - next) { "a sample encryption table runs past its box" }
                parts = IntArray(2 * count) { i ->
                    val field = next + 6 * (i / 2)
                    val bytes = if (i % 2 == 0) u16(segment, field).toLong() else u32(segment, field + 2)
                    refuseUnless(bytes <= segment.size) { "a subsample is longer than its segment" }
                    bytes.toInt()
                }
                next += 6 * count
            }
            reached(next)
            // An IV of 8 bytes is the first half of a counter block whose second half counts from zero.
            return Entry(iv.copyOf(BLOCK), parts)
        }

        private fun decryptSample(start: Int, size: Int, scheme: String, terms: Fmp4.ProtectionTerms, entry: Entry) {
            // Runs that name the same bytes again would cost time without an end, and give noise.
            decrypted += size
            refuseUnless(decrypted <= segment.size) { "the samples of a segment lie over each other" }
            val parts = entry.subsamples.ifEmpty(size)
            var total = 0L
            for (bytes in parts) total += bytes
            refuseUnless(total == size.toLong()) { "the subsamples hold $total bytes of a sample of $size" }
            // The chain of cbcs starts again in each subsample, and every other scheme goes on through the sample.
            if (scheme != "cbcs") {
                decryptRanges(start, parts, 0, parts.size, scheme, terms, entry.iv)
                return
            }
            var at = start
            for (i in parts.indices step 2) {
                decryptRanges(at, parts, i, i + 2, scheme, terms, entry.iv)
                at += parts[i] + parts[i + 1]
            }
        }

        private fun IntArray.ifEmpty(size: Int): IntArray = if (isEmpty()) intArrayOf(0, size) else this

        /** Decrypts the encrypted bytes of the subsamples [from] until [to] of [parts], the first of which starts at [start], as one run. */
        private fun decryptRanges(start: Int, parts: IntArray, from: Int, to: Int, scheme: String, terms: Fmp4.ProtectionTerms, iv: ByteArray) {
            var total = 0
            eachPiece(start, parts, from, to, scheme, terms) { _, size -> total += size }
            if (total == 0) return
            val keyId = terms.keyId ?: throw Fmp4UnsupportedException("a protected track names no key")
            val key = keys[keyId] ?: throw Fmp4KeyMissingException(keyId)
            val data = ByteArray(total)
            var filled = 0
            eachPiece(start, parts, from, to, scheme, terms) { at, size ->
                segment.copyInto(data, filled, at, at + size)
                filled += size
            }
            val plain = if (scheme.startsWith("cen")) ciphers.ctr(data, key, iv) else ciphers.cbc(data, key, iv)
            var taken = 0
            eachPiece(start, parts, from, to, scheme, terms) { at, size ->
                plain.copyInto(out, at, taken, taken + size)
                taken += size
            }
        }

        /** Calls [piece] with the place and size of each stretch of encrypted bytes. */
        private inline fun eachPiece(
            start: Int, parts: IntArray, from: Int, to: Int, scheme: String, terms: Fmp4.ProtectionTerms, piece: (Int, Int) -> Unit,
        ) {
            var next = start
            for (i in from until to step 2) {
                var at = next + parts[i]
                next = at + parts[i + 1]
                val crypt = terms.cryptBlocks * BLOCK
                val skip = terms.skipBlocks * BLOCK
                when {
                    scheme == "cenc" -> piece(at, next - at)
                    // Bytes after the last whole block are clear, and with no pattern every whole block is encrypted.
                    scheme == "cbc1" || crypt == 0 && skip == 0 -> piece(at, (next - at) / BLOCK * BLOCK)
                    // A pattern that the range cuts short leaves its last encrypted blocks clear.
                    crypt > 0 -> while (next - at >= crypt) {
                        piece(at, crypt)
                        at += minOf(crypt + skip, next - at)
                    }
                }
            }
        }
    }

    private const val BLOCK = 16
    private const val FRAGMENT_GROUPS = 0x10000L
    private val SCHEMES = setOf("cenc", "cens", "cbc1", "cbcs")
    private val FREE = "free".encodeToByteArray()

    /** The type of the `uuid` box that the Protected Interoperable File Format used before `senc` was standard. */
    private const val PIFF_SAMPLE_ENCRYPTION = "a2394f525a9b4f14a2446c427c648df4"
}
