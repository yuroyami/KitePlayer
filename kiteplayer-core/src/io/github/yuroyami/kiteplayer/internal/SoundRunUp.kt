package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo

/**
 * How long before a place a decoder of [stream] has to start for the sound to have its full level there, in
 * microseconds (#1849). The sound between is decoded and dropped.
 *
 * An MP3 frame takes up to 511 bytes from the frames before it, so the time grows as the bit rate falls, and in
 * a file of a variable rate the frames at hand can be much smaller than the average. An Opus decoder settles in
 * 80 ms, and AAC and Vorbis build each sample from two packets. Every other sound starts at its full level.
 *
 * KiteFFmpeg states the amount for each stream from the version after 0.9.0, as
 * `AudioStreamInfo.seekPrerollMicros` (yuroyami/KiteFFmpeg#584). It takes the place of this table then.
 */
internal fun soundRunUpUs(stream: PlayerStreamInfo?): Long = when (stream?.codec) {
    "mp3", "mp3float", "mp3adu", "mp3on4" -> {
        val reservoirUs = stream.bitrate?.takeIf { it > 0 }?.let { RESERVOIR_BITS * 1_000_000L / it } ?: 0L
        (reservoirUs + MP3_FRAMES_US).coerceIn(MP3_LEAST_US, MP3_MOST_US)
    }
    "opus", "aac", "aac_latm", "vorbis" -> SETTLING_US
    else -> 0L
}

/** Where a seek of [session] to [targetUs] aims, so that the sound at the target has its full level. */
internal fun seekAimUs(session: OpenSession, targetUs: Long): Long =
    if (readsSoundOnly(session)) (targetUs - soundRunUpUs(session.audioStream)).coerceAtLeast(0L) else targetUs

/**
 * Whether a seek of [session] goes by the sound: no film is read, or its picture is off. A film starts at the
 * keyframe before the target, which is nearly always early enough for its sound too.
 */
internal fun readsSoundOnly(session: OpenSession): Boolean =
    session.audioStream != null && (session.videoStream == null || session.videoStream?.isCoverArt == true || session.videoParked.value)

/**
 * How much earlier the pass of an A-B loop starts to read a film. With A exactly on a keyframe, the packet of
 * sound that covers A stands before that keyframe in the file, and every round was short by it (#1849).
 */
internal const val LOOP_RUN_UP_US: Long = 200_000

private const val RESERVOIR_BITS: Long = 511L * 8
private const val MP3_FRAMES_US: Long = 80_000
private const val MP3_LEAST_US: Long = 250_000
private const val MP3_MOST_US: Long = 1_000_000
private const val SETTLING_US: Long = 100_000
