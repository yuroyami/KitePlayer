package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.audio.LoudnessMeter
import io.github.yuroyami.kiteplayer.audio.LoudnessResult
import kotlinx.coroutines.withContext

/** Measurements over a whole file, decoded here rather than played. */
public object AudioAnalysis {

    /**
     * Decodes the primary audio stream and measures its integrated loudness to ITU-R BS.1770-4
     * with [LoudnessMeter], which is what ReplayGain and EBU R128 both want. Reads the whole
     * file, seconds on a long album, which it runs on the blocking-work dispatcher by itself, as
     * [Thumbnails.at] does, so a caller on the main thread may call it as it is (#923). A file with no audio that
     * passes the gates answers negative infinity, the way the meter does. A stream whose codec
     * changes along it is measured run after run as one programme, and a later stream run gives
     * the sound in the language of the first (#706).
     *
     * @throws IllegalArgumentException for an item with no audio stream
     * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the open or the decode fails
     * @throws io.github.yuroyami.kiteplayer.PlaybackException when the item's own reader fails during the open
     */
    @Throws(Exception::class)
    public suspend fun measureLoudness(item: MediaItem): LoudnessResult = withContext(blockingWork) { loudnessOf(item) }

    private suspend fun loudnessOf(item: MediaItem): LoudnessResult {
        // One meter for each format the sound arrives in. A stream whose codec changes along it is
        // read run after run, and the gates then judge the blocks of every meter together (#706).
        val meters = ArrayList<LoudnessMeter>()
        var format: Triple<Int, Int, Long?>? = null
        var language: String? = null
        val planeBytes = PlaneBytes()
        eachRun(item) { place, source ->
            val stream = if (place.first) {
                source.primaryAudio ?: throw IllegalArgumentException("${item.label} has no audio stream to measure")
            } else {
                source.laterRunAudio(language) ?: return@eachRun
            }
            if (place.first) language = stream.language
            source.decodedFrames(stream).collect { frame ->
                frame.use { decoded ->
                    val info = decoded.info
                    if (info.sampleCount == 0) return@use
                    val now = Triple(info.sampleRate, info.channelCount, info.channelLayoutMask)
                    if (now != format) {
                        meters += LoudnessMeter(info.sampleRate, info.channelCount, info.channelLayoutMask)
                        format = now
                    }
                    planeBytes.of(decoded) { bytes, count ->
                        meters.last().feed(decodeToFloat(bytes, info, byteCount = count), info.sampleCount)
                    }
                }
            }
        }
        val first = meters.firstOrNull() ?: return LoudnessMeter(48_000, 1).result()
        return first.resultWith(meters.drop(1))
    }
}
