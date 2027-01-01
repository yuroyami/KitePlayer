@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.mp4

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/**
 * A fragment that cannot be read or written as asked: one that names more samples than any real
 * segment holds, one in another codec than its stream began in, or one whose media lies before
 * the stream's start.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public open class Fmp4UnsupportedException(message: String) : IllegalArgumentException(message)

/**
 * The boxes of fragmented MP4 (ISO/IEC 14496-12) that the player reads by itself: an
 * initialization segment's tracks, and a media segment's samples. The subtitle tracks of a DASH
 * presentation are read this way, because FFmpeg's HLS reader takes subtitles only as WebVTT text
 * (#402), and the fragments of a later Period or of another HLS variant are rewritten from them
 * by [Fmp4Rewrite] (#403, #464).
 *
 * A box is a 32-bit size, a four-character type, and its data; a size of 1 is followed by a 64-bit
 * size, and a size of 0 runs to the end of its parent.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public object Fmp4 {

    /** One track of an initialization segment, with the defaults its fragments may lean on. */
    public class Track(
        public val id: Long,
        public val timescale: Long,
        /** The handler type: `vide`, `soun`, `subt`, `text`. */
        public val handler: String?,
        /** The four-character type of the track's sample entry, such as `stpp` or `wvtt`. */
        public val sampleEntry: String?,
        public val defaultDuration: Long,
        public val defaultSize: Long,
        public val defaultFlags: Long = 0,
        /** The whole sample entry box, which holds the codec's configuration, or null. */
        public val sampleEntryBytes: ByteArray? = null,
        /**
         * What the track's edit list takes from every time of its samples, in [timescale]: where
         * its one edit starts in the media, less an empty edit before it. FFmpeg's MP4 reader
         * applies exactly that to a fragment, and nothing for a list of more edits.
         */
        public val timeOffset: Long = 0,
        /** How the samples of each sample description are protected, in the order of the `stsd`, with null for a clear one. */
        public val protections: List<Protection?> = emptyList(),
        /** The sample description of a fragment that names none, counted from 1. */
        public val defaultDescription: Long = 1,
    ) {
        /** How the first sample description is protected, which is the one [sampleEntry] names, or null when it is clear. */
        public val protection: Protection? get() = protections.firstOrNull()

        /**
         * This track as it is once its samples are plain: its sample entry has the four characters of
         * its codec again and no `sinf`, so it compares with a clear track. A clear track is itself.
         */
        public fun unprotected(): Track {
            if (protections.all { it == null }) return this
            val format = protection?.format?.ifEmpty { null } ?: sampleEntry
            val entry = if (protection == null) sampleEntryBytes else sampleEntryBytes?.let { clearEntry(it, format.orEmpty()) }
            return Track(id, timescale, handler, format, defaultDuration, defaultSize, defaultFlags, entry, timeOffset, emptyList(), defaultDescription)
        }
    }

    /**
     * How the samples of one sample description are protected with Common Encryption (ISO/IEC
     * 23001-7), from the `sinf` box of its `encv` or `enca` sample entry.
     */
    public class Protection(
        /** The four characters the sample entry had before it was protected, such as `avc1`. */
        public val format: String,
        /** The scheme: `cenc`, `cens`, `cbc1` or `cbcs`, or another that this reader cannot undo, or empty when none is stated. */
        public val scheme: String,
        /** Whether samples are protected unless their fragment says otherwise. */
        public val isProtected: Boolean,
        /** The id of the key, as 32 lower case hexadecimal digits, or null when the entry states none. */
        public val keyId: String?,
        /** How many bytes of IV each sample has: 8 or 16, or 0 when all share [constantIv]. */
        public val ivSize: Int,
        /** The IV of every sample, or null when each has its own. */
        public val constantIv: ByteArray?,
        /** How many blocks of 16 bytes a pattern encrypts, before the [skipBlocks] that it leaves clear. Both are 0 with no pattern. */
        public val cryptBlocks: Int,
        public val skipBlocks: Int,
    )

    /** One sample of a media segment: when it decodes, how long it lasts, its flags and its bytes. */
    public class Sample(public val decodeTime: Long, public val duration: Long, public val compositionOffset: Long, public val data: ByteArray, public val flags: Long = 0) {
        /** Whether a decoder can start here: the sample-is-non-sync-sample flag is clear. */
        public val isSync: Boolean get() = flags and NON_SYNC == 0L
    }

    /** The samples of one fragment, a `moof` and its data, with the fragment's sequence number. */
    public class Fragment(public val sequence: Long, public val samples: List<Sample>)

    /** The sample-is-non-sync-sample bit of a sample's flags. */
    public const val NON_SYNC: Long = 0x10000

    /**
     * The most samples one media segment may hold, counted over all its fragments. A run's count
     * is a 32-bit number that costs four bytes, and a run of samples whose size is zero by default
     * needs no other byte at all, so without this a few bytes could ask for billions of samples
     * (#474). Ten seconds of 240 fps video are 2,400 samples and an hour of 48 kHz AAC about
     * 169,000, so no real segment comes near it, and the samples it allows cost about 12 MB.
     */
    public const val MAX_SAMPLES_PER_SEGMENT: Long = 1L shl 18

    private val EMPTY = ByteArray(0)

    /** The bytes of a sample entry's own fields, after its header and before its boxes. */
    private const val VISUAL_ENTRY_FIELDS = 78
    private const val SOUND_ENTRY_FIELDS = 28

    /** The tracks of the initialization segment [init]. */
    public fun tracks(init: ByteArray): List<Track> {
        val moov = boxes(init, 0, init.size).firstOrNull { it.type == "moov" } ?: return emptyList()
        val defaults = HashMap<Long, LongArray>()
        children(init, moov, "mvex").flatMap { children(init, it, "trex") }.forEach { trex ->
            val at = trex.dataStart + 4
            defaults[u32(init, at)] = longArrayOf(u32(init, at + 8), u32(init, at + 12), u32(init, at + 16), u32(init, at + 4))
        }
        val movieTimescale = children(init, moov, "mvhd").firstOrNull()?.let { mvhd ->
            u32(init, mvhd.dataStart + if (u8(init, mvhd.dataStart) == 1) 20 else 12)
        } ?: 0L
        return children(init, moov, "trak").mapNotNull { trak ->
            val tkhd = children(init, trak, "tkhd").firstOrNull() ?: return@mapNotNull null
            val version = u8(init, tkhd.dataStart)
            val id = u32(init, tkhd.dataStart + if (version == 1) 20 else 12)
            val mdia = children(init, trak, "mdia").firstOrNull() ?: return@mapNotNull null
            val mdhd = children(init, mdia, "mdhd").firstOrNull() ?: return@mapNotNull null
            val timescale = u32(init, mdhd.dataStart + if (u8(init, mdhd.dataStart) == 1) 20 else 12)
            val handler = children(init, mdia, "hdlr").firstOrNull()?.let { type(init, it.dataStart + 8) }
            val entries = sampleDescriptions(init, trak)?.let { boxes(init, it.dataStart + 8, it.end) }.orEmpty()
            val entry = entries.firstOrNull()
            val trex = defaults[id] ?: longArrayOf(0, 0, 0, 1)
            val edits = children(init, trak, "edts").flatMap { children(init, it, "elst") }.firstOrNull()
            Track(
                id, timescale.coerceAtLeast(1), handler, entry?.type, trex[0], trex[1], trex[2],
                entry?.let { init.copyOfRange(it.start, it.end) },
                edits?.let { timeOffset(init, it, timescale.coerceAtLeast(1), movieTimescale) } ?: 0L,
                entries.map { protection(init, it) },
                trex[3],
            )
        }
    }

    /** What the `sinf` box of the sample entry [entry] says of its protection, or null for a clear entry. */
    private fun protection(init: ByteArray, entry: Box): Protection? {
        if (entry.type != "encv" && entry.type != "enca") return null
        val sinf = protectionBoxes(init, entry).firstOrNull()
        val format = sinf?.let { children(init, it, "frma").firstOrNull() }?.let { type(init, it.dataStart) }.orEmpty()
        val scheme = sinf?.let { children(init, it, "schm").firstOrNull() }?.let { type(init, it.dataStart + 4) }.orEmpty()
        val tenc = sinf?.let { trackEncryption(init, it) } ?: return Protection(format, scheme, true, null, 0, null, 0, 0)
        val terms = protectionTerms(init, tenc.dataStart + 4, tenc.end, patterned = u8(init, tenc.dataStart) > 0)
        return Protection(format, scheme, terms.isProtected, terms.keyId, terms.ivSize, terms.constantIv, terms.cryptBlocks, terms.skipBlocks)
    }

    /**
     * The initialization segment [init] with a pattern of one encrypted block and no clear one stated
     * for each track under `cens` or `cbcs` that states no pattern. Both spell the same encryption.
     *
     * Sound is often protected that way. FFmpeg refuses a table of subsamples with no pattern stated,
     * and [Fmp4Rewrite] needs that table to put clear samples in a protected stream (#1514). An
     * [init] with nothing to state is answered itself.
     */
    public fun statingPatterns(init: ByteArray): ByteArray {
        val moov = boxes(init, 0, init.size).firstOrNull { it.type == "moov" } ?: return init
        var out = init
        val entries = children(init, moov, "trak").mapNotNull { sampleDescriptions(init, it) }.flatMap { boxes(init, it.dataStart + 8, it.end) }
        for (entry in entries) {
            val protection = protection(init, entry) ?: continue
            if (protection.scheme != "cens" && protection.scheme != "cbcs" || protection.cryptBlocks != 0 || protection.skipBlocks != 0) continue
            val tenc = protectionBoxes(init, entry).firstOrNull()?.let { trackEncryption(init, it) } ?: continue
            if (out === init) out = init.copyOf()
            // A `tenc` states a pattern from version 1 on, in the byte that version 0 reserves.
            if (out[tenc.dataStart].toInt() == 0) out[tenc.dataStart] = 1
            out[tenc.dataStart + 5] = 0x10
        }
        return out
    }

    /**
     * The initialization segment [init] with each protected sample entry written as the clear one it
     * was, for a stream that serves only its clear segments (#1522). FFmpeg asks for the key of a
     * protected entry even when no sample needs it. Every byte stays in its place, because the boxes
     * that say how the entry was protected become `free` boxes. A clear [init] is answered itself.
     */
    public fun withoutProtection(init: ByteArray): ByteArray {
        val moov = boxes(init, 0, init.size).firstOrNull { it.type == "moov" } ?: return init
        var out = init
        fun name(box: Box, type: String) {
            if (out === init) out = init.copyOf()
            for (i in 0 until 4) out[box.start + 4 + i] = type[i].code.toByte()
        }
        val entries = children(init, moov, "trak").mapNotNull { sampleDescriptions(init, it) }.flatMap { boxes(init, it.dataStart + 8, it.end) }
        for (entry in entries) {
            val format = protection(init, entry)?.format?.takeIf { it.length == 4 } ?: continue
            name(entry, format)
            protectionBoxes(init, entry).forEach { name(it, "free") }
        }
        return out
    }

    private fun sampleDescriptions(init: ByteArray, trak: Box): Box? =
        children(init, trak, "mdia").flatMap { children(init, it, "minf") }.flatMap { children(init, it, "stbl") }.flatMap { children(init, it, "stsd") }.firstOrNull()

    private fun trackEncryption(init: ByteArray, sinf: Box): Box? =
        children(init, sinf, "schi").flatMap { children(init, it, "tenc") }.firstOrNull()

    /** What a `tenc` box and an entry of a `seig` sample group both say, in the same bytes. */
    internal class ProtectionTerms(
        val isProtected: Boolean,
        val keyId: String?,
        val ivSize: Int,
        val constantIv: ByteArray?,
        val cryptBlocks: Int,
        val skipBlocks: Int,
    )

    /** The terms at [at] of [bytes], which end by [end]. A `tenc` of version 0 has no pattern, so its byte is not read. */
    internal fun protectionTerms(bytes: ByteArray, at: Int, end: Int, patterned: Boolean): ProtectionTerms {
        refuseUnless(at + 20 <= end) { "a box ends inside its fields" }
        val pattern = if (patterned) u8(bytes, at + 1) else 0
        val protected = u8(bytes, at + 2) != 0
        val ivSize = u8(bytes, at + 3)
        var constantIv: ByteArray? = null
        if (protected && ivSize == 0) {
            refuseUnless(at + 21 <= end) { "a box ends inside its fields" }
            val size = u8(bytes, at + 20)
            refuseUnless((size == 8 || size == 16) && at + 21 + size <= end) { "a constant IV of $size bytes" }
            constantIv = bytes.copyOfRange(at + 21, at + 21 + size)
        }
        refuseUnless(ivSize == 0 || ivSize == 8 || ivSize == 16) { "an IV of $ivSize bytes" }
        return ProtectionTerms(protected, hex(bytes, at + 4, 16), ivSize, constantIv, pattern shr 4, pattern and 0x0F)
    }

    internal fun hex(bytes: ByteArray, at: Int, count: Int): String =
        (at until at + count).joinToString("") { u8(bytes, it).toString(16).padStart(2, '0') }

    /**
     * The `sinf` boxes of the sample entry [entry]. A sound entry of version 1 or 2, as QuickTime
     * writes it, has 16 or 36 more bytes of fields before its boxes.
     */
    private fun protectionBoxes(bytes: ByteArray, entry: Box): List<Box> {
        val fields = entry.dataStart + if (entry.type == "encv") VISUAL_ENTRY_FIELDS else SOUND_ENTRY_FIELDS
        val starts = if (entry.type == "encv") listOf(fields) else listOf(fields, fields + 16, fields + 36)
        return starts.firstNotNullOfOrNull { from -> boxes(bytes, from, entry.end).filter { it.type == "sinf" }.ifEmpty { null } }.orEmpty()
    }

    /** The protected sample entry [entry] as the [format] it was, without its `sinf` boxes. */
    private fun clearEntry(entry: ByteArray, format: String): ByteArray {
        val box = boxes(entry, 0, entry.size).firstOrNull() ?: return entry
        val removed = protectionBoxes(entry, box)
        val out = ByteArray(entry.size - removed.sumOf { it.end - it.start })
        var from = 0
        var size = 0
        for (sinf in removed) {
            entry.copyInto(out, size, from, sinf.start)
            size += sinf.start - from
            from = sinf.end
        }
        entry.copyInto(out, size, from)
        for (i in 0 until 4) out[i] = (out.size shr (24 - 8 * i)).toByte()
        for (i in 0 until minOf(4, format.length)) out[4 + i] = format[i].code.toByte()
        return out
    }

    /**
     * The time offset of the edit list [elst], as FFmpeg's MP4 reader works it out: an empty edit
     * first, whose length is in [movieTimescale], then one edit that starts in the media.
     */
    private fun timeOffset(init: ByteArray, elst: Box, timescale: Long, movieTimescale: Long): Long {
        val long = u8(init, elst.dataStart) == 1
        val count = u32(init, elst.dataStart + 4)
        val entry = if (long) 20 else 12
        if (elst.dataStart + 8 + count * entry > elst.end) return 0L
        // As FFmpeg's mov_build_index takes it, whatever the list's length (#755): an empty edit
        // first gives the empty duration, the edit after it the start when it lies in the media,
        // and FFmpeg only warns of the entries after those.
        var empty = 0L
        var start = 0L
        var startIndex = 0L
        for (i in 0 until count) {
            val at = elst.dataStart + 8 + i.toInt() * entry
            val duration = if (long) u64(init, at) else u32(init, at)
            val time = if (long) u64(init, at + 8) else s32(init, at + 4)
            when {
                i == 0L && time == -1L -> { empty = duration; startIndex = 1 }
                i == startIndex && time >= 0 -> start = time
            }
        }
        if (movieTimescale <= 0 || (empty == 0L && start == 0L)) return 0L
        return start - rescaleNearest(empty, timescale, movieTimescale)
    }

    /** [value] × [to] / [from], rounded to the nearest as FFmpeg's av_rescale rounds, without overflow. */
    private fun rescaleNearest(value: Long, to: Long, from: Long): Long =
        value / from * to + (value % from * to + from / 2) / from

    /** The samples of [track] in the media segment [segment], in decode order. */
    public fun samples(segment: ByteArray, track: Track, maxSamples: Long = MAX_SAMPLES_PER_SEGMENT): List<Sample> =
        fragments(segment, track, maxSamples).flatMap { it.samples }

    /**
     * The fragments of [track] in the media segment [segment], each with its samples in decode order.
     *
     * @throws Fmp4UnsupportedException when the segment holds more than [maxSamples] samples,
     *         before any sample of the run that passes it is made
     * @throws IllegalArgumentException when a run's fields or samples lie outside their box or segment
     */
    public fun fragments(segment: ByteArray, track: Track, maxSamples: Long = MAX_SAMPLES_PER_SEGMENT): List<Fragment> {
        val fragments = ArrayList<Fragment>()
        walk(segment, track, maxSamples, object : Walker() {
            private var samples = ArrayList<Sample>()

            override fun fragment(sequence: Long) {
                samples = ArrayList()
                fragments += Fragment(sequence, samples)
            }

            override fun sample(time: Long, duration: Long, compositionOffset: Long, flags: Long, start: Int, size: Int) {
                val data = if (size == 0) EMPTY else segment.copyOfRange(start, start + size)
                samples += Sample(time, duration, compositionOffset, data, flags)
            }
        })
        return fragments
    }

    /** What [walk] meets in a media segment, in its order. */
    internal abstract class Walker {
        /** A `moof` starts. */
        open fun fragment(sequence: Long) {}

        /** A `traf` of the track starts, whose data offsets count from [base] and whose samples are of [description]. */
        open fun trackFragment(traf: Box, base: Long, description: Long) {}

        /** A `trun` starts. */
        open fun run() {}

        /** A sample of [size] bytes at [start], both inside the segment. */
        abstract fun sample(time: Long, duration: Long, compositionOffset: Long, flags: Long, start: Int, size: Int)
    }

    /** Tells [walker] of every fragment and sample of [track] in [segment], and refuses as [fragments] says. */
    internal fun walk(segment: ByteArray, track: Track, maxSamples: Long, walker: Walker) {
        var budget = maxSamples
        // No real file names a byte twice, so the samples together are never larger than the segment.
        var bytes = segment.size.toLong()
        for (moof in boxes(segment, 0, segment.size).filter { it.type == "moof" }) {
            walker.fragment(children(segment, moof, "mfhd").firstOrNull()?.let { u32(segment, it.dataStart + 4) } ?: 0L)
            // ISO/IEC 14496-12, 8.8.7.1: with neither an explicit base nor default-base-is-moof, a
            // track fragment after the first starts where the data of the one before it ends (#753).
            var nextBase: Long? = moof.start.toLong()
            for (traf in children(segment, moof, "traf")) {
                val tfhd = children(segment, traf, "tfhd").firstOrNull() ?: continue
                val flags = u24(segment, tfhd.dataStart + 1)
                val implicitBase = if (flags and 0x020000 != 0) moof.start.toLong() else nextBase ?: moof.start.toLong()
                if (u32(segment, tfhd.dataStart + 4) != track.id) {
                    nextBase = if (flags and 0x1 != 0) null else otherTrackDataEnd(segment, traf, tfhd, flags, implicitBase)
                    continue
                }
                var at = tfhd.dataStart + 8
                var base = implicitBase
                if (flags and 0x1 != 0) { base = u64(segment, at); at += 8 }
                var description = track.defaultDescription
                if (flags and 0x2 != 0) { description = u32(segment, at); at += 4 }
                var defaultDuration = track.defaultDuration
                var defaultSize = track.defaultSize
                var defaultFlags = track.defaultFlags
                if (flags and 0x8 != 0) { defaultDuration = u32(segment, at); at += 4 }
                if (flags and 0x10 != 0) { defaultSize = u32(segment, at); at += 4 }
                if (flags and 0x20 != 0) { defaultFlags = u32(segment, at); at += 4 }
                var time = children(segment, traf, "tfdt").firstOrNull()?.let { tfdt ->
                    if (u8(segment, tfdt.dataStart) == 1) u64(segment, tfdt.dataStart + 4) else u32(segment, tfdt.dataStart + 4)
                } ?: 0L
                walker.trackFragment(traf, base, description)
                var dataAt = base
                for (trun in children(segment, traf, "trun")) {
                    walker.run()
                    val version = u8(segment, trun.dataStart)
                    val runFlags = u24(segment, trun.dataStart + 1)
                    val count = u32(segment, trun.dataStart + 4)
                    if (count > budget) {
                        throw Fmp4UnsupportedException(
                            "a media segment asks for more than $maxSamples samples, which no real segment holds",
                        )
                    }
                    budget -= count
                    var field = trun.dataStart + 8
                    if (runFlags and 0x1 != 0) { dataAt = base + s32(segment, field); field += 4 }
                    var firstFlags: Long? = null
                    if (runFlags and 0x4 != 0) { firstFlags = u32(segment, field); field += 4 }
                    // Every field the run's samples carry must lie in the run, and samples of the
                    // default size in the segment, before any sample is made.
                    val perSample = 4L * (runFlags and 0xF00).countOneBits()
                    refuseUnless(field + count * perSample <= trun.end) { "a run's sample fields run past its box" }
                    if (runFlags and 0x200 == 0) {
                        refuseUnless(dataAt >= 0 && dataAt <= segment.size && count * defaultSize <= segment.size - dataAt) {
                            "a sample lies outside its segment"
                        }
                    }
                    for (i in 0 until count) {
                        var duration = defaultDuration
                        var size = defaultSize
                        var sampleFlags = if (i == 0L && firstFlags != null) firstFlags else defaultFlags
                        var offset = 0L
                        if (runFlags and 0x100 != 0) { duration = u32(segment, field); field += 4 }
                        if (runFlags and 0x200 != 0) { size = u32(segment, field); field += 4 }
                        if (runFlags and 0x400 != 0) { sampleFlags = u32(segment, field); field += 4 }
                        if (runFlags and 0x800 != 0) {
                            offset = if (version == 0) u32(segment, field) else s32(segment, field)
                            field += 4
                        }
                        refuseUnless(dataAt >= 0 && dataAt <= segment.size && size <= segment.size - dataAt) {
                            "a sample lies outside its segment"
                        }
                        bytes -= size
                        if (bytes < 0) throw Fmp4UnsupportedException("the samples of a media segment are larger than the segment")
                        walker.sample(time, duration, offset, sampleFlags, dataAt.toInt(), size.toInt())
                        dataAt += size
                        time += duration
                    }
                }
                nextBase = dataAt
            }
        }
    }

    /**
     * Where the data of another track's fragment [traf] ends, from [base], for the base of the track
     * fragment after it (#753). Null when its samples take their size from that track's own
     * defaults, which the reader of one track does not have.
     */
    private fun otherTrackDataEnd(segment: ByteArray, traf: Box, tfhd: Box, flags: Int, base: Long): Long? {
        var at = tfhd.dataStart + 8
        if (flags and 0x2 != 0) at += 4
        if (flags and 0x8 != 0) at += 4
        val defaultSize = if (flags and 0x10 != 0) u32(segment, at) else null
        var dataAt = base
        for (trun in children(segment, traf, "trun")) {
            val runFlags = u24(segment, trun.dataStart + 1)
            val count = u32(segment, trun.dataStart + 4)
            refuseUnless(count <= MAX_SAMPLES_PER_SEGMENT) { "a media segment asks for more than $MAX_SAMPLES_PER_SEGMENT samples" }
            var field = trun.dataStart + 8
            if (runFlags and 0x1 != 0) { dataAt = base + s32(segment, field); field += 4 }
            if (runFlags and 0x4 != 0) field += 4
            if (runFlags and 0x200 == 0) {
                dataAt += count * (defaultSize ?: return null)
                continue
            }
            val stride = 4 * (runFlags and 0xF00).countOneBits()
            val sizeAt = 4 * (runFlags and 0x100).countOneBits()
            refuseUnless(field + count * stride <= trun.end) { "a run's sample fields run past its box" }
            for (i in 0 until count.toInt()) dataAt += u32(segment, field + i * stride + sizeAt)
        }
        return dataAt
    }

    /** One box: where it starts, where its data starts, where it ends, and its type. */
    public class Box(public val type: String, public val start: Int, public val dataStart: Int, public val end: Int)

    /** The most boxes on one level, far more than a segment has. */
    private const val MAX_BOXES = 1 shl 16

    /** The boxes laid end to end from [from] to [to] of [bytes]. A box that runs past [to] ends the list. */
    public fun boxes(bytes: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var at = from
        while (at + 8 <= to) {
            var size = u32(bytes, at)
            val type = type(bytes, at + 4)
            var header = 8
            if (size == 1L) {
                if (at + 16 > to) break
                size = u64(bytes, at + 8)
                header = 16
            } else if (size == 0L) {
                size = (to - at).toLong()
            }
            if (size < header || at + size > to) break
            if (out.size == MAX_BOXES) throw Fmp4UnsupportedException("more than $MAX_BOXES boxes stand in a row")
            out += Box(type, at, at + header, (at + size).toInt())
            at += size.toInt()
        }
        return out
    }

    private fun children(bytes: ByteArray, parent: Box, type: String): List<Box> =
        boxes(bytes, parent.dataStart, parent.end).filter { it.type == type }

    internal fun type(bytes: ByteArray, at: Int): String =
        if (at + 4 > bytes.size) "" else CharArray(4) { (bytes[at + it].toInt() and 0xFF).toChar() }.concatToString()

    /**
     * Refuses a malformed box with [Fmp4UnsupportedException], the reader's own refusal, which the
     * DASH readers turn into theirs, rather than an index error that escaped them (#754).
     */
    internal inline fun refuseUnless(condition: Boolean, message: () -> String) {
        if (!condition) throw Fmp4UnsupportedException(message())
    }

    /** The byte at [at] of [bytes], refused as a box that ends inside its fields when past the end (#754). */
    internal fun u8(bytes: ByteArray, at: Int): Int {
        refuseUnless(at >= 0 && at < bytes.size) { "a box ends inside its fields" }
        return bytes[at].toInt() and 0xFF
    }

    internal fun u16(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl 8) or u8(bytes, at + 1)

    internal fun u24(bytes: ByteArray, at: Int): Int =
        (u8(bytes, at) shl 16) or (u8(bytes, at + 1) shl 8) or u8(bytes, at + 2)

    public fun u32(bytes: ByteArray, at: Int): Long {
        refuseUnless(at >= 0 && at + 4 <= bytes.size) { "a box ends inside its fields" }
        return ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)
    }

    private fun s32(bytes: ByteArray, at: Int): Long = u32(bytes, at).toInt().toLong()

    public fun u64(bytes: ByteArray, at: Int): Long = (u32(bytes, at) shl 32) or u32(bytes, at + 4)
}
