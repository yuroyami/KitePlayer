package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import kotlinx.atomicfu.atomic
import kotlin.math.pow

/**
 * The software half of the HDR-to-SDR law: the same arithmetic as the Metal
 * shader's kp_tone_map, LUT-accelerated for the CPU tier. PQ or HLG electricals are linearized
 * per channel, BT.2020 primaries fold to BT.709, luminance rolls off through the BT.2390 EETF
 * anchored at 203 nits (BT.2408 reference white), and the result encodes as gamma 2.2.
 *
 * The source peak is the content's own, from its static HDR metadata, and 1000 nits when it
 * declares none; HLG keeps its nominal 1000 nits.
 */
internal class HdrToneMap private constructor(
    private val transfer: ColorTransfer,
    private val gamut2020: Boolean,
    private val srcPeak: Double,
) : DisplayLaw {
    private val isHlg = transfer == ColorTransfer.Hlg

    /** Electrical code, [DisplayLaw.STEPS] of them, to linear light in nits (PQ) or scene light 0..1 (HLG, pre-OOTF). */
    private val eotf = lightOfCodes(if (isHlg) ::hlgDecode else { e -> pqDecode(e) * 10000.0 })

    /** Scene luminance to the HLG OOTF's Ys^0.2 factor and its 1000 nits. */
    private val hlgOotf = if (isHlg) FloatTable(-24, 0) { 1000.0 * it.pow(0.2) } else null

    /**
     * Display luminance in nits to the factor that takes it to SDR light: what the EETF makes of it,
     * over itself, over reference white. Above the peak the EETF is flat, so the factor shrinks with
     * the real luminance. PQ ends at 10000 nits.
     */
    private val ratio = (if (isHlg) 1000.0 else srcPeak).let { peak ->
        FloatTable(-14, 14) { nits -> eetfNits(minOf(nits, peak), peak) / nits / 203.0 }
    }

    override fun mapRow(row: LawRow, into: IntArray, count: Int) {
        row.decode(eotf, count)
        // BT.2100 OOTF at Lw = 1000: display = 1000 * Ys^0.2 * scene.
        if (hlgOotf != null) row.scaleByLuma(0.2627f, 0.6780f, 0.0593f, hlgOotf, count)
        if (gamut2020) {
            row.toBt709(count)
            row.cutBelowZero(count)
        }
        row.scaleByLuma(0.2126f, 0.7152f, 0.0722f, ratio, count)
        row.encode(gamma22, into, count)
    }

    internal companion object {
        internal const val SRC_PEAK = 1000.0

        private val gamma22 = LightBytes { it.pow(2.2) }

        private fun hlgDecode(e: Double): Double =
            if (e <= 0.5) e * e / 3.0 else (kotlin.math.exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0

        private const val PQ_M1 = 0.1593017578125
        private const val PQ_M2 = 78.84375
        private const val PQ_C1 = 0.8359375
        private const val PQ_C2 = 18.8515625
        private const val PQ_C3 = 18.6875

        internal fun pqEncode(y: Double): Double {
            val p = y.coerceAtLeast(0.0).pow(PQ_M1)
            return ((PQ_C1 + PQ_C2 * p) / (1.0 + PQ_C3 * p)).pow(PQ_M2)
        }

        internal fun pqDecode(e: Double): Double {
            val p = e.coerceAtLeast(0.0).pow(1.0 / PQ_M2)
            return ((p - PQ_C1).coerceAtLeast(0.0) / (PQ_C2 - PQ_C3 * p)).pow(1.0 / PQ_M1)
        }

        /** BT.2390 EETF from [0, srcPeak] into [0, 203] nits, in normalized PQ space. */
        internal fun eetfNits(nits: Double, srcPeak: Double = SRC_PEAK): Double {
            val srcPq = pqEncode(srcPeak / 10000.0)
            val dstPq = pqEncode(203.0 / 10000.0)
            val e1 = (pqEncode(nits / 10000.0) / srcPq).coerceIn(0.0, 1.0)
            val maxLum = dstPq / srcPq
            val ks = 1.5 * maxLum - 0.5
            val e2 = if (e1 <= ks) e1 else {
                val t = (e1 - ks) / (1.0 - ks)
                val t2 = t * t
                val t3 = t2 * t
                (2 * t3 - 3 * t2 + 1) * ks + (t3 - 2 * t2 + t) * (1 - ks) + (-2 * t3 + 3 * t2) * maxLum
            }
            return pqDecode(e2 * srcPq) * 10000.0
        }

        /** The tables last built, reused while the colour and the peak stay the same, as they do for a whole stream. */
        private val last = atomic<HdrToneMap?>(null)

        /**
         * Null when the frame is SDR, which is what keeps the SDR path bit-exact. [peakNits] is the
         * content's peak from its HDR metadata, and null means the 1000 nits a PQ master is assumed
         * to have.
         */
        internal fun forColorSpaceOrNull(colorSpace: ColorSpaceInfo, peakNits: Float? = null): HdrToneMap? {
            if (!colorSpace.isHdr) return null
            val gamut2020 = colorSpace.primaries == ColorPrimaries.Bt2020
            val srcPeak = peakNits?.toDouble() ?: SRC_PEAK
            last.value?.takeIf { it.transfer == colorSpace.transfer && it.gamut2020 == gamut2020 && it.srcPeak == srcPeak }
                ?.let { return it }
            return HdrToneMap(colorSpace.transfer, gamut2020, srcPeak).also { last.value = it }
        }
    }
}

/**
 * Whether the software converter will roll this colour off to SDR.
 *
 * The SAME decision `toRgba` makes, exposed so a renderer can PUBLISH what happened rather than
 * guess it from the stream's metadata. A renderer that hands HDR to a display able to show it
 * must stay quiet, and only the converter knows which of the two occurred.
 */
internal fun toneMapsHdrColor(colorSpace: ColorSpaceInfo): Boolean =
    colorSpace.isHdr
