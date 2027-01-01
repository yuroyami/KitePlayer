package io.github.yuroyami.kiteplayer.network.smooth

import io.github.yuroyami.kiteplayer.network.dash.DashDetection
import io.github.yuroyami.kiteplayer.network.dash.DashUnsupportedException
import io.github.yuroyami.kiteplayer.network.xml.XmlElement
import io.github.yuroyami.kiteplayer.network.xml.XmlLimits
import io.github.yuroyami.kiteplayer.network.xml.XmlMini

/**
 * A Smooth Streaming client manifest (MS-SSTR, section 2.2.2), as far as the reader plays it. All
 * times are in ticks of each stream's [SmoothStream.timescale].
 */
internal class SmoothManifest(
    val isLive: Boolean,
    /** How far back a live presentation keeps its fragments, or null when it keeps all of them. */
    val dvrWindowTicks: Long?,
    /** The `SystemID` of each `ProtectionHeader`, in lower case without braces. */
    val protectionSystems: List<String>,
    val streams: List<SmoothStream>,
)

/** One `StreamIndex`: a stream of one type, its quality levels and its fragments. */
internal class SmoothStream(
    /** `video`, `audio` or `text`, in lower case. */
    val type: String,
    val name: String?,
    val language: String?,
    val timescale: Long,
    /** The address of a fragment, with `{bitrate}` and `{start time}` still to fill in. */
    val url: String,
    val levels: List<SmoothLevel>,
    val chunks: List<SmoothChunk>,
)

/** One `QualityLevel` of a stream. */
internal class SmoothLevel(
    val bitrate: Long,
    val fourCC: String?,
    val width: Int?,
    val height: Int?,
    /** The codec's configuration: H.264 parameter sets with start codes, or an AAC `AudioSpecificConfig`. */
    val codecPrivateData: ByteArray,
    val samplingRate: Int?,
    val channels: Int?,
    val audioTag: Int?,
    /** How many bytes give the length of each H.264 NAL unit in a sample. */
    val nalLengthSize: Int,
    /** The `CustomAttributes` of the level, which `{CustomAttributes}` in a fragment's address names. */
    val customAttributes: List<Pair<String, String>>,
)

/** One fragment of a stream: where it starts and how long it lasts. */
internal class SmoothChunk(val start: Long, val duration: Long)

/** Reads a Smooth Streaming client manifest. */
internal object SmoothManifestParser {

    /** The tick rate MS-SSTR gives a manifest that states none: 100 ns. */
    const val DEFAULT_TIMESCALE: Long = 10_000_000

    /**
     * The most fragments the streams of one manifest may list together, counted after each `r`
     * repeats its fragment. A day of two second fragments is 43,200 for each stream, and a repeat count would otherwise let a few bytes ask
     * for billions.
     */
    const val MAX_CHUNKS: Long = 1L shl 18

    /** The root element of a Smooth Streaming client manifest. */
    const val ROOT: String = "SmoothStreamingMedia"

    /** [xml] read as a client manifest, under [limits]. */
    fun parse(xml: String, limits: XmlLimits = XmlLimits()): SmoothManifest {
        val root = XmlMini.parse(xml, limits)
        if (root.name.substringAfter(':') != ROOT) throw DashUnsupportedException("the document is not a Smooth Streaming manifest")
        val timescale = positive(root.attr("TimeScale")) ?: DEFAULT_TIMESCALE
        val duration = root.attr("Duration")?.toLongOrNull()?.takeIf { it > 0 }
        var fragments = 0L
        val streams = root.children("StreamIndex").map { element ->
            stream(element, timescale, duration, MAX_CHUNKS - fragments).also { fragments += it.chunks.size }
        }
        return SmoothManifest(
            isLive = root.attr("IsLive").equals("true", ignoreCase = true),
            dvrWindowTicks = positive(root.attr("DVRWindowLength")),
            protectionSystems = root.children("Protection").flatMap { it.children("ProtectionHeader") }
                .mapNotNull { it.attr("SystemID")?.trim()?.removePrefix("{")?.removeSuffix("}")?.lowercase() },
            streams = streams,
        )
    }

