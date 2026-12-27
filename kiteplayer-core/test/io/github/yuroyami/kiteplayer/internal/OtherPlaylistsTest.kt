@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The lists of Windows Media Player and iTunes, and JSPF (#1880). */
class OtherPlaylistsTest {

    @Test
    fun anAsxListOfAStation() {
        val asx = """
            <ASX version="3.0">
              <Title>Radio & Friends</Title>
              <!-- <Entry><Ref href="http://hidden.test/"/></Entry> -->
              <Entry>
                <Title>Live &amp; loud</Title>
                <AUTHOR>The Station</author>
                <Ref href="http://a.test/live?x=1&y=2" />
                <REF HREF='http://b.test/live'/>
              </Entry>
              <entry>
                <ref href = jingle.mp3/>
                <duration value="00:01:30.5"/><starttime value="5"/>
              <entry><title>Unclosed<ref href="mms://c.test/live">
              <entryref href="more.asx"/>
            </ASX>
        """.trimIndent()
        val list = Playlists.contents(asx, "http://radio.test/lists/listen.asx")!!
        assertEquals("Radio & Friends", list.title)
        assertEquals(
            listOf("http://a.test/live?x=1&y=2", "http://radio.test/lists/jingle.mp3", "http://radio.test/lists/more.asx", "mms://c.test/live").toSet(),
            list.entries.map { it.item.uri }.toSet(),
        )
        assertEquals("Live & loud" to "The Station", list.entries[0].item.let { it.title to it.artist })
        assertEquals(90_500.milliseconds, list.entries[1].length)
        assertEquals(MediaClip(5.seconds), list.entries[1].item.clip)
        assertEquals("Unclosed", list.entries.single { it.item.uri.startsWith("mms") }.item.title)
    }

    @Test
    fun anAsxListKeepsItsOrderAndItsWholeTitles() {
        val asx = """<asx><title>I <3 radio</title>
            <entry><title>Rock <![CDATA[& roll]]></title><base href="http://one.test/"/><ref href="1.mp3">
            <entryref href="2.asx"/>
            <entry><ref href="3.mp3"/></entry></asx>"""
        val list = Playlists.contents(asx, "http://radio.test/listen.asx")!!
        assertEquals("I <3 radio", list.title)
        assertEquals("Rock & roll", list.entries[0].item.title)
        assertEquals(listOf("http://one.test/1.mp3", "http://radio.test/2.asx", "http://radio.test/3.mp3"), list.entries.map { it.item.uri })
        assertEquals("A <3 B", Playlists.contents("<?wpl version=\"1.0\"?><smil><head><title>A <3 B</title></head></smil>", "/m/x.wpl")?.title)
    }

    @Test
    fun theOlderFormOfAsx() {
        val text = "[Reference]\r\nRef1=http://a.test/live?MSWMExt=.asf\r\nRef2=http://b.test/live\r\n"
        assertEquals(listOf("http://a.test/live?MSWMExt=.asf", "http://b.test/live"), Playlists.parse(text, "http://a.test/x")?.map { it.uri })
    }

    @Test
    fun aWplListOfWindowsMediaPlayer() {
        val wpl = """
            <?wpl version="1.0"?>
            <smil>
                <head>
                    <meta name="Generator" content="Microsoft Windows Media Player -- 12.0.19041.1266"/>
                    <meta name="ItemCount" content="2"/>
                    <title>Dinner &amp; dance</title>
                </head>
                <body><seq>
                        <media src="..\Album\01 Café.mp3" tid="{1}"/>
                        <media src="C:\Music\Tom &apos;n&apos; Jerry.wma"/>
                </seq></body>
            </smil>
        """.trimIndent()
        val list = Playlists.contents(wpl, "/music/Playlists/dinner.wpl")!!
        assertEquals("Dinner & dance", list.title)
        assertEquals(listOf("/music/Album/01 Café.mp3", "C:\\Music\\Tom 'n' Jerry.wma"), list.entries.map { it.item.uri })
    }

    @Test
    fun aZplListNamesItsSongs() {
        val zpl = """<?zpl version="2.0"?><smil><head><title>Mix</title></head><body><seq>
            <media src="a.mp3" albumTitle="Album" albumArtist="Band" trackTitle="Song" trackArtist="Singer" duration="215000" /></seq></body></smil>"""
        val entry = Playlists.contents(zpl, "/m/mix.zpl")!!.entries.single()
        assertEquals(listOf("Song", "Singer", "Album"), entry.item.let { listOf(it.title, it.artist, it.album) })
        assertEquals(215.seconds, entry.length)
    }

    @Test
    fun anItunesListKeepsItsOrder() {
        fun song(id: Int, name: String, more: String) =
            "<key>$id</key><dict><key>Track ID</key><integer>$id</integer><key>Name</key><string>$name</string>$more</dict>"
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple Computer//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict>
            <key>Major Version</key><integer>1</integer><key>Show Content Ratings</key><true/>
            <key>Tracks</key><dict>
            ${song(10, "One &#38; only", "<key>Artist</key><string>Band</string><key>Album</key><string>First</string><key>Total Time</key><integer>201500</integer><key>Location</key><string>file://localhost/Users/me/Music/01%20One%20%26.mp3</string>")}
            ${song(12, "Two", "<key>Start Time</key><integer>2000</integer><key>Location</key><string>file:///C:/Music/Two.m4a</string>")}
            ${song(14, "Only on a server", "<key>Track Type</key><string>Remote</string>")}
            </dict>
            <key>Playlists</key><array><dict><key>Name</key><string>Mine</string><key>Playlist Items</key><array>
            <dict><key>Track ID</key><integer>12</integer></dict><dict><key>Track ID</key><integer>14</integer></dict>
            <dict><key>Track ID</key><integer>10</integer></dict></array></dict></array>
            </dict></plist>"""
        val list = Playlists.contents(xml, "/Users/me/list.xml")!!
        assertEquals("Mine", list.title)
        assertEquals(listOf("C:/Music/Two.m4a", "/Users/me/Music/01 One &.mp3"), list.entries.map { it.item.uri })
        assertEquals(MediaClip(2.seconds), list.entries[0].item.clip)
        assertEquals(listOf("One & only", "Band", "First"), list.entries[1].item.let { listOf(it.title, it.artist, it.album) })
        assertEquals(201_500.milliseconds, list.entries[1].length)
        assertNull(Playlists.parse("""<plist version="1.0"><dict><key>Name</key><string>x</string></dict></plist>""", "/x"))
    }

    @Test
    fun aJspfListSaysWhatXspfSays() {
        val json = """
            {"playlist": {"title": "Weekly", "creator": "someone", "image": "https://e.test/w.jpg", "track": [
              {"location": ["a%20b.mp3", "other.mp3"], "title": "A \u0026 B", "creator": "Band", "album": "First", "duration": 12500, "annotation": "note"},
              {"title": "no address", "identifier": "https://musicbrainz.org/recording/1"},
              {"location": "https://e.test/c.mp3"}]}}
        """.trimIndent()
        val xspf = """<playlist version="1" xmlns="http://xspf.org/ns/0/"><title>Weekly</title><creator>someone</creator><image>https://e.test/w.jpg</image><trackList>
            <track><location>a%20b.mp3</location><title>A &amp; B</title><creator>Band</creator><album>First</album><duration>12500</duration><annotation>note</annotation></track>
            <track><location>https://e.test/c.mp3</location></track></trackList></playlist>"""
        for (base in listOf("/m/list", "https://e.test/lists/1")) {
            assertEquals(Playlists.contents(xspf, base), Playlists.contents(json, base))
            assertEquals(Playlists.contents(xspf, base), Playlists.contents("[$json]", base))
        }
    }

    @Test
    fun jsonAndOtherMarkupIsNoList() {
        for (text in listOf("{\"error\": \"gone\"}", "{broken", "[{\"a\":1}]", "<html><body>x</body></html>", "<smil><body><video src=\"a\"/></body></smil>", "<rss/>", "<")) {
            assertNull(Playlists.contents(text, "/x/list.m3u"), text)
        }
    }

    @Test
    fun hostileFilesEndSoon() {
        val started = TimeSource.Monotonic.markNow()
        val many = 200_000
        val texts = listOf(
            "<asx>" + "<entry>".repeat(many), "<asx>" + "<ref href=\"x".repeat(many), "<asx>" + "<ref a='".repeat(many), "<asx>" + "&".repeat(many),
            "<asx>" + "<".repeat(many), "<asx>" + "<!".repeat(many), "<asx" + " a".repeat(many), "<smil>" + "</".repeat(many),
            "<plist>" + "<dict><key>a</key>".repeat(many), "<plist>" + "<array>".repeat(many), "<plist><dict>" + "<key>".repeat(many),
            "{\"playlist\":".repeat(many), "[{" + "\"a\":[{".repeat(many), "<asx><![CDATA[".repeat(many), "<a>".repeat(many),
        )
        for (text in texts) Playlists.contents(text, "/x/list")
        assertTrue(started.elapsedNow() < 30.seconds, "${started.elapsedNow()}")
    }

    @Test
    fun theFirstBytesOfAListAreKnown() {
        for (text in listOf(
            "\uFEFF<ASX version=\"3.0\">", "<?wpl version=\"1.0\"?>\n<smil>", "<?xml version=\"1.0\"?>\n<playlist version=\"1\" xmlns=\"http://xspf.org/ns/0/\">",
            "{\"playlist\": {", "[ {\"playlist\": {", "[Reference]\nRef1=http://a.test/",
        )) assertTrue(startsLikeMarkupList(text.encodeToByteArray()), text)
        for (text in listOf("<!DOCTYPE html><p>an <asx> tag", "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\">", "{\"a\":1}", "#EXTM3U", "", "0&²u")) {
            assertFalse(startsLikeMarkupList(text.encodeToByteArray()), text)
        }
    }
}
