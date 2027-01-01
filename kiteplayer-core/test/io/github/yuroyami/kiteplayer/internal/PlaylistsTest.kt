package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Playlist files as queue items (#490): M3U, PLS and XSPF, and the addresses they name. */
class PlaylistsTest {

    private val songs = listOf("One", "Two", "Three", "Four", "Five")

    private fun expected(base: String) = songs.mapIndexed { index, title -> "$base/${index + 1} $title.mp3" to title }

    private fun read(items: List<MediaItem>?) = items.orEmpty().map { it.uri to it.title }

    @Test
    fun anM3uListWithRelativeEntriesTitlesAndCrlfIsAQueue() {
        val m3u = "#EXTM3U\r\n" + songs.withIndex().joinToString("") { (index, title) ->
            "#EXTINF:180,$title\r\n${index + 1} $title.mp3\r\n"
        }
        assertEquals(expected("/music/album"), read(Playlists.parse(m3u, "/music/album/list.m3u")))
    }

    @Test
    fun thePlsAndXspfFormsOfTheSameListGiveTheSameQueue() {
        val pls = "[playlist]\n" + songs.withIndex().joinToString("") { (index, title) ->
            "File${index + 1}=${index + 1} $title.mp3\nTitle${index + 1}=$title\n"
        } + "NumberOfEntries=5\nVersion=2\n"
        assertEquals(expected("/music/album"), read(Playlists.parse(pls, "/music/album/list.pls")))
        val xspf = """<?xml version="1.0" encoding="UTF-8"?>
            <playlist version="1" xmlns="http://xspf.org/ns/0/"><trackList>
            ${songs.withIndex().joinToString("") { (index, title) -> "<track><location>${index + 1} $title.mp3</location><title>$title</title></track>" }}
            </trackList></playlist>"""
        assertEquals(expected("/music/album"), read(Playlists.parse(xspf, "/music/album/list.xspf")))
    }

    /** A title full of ampersands reads in linear time and keeps them, with references decoded (#862). */
    @Test
    fun anXspfTitleFullOfAmpersandsIsReadWhole() {
        val ampersands = "&".repeat(200_000)
        val xspf = """<?xml version="1.0"?><playlist version="1" xmlns="http://xspf.org/ns/0/"><trackList>""" +
            "<track><location>a.mp3</location><title>$ampersands x;&amp;&#65;&#x42;&bogus;</title></track>" +
            "</trackList></playlist>"
        val items = Playlists.parse(xspf, "/m/list.xspf").orEmpty()
        assertEquals(listOf("$ampersands x;&AB&bogus;"), items.map { it.title })
    }

    @Test
    fun anHlsPlaylistIsNoQueue() {
        assertNull(Playlists.parse("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg0.ts\n", "https://cdn.test/live.m3u8"))
        assertNull(Playlists.parse("<html><body>not found</body></html>", "https://cdn.test/list.m3u"))
    }

    @Test
    fun aListWrittenOnWindowsResolvesItsBackslashes() {
        val m3u = "Disc 1\\01 Intro.mp3\r\n..\\Other\\02 Song.flac\r\n"
        assertEquals(
            listOf("/music/Album/Disc 1/01 Intro.mp3", "/music/Other/02 Song.flac"),
            read(Playlists.parse(m3u, "/music/Album/list.m3u")).map { it.first },
        )
        assertEquals(
            listOf("C:\\Music\\Album\\Disc 1\\01 Intro.mp3", "C:\\Music\\Other\\02 Song.flac"),
            read(Playlists.parse(m3u, "C:\\Music\\Album\\list.m3u")).map { it.first },
        )
    }

    @Test
    fun fileAddressesBecomePathsAndServerAddressesResolveBesideTheList() {
        val m3u = "file:///home/me/Music/A%20Song.mp3\nfile:///C:/Music/B.mp3\nhttps://radio.test/live\n"
        assertEquals(
            listOf("/home/me/Music/A Song.mp3", "C:/Music/B.mp3", "https://radio.test/live"),
            read(Playlists.parse(m3u, "/anywhere/list.m3u")).map { it.first },
        )
        assertEquals(
            listOf("https://host.test/lists/a.mp3", "https://host.test/b.mp3"),
            read(Playlists.parse("a.mp3\n../b.mp3\n", "https://host.test/lists/x.m3u?token=1")).map { it.first },
        )
    }

    @Test
    fun iptvOptionsBecomeTheItemsHeaders() {
        val m3u = "#EXTM3U\n#EXTINF:-1 tvg-name=\"A, B\",Channel One\n#EXTVLCOPT:http-referrer=https://site.test/\n" +
            "#EXTVLCOPT:http-user-agent=Box/1.0\nhttps://tv.test/one.ts\nhttps://tv.test/two.ts\n"
        val items = Playlists.parse(m3u, "https://tv.test/list.m3u").orEmpty()
        assertEquals("Channel One", items[0].title)
        assertEquals(mapOf("Referer" to "https://site.test/", "User-Agent" to "Box/1.0"), items[0].headers)
        assertEquals(emptyMap(), items[1].headers, "the options of one entry carried to the next")
    }

    @Test
    fun anXspfTracksNamesAndEntitiesAreRead() {
        val xspf = """<playlist><trackList><track><title>Rock &amp; Roll</title><creator>Somebody</creator>
            <album>&#x41;lbum</album><location>file:///music/r%26r.ogg</location></track></trackList></playlist>"""
        val item = Playlists.parse(xspf, "/lists/x.xspf").orEmpty().single()
        assertEquals(listOf("/music/r&r.ogg", "Rock & Roll", "Somebody", "Album"), listOf(item.uri, item.title, item.artist, item.album))
    }

    /** An XSPF element is its namespace and local name, whatever prefix spells it (#490). */
    @Test
    fun aPrefixedXspfListIsTheSameListAsAnUnprefixedOne() {
        val plain = """<?xml version="1.0"?><playlist version="1" xmlns="http://xspf.org/ns/0/"><trackList>
            <track><location>song.flac</location><title>Song</title></track></trackList></playlist>"""
        val prefixed = """<?xml version="1.0"?><x:playlist version="1" xmlns:x="http://xspf.org/ns/0/"><x:trackList>
            <x:track><x:location>song.flac</x:location><x:title>Song</x:title></x:track></x:trackList></x:playlist>"""
        val expected = listOf("https://cdn.test/lists/song.flac" to "Song")
        assertEquals(expected, read(Playlists.parse(plain, "https://cdn.test/lists/a.xspf")))
        assertEquals(expected, read(Playlists.parse(prefixed, "https://cdn.test/lists/a.xspf")))
        // An element of another namespace with the same local name is not XSPF's.
        val foreign = """<playlist xmlns="http://xspf.org/ns/0/" xmlns:o="urn:other"><trackList>
            <track><o:location>wrong.flac</o:location><location>right.flac</location></track></trackList></playlist>"""
        assertEquals(listOf("https://cdn.test/lists/right.flac"), read(Playlists.parse(foreign, "https://cdn.test/lists/a.xspf")).map { it.first })
    }

    /** A closing tag in character data, a comment or an extension ends nothing (#490). */
    @Test
    fun closingTagTextInsideCdataCommentsAndExtensionsLosesNoTrack() {
        val xspf = """<playlist xmlns="http://xspf.org/ns/0/"><trackList>
            <track><title><![CDATA[Literal </track> marker]]></title><!-- </track> --><extension application="urn:x">
            <inner><track>not a track</track></inner></extension><location>one.flac</location></track>
            <track><location>two.flac</location></track></trackList></playlist>"""
        val items = Playlists.parse(xspf, "https://cdn.test/lists/a.xspf").orEmpty()
        assertEquals(listOf("https://cdn.test/lists/one.flac", "https://cdn.test/lists/two.flac"), items.map { it.uri })
        assertEquals("Literal </track> marker", items.first().title)
    }

    /** `xml:base` applies to what it holds, the nearest one winning (#490). */
    @Test
    fun xmlBaseIsInheritedAndOverridden() {
        val xspf = """<playlist xmlns="http://xspf.org/ns/0/" xml:base="https://other.test/audio/"><trackList>
            <track><location>song.flac</location></track>
            <track xml:base="../video/"><location>clip.mp4</location></track></trackList></playlist>"""
        assertEquals(
            listOf("https://other.test/audio/song.flac", "https://other.test/video/clip.mp4"),
            read(Playlists.parse(xspf, "https://cdn.test/lists/a.xspf")).map { it.first },
        )
    }

    /** A location is a URI reference, so beside a list on disk its escapes are decoded (#490). */
    @Test
    fun anEscapedLocalLocationNamesTheFileItEscapes() {
        val xspf = """<playlist xmlns="http://xspf.org/ns/0/"><trackList>
            <track><location>My%20Song.flac</location></track>
            <track><location>%C3%89t%C3%A9.flac</location></track></trackList></playlist>"""
        assertEquals(
            listOf("/music/My Song.flac", "/music/\u00c9t\u00e9.flac"),
            read(Playlists.parse(xspf, "/music/list.xspf")).map { it.first },
        )
        // A folder whose own name holds a percent sign keeps it.
        assertEquals(
            listOf("/music/100% hits/My Song.flac"),
            read(Playlists.parse(xspf.replace("<track><location>%C3%89t%C3%A9.flac</location></track>", ""), "/music/100% hits/list.xspf")).map { it.first },
        )
        // An M3U path is a path, so a percent sign in it is the file's own.
        assertEquals(listOf("/music/My%20Song.flac"), read(Playlists.parse("My%20Song.flac\n", "/music/list.m3u")).map { it.first })
    }

    @Test
    fun markupThatIsNotAWellFormedXspfListIsNoList() {
        assertNull(Playlists.parse("<playlist><trackList><track><location>a.flac</location></track>", "/m/a.xspf"))
        assertNull(Playlists.parse("<rss><channel/></rss>", "/m/a.xspf"))
    }

    /** An album ripped to one file with its cue sheet plays as its tracks (#456). */
    @Test
    fun aCueSheetsTracksAreClipsOfItsFile() {
        val cue = """
            REM GENRE Rock
            PERFORMER "The Band"
            TITLE "The Album"
            FILE "The Album.flac" WAVE
              TRACK 01 AUDIO
                TITLE "Opening"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Second Song"
                PERFORMER "A Guest"
                INDEX 00 04:10:00
                INDEX 01 04:12:37
              TRACK 03 AUDIO
                TITLE "Closer"
                INDEX 01 08:03:00
        """.trimIndent()
        val items = Playlists.parse(cue, "/music/The Band/album.cue").orEmpty()
        assertEquals(List(3) { "/music/The Band/The Album.flac" }, items.map { it.uri })
        assertEquals(listOf("Opening", "Second Song", "Closer"), items.map { it.title })
        assertEquals(listOf("The Band", "A Guest", "The Band"), items.map { it.artist })
        assertEquals(List(3) { "The Album" }, items.map { it.album })
        val clips = items.map { it.clip!! }
        // The pregap of track 2, 4:10 to 4:12 and 37 frames, plays at the end of track 1, so the
        // tracks meet at one boundary and no second of the file is left out (#456).
        val second = (4 * 60 + 12).seconds + (37 * 1_000_000 / 75).microseconds
        assertEquals(MediaClip(0.seconds, second), clips[0])
        assertEquals(second, clips[1].start)
        assertEquals(483.seconds, clips[1].end)
        assertEquals(MediaClip(483.seconds, null), clips[2])
        clips.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start, "a gap or an overlap between $a and $b") }
    }

    /** The first track starts at its own INDEX 01, past a pregap before it (#456). */
    @Test
    fun aFirstTracksPregapIsBeforeItsStart() {
        val cue = "FILE a.flac WAVE\nTRACK 01 AUDIO\nINDEX 00 00:00:00\nINDEX 01 00:02:00\nTRACK 02 AUDIO\nINDEX 00 03:00:00\nINDEX 01 03:01:15\n"
        val clips = Playlists.parse(cue, "/m/a.cue").orEmpty().map { it.clip }
        val second = 181.seconds + (15 * 1_000_000 / 75).microseconds
        assertEquals(listOf(MediaClip(2.seconds, second), MediaClip(second, null)), clips)
    }

    /** A time too long to be a disc skips its track and keeps the rest of the sheet (#874). */
    @Test
    fun aCueTimeWithTooManyMinutesSkipsItsTrack() {
        for (minutes in listOf("10000000000000", "153722867280913", "100001")) {
            val cue = "FILE a.flac WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 $minutes:00:00\n" +
                "TRACK 03 AUDIO\nINDEX 01 03:00:00\n"
            val clips = Playlists.parse(cue, "/m/a.cue").orEmpty().map { it.clip }
            assertEquals(listOf(MediaClip(0.seconds, 180.seconds), MediaClip(180.seconds, null)), clips, minutes)
        }
    }

    @Test
    fun aCueSheetOfSeveralFilesEndsEachFilesLastTrackAtItsEnd() {
        val cue = "FILE disc1.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 03:00:00\n" +
            "FILE \"disc 2.wav\" WAVE\nTRACK 03 AUDIO\nINDEX 01 00:00:00\nTRACK 04 MODE1/2352\nINDEX 01 05:00:00\n"
        val items = Playlists.parse(cue, "https://host.test/rips/album.cue").orEmpty()
        assertEquals(
            listOf("https://host.test/rips/disc1.wav", "https://host.test/rips/disc1.wav", "https://host.test/rips/disc 2.wav"),
            items.map { it.uri },
            "a data track was taken for audio",
        )
        assertEquals(listOf(MediaClip(0.seconds, 180.seconds), MediaClip(180.seconds, null), MediaClip(0.seconds, null)), items.map { it.clip })
    }

    @Test
    fun referencesResolveAsRfc3986Says() {
        val base = "http://a/b/c/d;p?q"
        val cases = mapOf(
            "g:h" to "g:h",
            "g" to "http://a/b/c/g",
            "./g" to "http://a/b/c/g",
            "g/" to "http://a/b/c/g/",
            "/g" to "http://a/g",
            "//g" to "http://g",
            "?y" to "http://a/b/c/d;p?y",
            "g?y" to "http://a/b/c/g?y",
            "#s" to "http://a/b/c/d;p?q#s",
            "g#s" to "http://a/b/c/g#s",
            "g?y#s" to "http://a/b/c/g?y#s",
            ";x" to "http://a/b/c/;x",
            "g;x" to "http://a/b/c/g;x",
            "" to "http://a/b/c/d;p?q",
            "." to "http://a/b/c/",
            "./" to "http://a/b/c/",
            ".." to "http://a/b/",
            "../" to "http://a/b/",
            "../g" to "http://a/b/g",
            "../.." to "http://a/",
            "../../" to "http://a/",
            "../../g" to "http://a/g",
            "../../../g" to "http://a/g",
            "../../../../g" to "http://a/g",
            "/./g" to "http://a/g",
            "/../g" to "http://a/g",
            "g." to "http://a/b/c/g.",
            ".g" to "http://a/b/c/.g",
            "g.." to "http://a/b/c/g..",
            "..g" to "http://a/b/c/..g",
            "./../g" to "http://a/b/g",
            "./g/." to "http://a/b/c/g/",
            "g/./h" to "http://a/b/c/g/h",
            "g/../h" to "http://a/b/c/h",
            "g;x=1/./y" to "http://a/b/c/g;x=1/y",
            "g;x=1/../y" to "http://a/b/c/y",
        )
        for ((reference, expected) in cases) {
            assertEquals(expected, resolveUriReference(base, reference), "for \"$reference\"")
        }
    }

    /** A sheet with one file for each track, whose gap stands at the end of the file before (#1149). */
    @Test
    fun aCueSheetWithAFileForEachTrackKeepsEveryTrack() {
        val cue = """
            TITLE "Album"
            FILE "01 One.wav" WAVE
              TRACK 01 AUDIO
                TITLE "One"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Two"
                INDEX 00 03:58:20
            FILE "02 Two.wav" WAVE
                INDEX 01 00:00:00
              TRACK 03 AUDIO
                TITLE "Three"
                INDEX 00 04:10:00
            FILE "03 Three.wav" WAVE
                INDEX 01 00:00:00
        """.trimIndent()
        val items = Playlists.parse(cue, "/music/album.cue").orEmpty()
        assertEquals(
            listOf("/music/01 One.wav" to "One", "/music/02 Two.wav" to "Two", "/music/03 Three.wav" to "Three"),
            items.map { it.uri to it.title },
        )
        assertTrue(items.all { it.album == "Album" })
    }

    /** An IPTV list as Kodi writes it: headers behind a bar, and attributes for each channel (#1258). */
    @Test
    fun anIptvListKeepsItsHeadersAndItsAttributes() {
        val list = "#EXTM3U\n" +
            "#EXTINF:-1 tvg-id=\"one.tv\" tvg-logo=\"https://img.test/one,1.png\" group-title=\"News\",One\n" +
            "https://tv.test/one.m3u8|User-Agent=Box%201.0&Referer=https://tv.test/\n" +
            "#EXTINF:-1,Two\n#EXTGRP:Sport\n#KODIPROP:inputstream.adaptive.manifest_type=mpd\nhttps://tv.test/two.mpd\n" +
            "/music/a|b=c.mp3\n"
        val entries = io.github.yuroyami.kiteplayer.Playlists.entries(list, "https://lists.test/tv.m3u")!!
        val one = entries[0]
        assertEquals("https://tv.test/one.m3u8", one.item.uri)
        assertEquals(mapOf("User-Agent" to "Box 1.0", "Referer" to "https://tv.test/"), one.item.headers)
        assertEquals("One", one.item.title)
        assertEquals(mapOf("tvg-id" to "one.tv", "tvg-logo" to "https://img.test/one,1.png", "group-title" to "News"), one.attributes)
        assertEquals(mapOf("group-title" to "Sport", "inputstream.adaptive.manifest_type" to "mpd"), entries[1].attributes)
        assertEquals(emptyMap(), entries[2].attributes)
        assertEquals("/lists/a|b=c.mp3", io.github.yuroyami.kiteplayer.Playlists.parse("a|b=c.mp3", "/lists/x.m3u")!!.single().uri)
    }

    private fun contents(text: String, base: String) = assertNotNull(Playlists.contents(text, base))

    @Test
    fun anM3uListSaysHowLongEachItemIsAndHowItLooks() {
        val list = "#EXTM3U url-tvg=\"https://guide.test/a.xml,guide/b.xml.gz\" x-tvg-url=\"https://guide.test/a.xml\"\n#PLAYLIST: Evening songs \n#EXTIMG:front.jpg\n" +
            "#EXTINF:215,Artist - One\n#EXTIMG:covers/one.png\none.mp3\n" +
            "#EXTINF:61.5 tvg-logo=\"/logos/two.png\",Two\ntwo.mp3\n" +
            "#EXTINF:-1,Three\n#EXTIMG:front cover\nthree.mp3\n#EXTINF:0,Four\nfour.mp3\nfive.mp3\n#EXTINF:1e999,Six\nsix.mp3\n"
        val read = contents(list, "https://lists.test/m/a.m3u")
        assertEquals("Evening songs", read.title)
        assertEquals("https://lists.test/m/front.jpg", read.artwork)
        assertEquals(listOf("https://guide.test/a.xml", "https://lists.test/m/guide/b.xml.gz"), read.guides)
        assertNull(read.author)
        assertEquals(listOf(215.seconds, 61.5.seconds, null, null, null, 1.seconds), read.entries.map { it.length })
        assertEquals(listOf(215_000L, 61_500L, -1L, -1L, -1L, 1_000L), read.entries.map { it.lengthMillis })
        val pictures = listOf("https://lists.test/m/covers/one.png", "https://lists.test/logos/two.png", null, null, null, null)
        assertEquals(pictures, read.entries.map { it.artwork })
        assertEquals(pictures, read.entries.map { it.item.cover?.uri })
        assertTrue(read.entries.mapNotNull { it.item.cover }.all { it.preferFile }, "the picture in the file wins")
        assertEquals("Artist - One", read.entries.first().item.title)
        assertNull(read.entries.first().item.artist)
        assertEquals(read.entries, Playlists.entries(list, "https://lists.test/m/a.m3u"))
        assertTrue(Playlists.parse(list, "https://lists.test/m/a.m3u").orEmpty().all { it.cover == null })
    }

    @Test
    fun aPictureAboveEachItemIsOfThatItem() {
        fun pictures(list: String) = contents(list, "/m/a.m3u").let { read -> read.artwork to read.entries.map { it.artwork } }
        assertEquals(null to listOf("/m/1.jpg", "/m/2.jpg"), pictures("#EXTM3U\n#EXTIMG:1.jpg\n#EXTINF:1,A\na.mp3\n#EXTIMG:2.jpg\n#EXTINF:1,B\nb.mp3\n"))
        assertEquals(null to listOf("/m/1.jpg", null), pictures("#EXTM3U\n#EXTART:A\n#EXTIMG:1.jpg\na.mp3\nb.mp3\n"))
        assertEquals("/m/l.jpg" to listOf("/m/1.jpg", null), pictures("#EXTM3U\n#EXTIMG:l.jpg\n#EXTINF:1,A\n#EXTIMG:1.jpg\na.mp3\n#EXTINF:1,B\nb.mp3\n"))
        assertEquals("/m/l.jpg" to listOf(null, null), pictures("#EXTM3U\n#EXTALB:C\n#EXTIMG:l.jpg\n#EXTINF:1,A\na.mp3\n#EXTINF:1,B\nb.mp3\n"))
    }

    @Test
    fun aPictureCanHaveAQueryAndAWordIsNone() {
        val list = "#EXTM3U\n#EXTINF:1,A\n#EXTIMG:a.jpg?w=100\na.mp3\n#EXTINF:1,B\n#EXTIMG:/art?id=5\nb.mp3\n" +
            "#EXTINF:-1 tvg-logo=\"N/A\",C\nc.ts\n#EXTINF:-1 tvg-logo=\" logos/d.png \",D\nd.ts\n"
        val pictures = contents(list, "https://lists.test/m/a.m3u").entries.map { it.artwork }
        assertEquals(listOf("https://lists.test/m/a.jpg?w=100", "https://lists.test/art?id=5", null, "https://lists.test/m/logos/d.png"), pictures)
    }

    @Test
    fun aPlsListSaysHowLongEachItemIs() {
        val read = contents("[playlist]\nFile1=a.mp3\nTitle1=A\nLength1=215\nFile2=b.mp3\nLength2=-1\nFile3=c.mp3\n", "/m/a.pls")
        assertEquals(listOf(215.seconds, null, null), read.entries.map { it.length })
    }

    @Test
    fun anXspfListSaysAllThatItHas() {
        val xspf = """<playlist xmlns="http://xspf.org/ns/0/"><title>Mix</title><creator>Somebody</creator><image>mix%20a.jpg</image><trackList>
            <track><location>a.flac</location><duration>271066</duration><image>a.png</image><annotation>Live</annotation></track>
            <track xml:base="https://cdn.test/x/"><location>b.flac</location><duration>0</duration><image>b.png</image></track>
            <track><location>c.flac</location><duration>long</duration></track></trackList></playlist>"""
        val read = contents(xspf, "/m/list.xspf")
        assertEquals(listOf<String?>("Mix", "Somebody", "/m/mix a.jpg"), listOf(read.title, read.author, read.artwork))
        assertEquals(listOf(271_066.milliseconds, null, null), read.entries.map { it.length })
        assertEquals(listOf("/m/a.png", "https://cdn.test/x/b.png", null), read.entries.map { it.artwork })
        assertEquals(mapOf("annotation" to "Live"), read.entries.first().attributes)
    }

    @Test
    fun aCueSheetSaysItsAlbumAndTheLengthsItKnows() {
        val cue = "PERFORMER \"Band\"\nTITLE \"Album\"\nFILE \"a.wav\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 03:00:00\n"
        val read = contents(cue, "/m/a.cue")
        assertEquals(listOf<String?>("Album", "Band"), listOf(read.title, read.author))
        assertEquals(listOf(180.seconds, null), read.entries.map { it.length })
    }

    @Test
    fun aChannelListSaysWhichEntriesAreLive() {
        val list = """#EXTM3U
            #EXTINF:-1 tvg-id="one" group-title="News",One
            http://tv.test:8080/user/word/77
            #EXTINF:-1,Two
            https://tv.test/two.ts?token=a.mp4
            #EXTINF:-1 tvg-id="film",A film
            http://tv.test/movie/user/word/9.mp4
            #EXTINF:-1 tvg-id="hls",Three
            http://tv.test/three.m3u8
            #EXTINF:30 tvg-id="part",Four
            http://tv.test/four.ts
            #EXTINF:-1,A song that is converted as it is sent
            http://music.test/rest/stream?id=5
            #EXTINF:-1 tvg-id="disk",On the disk
            /tv/five.ts
        """.trimIndent()
        assertEquals(listOf(true, true, null, null, null, null, null), contents(list, "/m/tv.m3u").entries.map { it.item.isLive })
    }

    /** A list from a server names what a server may name. A file of the device and a camera beside it are not that. */
    @Test
    fun aListFromAServerNamesNoFileOfTheDevice() {
        val m3u = "#EXTM3U\nfile:///etc/hosts\nhttps://cdn.test/a.mp3\nsmb://nas/film.mkv\nb.mp3\n"
        assertEquals(
            listOf("https://cdn.test/a.mp3", "https://host.test/b.mp3"),
            read(Playlists.parse(m3u, "https://host.test/list.m3u")).map { it.first },
        )
        assertEquals("/etc/hosts", read(Playlists.parse(m3u, "/music/list.m3u")).first().first, "a list on the device still can")
    }

    @Test
    fun aListWithMoreEntriesThanAnyAppShowsIsNoList() {
        assertNull(Playlists.parse("a\n".repeat(300_001), "/music/list.m3u"))
        assertEquals(1_000, Playlists.parse("a\n".repeat(1_000), "/music/list.m3u")?.size)
    }

    @Test
    fun anXspfListOfManyElementsOrAttributesIsNoList() {
        val head = """<playlist version="1" xmlns="http://xspf.org/ns/0/"><trackList><track><location>a.mp3</location>"""
        val tail = "</track></trackList></playlist>"
        assertEquals(1, Playlists.parse(head + tail, "/m/a.xspf")?.size)
        assertNull(Playlists.parse(head + "<a/>".repeat(600_000) + tail, "/m/a.xspf"))
        assertNull(Playlists.parse(head + "<a " + (0 until 200).joinToString(" ") { "b$it=\"\"" } + "/>" + tail, "/m/a.xspf"))
    }
}
