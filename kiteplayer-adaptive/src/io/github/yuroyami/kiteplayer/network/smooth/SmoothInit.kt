package io.github.yuroyami.kiteplayer.network.smooth

/**
 * A quality level as FFmpeg's MP4 reader is to read it: the HLS `CODECS` value of its codec and an
 * initialization segment written from its `CodecPrivateData`, because Smooth Streaming fragments
 * carry no `moov` (#700).
 */
internal class SmoothCodec(val codecs: String, val init: ByteArray, val channels: Int?)

/** Writes the initialization of a quality level: one track, numbered [TRACK_ID], in the stream's timescale. */
internal object SmoothInit {

    /** The track id of every initialization written here. */
    const val TRACK_ID: Long = 1

    private val AVC = setOf("h264", "x264", "avc1", "davc")
    private val AAC = setOf("aacl", "aach", "aacp", "mp4a")

    /** [level] of [stream] described, or null when it is in a codec the reader cannot describe: only H.264 and AAC are. */
    fun describe(stream: SmoothStream, level: SmoothLevel): SmoothCodec? {
        val fourCC = level.fourCC?.lowercase()
        return when {
            stream.type == "video" && fourCC in AVC -> avc(stream, level)
            stream.type == "audio" && (fourCC in AAC || (fourCC.isNullOrEmpty() && level.audioTag == AAC_AUDIO_TAG)) -> aac(stream, level)
            else -> null
        }
    }

    private fun avc(stream: SmoothStream, level: SmoothLevel): SmoothCodec? {
        val units = nalUnits(level.codecPrivateData)
        val sps = units.filter { it.isNotEmpty() && it[0].toInt() and 0x1F == 7 }
        val pps = units.filter { it.isNotEmpty() && it[0].toInt() and 0x1F == 8 }
        if (sps.isEmpty() || pps.isEmpty() || sps[0].size < 4) return null
        // The box has five bits for the count of the first and eight for that of the second.
        if (sps.size > 31 || pps.size > 255) return null
        val width = level.width ?: return null
        val height = level.height ?: return null
        val avcC = box(
            "avcC",
            byteArrayOf(1, sps[0][1], sps[0][2], sps[0][3], (0xFC or (level.nalLengthSize - 1)).toByte(), (0xE0 or sps.size).toByte()) +
                sps.fold(ByteArray(0)) { all, unit -> all + u16(unit.size) + unit } +
                byteArrayOf(pps.size.toByte()) + pps.fold(ByteArray(0)) { all, unit -> all + u16(unit.size) + unit },
        )
        // A visual sample entry: its reserved bytes and reference index, then 70 bytes of fields.
        val entry = box(
            "avc1",
            ByteArray(6) + u16(1) + ByteArray(16) + u16(width) + u16(height) + u32(0x0048_0000) + u32(0x0048_0000) +
                ByteArray(4) + u16(1) + ByteArray(32) + u16(0x18) + u16(0xFFFF) + avcC,
        )
        val codecs = "avc1." + (1..3).joinToString("") { (sps[0][it].toInt() and 0xFF).toString(16).padStart(2, '0') }
        return SmoothCodec(codecs, init(stream.timescale, "vide", entry, width, height), null)
    }

    private fun aac(stream: SmoothStream, level: SmoothLevel): SmoothCodec? {
        val rate = level.samplingRate ?: return null
        val channels = level.channels ?: return null
        // A level may leave out its configuration, which AAC-LC then states from the rate and the channels.
        val config = level.codecPrivateData.takeIf { it.size >= 2 } ?: run {
            val index = SAMPLE_RATES.indexOf(rate).takeIf { it >= 0 } ?: return null
            val bits = (2 shl 11) or (index shl 7) or (channels shl 3)
            byteArrayOf((bits shr 8).toByte(), bits.toByte())
        }
        val objectType = (config[0].toInt() and 0xFF) shr 3
        val decoderSpecific = descriptor(0x05, config)
        val decoderConfig = descriptor(0x04, byteArrayOf(0x40, 0x15, 0, 0, 0) + u32(level.bitrate) + u32(level.bitrate) + decoderSpecific)
        val esds = fullBox("esds", descriptor(0x03, u16(TRACK_ID.toInt()) + byteArrayOf(0) + decoderConfig + descriptor(0x06, byteArrayOf(2))))
        // A sound sample entry of version 0: reserved bytes, reference index, 20 bytes of fields.
        val entry = box(
            "mp4a",
            ByteArray(6) + u16(1) + ByteArray(8) + u16(channels) + u16(16) + ByteArray(4) + u32((rate.toLong() and 0xFFFF) shl 16) + esds,
        )
        return SmoothCodec("mp4a.40.$objectType", init(stream.timescale, "soun", entry, 0, 0), channels)
    }

