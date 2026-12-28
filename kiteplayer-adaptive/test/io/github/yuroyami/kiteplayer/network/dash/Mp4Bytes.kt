package io.github.yuroyami.kiteplayer.network.dash

/** Fragmented MP4 bytes written by hand for the tests: an initialization segment and media segments. */
internal object Mp4Bytes {

    fun box(type: String, payload: ByteArray): ByteArray = u32((8 + payload.size).toLong()) + type.encodeToByteArray() + payload

    fun u32(value: Long): ByteArray = ByteArray(4) { ((value shr (24 - 8 * it)) and 0xFF).toByte() }

    fun u64(value: Long): ByteArray = u32(value ushr 32) + u32(value and 0xFFFF_FFFFL)

    fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()) + payload)

    /**
     * An initialization segment of one track: [trackId], [timescale], the [handler] type, a sample
     * entry of type [sampleEntry], and trex defaults of [defaultDuration] and [defaultSize]. [edits]
     * are the entries of an edit list, each a length in [movieTimescale] and a start in the media,
     * which is -1 for an empty edit. [more] are the sample entries after the first, and
     * [defaultDescription] the one that a fragment uses when it names none, from 1.
     */
    fun init(
        trackId: Long,
        timescale: Long,
        handler: String,
        sampleEntry: String,
        defaultDuration: Long = 0,
        defaultSize: Long = 0,
        entry: ByteArray = box(sampleEntry, ByteArray(8)),
        edits: List<Pair<Long, Long>> = emptyList(),
        movieTimescale: Long = 0,
        more: List<ByteArray> = emptyList(),
        defaultDescription: Long = 1,
    ): ByteArray {
        val tkhd = fullBox("tkhd", 0, 3, u32(0) + u32(0) + u32(trackId) + ByteArray(68))
        val mdhd = fullBox("mdhd", 0, 0, u32(0) + u32(0) + u32(timescale) + u32(0) + ByteArray(4))
        val hdlr = fullBox("hdlr", 0, 0, u32(0) + handler.encodeToByteArray() + ByteArray(12) + byteArrayOf(0))
        val stsd = fullBox("stsd", 0, 0, u32(1L + more.size) + more.fold(entry) { all, next -> all + next })
        val minf = box("minf", box("stbl", stsd))
        val elst = fullBox("elst", 0, 0, u32(edits.size.toLong()) + edits.fold(ByteArray(0)) { all, (length, start) -> all + u32(length) + u32(start) + u32(0x10000) })
        val edts = if (edits.isEmpty()) ByteArray(0) else box("edts", elst)
        val trak = box("trak", tkhd + edts + box("mdia", mdhd + hdlr + minf))
        val trex = fullBox("trex", 0, 0, u32(trackId) + u32(defaultDescription) + u32(defaultDuration) + u32(defaultSize) + u32(0))
        return box("ftyp", "iso6".encodeToByteArray() + u32(0)) + box("moov", fullBox("mvhd", 0, 0, ByteArray(8) + u32(movieTimescale) + ByteArray(84)) + trak + box("mvex", trex))
    }

    /**
     * The clear sample entry [entry] of a picture or of sound as an `encv` or `enca` entry under
     * [scheme], with the key [keyId], samples that carry [ivSize] bytes of IV or share [constantIv],
     * and a pattern of [crypt] encrypted blocks and [skip] clear ones.
     */
    fun protectedEntry(
        entry: ByteArray,
        scheme: String,
        keyId: ByteArray,
        ivSize: Int = 0,
        constantIv: ByteArray = ByteArray(0),
        crypt: Int = 0,
        skip: Int = 0,
        picture: Boolean = true,
        isProtected: Boolean = true,
    ): ByteArray {
        val terms = byteArrayOf(0, (crypt shl 4 or skip).toByte(), if (isProtected) 1 else 0, ivSize.toByte()) + keyId +
            (if (isProtected && ivSize == 0) byteArrayOf(constantIv.size.toByte()) + constantIv else ByteArray(0))
        val sinf = box(
            "sinf",
            box("frma", entry.copyOfRange(4, 8)) + fullBox("schm", 0, 0, scheme.encodeToByteArray() + u32(0x10000)) +
                box("schi", fullBox("tenc", if (crypt or skip != 0) 1 else 0, 0, terms)),
        )
        return box(if (picture) "encv" else "enca", entry.copyOfRange(8, entry.size) + sinf)
    }

    /** One sample: its duration, or null to lean on the defaults, its bytes, and its flags and composition offset when stated. */
    class Sample(val duration: Long?, val data: ByteArray, val flags: Long? = null, val compositionOffset: Long? = null)

    /** An `avc1` sample entry whose `avcC` holds [sps] and [pps], with NAL lengths of [lengthSize] bytes. */
    fun avc1(sps: ByteArray, pps: ByteArray, lengthSize: Int = 4): ByteArray {
        val avcC = byteArrayOf(1, 0x64, 0, 0x1F, (0xFC or (lengthSize - 1)).toByte(), (0xE0 or 1).toByte()) +
            byteArrayOf((sps.size shr 8).toByte(), sps.size.toByte()) + sps +
            byteArrayOf(1, (pps.size shr 8).toByte(), pps.size.toByte()) + pps
        // The 78 bytes of a visual sample entry's own fields, then its boxes.
        return box("avc1", ByteArray(78) + box("avcC", avcC))
    }

    /**
     * An `mp4a` sample entry of [channels] channels at [sampleRate], whose `esds` states the bit
     * rate [bitRate] and hands the decoder [setup].
     */
    fun mp4a(channels: Int = 2, sampleRate: Int = 48_000, bitRate: Long = 96_000, setup: ByteArray = byteArrayOf(0x11, 0x90.toByte())): ByteArray {
        val specific = byteArrayOf(0x05, setup.size.toByte()) + setup
        // The object type of AAC, an audio stream, a buffer size, then the largest and the average bit rate.
        val config = byteArrayOf(0x40, 0x15, 0, 0, 0) + u32(bitRate) + u32(bitRate) + specific
        val stream = byteArrayOf(0, 1, 0) + byteArrayOf(0x04, config.size.toByte()) + config + byteArrayOf(0x06, 1, 2)
        val esds = fullBox("esds", 0, 0, byteArrayOf(0x03, stream.size.toByte()) + stream)
        // Six reserved bytes and a data reference, eight reserved bytes, channels, sample size, four more, the rate.
        val fields = ByteArray(6) + byteArrayOf(0, 1) + ByteArray(8) + byteArrayOf(0, channels.toByte(), 0, 16) + ByteArray(4) + u32(sampleRate.toLong() shl 16)
        return box("mp4a", fields + esds + box("btrt", u32(0) + u32(bitRate) + u32(bitRate)))
    }

    /**
     * A visual sample entry of type [type] whose `hvcC` holds [vps], [sps] and [pps] with 4-byte
     * NAL lengths, as `hvc1` and `hev1` carry it, and Dolby Vision's `dvh1` and `dvhe` beside a `dvcC`.
     */
    fun hevcEntry(type: String, vps: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray {
        fun array(nalType: Int, unit: ByteArray) =
            byteArrayOf(nalType.toByte(), 0, 1, (unit.size shr 8).toByte(), unit.size.toByte()) + unit
        // Twenty-one bytes of profile, level and format fields, the NAL length size in the low bits
        // of the twenty-second, then the count of arrays.
        val hvcC = byteArrayOf(1) + ByteArray(20) + byteArrayOf(0x0F, 3) +
            array(32, vps) + array(33, sps) + array(34, pps)
        val dvcC = if (type.startsWith("dv")) box("dvcC", byteArrayOf(1, 0, 10, 0x35, 0, 0, 0, 0) + ByteArray(16)) else ByteArray(0)
        return box(type, ByteArray(78) + box("hvcC", hvcC) + dvcC)
    }

    /**
     * A media segment of one fragment of [trackId]: a `tfdt` of [decodeTime], and a `trun` with a
     * data offset and, for each sample, its size and its duration when it has one.
     */
    fun segment(trackId: Long, decodeTime: Long, samples: List<Sample>): ByteArray {
        val durations = samples.all { it.duration != null }
        val flags = samples.any { it.flags != null }
        val offsets = samples.any { it.compositionOffset != null }
        // default-base-is-moof, as DASH packagers write it.
        val tfhd = fullBox("tfhd", 0, 0x020000, u32(trackId))
        val tfdt = fullBox("tfdt", 1, 0, u64(decodeTime))
        fun trun(dataOffset: Long): ByteArray {
            var entries = ByteArray(0)
            for (sample in samples) {
                if (durations) entries += u32(sample.duration!!)
                entries += u32(sample.data.size.toLong())
                if (flags) entries += u32(sample.flags ?: 0)
                if (offsets) entries += u32(sample.compositionOffset ?: 0)
            }
            val runFlags = 0x1 or 0x200 or (if (durations) 0x100 else 0) or (if (flags) 0x400 else 0) or (if (offsets) 0x800 else 0)
            return fullBox("trun", if (offsets) 1 else 0, runFlags, u32(samples.size.toLong()) + u32(dataOffset) + entries)
        }
        fun moof(dataOffset: Long) = box("moof", fullBox("mfhd", 0, 0, u32(1)) + box("traf", tfhd + tfdt + trun(dataOffset)))
        // The data starts right after the moof and the mdat's own header.
        val moofSize = moof(0).size
        val mdat = box("mdat", samples.fold(ByteArray(0)) { all, sample -> all + sample.data })
        return box("styp", "msdh".encodeToByteArray() + u32(0)) + moof((moofSize + 8).toLong()) + mdat
    }

    /**
     * A media segment of [trackId] whose `traf` holds one `trun` of [count] samples for each of
     * [runs], with no field per sample: every sample takes the default size, [tfhdSize] when it is
     * given and the track's otherwise. Its data starts at the payload of [mdat], which follows the
     * `moof`, unless [baseOffset] sets a base of its own, from which the data starts at once.
     */
    fun defaultRuns(
        trackId: Long,
        runs: List<Long>,
        mdat: ByteArray = ByteArray(0),
        tfhdSize: Long? = null,
        baseOffset: Long? = null,
    ): ByteArray {
        val tfhdFlags = 0x020000 or (if (tfhdSize != null) 0x10 else 0) or (if (baseOffset != null) 0x1 else 0)
        val tfhd = fullBox(
            "tfhd", 0, tfhdFlags,
            u32(trackId) + (baseOffset?.let { u64(it) } ?: ByteArray(0)) + (tfhdSize?.let { u32(it) } ?: ByteArray(0)),
        )
        fun moof(dataOffset: Long): ByteArray {
            val truns = runs.fold(ByteArray(0)) { all, count -> all + fullBox("trun", 0, 0x1, u32(count) + u32(dataOffset)) }
            return box("moof", fullBox("mfhd", 0, 0, u32(1)) + box("traf", tfhd + truns))
        }
        val dataOffset = if (baseOffset != null) 0L else (moof(0).size + 8).toLong()
        return moof(dataOffset) + box("mdat", mdat)
    }

    /** A WebVTT sample (ISO/IEC 14496-30) of one cue for each of [cues], or an empty one when there are none. */
    fun wvttSample(vararg cues: String): ByteArray =
        if (cues.isEmpty()) box("vtte", ByteArray(0)) else cues.fold(ByteArray(0)) { all, text ->
            all + box("vttc", box("sttg", "line:90%".encodeToByteArray()) + box("payl", text.encodeToByteArray()))
        }

    /** One cue of a WebVTT sample, with its settings and its identifier where it has them. */
    fun wvttCue(text: String, settings: String, id: String?): ByteArray = box(
        "vttc",
        (id?.let { box("iden", it.encodeToByteArray()) } ?: ByteArray(0)) +
            (if (settings.isEmpty()) ByteArray(0) else box("sttg", settings.encodeToByteArray())) + box("payl", text.encodeToByteArray()),
    )

    /** One sample under Common Encryption: its encrypted bytes, its own IV if any, and its clear and protected bytes in turn. */
    class ProtectedSample(val data: ByteArray, val iv: ByteArray, val subsamples: List<Pair<Int, Int>>) {
        /** What a table of samples holds for this one, with the subsamples when [split]. */
        fun entry(split: Boolean): ByteArray = iv + if (!split) ByteArray(0) else
            subsamples.fold(u16(subsamples.size)) { all, (clear, protected) -> all + u16(clear) + u32(protected.toLong()) }
    }

    /** Where a protected fragment lists its samples: in `senc`, in the older PIFF box, or in the `mdat` through `saiz` and `saio`. */
    enum class Table { Senc, Piff, Auxiliary, AuxiliaryOfType, AuxiliaryPerRun, None }

    /**
     * A media segment of one protected fragment of [trackId] that lists the first [listed] of its
     * [samples] in [table], and names the sample description [description] when it is given.
     * [Table.AuxiliaryPerRun] gives each sample a `trun` of its own. [extra] ends the `traf`.
     */
    fun protectedSegment(
        trackId: Long,
        samples: List<ProtectedSample>,
        table: Table = Table.Senc,
        scheme: String = "",
        description: Long? = null,
        extra: ByteArray = ByteArray(0),
        listed: Int = samples.size,
    ): ByteArray {
        val split = samples.any { it.subsamples.isNotEmpty() }
        val entries = samples.take(listed).map { it.entry(split) }
        val auxiliary = table != Table.Senc && table != Table.Piff && table != Table.None
        // The entries that `saio` points at stand in the mdat, before the samples, a gap between each two.
        val listing = if (auxiliary) entries.fold(ByteArray(0)) { all, entry -> all + entry + gap(table) } else ByteArray(0)
        val inline = u32(listed.toLong()) + entries.fold(ByteArray(0)) { all, entry -> all + entry }
        fun traf(dataStart: Long): ByteArray {
            val runs = if (table == Table.AuxiliaryPerRun) samples.map { listOf(it) } else listOf(samples)
            var at = dataStart + listing.size
            var truns = ByteArray(0)
            for (run in runs) {
                val sizes = run.fold(ByteArray(0)) { all, sample -> all + u32(sample.data.size.toLong()) }
                truns += fullBox("trun", 0, 0x201, u32(run.size.toLong()) + u32(at) + sizes)
                at += run.sumOf { it.data.size }
            }
            val type = if (table == Table.AuxiliaryOfType) scheme.encodeToByteArray() + u32(0) else ByteArray(0)
            val typed = if (type.isEmpty()) 0 else 1
            var entryAt = dataStart
            val offsets = entries.map { entry -> u32(entryAt).also { entryAt += entry.size + gap(table).size } }
            val tables = when (table) {
                Table.Senc -> fullBox("senc", 0, if (split) 2 else 0, inline)
                Table.Piff -> box("uuid", PIFF + byteArrayOf(0, 0, 0, if (split) 2 else 0) + inline)
                Table.None -> ByteArray(0)
                else -> {
                    val sizes = byteArrayOf(0) + u32(entries.size.toLong()) + entries.map { it.size.toByte() }.toByteArray()
                    val places = if (table == Table.AuxiliaryPerRun) offsets else offsets.take(1)
                    fullBox("saiz", 0, typed, type + sizes) + fullBox("saio", 0, typed, type + u32(places.size.toLong()) + places.fold(ByteArray(0)) { all, next -> all + next })
                }
            }
            val tfhd = fullBox("tfhd", 0, 0x020000 or (if (description != null) 2 else 0), u32(trackId) + (description?.let { u32(it) } ?: ByteArray(0)))
            return box("traf", tfhd + fullBox("tfdt", 1, 0, u64(0)) + truns + tables + extra)
        }
        fun moof(dataStart: Long) = box("moof", fullBox("mfhd", 0, 0, u32(1)) + traf(dataStart))
        return moof((moof(0).size + 8).toLong()) + box("mdat", samples.fold(listing) { all, sample -> all + sample.data })
    }

    private fun gap(table: Table) = if (table == Table.AuxiliaryPerRun) byteArrayOf(0x55, 0x55, 0x55) else ByteArray(0)

    /** The `sgpd` and `sbgp` boxes that give the runs [members], each a count of samples and an index, the key terms [groups]. */
    fun keyGroups(groups: List<ByteArray>, members: List<Pair<Long, Long>>, oneLength: Boolean = true): ByteArray {
        val length = if (oneLength) groups.first().size.toLong() else 0L
        val described = groups.fold(ByteArray(0)) { all, group -> all + (if (oneLength) ByteArray(0) else u32(group.size.toLong())) + group }
        val seig = "seig".encodeToByteArray()
        return fullBox("sbgp", 0, 0, seig + u32(members.size.toLong()) + members.fold(ByteArray(0)) { all, (samples, group) -> all + u32(samples) + u32(group) }) +
            fullBox("sgpd", 1, 0, seig + u32(length) + u32(groups.size.toLong()) + described)
    }

    private val PIFF = intArrayOf(0xA2, 0x39, 0x4F, 0x52, 0x5A, 0x9B, 0x4F, 0x14, 0xA2, 0x44, 0x6C, 0x42, 0x7C, 0x64, 0x8D, 0xF4).map { it.toByte() }.toByteArray()

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())
}
