package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The whole player on a video whose pictures carry closed captions (#236): the track CC1 appears
 * once the first captioned pictures are decoded, and choosing it shows the caption. The stream is
 * `cc-base.h264` with an A/53 caption message written before every picture, a pop-on HELLO, and in
 * the CEA-708 test the first picture's message also carries a DTVCC packet with HELLO in service 1
 * and HOLA in service 2 (#678).
 */
class CaptionsInsideVideoPlaybackTest {

    private val base: File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, MEDIA) },
        File("testmedia/$MEDIA"),
        File("../testmedia/$MEDIA"),
    ).filterNotNull().firstOrNull { it.isFile }

    private val captioned = File.createTempFile("captioned", ".h264")

    @AfterTest
    fun cleanup() {
        captioned.delete()
    }

    private fun odd(byte: Int): Int = if (Integer.bitCount(byte and 0x7F) % 2 == 0) byte or 0x80 else byte

    private fun captionSei(index: Int): ByteArray {
        val (a, b) = when (index) {
            0, 1 -> 0x14 to 0x20
            2 -> 'H'.code to 'E'.code
            3 -> 'L'.code to 'L'.code
            4 -> 'O'.code to 0
            5, 6 -> 0x14 to 0x2F
            in 80..81 -> 0x14 to 0x2C
            else -> 0 to 0
        }
        return byteArrayOf(
            0, 0, 0, 1, 0x06, 0x04, 0x0E,
            0xB5.toByte(), 0x00, 0x31, 0x47, 0x41, 0x39, 0x34, 0x03, 0xC1.toByte(), 0xFF.toByte(),
            0xFC.toByte(), odd(a).toByte(), odd(b).toByte(), 0xFF.toByte(),
            0x80.toByte(),
        )
    }

    /**
     * Each picture's message with two CEA-608 pairs: HELLO on CC1 in field 1, as [captionSei] writes
     * it, and HOLA on CC3 in field 2, which uses the same control codes (#892).
     */
    private fun twoFieldSei(index: Int): ByteArray {
        val (a, b) = when (index) {
            0, 1 -> 0x14 to 0x20
            2 -> 'H'.code to 'E'.code
            3 -> 'L'.code to 'L'.code
            4 -> 'O'.code to 0
            5, 6 -> 0x14 to 0x2F
            in 80..81 -> 0x14 to 0x2C
            else -> 0 to 0
        }
        val (c, d) = when (index) {
            0, 1 -> 0x14 to 0x20
            2 -> 'H'.code to 'O'.code
            3 -> 'L'.code to 'A'.code
            5, 6 -> 0x14 to 0x2F
            in 80..81 -> 0x14 to 0x2C
            else -> 0 to 0
        }
        return byteArrayOf(
            0, 0, 0, 1, 0x06, 0x04, 0x11,
            0xB5.toByte(), 0x00, 0x31, 0x47, 0x41, 0x39, 0x34, 0x03, 0xC2.toByte(), 0xFF.toByte(),
            0xFC.toByte(), odd(a).toByte(), odd(b).toByte(),
            0xFD.toByte(), odd(c).toByte(), odd(d).toByte(), 0xFF.toByte(),
            0x80.toByte(),
        )
    }

    /** CC3 is a track of its own beside CC1, and choosing it shows its own text (#892). */
    @Test
    fun cc3IsATrackBesideCc1AndShowsItsOwnText() = runBlocking {
        val file = writeCaptioned(requireTestMedia(base, "no $MEDIA to play; run scripts/testmedia.sh").readBytes(), ::twoFieldSei)
        val player = KitePlayer()
        try {
            player.open(MediaItem(file.path, formatHint = "h264"))
            player.play()
            val cc3 = withTimeout(10.seconds) {
                while (true) {
                    player.state.value.tracks.all.firstOrNull { it.kind == TrackKind.Subtitle && it.title == "CC3" }?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            val titles = player.state.value.tracks.all.filter { it.kind == TrackKind.Subtitle }.map { it.title }
            assertEquals(listOf("CC1", "CC3"), titles.sortedBy { it }, "an empty channel makes no track")
            assertIs<TrackChange.Applied>(player.selectTrack(TrackKind.Subtitle, cc3.id))
            val shown = withTimeout(10.seconds) {
                while (true) {
                    player.subtitleCues.value.filterIsInstance<SubtitleCue.Text>()
                        .firstOrNull { cue -> cue.plainText.isNotBlank() }
                        ?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            assertEquals("HOLA", shown.plainText.trim(), "CC3's text, not CC1's")
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
        }
    }

    /**
     * The first picture's message with its CEA-608 pair and one DTVCC packet: service 1 defines a
     * visible window at the bottom centre and writes HELLO, and service 2 does the same with HOLA.
     */
    private fun cea708Sei(index: Int): ByteArray {
        if (index != 0) return captionSei(index)
        fun window(text: String) = byteArrayOf(0x98.toByte(), 0x20, 0xDA.toByte(), 0x32, 0x71, 0x1F, 0x09) + text.encodeToByteArray()
        val one = window("HELLO")
        val two = window("HOLA")
        val body = byteArrayOf(((1 shl 5) or one.size).toByte()) + one + byteArrayOf(((2 shl 5) or two.size).toByte()) + two
        val packet = (byteArrayOf(0) + body).let { if (it.size % 2 == 0) it else it + 0 }
        packet[0] = (packet.size / 2).toByte()
        val triplets = ArrayList<Byte>()
        triplets += listOf(0xFC.toByte(), odd(0x14).toByte(), odd(0x20).toByte())
        for (pair in 0 until packet.size / 2) {
            triplets += (if (pair == 0) 0xFF else 0xFE).toByte()
            triplets += packet[pair * 2]
            triplets += packet[pair * 2 + 1]
        }
        val count = triplets.size / 3
        val payload = byteArrayOf(0xB5.toByte(), 0x00, 0x31, 0x47, 0x41, 0x39, 0x34, 0x03, (0xC0 or count).toByte(), 0xFF.toByte()) +
            triplets.toByteArray() + byteArrayOf(0xFF.toByte())
        return byteArrayOf(0, 0, 0, 1, 0x06, 0x04, payload.size.toByte()) + payload + byteArrayOf(0x80.toByte())
    }

    private fun writeCaptioned(bytes: ByteArray, sei: (Int) -> ByteArray = ::captionSei): File {
        val starts = (0 until bytes.size - 3).filter { bytes[it] == 0.toByte() && bytes[it + 1] == 0.toByte() && bytes[it + 2] == 1.toByte() }
        val out = ByteArrayOutputStream()
        var picture = 0
        for ((n, start) in starts.withIndex()) {
            val from = if (start > 0 && bytes[start - 1] == 0.toByte()) start - 1 else start
            val end = starts.getOrNull(n + 1)?.let { next -> if (bytes[next - 1] == 0.toByte()) next - 1 else next } ?: bytes.size
            val type = bytes[start + 3].toInt() and 0x1F
            if (type == 1 || type == 5) out.write(sei(picture++))
            out.write(bytes, from, end - from)
        }
        captioned.writeBytes(out.toByteArray())
        return captioned
    }

    @Test
    fun theCaptionTrackAppearsAndChoosingItShowsTheCaption() = showsTheCaption(KitePlayer())

    /**
     * A hardware decoder scans a copy of each packet for captions, which it takes through
     * `copyInto` rather than a new array (#889). VideoToolbox is the hardware decoder of the desktop JVM on a Mac.
     */
    @Test
    fun theCaptionShowsThroughVideoToolboxOnAMac() {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return
        val player = KitePlayer { hardwareDecode = HwdecPolicy.Require }
        showsTheCaption(player) {
            // The stats refresh once a second, and the caption shows before the first refresh.
            withTimeoutOrNull(5.seconds) {
                while (player.stats.value.hardwareDecode == HwdecStatus.Software) delay(50)
            }
            val decode = player.stats.value.hardwareDecode
            assertTrue(decode is HwdecStatus.HardwareZeroCopy || decode is HwdecStatus.HardwareWithDownload, "decoded with $decode")
        }
    }

    private fun showsTheCaption(player: KitePlayer, check: suspend () -> Unit = {}) = runBlocking {
        val file = writeCaptioned(requireTestMedia(base, "no $MEDIA to play; run scripts/testmedia.sh").readBytes())
        try {
            player.open(MediaItem(file.path, formatHint = "h264"))
            player.play()
            val track = withTimeout(10.seconds) {
                while (true) {
                    player.state.value.tracks.all.firstOrNull { it.kind == TrackKind.Subtitle && it.title == "CC1" }?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            assertIs<TrackChange.Applied>(player.selectTrack(TrackKind.Subtitle, track.id))
            val shown = withTimeout(10.seconds) {
                while (true) {
                    player.subtitleCues.value.filterIsInstance<SubtitleCue.Text>()
                        .firstOrNull { cue -> cue.spans.joinToString("") { it.text }.contains("HELLO") }
                        ?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            assertEquals("HELLO", shown.spans.joinToString("") { it.text }.trim())
            check()
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
        }
    }

    @Test
    fun eachCea708ServiceIsATrackThatShowsItsOwnWindow() = runBlocking {
        val file = writeCaptioned(requireTestMedia(base, "no $MEDIA to play; run scripts/testmedia.sh").readBytes(), ::cea708Sei)
        val player = KitePlayer()
        try {
            player.open(MediaItem(file.path, formatHint = "h264"))
            player.play()
            val second = withTimeout(10.seconds) {
                while (true) {
                    player.state.value.tracks.all.firstOrNull { it.kind == TrackKind.Subtitle && it.title == "Service 2" }?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            val titles = player.state.value.tracks.all.filter { it.kind == TrackKind.Subtitle }.map { it.title }
            assertEquals(listOf("CC1", "Service 1", "Service 2"), titles.sortedBy { it })
            assertIs<TrackChange.Applied>(player.selectTrack(TrackKind.Subtitle, second.id))
            val shown = withTimeout(10.seconds) {
                while (true) {
                    player.subtitleCues.value.filterIsInstance<SubtitleCue.Text>()
                        .firstOrNull { cue -> cue.plainText.isNotBlank() }
                        ?.let { return@withTimeout it }
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            assertEquals("HOLA", shown.plainText, "service 2's window, not service 1's")
            assertEquals(io.github.yuroyami.kiteplayer.subtitle.CueAlignment.BottomCenter, shown.layout.alignment)
            // The grid of a caption window lies inside the safe title area (#1355).
            assertEquals(0.05f + 0.9f * 50 / 99f, shown.layout.positionX!!, 1e-4f)
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
        }
    }

    private val folder = java.nio.file.Files.createTempDirectory("captions").toFile()

    @AfterTest
    fun removeTheStreams() {
        folder.deleteRecursively()
    }

    /** The pictures with CEA-708 services 1 and 2, copied by the `ffmpeg` command line into [out]. */
    private fun muxed(vararg out: String): Boolean {
        val file = writeCaptioned(requireTestMedia(base, "no $MEDIA to play; run scripts/testmedia.sh").readBytes(), ::cea708Sei)
        val command = listOf("ffmpeg", "-v", "error", "-y", "-r", "30", "-i", file.path, "-c", "copy") + out
        val process = try {
            ProcessBuilder(command).directory(folder).redirectErrorStream(true).redirectOutput(File(folder, "ffmpeg.log")).start()
        } catch (_: java.io.IOException) {
            println("skipped: no ffmpeg on PATH")
            return false
        }
        check(process.waitFor() == 0) { File(folder, "ffmpeg.log").readText() }
        return true
    }

    /** Both services have the language that the stream names, and the viewer's own language picks the second (#1643). */
    private fun bothServicesHaveTheirLanguage(address: String) = runBlocking {
        val player = KitePlayer(PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("es"))))
        try {
            player.open(MediaItem(address))
            player.play()
            withTimeoutOrNull(10.seconds) {
                while (player.state.value.tracks.let { tracks -> tracks.selectedSubtitle == null || tracks.all.count { it.title.orEmpty().startsWith("Service") } < 2 }) delay(20)
            }
            val tracks = player.state.value.tracks
            val services = tracks.all.filter { it.title.orEmpty().startsWith("Service") }.sortedBy { it.title }
            assertEquals(listOf("Service 1" to "eng", "Service 2" to "spa"), services.map { it.title!!.take(9) to it.language }, "${tracks.all}")
            assertEquals(services[1].id, tracks.selectedSubtitle, "the viewer's language picks service 2")
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
        }
    }

    private fun served(test: (String) -> Unit) {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val file = File(folder, exchange.requestURI.path.trimStart('/'))
            if (file.isFile) {
                exchange.sendResponseHeaders(200, file.length())
                exchange.responseBody.use { file.inputStream().copyTo(it) }
            } else {
                exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun aTransportStreamNamesTheLanguageOfEachService() {
        if (!muxed("film.ts")) return
        val file = File(folder, "film.ts")
        file.writeBytes(withCaptionDescriptor(file.readBytes()))
        bothServicesHaveTheirLanguage(file.path)
        served { bothServicesHaveTheirLanguage("$it/film.ts") }
    }

    @Test
    fun anHlsStreamNamesTheLanguageOfEachService() {
        if (!muxed("-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_playlist_type", "vod", "v.m3u8")) return
        File(folder, "main.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="cc",NAME="English",LANGUAGE="eng",INSTREAM-ID="SERVICE1"
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="cc",NAME="Español",LANGUAGE="spa",INSTREAM-ID="SERVICE2"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,CLOSED-CAPTIONS="cc"
            v.m3u8
            """.trimIndent() + "\n",
        )
        served { bothServicesHaveTheirLanguage("$it/main.m3u8") }
    }

    @Test
    fun aDashStreamNamesTheLanguageOfEachService() {
        if (!muxed("-f", "dash", "-seg_duration", "2", "film.mpd")) return
        val manifest = File(folder, "film.mpd")
        val text = manifest.readText()
        val at = text.indexOf('>', text.indexOf("<AdaptationSet")) + 1
        manifest.writeText(
            text.substring(0, at) +
                "<Accessibility schemeIdUri=\"urn:scte:dash:cc:cea-708:2015\" value=\"1=lang:eng;2=lang:spa\"/>" + text.substring(at),
        )
        served { bothServicesHaveTheirLanguage("$it/film.mpd") }
    }

    /** [ts] with a caption service descriptor for services 1 and 2 on the first stream of its program maps. */
    private fun withCaptionDescriptor(ts: ByteArray): ByteArray {
        fun entry(language: String, service: Int) = language.encodeToByteArray() + byteArrayOf((0xC0 or service).toByte(), 0x7F, 0xFF.toByte())
        val entries = entry("eng", 1) + entry("spa", 2)
        val descriptor = byteArrayOf(0x86.toByte(), (1 + entries.size).toByte(), 0xE2.toByte()) + entries
        var changed = 0
        for (packet in ts.indices step 188) {
            val pid = (ts[packet + 1].toInt() and 0x1F shl 8) or (ts[packet + 2].toInt() and 0xFF)
            val start = packet + 5
            if (pid != 0x1000 || ts[start].toInt() != 2) continue
            val length = (ts[start + 1].toInt() and 0x0F shl 8) or (ts[start + 2].toInt() and 0xFF)
            val stream = start + 12 + (ts[start + 11].toInt() and 0xFF)
            val body = ts.copyOfRange(start, stream + 5) + descriptor + ts.copyOfRange(stream + 5, start + 3 + length - 4)
            val own = stream + 4 - start
            body[own] = (body[own] + descriptor.size).toByte()
            body[2] = (length + descriptor.size).toByte()
            var crc = -1
            for (byte in body) {
                crc = crc xor (byte.toInt() shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            (body + ByteArray(4) { (crc ushr (24 - 8 * it)).toByte() }).copyInto(ts, start)
            changed++
        }
        check(changed > 0) { "no program map found" }
        return ts
    }

    private companion object {
        const val MEDIA = "cc-base.h264"
    }
}
