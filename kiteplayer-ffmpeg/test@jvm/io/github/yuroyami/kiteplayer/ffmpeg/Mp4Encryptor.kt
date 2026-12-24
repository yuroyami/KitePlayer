package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One content key and its id, each as 32 hexadecimal digits. */
internal class ContentKey(val id: String, val key: String)

/** The schemes of Common Encryption: AES in counter mode or chained, on whole samples or in a pattern of blocks. */
internal enum class CencScheme(val counter: Boolean, val pattern: Boolean) {
    cenc(counter = true, pattern = false),
    cens(counter = true, pattern = true),
    cbc1(counter = false, pattern = false),
    cbcs(counter = false, pattern = true),
}

/**
 * Writes a clear MP4 again as one protected with Common Encryption (ISO/IEC 23001-7), for the tests
 * of schemes that the `ffmpeg` command line cannot write.
 *
 * It takes a plain MP4 whose `moov` follows its `mdat`, as `ffmpeg` writes one, with one H.264
 * track, one sound track or both. Every sample of a track uses one constant IV. The picture keeps
 * the head of each slice clear, and with [CencScheme.pattern] one block in ten is encrypted. The
 * sound is encrypted whole.
 *
 * It takes the initialization segment of a fragmented stream too, and [encryptFragments] its segments.
 */
