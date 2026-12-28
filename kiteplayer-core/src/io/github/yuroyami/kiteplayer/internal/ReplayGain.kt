package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.ReplayGainMode
import io.github.yuroyami.kiteplayer.spi.StreamReplayGain
import kotlin.math.pow

/**
 * What a container said about its own loudness, in the two vocabularies that exist.
 *
 * Gains are decibels to apply; peaks are the highest sample magnitude in the material, where 1 is
 * full scale. A peak above 1 is legal and common: it means the encoder measured the decoded signal
 * and found intersample peaks that the source's own samples never reached.
 */
internal data class ReplayGainTags(
    val trackGainDb: Float?,
    val albumGainDb: Float?,
    val trackPeak: Float?,
    val albumPeak: Float?,
)

/** How many dB of R128 sit in one unit of its fixed-point encoding. */
private const val R128_UNITS_PER_DB = 256f

/**
 * R128 targets -23 LUFS and ReplayGain targets -18, so an R128 gain lands five decibels quieter
 * than the same file's ReplayGain would. Forgetting this plays every Opus file noticeably quiet.
 */
private const val R128_TO_REPLAYGAIN_DB = 5f

/** The loudness that a ReplayGain brings a song to, in LUFS. */
internal const val REPLAY_GAIN_LUFS = -18f

/** Whether [uri] is a file on this device: a path, or an address of the system's files. */
internal fun isOnTheDevice(uri: String): Boolean {
    val scheme = uri.substringBefore(':', "").lowercase()
    // One letter is a drive of Windows.
    return scheme.length <= 1 || '/' in scheme || scheme == "file" || scheme == "content"
}

/**
 * Reads one gain value.
 *
 * ReplayGain writes a decimal with an optional `dB` suffix, and encoders disagree about the space
 * before it and the case of it. R128 writes a Q7.8 fixed-point INTEGER instead, so a decimal there
 * is not a lenient spelling of the same thing, it is a different tag being misread; it is refused.
 *
 * @return null for anything unparseable. Never zero as a stand-in: zero is a real measurement
 *         meaning the file needs no change, and a caller must be able to tell that from silence.
 */
internal fun parseGainDb(value: String, r128: Boolean): Float? {
    val text = value.trim()
    if (text.isEmpty()) return null
    if (r128) {
        val units = text.toIntOrNull() ?: return null
        return units / R128_UNITS_PER_DB + R128_TO_REPLAYGAIN_DB
    }
    val number = text.removeSuffix("dB").removeSuffix("DB").removeSuffix("db").removeSuffix("Db").trim()
    val parsed = number.toFloatOrNull() ?: return null
    return if (parsed.isFinite()) parsed else null
}

/** Reads one peak. Negative is impossible for a magnitude, so it is refused rather than clamped. */
internal fun parsePeak(value: String): Float? {
    val parsed = value.trim().toFloatOrNull() ?: return null
    return if (parsed.isFinite() && parsed >= 0f) parsed else null
}

/**
 * Finds the four values in a container's and a stream's tags.
 *
 * Keys are matched case-insensitively because containers disagree, and the STREAM wins: FFmpeg
 * surfaces ReplayGain on the audio stream for some containers and on the format for others, and
 * when both carry one the stream is the more specific answer.
 *
 * Matroska has one name for both, `REPLAYGAIN_GAIN` and `REPLAYGAIN_PEAK`, and the target of its tag
 * says which is meant (#1285). FFmpeg puts a tag of a track on the stream and one of the album on the
 * container, there with `ALBUM/` before the name when the file names the target. So those names are
 * read from each side on its own, before the two are merged, and only when the names above say nothing.
 *
 * [stated] is what the file says outside its tags. It counts for the track or for the album only when
 * no tag gives that one a gain, and then its peak comes with it, because the two were measured together.
 */
