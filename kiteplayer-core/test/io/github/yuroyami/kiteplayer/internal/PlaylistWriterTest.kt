package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaylistContents
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.PlaylistFormat
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A queue written as a playlist file reads back as the same items (#1684). */
class PlaylistWriterTest {

    private fun back(items: List<MediaItem>, format: PlaylistFormat, base: String?, readAt: String = base ?: "/elsewhere/x.m3u"): List<MediaItem>? =
        Playlists.parse(Playlists.write(items, format, base), readAt)

    private fun file(uri: String, title: String? = null) = MediaItem(uri, title = title)

    private val names = listOf(
        "/music/album/1 One.mp3", "/music/album/100%25 & more #1.mp3", "/music/album/#hash.mp3", "/music/album/<tag>.mp3",
        "/music/album/ab:cd.mp3", "/music/album/disc 2/Señorita 日本 😀.flac", "/music/other/up.mp3", "/films/far.mkv",
        "/music/album/ends with a space ", "/music/album/a\nb.mp3", "/music/album/back\\slash.mp3", "/music/album/a|b=c.mp3",
        "/music/album/what?.mp3", "/music/album/say \"hi\".mp3",
        "https://example.com/tv/a.m3u8?token=1&x=/a/b#part", "https://example.com/a|b=c.ts", "rtsp://cam.local:554/live",
    )

    @Test
    fun everyAddressReadsBackFromEveryFormatAndPlace() {
        for (format in PlaylistFormat.entries) for (base in listOf(null, "/music/album/list.m3u", "file:///music/album/list.m3u", "/list.m3u", "https://example.com/tv/list.m3u")) {
            for (name in names) {
                // A bar in an address of a server is written as its escape, which names the same thing.
                val expected = if (format != PlaylistFormat.Xspf) name.replace("com/a|b", "com/a%7Cb") else name
                // A list on a server names no file of the device (see `aListFromAServerNamesNoFileOfTheDevice`).
                val kept = if (base?.startsWith("https:") != true || io.github.yuroyami.kiteplayer.internal.mayListFromWeb(name)) listOf(expected) else emptyList()
                assertEquals(kept, back(listOf(file(name)), format, base)?.map { it.uri }, "$format at $base")
            }
        }
    }

    @Test
    fun windowsPathsReadBackToo() {
        val base = "C:\\Music\\Album\\list.m3u"
        for (format in listOf(PlaylistFormat.M3u8, PlaylistFormat.Pls)) {
            for (name in listOf("C:\\Music\\Album\\a b.mp3", "C:\\Music\\b.mp3", "D:\\c.mp3", "\\\\nas\\films\\d.mkv")) {
                assertEquals(listOf(name), back(listOf(file(name)), format, base)?.map { it.uri }, "$format")
            }
        }
        assertTrue("\na b.mp3\n" in Playlists.write(listOf(file("C:\\Music\\Album\\a b.mp3")), base = base))
        assertEquals(listOf("C:/Music/Album/a b.mp3"), back(listOf(file("C:\\Music\\Album\\a b.mp3")), PlaylistFormat.Xspf, base)?.map { it.uri })
    }

    @Test
    fun filesNearTheListAreWrittenRelativeToIt() {
        val items = listOf(file("/music/album/one.mp3"), file("/music/album/2/two.mp3"), file("/music/three.mp3"), file("/films/four.mkv"))
        assertEquals(
            "#EXTM3U\none.mp3\n2/two.mp3\n../three.mp3\n/films/four.mkv\n",
            Playlists.write(items, base = "/music/album/list.m3u8"),
        )
        assertEquals(
            "#EXTM3U\n/music/album/one.mp3\n/music/album/2/two.mp3\n/music/three.mp3\n/films/four.mkv\n",
            Playlists.write(items),
        )
        // VLC would read this one as an address with a fragment, and mpv reads an escape as part of the name.
        assertEquals("#EXTM3U\nfile:///music/album/%231%20One.mp3\n", Playlists.write(listOf(file("/music/album/#1 One.mp3")), base = "/music/album/list.m3u8"))
        // On a server, a path of this disk is no address of the server.
        assertTrue("\nfile:///films/four.mkv\n" in Playlists.write(items, base = "https://example.com/list.m3u8"))
    }

    @Test
    fun theFormatsLookAsOtherPlayersExpectThem() {
        val items = listOf(MediaItem("/m/a b.mp3", title = "A & B", artist = "Someone", clip = MediaClip(0.seconds, 12_500.milliseconds)))
        assertEquals(
            "[playlist]\nFile1=a b.mp3\nTitle1=A & B\nLength1=12.5\nNumberOfEntries=1\nVersion=2\n",
            Playlists.write(items, PlaylistFormat.Pls, "/m/list.pls"),
        )
        assertEquals(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <playlist version="1" xmlns="http://xspf.org/ns/0/">
              <trackList>
                <track>
                  <location>a%20b.mp3</location>
                  <title>A &amp; B</title>
                  <creator>Someone</creator>
                  <duration>12500</duration>
                </track>
              </trackList>
            </playlist>

            """.trimIndent(),
            Playlists.write(items, PlaylistFormat.Xspf, "/m/list.xspf"),
        )
    }

    @Test
    fun aWholeTvListReadsBack() {
        val text = """
            #EXTM3U url-tvg="https://example.com/a.xml,https://example.com/b.xml"
            #PLAYLIST:My channels
            #EXTIMG:https://example.com/list.png
            #EXTINF:-1 tvg-id="one" tvg-logo="logos/1.png" group-title="News, all",Channel "One", the first
            #KODIPROP:inputstreamaddon=inputstream.adaptive
            https://example.com/tv/1.m3u8
            #EXTINF:12.5,A song
            #EXTIMG:covers/2.jpg
            #EXTART:Someone
            #EXTALB:Something
            #EXTVLCOPT:start-time=1.5
            #EXTVLCOPT:stop-time=3
            2.mp3
        """.trimIndent()
        val list = Playlists.contents(text, "https://example.com/tv/list.m3u")!!
        assertEquals(MediaClip(1_500.milliseconds, 3.seconds), list.entries[1].item.clip)
        assertEquals("https://example.com/tv/logos/1.png", list.entries[0].artwork)
        // The logo is written against the new place of the list, so only its spelling differs.
        for ((base, logo) in listOf("https://example.com/tv/other.m3u" to "logos/1.png", null to "https://example.com/tv/logos/1.png")) {
            val written = Playlists.write(list, base = base)
            val expected = list.entries[0].let { it.copy(attributes = it.attributes + ("tvg-logo" to logo)) }
            assertEquals(list.copy(entries = listOf(expected, list.entries[1])), Playlists.contents(written, base ?: "/x/list.m3u"), written)
        }
    }

    @Test
    fun theAuthorAndThePictureOfAnXspfListReadBack() {
        val entry = PlaylistEntry(MediaItem("/m/a.mp3", title = "Tom & <Jerry>\n\"2\"", album = "Ünï"), mapOf("annotation" to "note"), 3.seconds)
        val list = PlaylistContents(listOf(entry), title = "Mine", author = "Me", artwork = "/m/cover.png")
        assertEquals(list, Playlists.contents(Playlists.write(list, PlaylistFormat.Xspf, "/m/list.xspf"), "/m/list.xspf"))
    }

    @Test
    fun theTracksOfACueSheetStayParts() {
        val sheet = "TITLE \"Album\"\nFILE \"album.flac\" WAVE\nTRACK 01 AUDIO\nTITLE \"One\"\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nTITLE \"Two\"\nINDEX 01 03:20:37\n"
        val list = Playlists.contents(sheet, "/m/album.cue")!!
        val again = Playlists.contents(Playlists.write(list, base = "/m/list.m3u"), "/m/list.m3u")!!
        assertEquals(200_493_333.microseconds, again.entries[1].item.clip?.start)
        assertEquals(null, again.entries[1].item.clip?.end)
        assertEquals(list.entries.map { it.item.copy(clip = null) }, again.entries.map { it.item.copy(clip = null) })
        assertEquals(list.entries[0].item.clip, again.entries[0].item.clip)
    }

    @Test
    fun secretsAreWrittenOnlyWhenAsked() {
        val entry = PlaylistEntry(
            MediaItem(
                "https://me:hidden@example.com/a.m3u8",
                headers = mapOf("Referer" to "https://example.com/", "User-Agent" to "Box 1", "Authorization" to "Bearer a&b=c"),
            ),
            mapOf("inputstream.adaptive.license_key" to "hidden", "tvg-id" to "one"),
        )
        val list = PlaylistContents(listOf(entry))
        for (format in PlaylistFormat.entries) {
            val text = Playlists.write(list, format)
            for (secret in listOf("hidden", "Bearer", "Box", "Referer", "referrer")) assertFalse(secret in text, "$format: $text")
            assertEquals("https://example.com/a.m3u8", Playlists.parse(text, "/x/list")!!.single().uri)
        }
        assertEquals(list, Playlists.contents(Playlists.write(list, withSecrets = true), "/x/list.m3u"))
    }

    @Test
    fun aPictureStaysWithItsItem() {
        val places = listOf(
            "/m/list.m3u" to listOf("/m/a.jpg", "/m/covers/abc", "/other/cover"),
            "C:\\M\\list.m3u" to listOf("C:\\M\\covers\\a.png"),
            "https://example.com/tv/list.m3u" to listOf("https://example.com/tv/art?id=5", "https://example.com/tv/a.jpg"),
        )
        for ((base, pictures) in places) for (picture in pictures) for (title in listOf(null, "A")) for (logo in listOf(false, true)) {
            val attributes = if (logo) mapOf("tvg-logo" to picture) else emptyMap()
            val one = PlaylistEntry(MediaItem("https://example.com/tv/1.ts", title = title), attributes, artwork = picture)
            val bare = PlaylistEntry(MediaItem("https://example.com/tv/2.ts"))
            for (entries in listOf(listOf(one), listOf(bare, one), listOf(one, bare))) for (own in listOf(null, "/m/list.jpg")) {
                val again = Playlists.contents(Playlists.write(PlaylistContents(entries, artwork = own), base = base), base)!!
                assertEquals(entries.map { it.artwork }, again.entries.map { it.artwork }, "$picture at $base")
                if (own != null) assertEquals(own.takeUnless { base.startsWith("https:") }, again.artwork, "the picture of the list at $base")
            }
        }
    }

    @Test
    fun songsNamedFileAndTrackAreNoCueSheet() {
        val items = listOf(file("/m/File 1.mp3"), file("/m/Track 2.mp3", "Two"))
        assertEquals(items.map { it.uri }, back(items, PlaylistFormat.M3u8, "/m/list.m3u")?.map { it.uri })
    }

    @Test
    fun headersKeysAndPasswordsInAttributesAreSecretsToo() {
        val item = MediaItem("https://example.com/a.mpd", title = "A")
        val secrets = mapOf(
            "inputstream.adaptive.manifest_headers" to "Authorization=hidden", "inputstream.adaptive.common_headers" to "Cookie=hidden",
            "inputstream.adaptive.drm_legacy" to "org.w3.clearkey|hidden:hidden", "inputstream.adaptive.drm" to "{hidden}",
            "inputstream.adaptive.License_Key" to "hidden", "user-agent" to "hidden", "http-referrer" to "https://hidden/",
        )
        val places = mapOf(
            "catchup-source" to "https://me:hidden@example.com/{utc}",
            "tvg-url" to "https://me:hidden@example.com/a.xml,https://me:hidden@example.com/b.xml",
        )
        val written = Playlists.write(PlaylistContents(listOf(PlaylistEntry(item, secrets + places))))
        assertFalse("hidden" in written, written)
        val kept = mapOf("catchup-source" to "https://example.com/{utc}", "tvg-url" to "https://example.com/a.xml,https://example.com/b.xml")
        assertEquals(kept, Playlists.entries(written, "/x/list.m3u")!!.single().attributes)
        val all = Playlists.write(PlaylistContents(listOf(PlaylistEntry(item, secrets))), withSecrets = true)
        assertEquals(secrets.mapKeys { it.key.lowercase() }, Playlists.entries(all, "/x/list.m3u")!!.single().attributes)
    }

    @Test
    fun theNamesOfKodiStayOnLinesOfTheirOwn() {
        val attributes = mapOf("inputstream" to "inputstream.adaptive", "mimetype" to "application/dash+xml", "tvg-id" to "one")
        val written = Playlists.write(PlaylistContents(listOf(PlaylistEntry(MediaItem("https://example.com/a.mpd"), attributes))))
        assertTrue("\n#KODIPROP:inputstream=inputstream.adaptive\n#KODIPROP:mimetype=application/dash+xml\n" in written, written)
        assertEquals(attributes, Playlists.entries(written, "/x/list.m3u")!!.single().attributes)
    }

    @Test
    fun aMulticastGroupKeepsItsSign() {
        for (format in PlaylistFormat.entries) for (uri in listOf("udp://@239.0.0.1:1234", "rtp://10.0.0.1@232.1.1.1:5000")) {
            assertEquals(listOf(uri), back(listOf(file(uri)), format, null)?.map { it.uri }, "$format")
        }
    }

    @Test
    fun aShareWrittenWithSlashesIsNoFolderOfTheDiskOfTheList() {
        for (format in PlaylistFormat.entries) {
            assertEquals(listOf("//nas/films/a.mkv"), back(listOf(file("file://nas/films/a.mkv")), format, "C:\\M\\list.m3u")?.map { it.uri }, "$format")
        }
    }

    @Test
    fun anItemWithNoAddressGivesNothingToTheNext() {
        val again = Playlists.entries(Playlists.write(listOf(file("", "Nothing"), file("/m/b.mp3"))), "/x/list.m3u")!!
        assertEquals(listOf(null), again.map { it.item.title })
    }

    @Test
    fun textsWithLineBreaksCannotAddLines() {
        val item = MediaItem("/m/a.mp3", title = "one\n#EXTINF:1,two\r\n/etc/passwd", artist = "x\ny")
        for (format in PlaylistFormat.entries) assertEquals(listOf("/m/a.mp3"), back(listOf(item), format, null)?.map { it.uri }, "$format")
        val entry = PlaylistEntry(item, mapOf("group-title" to "a\" tvg-id=\"b\n/etc/passwd"))
        assertEquals(listOf("/m/a.mp3"), Playlists.parse(Playlists.write(PlaylistContents(listOf(entry))), "/x/list.m3u")?.map { it.uri })
    }
}