    private fun stream(element: XmlElement, parentTimescale: Long, manifestDuration: Long?, most: Long): SmoothStream {
        val timescale = positive(element.attr("TimeScale")) ?: parentTimescale
        val width = int(element.attr("MaxWidth")) ?: int(element.attr("DisplayWidth"))
        val height = int(element.attr("MaxHeight")) ?: int(element.attr("DisplayHeight"))
        val levels = element.children("QualityLevel").mapNotNull { level ->
            val bitrate = level.attr("Bitrate")?.toLongOrNull() ?: return@mapNotNull null
            SmoothLevel(
                bitrate = bitrate,
                fourCC = level.attr("FourCC")?.trim()?.takeIf { it.isNotEmpty() } ?: element.attr("FourCC")?.trim(),
                width = int(level.attr("MaxWidth")) ?: int(level.attr("Width")) ?: width,
                height = int(level.attr("MaxHeight")) ?: int(level.attr("Height")) ?: height,
                codecPrivateData = hex(level.attr("CodecPrivateData").orEmpty()),
                samplingRate = int(level.attr("SamplingRate")),
                channels = int(level.attr("Channels")),
                audioTag = int(level.attr("AudioTag")),
                nalLengthSize = int(level.attr("NALUnitLengthField"))?.takeIf { it in setOf(1, 2, 4) } ?: 4,
                customAttributes = level.children("CustomAttributes").flatMap { it.children("Attribute") }
                    .mapNotNull { attribute -> attribute.attr("Name")?.let { it to attribute.attr("Value").orEmpty() } },
            )
        }
        return SmoothStream(
            type = element.attr("Type").orEmpty().lowercase(),
            name = element.attr("Name"),
            language = element.attr("Language")?.takeIf { it.isNotBlank() },
            timescale = timescale,
            url = element.attr("Url").orEmpty(),
            levels = levels,
            // The manifest's duration counts in its own timescale, and the stream's last fragment in the stream's.
            chunks = chunks(element.children("c"), manifestDuration?.let { it * timescale / parentTimescale }, most),
        )
    }

    /**
     * The fragments that the `c` elements [list] name. A fragment with no `t` starts where the one
     * before it ends, and the first one at zero. One with no `d` lasts until the next one starts,
     * and the last one until [streamEnd], or as long as the one before it. An `r` of n stands for n
     * fragments of the same length in a row. [most] is how many the stream may have.
     */
    private fun chunks(list: List<XmlElement>, streamEnd: Long?, most: Long): List<SmoothChunk> {
        val starts = ArrayList<Long>()
        val durations = ArrayList<Long?>()
        for (c in list) {
            val stated = c.attr("t")?.toLongOrNull()
            val previous = starts.lastIndex
            if (previous >= 0 && durations[previous] == null && stated != null) durations[previous] = stated - starts[previous]
            val start = stated ?: when {
                previous < 0 -> 0L
                else -> durations[previous]?.let { starts[previous] + it }
                    ?: throw DashUnsupportedException("a fragment states neither its start nor the length of the one before it")
            }
            val duration = c.attr("d")?.toLongOrNull()?.takeIf { it > 0 }
            val repeat = (c.attr("r")?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
            if (repeat > most - starts.size) throw DashUnsupportedException("the streams list more than $MAX_CHUNKS fragments")
            if (repeat > 1 && duration == null) throw DashUnsupportedException("a repeated fragment states no length")
            for (i in 0 until repeat) {
                starts += start + i * (duration ?: 0L)
                durations += duration
            }
        }
        return starts.indices.map { i ->
            val duration = durations[i]
                ?: streamEnd?.let { it - starts[i] }?.takeIf { it > 0 }
                ?: durations.getOrNull(i - 1)
                ?: throw DashUnsupportedException("the last fragment of a stream states no length")
            SmoothChunk(starts[i], duration)
        }
    }

    private fun positive(text: String?): Long? = text?.trim()?.toLongOrNull()?.takeIf { it > 0 }

    private fun int(text: String?): Int? = text?.trim()?.toIntOrNull()?.takeIf { it > 0 }

    /** The bytes that the hexadecimal [text] spells, refused when it is not hexadecimal. */
    private fun hex(text: String): ByteArray {
        val digits = text.trim()
        if (digits.length % 2 != 0) throw DashUnsupportedException("a CodecPrivateData has an odd number of digits")
        return ByteArray(digits.length / 2) { i ->
            val high = digits[2 * i].digitToIntOrNull(16)
            val low = digits[2 * i + 1].digitToIntOrNull(16)
            if (high == null || low == null) throw DashUnsupportedException("a CodecPrivateData is not hexadecimal")
            ((high shl 4) or low).toByte()
        }
    }
}

/**
 * How the automatic transport tells a Smooth Streaming manifest from media: by its content type, by
 * a path that ends in `.ism/Manifest` or `.isml/Manifest`, or by the root element of the document.
 */
internal object SmoothDetection {

    /** The media type that IIS Media Services sends with a client manifest. */
    const val MEDIA_TYPE: String = "application/vnd.ms-sstr+xml"

    private val PATH = Regex(""".*\.isml?/manifest(\(.*\))?""")

    /**
     * True when the response says that it is a client manifest: [contentType] is [MEDIA_TYPE], or the
     * path of [address] ends as a manifest's does and the type does not call the bytes media.
     */
    fun declared(contentType: String?, address: String?): Boolean {
        if (contentType?.substringBefore(';')?.trim()?.lowercase() == MEDIA_TYPE) return true
        val path = address?.substringBefore('#')?.substringBefore('?')?.lowercase() ?: return false
        return PATH.matches(path) && DashDetection.worthSniffing(contentType)
    }
}