internal fun parseReplayGain(
    container: Map<String, String>,
    stream: Map<String, String>,
    stated: StreamReplayGain? = null,
): ReplayGainTags {
    val merged = HashMap<String, String>(container.size + stream.size)
    for ((key, value) in container) merged[key.uppercase()] = value
    for ((key, value) in stream) merged[key.uppercase()] = value

    fun gain(replayGainKey: String, r128Key: String): Float? =
        merged[replayGainKey]?.let { parseGainDb(it, r128 = false) }
            ?: merged[r128Key]?.let { parseGainDb(it, r128 = true) }

    fun ofStream(key: String): String? = stream.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
    fun ofAlbum(key: String): String? =
        container.entries.firstOrNull { it.key.equals("ALBUM/$key", ignoreCase = true) }?.value
            ?: container.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    val tags = ReplayGainTags(
        trackGainDb = gain("REPLAYGAIN_TRACK_GAIN", "R128_TRACK_GAIN")
            ?: ofStream("REPLAYGAIN_GAIN")?.let { parseGainDb(it, r128 = false) },
        albumGainDb = gain("REPLAYGAIN_ALBUM_GAIN", "R128_ALBUM_GAIN")
            ?: ofAlbum("REPLAYGAIN_GAIN")?.let { parseGainDb(it, r128 = false) },
        trackPeak = (merged["REPLAYGAIN_TRACK_PEAK"] ?: ofStream("REPLAYGAIN_PEAK"))?.let { parsePeak(it) },
        albumPeak = (merged["REPLAYGAIN_ALBUM_PEAK"] ?: ofAlbum("REPLAYGAIN_PEAK"))?.let { parsePeak(it) },
    )
    val trackGain = stated?.trackGainDb?.takeIf { it.isFinite() && tags.trackGainDb == null }
    val albumGain = stated?.albumGainDb?.takeIf { it.isFinite() && tags.albumGainDb == null }
    fun peak(value: Float?): Float? = value?.takeIf { it.isFinite() && it >= 0f }
    return ReplayGainTags(
        trackGainDb = trackGain ?: tags.trackGainDb,
        albumGainDb = albumGain ?: tags.albumGainDb,
        trackPeak = tags.trackPeak ?: if (trackGain != null) peak(stated.trackPeak) else null,
        albumPeak = tags.albumPeak ?: if (albumGain != null) peak(stated.albumPeak) else null,
    )
}

/**
 * The linear gain to apply, already clamped so it cannot clip.
 *
 * The clamp is the part that matters. A positive gain over material that already peaks near full
 * scale would push samples past it, and the peak in the tag is exactly the number that says by how
 * much. So the gain is reduced until `peak * gain` sits on full scale, and a tag asking for +6 dB
 * can legitimately deliver less. An attenuation is never touched: turning something down cannot
 * clip, so the clamp must not interfere with it.
 *
 * With no peak in the tags, the material is taken to reach full scale already, so a boost is held
 * at unity: nothing says how much room there is above it. Opus tags never carry a peak. A volume
 * boost is the volume stage's job, with the limiter behind it, and it never widens this clamp.
 */
internal fun replayGainLinear(
    tags: ReplayGainTags,
    mode: ReplayGainMode,
    preampDb: Float,
    fallbackDb: Float,
): Float {
    if (mode == ReplayGainMode.Off) return 1f

    val (gainDb, peak) = when (mode) {
        ReplayGainMode.Album -> (tags.albumGainDb ?: tags.trackGainDb) to (tags.albumPeak ?: tags.trackPeak)
        else -> (tags.trackGainDb ?: tags.albumGainDb) to (tags.trackPeak ?: tags.albumPeak)
    }

    val decibels = (gainDb ?: fallbackDb) + preampDb
    val linear = 10f.pow(decibels / 20f)
    if (!linear.isFinite() || linear <= 0f) return 1f
    if (linear <= 1f) return linear

    // Only an amplification can clip. An unknown peak is taken to be full scale (#203).
    val knownPeak = peak?.takeIf { it > 0f } ?: return 1f
    return minOf(linear, 1f / knownPeak)
}