internal class Mp4Encryptor(
    private val scheme: CencScheme,
    /** The key of each track by its handler type, `vide` or `soun`. A track with none stays clear. */
    private val keys: Map<String, ContentKey>,
) {
    fun encrypt(clear: ByteArray): ByteArray {
        val out = clear.copyOf()
        val moov = boxes(clear, 0, clear.size).single { it.type == "moov" }
        require(boxes(clear, 0, clear.size).none { it.type == "mdat" && it.start > moov.start }) { "the moov must follow the mdat" }
        val body = boxes(clear, moov.data, moov.end).map { child ->
            if (child.type == "trak") protectTrack(clear, child, out) else clear.copyOfRange(child.start, child.end)
        }
        return out.copyOf(moov.start) + Mp4Bytes.box("moov", body.joined()) + out.copyOfRange(moov.end, out.size)
    }

    /**
     * The media segment [segment] of the clear initialization [init] with its samples encrypted, and
     * a `senc` in each fragment of the picture. Each `traf` counts its data offsets from its `moof`,
     * as `ffmpeg` writes a segment.
     */
    fun encryptFragments(segment: ByteArray, init: ByteArray): ByteArray {
        val handlers = Fmp4.tracks(init).associate { it.id.toInt() to it.handler }
        val out = segment.copyOf()
        return boxes(segment, 0, segment.size).map { box ->
            if (box.type == "moof") protectFragment(segment, box, handlers, out) else out.copyOfRange(box.start, box.end)
        }.joined()
    }

    /** Encrypts the samples of [moof] in [out] and returns the `moof` with its tables, whose growth moves its data. */
    private fun protectFragment(segment: ByteArray, moof: Box, handlers: Map<Int, String?>, out: ByteArray): ByteArray {
        val bytes = ByteBuffer.wrap(segment)
        val tables = boxes(segment, moof.data, moof.end).filter { it.type == "traf" }.associate { traf ->
            val tfhd = child(segment, traf, "tfhd").data
            check(bytes.getInt(tfhd) and 0x020001 == 0x020000) { "the data offsets do not count from the moof" }
            val handler = handlers[bytes.getInt(tfhd + 4)]
            val key = keys[handler]
            val split = if (key == null) emptyList() else runs(segment, moof, traf).map { (at, size) -> encryptSample(out, at, size, handler == "vide", key) }
            traf.start to if (key != null && handler == "vide") sampleEncryption(split) else ByteArray(0)
        }
        val growth = tables.values.sumOf { it.size }
        val body = boxes(segment, moof.data, moof.end).map { child ->
            if (child.type != "traf") return@map segment.copyOfRange(child.start, child.end)
            val moved = boxes(segment, child.data, child.end).map { box ->
                segment.copyOfRange(box.start, box.end).also { copy ->
                    if (box.type == "trun") ByteBuffer.wrap(copy).putInt(16, bytes.getInt(box.data + 8) + growth)
                }
            }
            Mp4Bytes.box("traf", moved.joined() + tables.getValue(child.start))
        }
        return Mp4Bytes.box("moof", body.joined())
    }

    /** The place and the size of each sample of [traf], whose every `trun` states its data offset. */
    private fun runs(segment: ByteArray, moof: Box, traf: Box): List<Pair<Int, Int>> {
        val bytes = ByteBuffer.wrap(segment)
        val tfhd = child(segment, traf, "tfhd").data
        val stated = bytes.getInt(tfhd)
        val defaultSize = if (stated and 0x10 != 0) bytes.getInt(tfhd + 8 + 4 * (stated and 0xA).countOneBits()) else 0
        return boxes(segment, traf.data, traf.end).filter { it.type == "trun" }.flatMap { trun ->
            val flags = bytes.getInt(trun.data)
            check(flags and 1 != 0) { "a run states no data offset" }
            var at = moof.start + bytes.getInt(trun.data + 8)
            val fields = trun.data + 12 + if (flags and 4 != 0) 4 else 0
            val stride = 4 * (flags and 0xF00).countOneBits()
            List(bytes.getInt(trun.data + 4)) { i ->
                val size = if (flags and 0x200 != 0) bytes.getInt(fields + i * stride + 4 * (flags and 0x100).countOneBits()) else defaultSize
                (at to size).also { at += size }
            }
        }
    }

    /** The `trak` box [trak] of [clear] with its protection written in, its samples encrypted in [out]. */
    private fun protectTrack(clear: ByteArray, trak: Box, out: ByteArray): ByteArray {
        val mdia = child(clear, trak, "mdia")
        val handler = child(clear, mdia, "hdlr").let { clear.decodeToString(it.data + 8, it.data + 12) }
        val key = keys[handler] ?: return clear.copyOfRange(trak.start, trak.end)
        val stbl = child(clear, child(clear, mdia, "minf"), "stbl")
        val picture = handler == "vide"
        val split = samples(clear, stbl).map { (at, size) -> encryptSample(out, at, size, picture, key) }
        val table = boxes(clear, stbl.data, stbl.end).map { box ->
            if (box.type == "stsd") protectedDescription(clear, box, picture, key) else clear.copyOfRange(box.start, box.end)
        }
        // Only the picture has clear parts to list. With no `senc` a sample is encrypted whole.
        val senc = if (picture && split.isNotEmpty()) listOf(sampleEncryption(split)) else emptyList()
        return rebuilt(clear, trak, listOf("mdia", "minf"), Mp4Bytes.box("stbl", (table + senc).joined()))
    }

    /** [box] of [clear] with the `stbl` under [path] replaced by [stbl]. */
    private fun rebuilt(clear: ByteArray, box: Box, path: List<String>, stbl: ByteArray): ByteArray =
        Mp4Bytes.box(box.type, boxes(clear, box.data, box.end).map { child ->
            when {
                child.type == path.firstOrNull() -> rebuilt(clear, child, path.drop(1), stbl)
                path.isEmpty() && child.type == "stbl" -> stbl
                else -> clear.copyOfRange(child.start, child.end)
            }
        }.joined())

    /** The `stsd` box [stsd] with its one entry renamed `encv` or `enca` and the scheme and the key id in it. */
    private fun protectedDescription(clear: ByteArray, stsd: Box, picture: Boolean, key: ContentKey): ByteArray {
        val entry = boxes(clear, stsd.data + 8, stsd.end).single()
        // One block of ten for the pattern of a picture, and no pattern for sound that is encrypted whole.
        val pattern = if (scheme.pattern && picture) 0x19 else 0
        val tenc = Mp4Bytes.fullBox(
            "tenc", 1, 0,
            byteArrayOf(0, pattern.toByte(), 1, 0) + hex(key.id) + byteArrayOf(IV.size.toByte()) + IV,
        )
        val sinf = Mp4Bytes.box(
            "sinf",
            Mp4Bytes.box("frma", entry.type.encodeToByteArray()) +
                Mp4Bytes.fullBox("schm", 0, 0, scheme.name.encodeToByteArray() + Mp4Bytes.u32(0x10000)) +
                Mp4Bytes.box("schi", tenc),
        )
        val protected = Mp4Bytes.box(if (picture) "encv" else "enca", clear.copyOfRange(entry.data, entry.end) + sinf)
        return Mp4Bytes.fullBox("stsd", 0, 0, Mp4Bytes.u32(1) + protected)
    }

    /** The `senc` box, which lists the clear and the protected bytes of each sample. */
    private fun sampleEncryption(samples: List<List<Subsample>>): ByteArray = Mp4Bytes.fullBox(
        "senc", 0, 2,
        Mp4Bytes.u32(samples.size.toLong()) + samples.map { parts ->
            u16(parts.size) + parts.map { u16(it.clear) + Mp4Bytes.u32(it.protected.toLong()) }.joined()
        }.joined(),
    )

    private class Subsample(val clear: Int, val protected: Int)

    /** Encrypts the sample of [size] bytes at [at] in place, and returns its clear and protected parts. */
    private fun encryptSample(out: ByteArray, at: Int, size: Int, picture: Boolean, key: ContentKey): List<Subsample> {
        if (!picture) {
            // The chained schemes leave an incomplete last block clear, and counter mode takes every byte.
            val length = if (scheme.counter) size else size / 16 * 16
            cipher(key).doFinal(out, at, length, out, at)
            return emptyList()
        }
        val parts = ArrayList<Subsample>()
        var clear = 0
        var nal = at
        while (nal < at + size) {
            val length = 4 + ByteBuffer.wrap(out, nal, 4).int
            // The types 1 and 5 are slices. Their first bytes stay clear, for a parser to read.
            val slice = out[nal + 4].toInt() and 0x1F in setOf(1, 5)
            val protected = if (slice) ((length - CLEAR_HEAD) / 16 * 16).coerceAtLeast(0) else 0
            clear += length - protected
            if (protected > 0) {
                parts += Subsample(clear, protected)
                clear = 0
            }
            nal += length
        }
        if (clear > 0) parts += Subsample(clear, 0)
        var running = cipher(key)
        var from = at
        for (part in parts) {
            from += part.clear
            // Only cbcs starts the chain again in each part.
            if (scheme == CencScheme.cbcs) running = cipher(key)
            val step = if (scheme.pattern) 160 else 16
            for (block in 0 until part.protected step step) running.update(out, from + block, 16, out, from + block)
            from += part.protected
        }
        return parts
    }

    private fun cipher(key: ContentKey): Cipher =
        Cipher.getInstance(if (scheme.counter) "AES/CTR/NoPadding" else "AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(hex(key.key), "AES"), IvParameterSpec(IV))
        }

    /** The place and the size of each sample, from the chunk offsets, the chunk table and the size table. */
    private fun samples(clear: ByteArray, stbl: Box): List<Pair<Int, Int>> {
        val bytes = ByteBuffer.wrap(clear)
        val stsz = child(clear, stbl, "stsz").data
        val stsc = child(clear, stbl, "stsc").data
        val stco = child(clear, stbl, "stco").data
        val one = bytes.getInt(stsz + 4)
        val runs = (0 until bytes.getInt(stsc + 4)).map { bytes.getInt(stsc + 8 + it * 12) to bytes.getInt(stsc + 12 + it * 12) }
        val samples = ArrayList<Pair<Int, Int>>()
        for (chunk in 0 until bytes.getInt(stco + 4)) {
            var at = bytes.getInt(stco + 8 + chunk * 4)
            repeat(runs.last { it.first <= chunk + 1 }.second) {
                val size = if (one != 0) one else bytes.getInt(stsz + 12 + samples.size * 4)
                samples += at to size
                at += size
            }
        }
        check(samples.size == bytes.getInt(stsz + 8)) { "the chunks hold ${samples.size} samples and the size table ${bytes.getInt(stsz + 8)}" }
        return samples
    }

    /** One box of a file: where it starts, where its content starts and where it ends. */
    private class Box(val type: String, val start: Int, val data: Int, val end: Int)

    private fun child(bytes: ByteArray, parent: Box, type: String): Box = boxes(bytes, parent.data, parent.end).single { it.type == type }

    private fun boxes(bytes: ByteArray, from: Int, to: Int): List<Box> = buildList {
        var at = from
        while (at < to) {
            val size = ByteBuffer.wrap(bytes, at, 4).int
            require(size >= 8) { "a box of $size bytes, whose size this writer does not read" }
            add(Box(bytes.decodeToString(at + 4, at + 8), at, at + 8, at + size))
            at += size
        }
    }

    private fun List<ByteArray>.joined(): ByteArray = fold(ByteArray(0)) { all, next -> all + next }

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun hex(digits: String): ByteArray = digits.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        /** The bytes of a slice that stay clear: its length, its header and some of its data. */
        const val CLEAR_HEAD = 48

        val IV = ByteArray(16) { (it * 7 + 1).toByte() }
    }
}
