package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.StreamVariant
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * What this device could not decode in time, for each codec: the smallest number of pixels in a second that was too much
 * (#1791). Kept as long as the app runs, so a later film does not start with the quality that failed.
 */
internal class DecodeLimits {
    private val failed = atomic(emptyMap<String, Double>())

    /** True until something failed. */
    val isEmpty: Boolean get() = failed.value.isEmpty()

    /** [variant] lost its pictures at [speed]. */
    fun note(variant: StreamVariant, speed: Double) {
        val load = pixelsPerSecond(variant, speed) ?: return
        val codec = pictureCodec(variant)
        failed.update { all -> all + (codec to minOf(all[codec] ?: load, load)) }
    }

    /** True when [variant] at [speed] asks for about as much as what failed before, in the same codec. */
    fun refuses(variant: StreamVariant, speed: Double): Boolean {
        val limit = failed.value[pictureCodec(variant)] ?: return false
        return (pixelsPerSecond(variant, speed) ?: return false) > limit * EASIER
    }

    /**
     * True when [variant] is clearly less work than [failed]: fewer pixels in a second in a codec that is no harder, or as
     * many in an older codec.
     */
    fun isEasier(variant: StreamVariant, failed: StreamVariant): Boolean {
        val before = pixelsPerSecond(failed, 1.0) ?: return false
        val now = pixelsPerSecond(variant, 1.0) ?: return false
        val harder = codecAge(variant) - codecAge(failed)
        return now <= before * if (harder > 0) MUCH_EASIER else if (harder < 0) SAME else EASIER
    }

    private fun pixelsPerSecond(variant: StreamVariant, speed: Double): Double? {
        val pixels = (variant.width ?: return null).toDouble() * (variant.height ?: return null)
        val rate = variant.frameRate?.takeIf { it > 0 } ?: USUAL_RATE
        return (pixels * rate * speed).takeIf { it > 0 }
    }

    /** The family of the picture's codec, with one name for each family, or "" when the stream names none. */
    private fun pictureCodec(variant: StreamVariant): String {
        for (codec in variant.codecs.orEmpty().split(',')) {
            val family = FAMILIES.entries.firstOrNull { (name, _) -> codec.trim().startsWith(name) } ?: continue
            return family.value
        }
        return ""
    }

    private fun codecAge(variant: StreamVariant): Int = when (pictureCodec(variant)) {
        "vvc" -> 3
        "av1" -> 2
        "hevc", "vp9" -> 1
        else -> 0
    }

    companion object {
        /** The one that every player of the app shares. */
        val ofThisRun = DecodeLimits()

        /** A variant with less than this share of the work that failed is worth a try. */
        private const val EASIER = 0.9
        private const val MUCH_EASIER = 0.5
        private const val SAME = 1.05

        /** For a stream that does not state its frame rate. */
        private const val USUAL_RATE = 30.0

        private val FAMILIES = mapOf(
            "avc" to "avc", "dva" to "avc", "hvc" to "hevc", "hev" to "hevc", "dvh" to "hevc", "vp9" to "vp9", "vp09" to "vp9",
            "av01" to "av1", "dav1" to "av1", "vvc" to "vvc", "vvi" to "vvc",
        )
    }
}
