package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Where two MPEG-TS segments of an HLS stream meet. The packets of a TS file are counted, and FFmpeg
 * marks a picture or a sound as damaged when the count jumps. Segments that were made apart count
 * from a start of their own, so that jump alone is no damage. Packets missing inside a segment are.
 */
class SegmentJointTest {

    @Test
    fun segmentsThatCountFromTheirOwnStartAreWhole() = withStream { stream ->
        stream.edit = { _, bytes -> countedFromZero(bytes) }
        assertEquals(0, stream.damage("ts-0.m3u8"), "sound and picture in one file")
        assertEquals(0, stream.damage("alt.m3u8"), "sound in files of its own")
    }

    @Test
    fun anAdvertisementBetweenDiscontinuitiesIsWhole() = withStream { stream ->
        stream.texts["ad.m3u8"] = playlist("ts-0-0.ts", "ts-0-1.ts", DISCONTINUITY, "live-20.ts", "live-21.ts", DISCONTINUITY, "ts-0-2.ts", "ts-0-3.ts")
        assertEquals(0, stream.damage("ad.m3u8"))
    }

    @Test
    fun encryptedSegmentsLeftOutOfAPlaylistAreNoDamage() = withStream { stream ->
        val key = "#EXT-X-KEY:METHOD=AES-128,URI=\"aes.key\",IV=0x000102030405060708090a0b0c0d0e0f"
        stream.texts["short.m3u8"] = playlist(key, "aes-0.ts", "aes-2.ts", "aes-3.ts")
        assertEquals(0, stream.damage("short.m3u8"))
    }

    @Test
    fun packetsMissingInsideASegmentAreDamage() = withStream { stream ->
        for (kind in listOf(VIDEO_PID, AUDIO_PID)) for (segment in listOf("ts-0-0.ts", "ts-0-3.ts")) {
            stream.edit = { name, bytes -> countedFromZero(bytes).let { if (name == segment) withAHole(it, kind) else it } }
            assertTrue(stream.damage("ts-0.m3u8") > 0, "a hole in stream $kind of $segment was not told")
        }
    }

    private fun playlist(vararg lines: String) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        for (line in lines) append(if (line.startsWith("#")) "$line\n" else "#EXTINF:2.000000,\n$line\n")
        append("#EXT-X-ENDLIST\n")
    }

    /** [segment] as a packager that starts anew writes it: the first packet of each stream has the number 0. */
    private fun countedFromZero(segment: ByteArray): ByteArray {
        if (segment.isEmpty() || segment[0] != SYNC) return segment
        val counted = segment.copyOf()
        val next = HashMap<Int, Int>()
        for (at in counted.indices step PACKET) {
            val pid = pidAt(counted, at)
            val flags = counted[at + 3].toInt()
            val number = next[pid] ?: 0
            // Only a packet with a payload moves the count on.
            counted[at + 3] = ((flags and 0xF0) or (if (flags and 0x10 != 0) number else (number + 15) and 0xF)).toByte()
            if (flags and 0x10 != 0) next[pid] = (number + 1) and 0xF
        }
        return counted
    }

    /** [segment] without three packets of [pid] in its middle, as a lossy path loses them. */
    private fun withAHole(segment: ByteArray, pid: Int): ByteArray {
        val packets = segment.indices.step(PACKET).map { segment.copyOfRange(it, it + PACKET) }
        val own = packets.indices.filter { pidAt(packets[it], 0) == pid }
        val lost = own.drop(own.size / 2).take(3).toSet()
        return packets.filterIndexed { at, _ -> at !in lost }.fold(ByteArray(0)) { all, packet -> all + packet }
    }

    private fun pidAt(bytes: ByteArray, at: Int) = ((bytes[at + 1].toInt() and 0x1F) shl 8) or (bytes[at + 2].toInt() and 0xFF)

    private fun withStream(test: suspend (Stream) -> Unit) = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        test(Stream("$mediaDir/hls"))
    }

    private class Stream(dir: String) : HlsFolder(dir) {

        /** How much damage reading and decoding all of [name] told, by the decoders and by warnings. */
        suspend fun damage(name: String): Long {
            val warnings = ArrayList<PlaybackWarning>()
            val source = openSource(item(name))
            source.onWarning = { warnings += it }
            val tracks = source.streams.filter { it.kind == TrackKind.Video || it.kind == TrackKind.Audio }
            source.selectStreams(tracks.map { it.index }.toSet())
            val video = tracks.first { it.kind == TrackKind.Video }
            val audio = tracks.first { it.kind == TrackKind.Audio }
            val pictures = checkNotNull(source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Off) })
            val sound = checkNotNull(source.audioDecoderFactories().firstNotNullOfOrNull { it.create(audio) })
            try {
                do {
                    val packet = source.readPacket()
                    if (packet == null || packet.streamIndex == video.index) {
                        while (!pictures.send(packet)) checkNotNull(pictures.receive()).close()
                        while (true) pictures.receive()?.close() ?: break
                    }
                    if (packet == null || packet.streamIndex == audio.index) {
                        while (!sound.send(packet)) checkNotNull(sound.receive()).close()
                        while (true) sound.receive()?.close() ?: break
                    }
                    packet?.close()
                } while (packet != null)
                return pictures.damagedInputs + sound.damagedInputs + warnings.size
            } finally {
                pictures.close()
                sound.close()
                source.close()
            }
        }
    }

    private companion object {
        const val DISCONTINUITY = "#EXT-X-DISCONTINUITY"
        const val PACKET = 188
        const val SYNC: Byte = 0x47

        /** The streams FFmpeg's muxer gives its picture and its sound. */
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
    }
}
