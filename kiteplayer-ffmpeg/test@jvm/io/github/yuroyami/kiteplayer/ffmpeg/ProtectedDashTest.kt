package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.network.dash.DashDoor
import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * DASH presentations under Common Encryption with the keys of their item (#1514). [Mp4Encryptor]
 * protects the segments of `testmedia/hls/tiers`, so each presentation must decode to exactly what
 * the same one in the clear does.
 */
class ProtectedDashTest {

    private val low = ContentKey("9eb4050de44b4802932e27d75083e266", "166634c675823c235a4a9446fad52e4d")
    private val high = ContentKey("11111111111111111111111111111111", "00112233445566778899aabbccddeeff")
    private val sound = ContentKey("0c0a0fe1d2c3b4a5968778695a4b3c2d", "f0e1d2c3b4a5968778695a4b3c2d1e0f")
    private val otherSound = ContentKey("22222222222222222222222222222222", "ffeeddccbbaa99887766554433221100")

    private fun keys(vararg keys: ContentKey) = DrmConfig(keys.associate { it.id to it.key })

    private fun clip(name: String): ByteArray {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        return File(dir, name).also { requireTestMedia(it.isFile, "testmedia is missing $name; run scripts/testmedia.sh") }.readBytes()
    }

    /** One of the files `tiers-N` as a representation: [n], under [name] in the manifest, with [key] or in the clear. */
    private class Tier(val n: Int, val name: String, val key: ContentKey?, val scheme: CencScheme = CencScheme.cenc, val states: Boolean = true)

    /** A server in memory that holds one manifest and the segments of its tiers. */
    private inner class Server(private val manifest: (fetched: Int) -> String) {
        val files = HashMap<String, ByteArray>()
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun with(vararg tiers: Tier) = apply {
            for (tier in tiers) {
                val init = clip("hls/tiers-${tier.n}-init.mp4")
                val encryptor = tier.key?.let { Mp4Encryptor(tier.scheme, mapOf("vide" to it, "soun" to it)) }
                files["${tier.name}-init.mp4"] = encryptor?.encrypt(init) ?: init
                for (n in 0 until SEGMENTS) {
                    val segment = clip("hls/tiers-${tier.n}-$n.m4s")
                    files["${tier.name}-$n.m4s"] = encryptor?.encryptFragments(segment, init) ?: segment
                }
            }
        }

        fun item(drm: DrmConfig?, demux: DemuxPolicy = DemuxPolicy()) = MediaItem(
            "${BASE}film.mpd",
            io = {
                val manifest = open("${BASE}film.mpd")!!
                assertNotNull(
                    DashDoor.readerIfManifest(
                        io = manifest, peek = { manifest.bytes.copyOf(it) }, open = ::open, dateOf = { null }, itemKeys = itemKeysOf(drm),
                    ),
                )
            },
            demux = demux,
            drm = drm,
        )

        private fun open(address: String): Answer? {
            val name = address.removePrefix(BASE)
            val before = synchronized(asked) { asked.count { it == name }.also { asked += name } }
            return Answer(address, if (name == "film.mpd") manifest(before).encodeToByteArray() else files[name] ?: return null)
        }
    }

    private class Answer(override val location: String, val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true
        override val contentType: String? get() = if (location.endsWith(".mpd")) "application/dash+xml" else null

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

        override fun close() = Unit
    }

    private fun mpd(length: Int, periods: String) =
        """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" type="static" mediaPresentationDuration="PT${length}S">$periods</MPD>"""

    private fun protection(tier: Tier) = if (tier.key == null) "" else {
        val id = tier.key.id.uppercase().let { "${it.take(8)}-${it.substring(8, 12)}-${it.substring(12, 16)}-${it.substring(16, 20)}-${it.drop(20)}" }
        (if (tier.states) """<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="${tier.scheme}" cenc:default_KID="$id"/>""" else "") +
            """<ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>"""
    }

    /** A Period of [seconds] with [pictures] in one set and [sounds] in another. */
    private fun period(id: String, seconds: Int, pictures: List<Tier>, sounds: List<Tier>): String {
        fun set(kind: String, tiers: List<Tier>, attributes: (Tier) -> String) = if (tiers.isEmpty()) "" else
            """<AdaptationSet contentType="$kind" mimeType="$kind/mp4">""" +
                """<SegmentTemplate timescale="1" duration="2" startNumber="0" initialization="${'$'}RepresentationID${'$'}-init.mp4" media="${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s"/>""" +
                tiers.joinToString("") { """<Representation id="${it.name}" ${attributes(it)}>${protection(it)}</Representation>""" } + "</AdaptationSet>"
        return """<Period id="$id" duration="PT${seconds}S">""" +
            set("video", pictures) { """codecs="avc1.42c01e" bandwidth="${300_000 * (it.n + 1)}" width="${320 shl it.n}" height="${180 shl it.n}"""" } +
            set("audio", sounds) { """codecs="mp4a.40.2" bandwidth="64000" audioSamplingRate="48000"""" } + "</Period>"
    }

    /** One Period of two pictures and one sound, each with the key given or in the clear. */
    private fun film(first: ContentKey?, second: ContentKey?, its: ContentKey?, scheme: CencScheme = CencScheme.cenc, states: Boolean = true): Server {
        val pictures = listOf(Tier(0, "p0", first, scheme, states), Tier(1, "p1", second, scheme, states))
        // FFmpeg reads the last bytes of `cens` sound as the standard does not, so that one stays clear.
        val voice = Tier(3, "s", its.takeIf { scheme != CencScheme.cens }, scheme, states)
        return Server { mpd(12, period("0", 12, pictures, listOf(voice))) }.with(pictures[0], pictures[1], voice)
    }

    /** Decodes [item], whose picture changes to the second in the second segment and back in the fourth. */
    private suspend fun upAndDown(item: MediaItem): DecodedItem {
        var moves = 0
        val decoded = decodeItem(item) { source, at ->
            if (moves == 0 && at >= 3_000_000) assertTrue(source.switchVariant(1), "the quality did not go up in place").also { moves++ }
            if (moves == 1 && at >= 7_000_000) assertTrue(source.switchVariant(0), "the quality did not go down in place").also { moves++ }
        }
        assertEquals(2, moves)
        return decoded
    }

    private val lowest = DemuxPolicy(maxVideoHeight = 180)

    @Test
    fun everySchemeChangesItsQualityInPlaceWithAKeyForEach() = runBlocking {
        val clear = upAndDown(film(null, null, null).item(null, lowest))
        assertEquals(2, clear.pictures.map { it.split(' ')[1] }.distinct().size, "the clear film does not change its picture size")
        assertTrue(clear.sound.isNotEmpty())
        for (scheme in CencScheme.entries) for (states in listOf(true, false)) {
            val server = film(low, high, sound, scheme, states)
            assertEquals(clear, upAndDown(server.item(keys(low, high, sound), lowest)), "$scheme, with stated ids: $states")
            assertEquals(1, server.asked.count { it == "film.mpd" }, "the film opened again")
        }
    }

    @Test
    fun aRepresentationWithoutItsKeyIsNotOffered() = runBlocking {
        val server = film(low, high, sound)
        val source = openSource(server.item(keys(low, sound)))
        assertEquals(1, source.variants.size)
        source.close()
        assertEquals(decodeItem(film(null, null, null).item(null, lowest)), decodeItem(server.item(keys(low, sound))))
        suspend fun missing(server: Server, vararg given: ContentKey) =
            assertFailsWith<PlaybackException> { openSource(server.item(keys(*given))).close() }.error
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}film.mpd", low.id), missing(server, otherSound))
        // A film never plays with no sound because the key of its sound is not there.
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}film.mpd", sound.id), missing(server, low, high))
        assertEquals(PlaybackError.DrmKeyMissing("${BASE}film.mpd", low.id), missing(film(low, low, null, states = false), otherSound))
        val refused = assertFailsWith<PlaybackException> { openSource(server.item(null)).close() }.error
        assertEquals(PlaybackError.DrmUnsupported("${BASE}film.mpd", "Widevine"), refused)
    }

    /** A clear advertisement between two protected Periods, and a protected one in a clear film, each Period with keys of its own. */
    @Test
    fun clearAndProtectedPeriodsPlayJoined() = runBlocking {
        fun joined(scheme: CencScheme, film: Boolean, ad: Boolean): Server {
            fun Tier.or(protect: Boolean) = if (protect && !(scheme == CencScheme.cens && n > 2)) this else Tier(n, name, null)
            val a = listOf(Tier(0, "a0", low, scheme).or(film), Tier(1, "a1", high, scheme).or(film))
            val aSound = Tier(3, "as", sound, scheme).or(film)
            val b = listOf(Tier(0, "b0", high, scheme).or(ad), Tier(1, "b1", low, scheme).or(ad))
            val bSound = Tier(3, "bs", otherSound, scheme).or(ad)
            val c = listOf(Tier(0, "c0", high, scheme).or(film), Tier(1, "c1", low, scheme).or(film))
            val cSound = Tier(3, "cs", otherSound, scheme).or(film)
            return Server { mpd(12, period("a", 4, a, listOf(aSound)) + period("b", 4, b, listOf(bSound)) + period("c", 4, c, listOf(cSound))) }
                .with(*(a + aSound + b + bSound + c + cSound).toTypedArray())
        }
        val clear = upAndDown(joined(CencScheme.cenc, film = false, ad = false).item(null, lowest))
        assertTrue(clear.pictures.size > 300, "only ${clear.pictures.size} pictures")
        val all = keys(low, high, sound, otherSound)
        for (scheme in CencScheme.entries) {
            assertEquals(clear, upAndDown(joined(scheme, film = true, ad = false).item(all, lowest)), "a clear part in a $scheme film")
            assertEquals(clear, upAndDown(joined(scheme, film = false, ad = true).item(all, lowest)), "a $scheme part in a clear film")
            assertEquals(clear, upAndDown(joined(scheme, film = true, ad = true).item(all, lowest)), "all in $scheme")
        }
    }

    /** A clear Period of ten seconds before a protected one plays, and the source says what follows (#1522). */
    @Test
    fun aClearPeriodPlaysBeforeAProtectedOne() = runBlocking {
        fun film(protected: Boolean): Server {
            val a = Tier(0, "a", null)
            val aSound = Tier(3, "as", null)
            val b = Tier(0, "b", low)
            val bSound = Tier(3, "bs", sound)
            val rest = if (protected) period("b", 10, listOf(b), listOf(bSound)) else ""
            return Server { mpd(if (protected) 20 else 10, period("a", 10, listOf(a), listOf(aSound)) + rest) }.with(a, aSound, b, bSound)
        }
        val clear = decodeItem(film(protected = false).item(null))
        for ((drm, error) in listOf(
            null to PlaybackError.DrmUnsupported("${BASE}film.mpd", "Widevine"),
            keys(high, sound) to PlaybackError.DrmKeyMissing("${BASE}film.mpd", low.id),
            // A film never plays on with no sound because the key of its sound is not there.
            keys(low) to PlaybackError.DrmKeyMissing("${BASE}film.mpd", sound.id),
        )) {
            var part: ProtectedPart? = null
            val server = film(protected = true)
            assertEquals(clear, decodeItem(server.item(drm)) { source, _ -> part = source.protectedPart })
            assertEquals(ProtectedPart(10.seconds, error), part)
            assertEquals(emptyList(), server.asked.filter { it.startsWith("b") }, "the protected Period was asked for")
        }
        assertTrue(decodeItem(film(protected = true).item(keys(low, sound))).pictures.size > clear.pictures.size)
    }

    /** Decodes [item] with a seek to each of [places] seconds in turn. */
    private suspend fun sought(item: MediaItem, vararg places: Int): DecodedItem {
        val left = places.toMutableList()
        return decodeItem(item) { source, _ ->
            left.removeFirstOrNull()?.let {
                source.seekToKeyframe(Pts(it * 1_000_000L))
                delay(50)
            }
        }
    }

    /** What a seek asks for ahead of FFmpeg (#1862) opens with the keys, and each header is asked for once (#1861). */
    @Test
    fun aSeekReadsAheadWithTheKeys() = runBlocking {
        val clear = sought(film(null, null, null).item(null, DemuxPolicy(maxVideoHeight = 180)), 8, 2, 9)
        assertTrue(clear.pictures.isNotEmpty() && clear.sound.isNotEmpty())
        for (scheme in listOf(CencScheme.cenc, CencScheme.cbcs)) {
            val server = film(low, high, sound, scheme)
            assertEquals(clear, sought(server.item(keys(low, high, sound), DemuxPolicy(maxVideoHeight = 180)), 8, 2, 9), "$scheme")
            for (header in listOf("p0-init.mp4", "s-init.mp4")) assertEquals(1, server.asked.count { it == header }, "$scheme: $header")
        }
    }

    /** A seek to the last clear second reads on for a moment, and the protected Period after it stays unread. */
    @Test
    fun aSeekBeforeAProtectedPeriodAsksForNothingOfIt() = runBlocking {
        val clear = listOf(Tier(0, "a", null), Tier(3, "as", null))
        val rest = listOf(Tier(0, "b", low), Tier(3, "bs", sound))
        val server = Server { mpd(20, period("a", 10, clear.take(1), clear.drop(1)) + period("b", 10, rest.take(1), rest.drop(1))) }
            .with(*(clear + rest).toTypedArray())
        val past = runCatching { sought(server.item(null), 9, 3, 9, 11) }.exceptionOrNull()
        assertTrue(past == null || past is UnsupportedOperationException, "$past")
        assertTrue("a-4.m4s" in server.asked, "the last clear segment was never read")
        assertEquals(emptyList(), server.asked.filter { it.startsWith("b") })
    }

    /** A live manifest that is read again keeps the keys, and offers the same representations. */
    @Test
    fun aLiveFilmKeepsPlayingAcrossItsReloads() = runBlocking {
        val started = Instant.now().minusSeconds(60)
        fun live(protect: Boolean): Server {
            val picture = Tier(0, "p0", low.takeIf { protect })
            val other = Tier(1, "p1", high.takeIf { protect })
            val voice = Tier(3, "s", sound.takeIf { protect })
            fun set(kind: String, codecs: String, tiers: List<Tier>, listed: Int) = """<AdaptationSet id="$kind" contentType="$kind" mimeType="$kind/mp4">""" +
                """<SegmentTemplate timescale="1" startNumber="0" initialization="${'$'}RepresentationID${'$'}-init.mp4" media="${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s">""" +
                """<SegmentTimeline><S t="0" d="2" r="${listed - 1}"/></SegmentTimeline></SegmentTemplate>""" +
                tiers.joinToString("") { """<Representation id="${it.name}" codecs="$codecs" bandwidth="${300_000 * (it.n + 1)}" ${if (it.n < 2) """width="${320 shl it.n}" height="${180 shl it.n}"""" else ""}>${protection(it)}</Representation>""" } +
                "</AdaptationSet>"
            return Server { fetched ->
                val listed = minOf(3 + fetched, SEGMENTS)
                val head = if (listed < SEGMENTS) """type="dynamic" minimumUpdatePeriod="PT1S" availabilityStartTime="$started"""" else """type="static" mediaPresentationDuration="PT12S""""
                """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" $head><Period id="0" start="PT0S">""" +
                    set("video", "avc1.42c01e", listOf(picture, other), listed) + set("audio", "mp4a.40.2", listOf(voice), listed) + "</Period></MPD>"
            }.with(picture, other, voice)
        }
        fun List<String>.hashes() = map { it.substringAfter(' ') }
        val whole = decodeItem(film(null, null, null).item(null, lowest)).pictures.hashes()
        // The second picture has no key, so each reload has to leave it out again.
        val server = live(protect = true)
        val pictures = decodeItem(server.item(keys(low, sound), lowest)).pictures.hashes()
        assertTrue(server.asked.count { it == "film.mpd" } > 1, "the manifest was never read again")
        assertTrue(pictures.size >= 120, "only ${pictures.size} pictures")
        assertEquals(whole.takeLast(pictures.size), pictures)
    }

    /** A manifest that names one whole MP4 file, with no index of its fragments, plays that file. */
    @Test
    fun aSingleProtectedFilePlays() = runBlocking {
        fun server(file: String, key: ContentKey?) = Server {
            mpd(2, """<Period><AdaptationSet contentType="video" mimeType="video/mp4">${protection(Tier(0, "", key))}""" +
                """<Representation id="v" bandwidth="1" codecs="avc1.42c00d,mp4a.40.2"><BaseURL>film.mp4</BaseURL></Representation></AdaptationSet></Period>""")
        }.apply { files["film.mp4"] = clip(file) }
        assertEquals(decodeItem(server("protected-clear.mp4", null).item(null)), decodeItem(server("protected.mp4", low).item(keys(low))))
    }

    /** What FFmpeg's own muxer protects, with one key for the picture and the sound. */
    @Test
    fun aFilmThatFfmpegProtectedPlaysAsItsClearTwin() = runBlocking {
        fun server(name: String) = Server { clip("dash/$name.mpd").decodeToString() }.apply {
            for (track in 0..1) for (n in listOf("init", "1", "2", "3", "4", "5", "6")) {
                val file = "$name-$track-$n.m4s"
                files[file] = clip("dash/$file")
            }
        }
        assertEquals(decodeItem(server("protected-clear").item(null)), decodeItem(server("protected").item(keys(low))))
    }

    private companion object {
        const val BASE = "https://cdn.test/dash/"
        const val SEGMENTS = 6
    }
}
