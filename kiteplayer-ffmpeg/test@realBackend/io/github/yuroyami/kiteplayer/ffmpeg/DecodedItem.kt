package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame

/** What an item decodes to: one line for each picture and for each buffer of sound, with a hash of its bytes. */
internal data class DecodedItem(val pictures: List<String>, val sound: List<String>)

/**
 * Reads [item] to its end and decodes its first picture track, and its first sound track if any, in
 * software. [onPicture] is told where each packet of the picture starts, in microseconds.
 */
internal suspend fun decodeItem(item: MediaItem, onPicture: suspend (KiteFFmpegSource, Long) -> Unit = { _, _ -> }): DecodedItem {
    val source = openSource(item)
    var videoDecoder: VideoDecoder? = null
    var audioDecoder: AudioDecoder? = null
    val pictures = ArrayList<String>()
    val sound = ArrayList<String>()
    fun keep(frame: VideoFrame) = frame.use {
        pictures += "${it.pts.micros} ${it.size} ${(it as KiteFFmpegVideoFrame).frame.copyPlanesToByteArray().contentHashCode()}"
    }
    fun keep(buffer: AudioBuffer) = buffer.use {
        val channels = List(it.format.channels) { channel -> FloatArray(it.frameCount).also { into -> buffer.copyChannel(channel, into) } }
        sound += "${it.pts.micros} ${it.format} ${channels.map { samples -> samples.contentHashCode() }}"
    }
    try {
        val video = source.streams.first { it.kind == TrackKind.Video }
        val audio = source.streams.firstOrNull { it.kind == TrackKind.Audio }
        source.selectStreams(setOfNotNull(video.index, audio?.index))
        val pictureDecoder = checkNotNull(source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Off) })
        videoDecoder = pictureDecoder
        val soundDecoder = audio?.let { track -> checkNotNull(source.audioDecoderFactories().firstNotNullOfOrNull { it.create(track) }) }
        audioDecoder = soundDecoder
        while (true) {
            val packet = source.readPacket()
            try {
                if (packet != null && packet.streamIndex == video.index) (packet.dts ?: packet.pts)?.let { onPicture(source, it.micros) }
                if (packet == null || packet.streamIndex == video.index) {
                    while (!pictureDecoder.send(packet)) keep(checkNotNull(pictureDecoder.receive()))
                    while (true) keep(pictureDecoder.receive() ?: break)
                }
                if (soundDecoder != null && (packet == null || packet.streamIndex == audio.index)) {
                    while (!soundDecoder.send(packet)) keep(checkNotNull(soundDecoder.receive()))
                    while (true) keep(soundDecoder.receive() ?: break)
                }
            } finally {
                packet?.close()
            }
            if (packet == null) break
        }
    } finally {
        videoDecoder?.close()
        audioDecoder?.close()
        source.close()
    }
    return DecodedItem(pictures, sound)
}