    /** An `ftyp` and a `moov` of one fragmented track whose sample entry is [entry]. */
    private fun init(timescale: Long, handler: String, entry: ByteArray, width: Int, height: Int): ByteArray {
        val matrix = u32(0x0001_0000) + u32(0) + u32(0) + u32(0) + u32(0x0001_0000) + u32(0) + u32(0) + u32(0) + u32(0x4000_0000)
        val mvhd = fullBox("mvhd", u32(0) + u32(0) + u32(timescale) + u32(0) + u32(0x0001_0000) + u16(0x0100) + ByteArray(10) + matrix + ByteArray(24) + u32(TRACK_ID + 1))
        val tkhd = fullBox(
            "tkhd",
            u32(0) + u32(0) + u32(TRACK_ID) + u32(0) + u32(0) + ByteArray(8) + u16(0) + u16(0) +
                u16(if (handler == "soun") 0x0100 else 0) + u16(0) + matrix + u32(width.toLong() shl 16) + u32(height.toLong() shl 16),
            flags = 0x000007,
        )
        // The language "und", packed as ISO 639-2/T in three five-bit letters.
        val mdhd = fullBox("mdhd", u32(0) + u32(0) + u32(timescale) + u32(0) + u16(0x55C4) + u16(0))
        val hdlr = fullBox("hdlr", u32(0) + handler.encodeToByteArray() + ByteArray(12) + "KitePlayer".encodeToByteArray() + ByteArray(1))
        val header = if (handler == "vide") fullBox("vmhd", ByteArray(8), flags = 1) else fullBox("smhd", ByteArray(4))
        val dinf = box("dinf", fullBox("dref", u32(1) + fullBox("url ", ByteArray(0), flags = 1)))
        val stbl = box(
            "stbl",
            fullBox("stsd", u32(1) + entry) + fullBox("stts", u32(0)) + fullBox("stsc", u32(0)) +
                fullBox("stsz", u32(0) + u32(0)) + fullBox("stco", u32(0)),
        )
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr + box("minf", header + dinf + stbl)))
        val mvex = box("mvex", fullBox("trex", u32(TRACK_ID) + u32(1) + u32(0) + u32(0) + u32(0)))
        return box("ftyp", "iso6".encodeToByteArray() + u32(1) + "iso6".encodeToByteArray() + "isom".encodeToByteArray()) +
            box("moov", mvhd + trak + mvex)
    }

    /** The NAL units of [bytes], which separates them with start codes of three or four bytes. */
    private fun nalUnits(bytes: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= bytes.size) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexed { index, start ->
            var end = if (index + 1 < starts.size) starts[index + 1] - 3 else bytes.size
            // A four byte start code leaves a zero before the next three byte one.
            while (end > start && bytes[end - 1].toInt() == 0) end--
            bytes.copyOfRange(start, end)
        }
    }

    /** An MPEG-4 descriptor (ISO/IEC 14496-1, 8.3.3): its tag, its length in one or four bytes, its data. */
    private fun descriptor(tag: Int, data: ByteArray): ByteArray {
        val size = data.size
        val length = if (size < 0x80) {
            byteArrayOf(size.toByte())
        } else {
            byteArrayOf((0x80 or (size shr 21 and 0x7F)).toByte(), (0x80 or (size shr 14 and 0x7F)).toByte(), (0x80 or (size shr 7 and 0x7F)).toByte(), (size and 0x7F).toByte())
        }
        return byteArrayOf(tag.toByte()) + length + data
    }

    private fun box(type: String, data: ByteArray): ByteArray = u32(8L + data.size) + type.encodeToByteArray() + data

    private fun fullBox(type: String, data: ByteArray, version: Int = 0, flags: Int = 0): ByteArray =
        box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()) + data)

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun u32(value: Long): ByteArray = ByteArray(4) { ((value shr (24 - 8 * it)) and 0xFF).toByte() }

    /** The `AudioTag` that names AAC (MS-SSTR, 2.2.2.5). */
    private const val AAC_AUDIO_TAG = 255

    /** The sampling frequencies an AAC `AudioSpecificConfig` numbers (ISO/IEC 14496-3, 1.6.3.4). */
    private val SAMPLE_RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
}
