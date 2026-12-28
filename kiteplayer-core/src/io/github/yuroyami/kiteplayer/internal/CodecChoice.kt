@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.StreamVariant
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlin.coroutines.cancellation.CancellationException
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.math.roundToInt
import kotlin.native.HiddenFromObjC

/**
 * Chooses the picture codec among the variants of a stream (#1695): the biggest picture that the device decodes in hardware,
 * in the first codec of the order that it has a chip for. It asks the device once for each codec and keeps the answers.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class CodecChoice(
    /** The names of the codecs, the best one first, or null for the newest first. An empty one chooses no codec. */
    order: List<String>?,
    /** Whether the device decodes a codec, as a playlist writes it, at a width and a height in hardware, or null when it cannot tell. */
    private val decodes: suspend (codec: String, width: Int?, height: Int?) -> Boolean?,
) {
    private val order: List<String> = order?.map { checkNotNull(videoCodecFamily(it)) { "unknown codec $it" } } ?: NEWEST_FIRST

    /** False when the order is empty, and then the bitrate alone decides. */
    internal val chooses: Boolean get() = order.isNotEmpty()

    /** For each kind of codec, how many pixels are known to be in hardware, how few are not, and which sizes nobody could tell. */
    private class Known(val upTo: Long = -1, val notFrom: Long = Long.MAX_VALUE, val untold: Set<Long> = emptySet()) {
        fun answer(pixels: Long): Boolean? = if (pixels <= upTo) true else if (pixels >= notFrom) false else null
        fun has(pixels: Long): Boolean = answer(pixels) != null || pixels in untold
    }

    private val known = atomic(emptyMap<String, Known>())

    /**
     * The index of the variant to play: [usual], which is the choice by the bitrate, or a better one of those that [allowed] takes.
     */
    public suspend fun choose(variants: List<StreamVariant>, usual: Int, allowed: (StreamVariant) -> Boolean): Int {
        val first = variants.firstOrNull { it.index == usual } ?: return usual
        if (!chooses || familyOf(first) == null) return usual
        val alike = variants.filter {
            it === first || familyOf(it) != null && it.isStereo3d == first.isStereo3d && it.degrees == first.degrees && allowed(it)
        }
        if (alike.size < 2) return usual
        ask(alike)
        val own = inHardware(first)
        val chip = alike.filter { inHardware(it) == true }
        // Another range of brightness is a smaller loss than a picture that stutters and drains the battery.
        val candidates = chip.filter { it.hdr == first.hdr }.ifEmpty { if (own == false) chip else emptyList() }
        if (candidates.isEmpty()) return usual
        if (variants.all { it.score != null }) {
            return if (own != false) usual else candidates.maxWith(compareBy({ it.score }, { it.bitrate })).index
        }
        // Dolby Vision or HDR10+ on top is worth more than a newer codec.
        if (own != false && first.supplementalCodecs != null) return usual
        val biggest = candidates.maxOf(::pixels)
        if (own != false && biggest < pixels(first)) return usual
        return candidates.filter { pixels(it) == biggest }
            .maxWith(compareBy({ rate(it, first) }, { -rank(it) }, { it.bitrate })).index
    }

    /** What the device answered for [variant], or null when it was not asked or cannot tell. */
    internal fun inHardware(variant: StreamVariant): Boolean? = known.value[kindOf(variant) ?: return null]?.answer(pixels(variant))

    /** The biggest picture of a codec goes first, since a yes for it is a yes for the smaller ones too. */
    private suspend fun ask(variants: List<StreamVariant>) {
        for (variant in variants.sortedByDescending(::pixels)) {
            val kind = kindOf(variant) ?: continue
            val pixels = pixels(variant)
            if (known.value[kind]?.has(pixels) == true) continue
            val codec = variant.codecs.orEmpty().split(',').first { videoCodecFamily(it) != null }.trim()
            val answer = try {
                decodes(codec, variant.width, variant.height)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            known.update { all ->
                val before = all[kind] ?: Known()
                all + (kind to when (answer) {
                    true -> Known(maxOf(before.upTo, pixels), before.notFrom, before.untold)
                    false -> Known(before.upTo, minOf(before.notFrom, pixels), before.untold)
                    null -> Known(before.upTo, before.notFrom, before.untold + pixels)
                })
            }
        }
    }

    private fun rank(variant: StreamVariant): Int = order.indexOf(familyOf(variant)).let { if (it < 0) order.size else it }

    private fun rate(variant: StreamVariant, usual: StreamVariant): Int = (variant.frameRate ?: usual.frameRate ?: 0.0).roundToInt()

    internal companion object {
        private val NEWEST_FIRST = listOf("vvc", "av1", "hevc", "vp9", "avc", "vp8")

        fun familyOf(variant: StreamVariant): String? = variant.codecs?.split(',')?.firstNotNullOfOrNull(::videoCodecFamily)

        fun pixels(variant: StreamVariant): Long = (variant.width ?: 0).toLong() * (variant.height ?: 0)

        /** The codec of [variant] with what makes a chip refuse it: the profile, but not the level, which follows the size. */
        private fun kindOf(variant: StreamVariant): String? {
            val codec = variant.codecs?.split(',')?.firstOrNull { videoCodecFamily(it) != null }?.trim() ?: return null
            val parts = codec.split('.')
            return when (val family = videoCodecFamily(codec)) {
                "hevc", "vp9" -> "$family ${parts.getOrNull(1)}"
                "av1" -> "$family ${parts.getOrNull(1)} ${parts.getOrNull(3)}"
                else -> family
            }
        }
    }
}

/**
 * The one name for the family of the picture codec [name], which is a name of RFC 6381 such as `hvc1.1.6.L93.B0`, or a usual
 * one such as `h264`. Null for anything else.
 */
internal fun videoCodecFamily(name: String): String? = when (name.trim().lowercase().substringBefore('.')) {
    "avc", "avc1", "avc3", "dva1", "dvav", "h264" -> "avc"
    "hevc", "hvc1", "hev1", "dvh1", "dvhe", "h265" -> "hevc"
    "vvc", "vvc1", "vvi1", "h266" -> "vvc"
    "av1", "av01", "dav1" -> "av1"
    "vp9", "vp09" -> "vp9"
    "vp8", "vp08" -> "vp8"
    else -> null
}
