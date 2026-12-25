package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteffmpeg.FFmpegLogLevel
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * HLS streams under Common Encryption with the keys of their item (#1514). [Mp4Encryptor] protects the
 * clear ladders of `testmedia/hls`, so each stream here must decode to exactly what its clear one does.
 */
class ProtectedHlsTest {

    private val low = ContentKey("9eb4050de44b4802932e27d75083e266", "166634c675823c235a4a9446fad52e4d")
    private val high = ContentKey("11111111111111111111111111111111", "00112233445566778899aabbccddeeff")
    private val sound = ContentKey("0c0a0fe1d2c3b4a5968778695a4b3c2d", "f0e1d2c3b4a5968778695a4b3c2d1e0f")
    private val otherSound = ContentKey("22222222222222222222222222222222", "ffeeddccbbaa99887766554433221100")

    private fun keys(vararg keys: ContentKey) = DrmConfig(keys.associate { it.id to it.key })

    private fun clip(name: String): ByteArray {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        return File(dir, "hls/$name").also { requireTestMedia(it.isFile, "testmedia is missing hls/$name; run scripts/testmedia.sh") }.readBytes()
    }

    /** A server in memory: the clips of `testmedia/hls`, with [files] in place of those of the same name. */
    private inner class Server {
        val files = HashMap<String, ByteArray>()
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** Changes a file each time it is asked for, by name, with how often that was before. */
        var edit: (String, Int, ByteArray) -> ByteArray = { _, _, bytes -> bytes }

        /** Waits before the file of that name is answered. */
        var hold: suspend (String) -> Unit = {}

        fun text(name: String, text: String) {
            files[name] = text.encodeToByteArray()
        }

        fun read(name: String): String = (files[name] ?: clip(name)).decodeToString()

        fun item(name: String, drm: DrmConfig?, demux: DemuxPolicy = DemuxPolicy()) =
            MediaItem("$BASE$name", io = { checkNotNull(open("$BASE$name")) }, demux = demux, drm = drm)

        private fun open(address: String): MediaIo? {
            val name = address.removePrefix(BASE)
            if (!address.startsWith(BASE)) return null
            val before = synchronized(asked) { asked.count { it == name }.also { asked += name } }
            val bytes = edit(name, before, files[name] ?: runCatching { clip(name) }.getOrNull() ?: return null)
            return Answer(address, bytes)
        }

        private inner class Answer(override val location: String, private val bytes: ByteArray) : MediaIo {
            private var position = 0
            override val size: Long get() = bytes.size.toLong()
            override val seekable: Boolean get() = true
            override val contentType: String? get() = if (location.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else null

            override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                if (position >= bytes.size) return -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(into, offset, position, position + count)
                position += count
                return count
            }

            override suspend fun seek(position: Long) {
                this.position = position.toInt()
            }

            override suspend fun openRelated(uri: String): MediaIo? = open(uri).also { hold(uri.removePrefix(BASE)) }
            override fun close() = Unit
        }

        /** Protects the variant or rendition [name] under [scheme], and names its keys as [lines] say. */
        fun protect(name: String, scheme: CencScheme, keys: Map<String, ContentKey>, lines: List<String>) {
            val encryptor = Mp4Encryptor(scheme, keys)
            val init = clip("$name-init.mp4")
            files["$name-init.mp4"] = encryptor.encrypt(init)
            for (n in 0 until SEGMENTS + 1) {
                val segment = runCatching { clip("$name-$n.m4s") }.getOrNull() ?: continue
                files["$name-$n.m4s"] = encryptor.encryptFragments(segment, init)
            }
            text("$name.m3u8", read("$name.m3u8").replace("#EXT-X-MAP", (lines + "#EXT-X-MAP").joinToString("\n")))
        }
    }

    /** The keys of a file with picture and sound. FFmpeg reads the last bytes of `cens` sound as the standard does not, so that one stays clear. */
    private fun both(scheme: CencScheme, picture: ContentKey, sound: ContentKey) =
        mapOf("vide" to picture) + if (scheme == CencScheme.cens) emptyMap() else mapOf("soun" to sound)

    private fun widevine(key: ContentKey?) = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\"," +
        (key?.let { "KEYID=0x${it.id.uppercase()}," } ?: "") + "KEYFORMATVERSIONS=\"1\",KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\""
    private val playReady = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;charset=UTF-16;base64,BBBB\",KEYFORMAT=\"com.microsoft.playready\""
    private val fairPlay = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://film\",KEYFORMAT=\"com.apple.streamingkeydelivery\""

    /** The three systems of one group, as a packager writes them. FFmpeg would keep the last. */
    private fun systems(key: ContentKey) = listOf(widevine(key), playReady, fairPlay)

    /** Decodes [item], whose variant changes to the second in the second segment and back in the fourth. */
    private suspend fun upAndDown(item: MediaItem): DecodedItem {
        var moves = 0
        val decoded = decodeItem(item) { source, at ->
            if (moves == 0 && at >= 3_000_000) assertTrue(source.switchVariant(1), "the quality did not go up in place").also { moves++ }
            if (moves == 1 && at >= 7_000_000) assertTrue(source.switchVariant(0), "the quality did not go down in place").also { moves++ }
        }
        assertEquals(2, moves)
        return decoded
    }

    private val lowest = DemuxPolicy(maxVideoHeight = 360)

    @Test
    fun everySchemeChangesItsQualityInPlaceWithAKeyForEach() = runBlocking {
        val plain = Server()
        val clear = upAndDown(plain.item("ladder.m3u8", null, lowest))
        assertEquals(2, clear.pictures.map { it.split(' ')[1] }.distinct().size, "the clear stream does not change its picture size")
        for (scheme in CencScheme.entries) {
            val server = Server()
            server.protect("ladder-0", scheme, both(scheme, low, sound), systems(low))
            server.protect("ladder-1", scheme, both(scheme, high, otherSound), systems(high))
            assertEquals(clear, upAndDown(server.item("ladder.m3u8", keys(low, high, sound, otherSound), lowest)), "$scheme")
            assertEquals(1, server.asked.count { it == "ladder.m3u8" }, "the stream opened again")
            // Every quality's playlist is read once more, for its key ids, and nothing else is.
            for (file in server.asked.distinct()) {
                val more = if (file.startsWith("ladder-") && file.endsWith(".m3u8")) 1 else 0
                assertTrue(server.asked.count { it == file } <= more + plain.asked.count { it == file }, "$scheme read $file too often")
            }
        }
    }

    @Test
    fun aSoundOfItsOwnHasAKeyOfItsOwn() = runBlocking {
        val demux = DemuxPolicy(maxVideoHeight = 180)
        val clear = upAndDown(Server().item("tiers.m3u8", null, demux))
        assertTrue(clear.sound.isNotEmpty())
        val server = Server()
        server.protect("tiers-0", CencScheme.cbcs, mapOf("vide" to low), systems(low))
        server.protect("tiers-1", CencScheme.cbcs, mapOf("vide" to high), systems(high))
        server.protect("tiers-3", CencScheme.cbcs, mapOf("soun" to sound), systems(sound))
        server.protect("tiers-4", CencScheme.cbcs, mapOf("soun" to otherSound), systems(otherSound))
        assertEquals(clear, upAndDown(server.item("tiers.m3u8", keys(low, high, sound, otherSound), demux)))
        // Without the key of the only sound of a quality, that quality is no choice, and here none is left.
        val failure = assertFailsWith<PlaybackException> { decodeItem(server.item("tiers.m3u8", keys(low, high), demux)) }
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}tiers.m3u8", sound.id), failure.error)
    }

    /** The same tiers as FFmpeg's own muxer protects them, one key for each picture and one for the sound. */
    @Test
    fun aLadderThatFfmpegProtectedPlaysAsItsClearTwin() = runBlocking {
        val clear = Server()
        clear.text("tiers.m3u8", clear.read("protected.m3u8").replace("protected-2", "tiers-3").replace("protected-", "tiers-"))
        assertEquals(upAndDown(clear.item("tiers.m3u8", null, DemuxPolicy(maxVideoHeight = 180))),
            upAndDown(Server().item("protected.m3u8", keys(low, high, sound), DemuxPolicy(maxVideoHeight = 180))))
    }

    @Test
    fun aStreamThatNamesNoKeyLineAtAllPlaysToo() = runBlocking {
        val clear = upAndDown(Server().item("ladder.m3u8", null, lowest))
        val server = Server()
        server.protect("ladder-0", CencScheme.cenc, mapOf("vide" to low, "soun" to low), emptyList())
        server.protect("ladder-1", CencScheme.cenc, mapOf("vide" to high, "soun" to high), emptyList())
        assertEquals(clear, upAndDown(server.item("ladder.m3u8", keys(low, high), lowest)))
        val failure = assertFailsWith<PlaybackException> { decodeItem(server.item("ladder-0.m3u8", keys(high))) }
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}ladder-0.m3u8", low.id), failure.error)
        // Nothing but a try can tell that the third quality has no key, so the choice falls back.
        val source = openSource(server.item("ladder.m3u8", keys(high), lowest))
        assertEquals(1, source.selectedVariant)
        source.close()
        // The stream offers the second quality, and stays where it is when that one turns out to need a key.
        var asked = false
        val stayed = decodeItem(server.item("ladder.m3u8", keys(low), lowest)) { playing, at ->
            if (!asked && at >= 3_000_000) {
                asked = true
                val refused = assertFailsWith<PlaybackException> { playing.switchVariant(1) }
                assertEquals(PlaybackError.DrmKeyMissing("${BASE}ladder.m3u8", high.id), refused.error)
            }
        }
        assertTrue(asked)
        assertEquals(decodeItem(Server().item("ladder-0.m3u8", null)), stayed)
    }

    @Test
    fun aQualityWithoutItsKeyIsNotOffered() = runBlocking {
        val server = Server()
        for ((name, key) in listOf("ladder-0" to low, "ladder-1" to high, "ladder-2" to otherSound)) {
            server.protect(name, CencScheme.cenc, mapOf("vide" to key, "soun" to key), systems(key))
        }
        val session = widevine(low).replace("EXT-X-KEY", "EXT-X-SESSION-KEY")
        server.text("ladder.m3u8", server.read("ladder.m3u8").replace("#EXT-X-VERSION:7", "#EXT-X-VERSION:7\n$session"))
        // The player would choose the third one.
        val source = openSource(server.item("ladder.m3u8", keys(low, high)))
        try {
            assertEquals(listOf(0, 1), source.variants.map { it.index })
            assertEquals(1, source.selectedVariant)
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.readPacket()?.close()
            assertEquals(false, source.switchVariant(2))
            assertTrue(source.switchVariant(0))
        } finally {
            source.close()
        }
        val pinned = openSource(server.item("ladder.m3u8", keys(low, high), DemuxPolicy(variant = 2)))
        assertEquals(1, pinned.selectedVariant)
        pinned.close()
        val failure = assertFailsWith<PlaybackException> { openSource(server.item("ladder.m3u8", keys(sound))) }
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}ladder.m3u8", otherSound.id), failure.error)
    }

    @Test
    fun clearAndProtectedPartsFollowEachOther() = runBlocking {
        val clear = upAndDown(Server().item("ad-break.m3u8", null, lowest))
        val clearLine = "#EXT-X-KEY:METHOD=NONE"
        fun lines(server: Server, name: String, film: List<String>, ad: List<String>) = server.text(
            name,
            server.read(name).replace(Regex("#EXT-X-MAP:URI=\"(ladder|ad)")) { map ->
                (if (map.groupValues[1] == "ad") ad else film).joinToString("") { "$it\n" } + map.value
            },
        )
        for (scheme in CencScheme.entries) {
            val film = Server()
            film.protect("ladder-0", scheme, both(scheme, low, sound), emptyList())
            film.protect("ladder-1", scheme, both(scheme, high, otherSound), emptyList())
            lines(film, "ad-break-0.m3u8", systems(low), listOf(clearLine))
            lines(film, "ad-break-1.m3u8", systems(high), listOf(clearLine))
            assertEquals(clear, upAndDown(film.item("ad-break.m3u8", keys(low, high, sound, otherSound), lowest)), "a clear part in a $scheme film")
            val ad = Server()
            ad.protect("ad-0", scheme, both(scheme, low, sound), emptyList())
            ad.protect("ad-1", scheme, both(scheme, high, otherSound), emptyList())
            lines(ad, "ad-break-0.m3u8", listOf(clearLine), systems(low))
            lines(ad, "ad-break-1.m3u8", listOf(clearLine), systems(high))
            assertEquals(clear, upAndDown(ad.item("ad-break.m3u8", keys(low, high, sound, otherSound), lowest)), "a $scheme part in a clear film")
        }
    }

    @Test
    fun aStreamInOneFilePlays() = runBlocking {
        fun server(protect: Boolean) = Server().also { server ->
            if (protect) server.protect("ladder-0", CencScheme.cbcs, mapOf("vide" to low, "soun" to sound), emptyList())
            val init = server.files["ladder-0-init.mp4"] ?: clip("ladder-0-init.mp4")
            var file = init
            val text = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            if (protect) text.append(systems(low).joinToString("\n")).append('\n')
            text.append("#EXT-X-MAP:URI=\"one.mp4\",BYTERANGE=\"${init.size}@0\"\n")
            for (n in 0 until SEGMENTS) {
                val segment = server.files["ladder-0-$n.m4s"] ?: clip("ladder-0-$n.m4s")
                text.append("#EXTINF:2.0,\n#EXT-X-BYTERANGE:${segment.size}@${file.size}\none.mp4\n")
                file += segment
            }
            server.files["one.mp4"] = file
            server.text("one.m3u8", "$text#EXT-X-ENDLIST\n")
        }
        val clear = decodeItem(server(protect = false).item("one.m3u8", null))
        assertEquals(clear, decodeItem(server(protect = true).item("one.m3u8", keys(low, sound))))
    }

    @Test
    fun aLiveStreamKeepsPlayingAcrossItsReloads() = runBlocking {
        fun server(protect: Boolean) = Server().also { server ->
            if (protect) {
                server.protect("ladder-0", CencScheme.cenc, mapOf("vide" to low, "soun" to sound), systems(low))
                server.protect("ladder-1", CencScheme.cenc, mapOf("vide" to high, "soun" to otherSound), systems(high))
            }
            // Three segments at first, and one more at each reload.
            server.edit = { name, before, bytes ->
                if (!name.endsWith("-0.m3u8") && !name.endsWith("-1.m3u8")) {
                    bytes
                } else {
                    val lines = bytes.decodeToString().lines().filterNot { it.startsWith("#EXT-X-PLAYLIST-TYPE") || it == "#EXT-X-ENDLIST" || it.isBlank() }
                        .map { if (it.startsWith("#EXT-X-TARGETDURATION")) "#EXT-X-TARGETDURATION:1" else it }
                    val listed = if (name.endsWith("-1.m3u8")) SEGMENTS else 3 + before
                    val first = lines.indexOfFirst { it.startsWith("#EXTINF") }
                    val kept = lines.take(first + 2 * listed) + if (listed >= SEGMENTS) listOf("#EXT-X-ENDLIST") else emptyList()
                    (kept.joinToString("\n") + "\n").encodeToByteArray()
                }
            }
        }
        val clear = decodeItem(server(protect = false).item("ladder.m3u8", null, lowest))
        assertTrue(clear.pictures.size > 300, "only ${clear.pictures.size} pictures, so the stream was not reloaded")
        val live = server(protect = true)
        assertEquals(clear, decodeItem(live.item("ladder.m3u8", keys(low, high, sound, otherSound), lowest)))
        assertTrue(live.asked.count { it == "ladder-0.m3u8" } > 1, "the playlist was never read again")
    }

    /** A segment that the server is still writing is decrypted fragment by fragment, before the rest of it is there. */
    @Test
    fun aSegmentThatIsStillWrittenPlaysAfterAQualityChange() = runBlocking {
        fun server(protect: Boolean) = Server().also { server ->
            if (protect) {
                server.protect("ladder-0", CencScheme.cbcs, mapOf("vide" to low, "soun" to sound), systems(low))
                server.protect("ladder-1", CencScheme.cbcs, mapOf("vide" to high, "soun" to otherSound), systems(high))
            }
            for (name in listOf("ladder-0.m3u8", "ladder-1.m3u8")) {
                server.text(name, server.read(name).replaceFirst("#EXTINF", "#EXT-X-KITEPLAYER-LATENCY:AHEAD=0,ARRIVING=YES\n#EXTINF"))
            }
        }
        val clear = upAndDown(server(protect = false).item("ladder.m3u8", null, lowest))
        assertEquals(clear, upAndDown(server(protect = true).item("ladder.m3u8", keys(low, high, sound, otherSound), lowest)))
    }

    @Test
    fun theSegmentOptionsOfTheCallerStayBesideTheKeys() = runBlocking {
        val server = Server()
        server.protect("ladder-0", CencScheme.cenc, mapOf("vide" to low, "soun" to sound), systems(low))
        val item = server.item("ladder-0.m3u8", keys(low, sound))
        assertEquals(decodeItem(Server().item("ladder-0.m3u8", null)), decodeItem(item.copy(openOptions = mapOf("seg_format_options" to "use_editlist=1"))))
        val failure = assertFailsWith<PlaybackException> {
            decodeItem(item.copy(openOptions = mapOf("seg_format_options" to "decryption_keys=${low.id}\\=${low.key}")))
        }
        assertTrue(failure.error is PlaybackError.ConfigurationInvalid, "failed with ${failure.error}")
        assertTrue(low.key !in failure.toString() + failure.error, "the key was said")
    }

    @Test
    fun mpegTsAndWebmStayRefusedWithKeys() = runBlocking {
        val server = Server()
        server.text("ts-0.m3u8", server.read("ts-0.m3u8").replaceFirst("#EXTINF", widevine(low) + "\n#EXTINF"))
        server.files["film.webm"] = File(formatMatrixMediaDir()!!, "dash/ondemand-video.webm").readBytes().copyOf(4096)
        server.text("webm.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:2\n${widevine(low)}\n#EXT-X-MAP:URI=\"film.webm\"\n#EXTINF:2,\n0.webm\n#EXT-X-ENDLIST\n")
        for (name in listOf("ts-0.m3u8", "webm.m3u8")) {
            val failure = assertFailsWith<PlaybackException>(name) { openSource(server.item(name, keys(low))) }
            assertEquals(PlaybackError.DrmUnsupported("$BASE$name", "Widevine"), failure.error)
        }
    }

    /** What [item] decodes to, and the protected part that it says follows. */
    private suspend fun start(item: MediaItem): Pair<DecodedItem, ProtectedPart?> {
        var opened: KiteFFmpegSource? = null
        val decoded = decodeItem(item) { source, _ -> opened = source }
        return decoded to opened?.protectedPart
    }

    /** The first five segments of the ladder alone, ten seconds, as [name]. */
    private fun Server.cutAt(name: String, segments: Int = 5) {
        val lines = read(name).trim().lines().filterNot { it == "#EXT-X-ENDLIST" }
        val first = lines.indexOfFirst { it.startsWith("#EXTINF") }
        text(name, lines.take(first + 2 * segments).joinToString("\n", postfix = "\n#EXT-X-ENDLIST\n"))
    }

    /** Puts [lines] before segment number [at] of [name]. */
    private fun Server.before(name: String, at: Int, lines: List<String>) {
        val all = read(name).lines()
        val first = all.indexOfFirst { it.startsWith("#EXTINF") } + 2 * at
        text(name, (all.take(first) + lines + all.drop(first)).joinToString("\n"))
    }

    /** Ten clear seconds and then a protected part: the clear part plays whole, and the source says what follows and where (#1522). */
    @Test
    fun aClearStartPlaysWithoutKeys() = runBlocking {
        for (name in listOf("ts-0.m3u8", "ladder-0.m3u8", "fmp4.m3u8")) {
            val clear = Server().also { if (name == "fmp4.m3u8") it.text(name, it.read(name).cutRanges(5)) else it.cutAt(name) }
            val server = Server()
            if (name == "fmp4.m3u8") server.text(name, server.read(name).beforeRange(5, systems(low))) else server.before(name, 5, systems(low))
            val (decoded, part) = start(server.item(name, null))
            assertEquals(decodeItem(clear.item(name, null)), decoded, name)
            assertEquals(ProtectedPart(10.seconds, PlaybackError.DrmUnsupported("$BASE$name", "Widevine")), part, name)
        }
        assertEquals(null, start(Server().item("ladder-0.m3u8", null)).second)
        // Nothing plays when the first segment is protected.
        val whole = Server().also { it.before("ladder-0.m3u8", 0, systems(low)) }
        val failure = assertFailsWith<PlaybackException> { openSource(whole.item("ladder-0.m3u8", null)) }
        assertEquals(PlaybackError.DrmUnsupported("${BASE}ladder-0.m3u8", "Widevine"), failure.error)
    }

    private fun String.rangeAt(n: Int): Int = lines().let { lines -> lines.indices.filter { lines[it].startsWith("#EXTINF") }[n] }
    private fun String.cutRanges(n: Int) = (lines().take(rangeAt(n)) + "#EXT-X-ENDLIST").joinToString("\n")
    private fun String.beforeRange(n: Int, added: List<String>) = lines().let { it.take(rangeAt(n)) + added + it.drop(rangeAt(n)) }.joinToString("\n")

    /** The clear segments and the protected ones share one initialization, which FFmpeg wants a key for even in the clear. */
    @Test
    fun aClearStartUnderAProtectedInitializationPlays() = runBlocking {
        val clear = decodeItem(Server().also { it.cutAt("ladder-0.m3u8") }.item("ladder-0.m3u8", null))
        for (scheme in listOf(CencScheme.cenc, CencScheme.cbcs)) {
            val server = Server()
            server.protect("ladder-0", scheme, mapOf("vide" to low, "soun" to sound), emptyList())
            for (n in 0 until 5) server.files.remove("ladder-0-$n.m4s")
            server.before("ladder-0.m3u8", 5, systems(low))
            assertEquals(clear, start(server.item("ladder-0.m3u8", null)).first, "$scheme with no keys")
            val (decoded, part) = start(server.item("ladder-0.m3u8", keys(high)))
            assertEquals(clear, decoded, "$scheme with another key")
            assertEquals(ProtectedPart(10.seconds, PlaybackError.DrmKeyMissing("${BASE}ladder-0.m3u8", low.id)), part)
        }
    }

    /** The sound of its own ends with the picture, also when the sound itself stays clear. */
    @Test
    fun soundAndPictureOfAClearStartEndTogether() = runBlocking {
        val demux = DemuxPolicy(maxVideoHeight = 180)
        val clear = decodeItem(Server().also { it.cutAt("tiers-0.m3u8"); it.cutAt("tiers-3.m3u8") }.item("tiers.m3u8", null, demux))
        for (drm in listOf(null, keys(otherSound))) for (protected in listOf(0..4, 0..2)) {
            val server = Server()
            for (n in protected) server.before("tiers-$n.m3u8", 5, systems(low))
            val (decoded, part) = start(server.item("tiers.m3u8", drm, demux))
            assertEquals(clear.pictures, decoded.pictures, "$protected")
            assertEquals(clear.sound.size, decoded.sound.size, "$protected")
            assertEquals(10.seconds, part?.start)
        }
    }

    /** One clear variant and two protected ones, with nothing in the master that tells them apart (#1522). */
    @Test
    fun aMasterPlaysItsClearVariant() = runBlocking {
        val clear = decodeItem(Server().item("ladder-0.m3u8", null))
        for (session in listOf(false, true)) {
            val server = Server()
            for (name in listOf("ladder-1", "ladder-2")) server.before("$name.m3u8", 0, systems(high))
            if (session) server.text("ladder.m3u8", server.read("ladder.m3u8").replace("#EXT-X-VERSION:7", "#EXT-X-VERSION:7\n" + widevine(high).replace("EXT-X-KEY", "EXT-X-SESSION-KEY")))
            // The player would choose the largest.
            val source = openSource(server.item("ladder.m3u8", null))
            assertEquals(listOf(0), source.variants.map { it.index })
            assertEquals(0, source.selectedVariant)
            source.close()
            assertEquals(clear to null, start(server.item("ladder.m3u8", null)))
            // One that plays whole goes before one that only starts clear, and that one before none.
            server.files.remove("ladder-2.m3u8")
            server.before("ladder-2.m3u8", 5, systems(high))
            assertEquals(clear to null, start(server.item("ladder.m3u8", null)))
            server.before("ladder-0.m3u8", 0, systems(high))
            assertEquals(10.seconds, start(server.item("ladder.m3u8", null)).second?.start)
            server.files.remove("ladder-2.m3u8")
            server.before("ladder-2.m3u8", 0, systems(high))
            val failure = assertFailsWith<PlaybackException> { openSource(server.item("ladder.m3u8", null)) }
            assertEquals(PlaybackError.DrmUnsupported("${BASE}ladder.m3u8", "Widevine"), failure.error)
        }
    }

    /**
     * What a stream asks for ahead of FFmpeg, at its open and at a seek (#1850, #1862), stops at the
     * protected part too. A seek to 9 seconds reads on past 10 in a stream that goes on.
     */
    @Test
    fun nothingBehindAProtectedPartIsAskedForAhead() = runBlocking {
        val demux = DemuxPolicy(maxVideoHeight = 180)
        for (name in listOf("ladder-0.m3u8", "ladder.m3u8", "tiers.m3u8")) for (drm in listOf(null, keys(high))) {
            val server = Server()
            val lists = if (name == "tiers.m3u8") 0..3 else 0..2
            for (n in lists) server.before("${name.substringBefore('.').substringBefore('-')}-$n.m3u8", 5, systems(low))
            var sought = 0
            decodeItem(server.item(name, drm, demux)) { source, at ->
                val to = listOf(9_000_000L, 3_000_000L, 9_500_000L, 11_000_000L).getOrNull(sought)
                if (to != null && at >= 0) {
                    sought++
                    try {
                        source.seekToKeyframe(io.github.yuroyami.kiteplayer.Pts(to))
                    } catch (refused: UnsupportedOperationException) {
                        assertEquals(11_000_000L, to, "only the seek past the clear part is refused: $refused")
                    }
                    delay(50)
                }
            }
            assertEquals(4, sought, name)
            val media = server.asked.filter { it.endsWith(".m4s") }
            assertTrue(media.any { it.endsWith("-4.m4s") }, "$name never reached the last clear segment: $media")
            assertEquals(emptyList(), media.filter { it.substringAfterLast('-').substringBefore('.').toInt() >= 5 }, "$name with ${drm != null}")
        }
    }

    /** Playlists, initializations and segments asked for ahead open with the keys, and each header is asked for once. */
    @Test
    fun whatIsAskedForAheadOpensWithTheKeys() = runBlocking {
        val demux = DemuxPolicy(maxVideoHeight = 180)
        suspend fun sought(server: Server, drm: DrmConfig?): DecodedItem {
            val places = mutableListOf(8_000_000L, 2_000_000L, 9_000_000L)
            return decodeItem(server.item("tiers.m3u8", drm, demux)) { source, _ ->
                places.removeFirstOrNull()?.let { source.seekToKeyframe(io.github.yuroyami.kiteplayer.Pts(it)) }
            }
        }
        val clear = sought(Server(), null)
        assertTrue(clear.pictures.isNotEmpty() && clear.sound.isNotEmpty())
        for (scheme in listOf(CencScheme.cenc, CencScheme.cbcs)) {
            val server = Server()
            for (n in 0..2) server.protect("tiers-$n", scheme, mapOf("vide" to low), systems(low))
            server.protect("tiers-3", scheme, mapOf("soun" to sound), systems(sound))
            assertEquals(clear, sought(server, keys(low, sound)), "$scheme")
            for (header in listOf("tiers-0-init.mp4", "tiers-3-init.mp4")) assertEquals(1, server.asked.count { it == header }, "$scheme: $header")
        }
    }

    /** A clear stream is asked for nothing more than before, and for nothing twice. */
    @Test
    fun aClearStreamIsReadAsBefore() = runBlocking {
        val server = Server()
        decodeItem(server.item("ladder.m3u8", null, lowest))
        assertEquals(1, server.asked.count { it == "ladder-0.m3u8" })
        assertEquals(emptyList(), server.asked.filter { it.startsWith("ladder-1") || it.startsWith("ladder-2") })
    }

    /** The playlists of the picture and of its sound are asked for beside each other (#1850). */
    @Test
    fun theSoundOfAnOpenDoesNotWaitForThePicture() = runBlocking {
        val server = Server()
        server.hold = { name -> if (name == "tiers-0.m3u8") withTimeout(5.seconds) { while ("tiers-3.m3u8" !in server.asked) delay(2) } }
        openSource(server.item("tiers.m3u8", null, DemuxPolicy(maxVideoHeight = 180))).close()
        for (list in listOf("tiers.m3u8", "tiers-0.m3u8", "tiers-3.m3u8")) assertEquals(1, server.asked.count { it == list }, list)
    }

    /** A live stream whose list reaches a protected segment plays up to it and ends there. */
    @Test
    fun aLiveStreamEndsWhereItsProtectedPartStarts() = runBlocking {
        // One segment more in each reload. A clear one ends when all are listed.
        fun Server.grow(ends: Boolean) = apply { edit = { name, before, bytes ->
            if (name != "ladder-0.m3u8") bytes else {
                val lines = bytes.decodeToString().lines().filterNot { it.startsWith("#EXT-X-PLAYLIST-TYPE") || it == "#EXT-X-ENDLIST" || it.isBlank() }
                    .map { if (it.startsWith("#EXT-X-TARGETDURATION")) "#EXT-X-TARGETDURATION:1" else it }
                val names = lines.indices.filter { lines[it].endsWith(".m4s") }
                val last = minOf(2 + before, names.lastIndex)
                val end = if (ends && last == names.lastIndex) "\n#EXT-X-ENDLIST\n" else "\n"
                (lines.take(names[last] + 1).joinToString("\n") + end).encodeToByteArray()
            }
        } }
        val clear = decodeItem(Server().also { it.cutAt("ladder-0.m3u8") }.grow(ends = true).item("ladder-0.m3u8", null))
        val server = Server().also { it.before("ladder-0.m3u8", 5, systems(low)) }.grow(ends = false)
        val (decoded, part) = start(server.item("ladder-0.m3u8", null))
        assertEquals(clear, decoded)
        assertTrue(server.asked.count { it == "ladder-0.m3u8" } > 1, "the playlist was never read again")
        assertEquals(null, part?.start)
        assertTrue(part?.error is PlaybackError.DrmUnsupported, "$part")
    }

    /** The player says early where the clear part ends, plays it to its end, and then fails. */
    @Test
    fun thePlayerPlaysTheClearStartAndThenFails() = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val server = Server()
            server.before("ladder-0.m3u8", 2, systems(low))
            withTimeout(30.seconds) { player.open(server.item("ladder-0.m3u8", null)) }
            assertEquals(4.seconds, player.state.value.protectedFrom)
            player.play()
            var last = player.position()
            withTimeout(30.seconds) {
                while (player.state.value.status != PlaybackStatus.Failed) {
                    if (player.state.value.status == PlaybackStatus.Playing) last = player.position()
                    delay(10)
                }
            }
            assertTrue(last > 3500.milliseconds, "the clear part stopped at $last")
            assertEquals(PlaybackError.DrmUnsupported("${BASE}ladder-0.m3u8", "Widevine"), player.state.value.error)
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun aSeekInAProtectedStreamLandsOnTheSamePicture() = runBlocking {
        suspend fun after(item: MediaItem): List<String> {
            var sought = false
            return decodeItem(item) { source, at ->
                if (!sought && at >= 1_000_000) {
                    sought = true
                    source.seekToKeyframe(io.github.yuroyami.kiteplayer.Pts(8_000_000))
                }
            }.pictures.filter { it.substringBefore(' ').toLong() >= 8_000_000 }
        }
        val clear = after(Server().item("ladder.m3u8", null, lowest))
        assertTrue(clear.isNotEmpty())
        val server = Server()
        server.protect("ladder-0", CencScheme.cbcs, mapOf("vide" to low, "soun" to sound), systems(low))
        assertEquals(clear, after(server.item("ladder.m3u8", keys(low, sound), lowest)))
    }

    /** The keys of a stream reach FFmpeg in an option string, and none of it may be said anywhere. */
    @Test
    fun noKeyOfAStreamIsSaid() = runBlocking {
        val said = Collections.synchronizedList(mutableListOf<String>())
        KiteLog.install { tag, message -> said += "$tag $message" }
        FFmpeg.setLogSink(FFmpegLogLevel.Trace) { _, component, message -> said += "$component $message" }
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val server = Server()
            server.protect("ladder-0", CencScheme.cenc, mapOf("vide" to low, "soun" to sound), systems(low))
            server.protect("ladder-1", CencScheme.cenc, mapOf("vide" to high, "soun" to otherSound), systems(high))
            server.text("ladder.m3u8", server.read("ladder.m3u8").replaceAfter("ladder-1.m3u8\n", ""))
            val film = server.item("ladder.m3u8", keys(low, high, sound, otherSound), lowest)
            withTimeout(30.seconds) { player.open(film) }
            said += player.supportBundle()
            said += player.state.value.toString()
            player.play()
            withTimeout(30.seconds) { while (player.state.value.status != PlaybackStatus.Ended) delay(20) }
            val refused = assertFailsWith<PlaybackException> { withTimeout(30.seconds) { player.open(film.copy(drm = keys(low, high))) } }
            said += "$refused ${refused.error}"
            said += player.state.value.toString()
            said += player.supportBundle()
            said += player.warningHistory().toString()
            said += player.diagnosticsDump()
        } finally {
            FFmpeg.setLogSink(sink = null)
            KiteLog.install(null)
            player.closeAndAwait()
        }
        assertTrue(said.size > 100, "only ${said.size} lines were heard, so the test proves nothing")
        assertTrue(said.any { sound.id in it }, "the missing key was named nowhere")
        for (key in listOf(low, high, sound, otherSound)) {
            assertNotEquals("", key.key)
            assertEquals(emptyList(), said.filter { it.contains(key.key, ignoreCase = true) }, "a key was said")
        }
    }

    private companion object {
        const val BASE = "https://cdn.test/hls/"
        const val SEGMENTS = 6
    }
}
