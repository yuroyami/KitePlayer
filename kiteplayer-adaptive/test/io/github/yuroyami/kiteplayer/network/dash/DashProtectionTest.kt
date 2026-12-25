package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.network.StreamKeys
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** What the keys of an item open in a manifest (#1514). */
class DashProtectionTest {

    private val url = "https://cdn.test/film.mpd"
    private val a = "0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a"
    private val b = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"
    private val widevine = """<ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>"""

    private fun id(kid: String) = """<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="$kid"/>"""

    private fun set(kind: String, protection: String, vararg representations: String, container: String = "mp4") =
        """<AdaptationSet mimeType="$kind/$container">$protection""" +
            """<SegmentTemplate media="${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" timescale="1" duration="2"/>""" +
            representations.withIndex().joinToString("") { (n, own) -> """<Representation id="$kind$n" bandwidth="${n + 1}">$own</Representation>""" } + "</AdaptationSet>"

    private fun manifest(vararg sets: String) = DashManifestParser.parse(
        """<MPD type="static" mediaPresentationDuration="PT4S" xmlns:cenc="urn:mpeg:cenc:2013"><Period>${sets.joinToString("")}</Period></MPD>""", url,
    )

    private fun keys(vararg ids: String) = StreamKeys(itemKeysOf(DrmConfig(ids.associateWith { "00112233445566778899aabbccddeeff" }))!!, url)

    private suspend fun offered(manifest: DashManifest, vararg ids: String): List<String> =
        manifest.openedWith(keys(*ids)).also { DashDoor.route(url, it, DashUrlPolicy.Default, Long.MAX_VALUE) }
            .periods.single().adaptationSets.filter { !it.isProtected }.flatMap { set -> set.representations.map { it.id!! } }

    private suspend fun refusal(manifest: DashManifest, vararg ids: String): PlaybackError =
        assertFailsWith<PlaybackException> { offered(manifest, *ids) }.error

    @Test
    fun aRepresentationStatesItsOwnKeyIdOrThatOfItsSet() {
        val dashed = "0A0A0A0A-0A0A-0A0A-0A0A-0A0A0A0A0A0A"
        val sets = manifest(set("video", id(dashed), "", id(b)), set("audio", widevine, "")).periods.single().adaptationSets
        assertEquals(listOf(listOf(a), listOf(b)), sets[0].representations.map { it.protectionKeyIds })
        assertEquals(listOf(emptyList()), sets[1].representations.map { it.protectionKeyIds })
        assertEquals(listOf(a, b), manifest(set("video", id("$dashed $b"), "")).periods.single().adaptationSets.single().representations.single().protectionKeyIds)
    }

    @Test
    fun onlyWhatTheKeysOpenIsOffered() = runTest {
        val film = manifest(set("video", widevine, id(a), id(b)), set("audio", id(a) + widevine, ""))
        assertEquals(listOf("video0", "video1", "audio0"), offered(film, a, b))
        assertEquals(listOf("video0", "audio0"), offered(film, a))
        assertEquals(PlaybackError.DrmKeyMissing(url, a), refusal(film, "0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c"))
        assertEquals(PlaybackError.DrmKeyMissing(url, a), refusal(film, b), "a film is not played with no sound")
        assertEquals(listOf("video0"), offered(manifest(set("video", widevine, "")), b), "a set that states no id may have its key")
        assertSame(film, film.openedWith(null))
    }

    @Test
    fun webmStaysRefusedWithKeys() = runTest {
        assertEquals(PlaybackError.DrmUnsupported(url, "Widevine"), refusal(manifest(set("video", widevine + id(a), "", container = "webm")), a))
    }

    @Test
    fun theKeysAreAskedForByIdOnce() = runTest {
        val asked = mutableListOf<Collection<String>>()
        val late = object : ItemKeys {
            override val known: Map<String, String> = emptyMap()
            override suspend fun keysFor(keyIds: Collection<String>): Map<String, String> {
                asked += keyIds
                return keyIds.associateWith { "00112233445566778899aabbccddeeff" }
            }
        }
        manifest(set("video", id(a), "", "", id(b)), set("audio", id(a), "")).openedWith(StreamKeys(late, url))
        assertEquals(listOf<Collection<String>>(listOf(a), listOf(b)), asked)
    }
}
