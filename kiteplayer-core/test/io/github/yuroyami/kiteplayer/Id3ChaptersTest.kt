package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.id3Chapters
import io.github.yuroyami.kiteplayer.internal.id3Texts
import io.github.yuroyami.kiteplayer.internal.readChapterList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** The links and the pictures inside the chapter frames of an ID3 tag, and the hidden chapters of a list (#1730). */
class Id3ChaptersTest {
    private val picture = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0, 7, 0, 0)

    private fun text(value: String) = value.encodeToByteArray()

    private fun four(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

    private fun seven(value: Int) = ByteArray(4) { ((value ushr (21 - 7 * it)) and 0x7F).toByte() }

    private fun frame(id: String, body: ByteArray, version: Int, format: Int = 0) =
        text(id) + (if (version == 4) seven(body.size) else four(body.size)) + byteArrayOf(0, format.toByte()) + body

    private fun chapter(start: Int, end: Int, version: Int, vararg parts: ByteArray) =
        frame("CHAP", text("chp\u0000") + four(start) + four(end) + ByteArray(8) { -1 } + parts.fold(ByteArray(0)) { all, part -> all + part }, version)

    private fun tag(version: Int, frames: ByteArray, flags: Int = 0) =
        text("ID3") + byteArrayOf(version.toByte(), 0, flags.toByte()) + seven(frames.size) + frames

    private fun title(value: String, version: Int) = frame("TIT2", byteArrayOf(3) + text(value), version)

    private fun apic(data: ByteArray, version: Int, type: String = "image/jpeg") =
        frame("APIC", byteArrayOf(0) + text("$type\u0000") + byteArrayOf(3) + text("front\u0000") + data, version)

    @Test
    fun bothVersionsGiveTheLinkAndThePicture() {
        for (version in 3..4) {
            val link = frame("WXXX", byteArrayOf(1, -1, -2, 'a'.code.toByte(), 0, 0, 0) + text("https://example.com/a"), version)
            val bytes = tag(
                version,
                title("Show", version) + chapter(0, 5000, version, title("One", version), link, apic(picture, version)) +
                    chapter(5000, 9000, version, title("Two", version)),
            )
            val (one, two) = id3Chapters(bytes)
            assertEquals(listOf(0L, 5000L), listOf(one.startMs, one.endMs))
            assertEquals("https://example.com/a", one.link)
            assertContentEquals(picture, one.picture)
            assertNull(two.link)
            assertNull(two.picture)
            // The texts of a chapter are not the show's.
            assertEquals(mapOf("TIT2" to "Show"), id3Texts(bytes))
        }
    }

    @Test
    fun aPictureCanBeAnAddress() {
        val one = id3Chapters(tag(3, chapter(0, 1, 3, apic(text("https://example.com/p.png"), 3, "-->")))).single()
        assertEquals("https://example.com/p.png", one.pictureUri)
        assertNull(one.picture)
    }

    @Test
    fun aTagThatHidesItsSyncBytesIsReadWhole() {
        val body = chapter(0, 1, 3, apic(picture, 3))
        val hidden = body.flatMap { if (it == (-1).toByte()) listOf(it, 0.toByte()) else listOf(it) }.toByteArray()
        assertContentEquals(picture, id3Chapters(tag(3, hidden, flags = 0x80)).single().picture)
    }

    @Test
    fun aDamagedTagGivesWhatItHas() {
        val whole = tag(3, chapter(0, 1, 3, apic(picture, 3)) + chapter(1, 2, 3, apic(picture, 3)))
        // No cut throws, and a cut in the second chapter leaves the first.
        for (cut in whole.indices) id3Chapters(whole.copyOf(cut))
        assertEquals(1, id3Chapters(whole.copyOf(whole.size - 1)).size)
        assertNull(id3Chapters(tag(3, chapter(0, 1, 3, frame("APIC", byteArrayOf(0) + text("image/png"), 3)))).single().picture)
    }

    @Test
    fun aHiddenChapterStaysOutOfTheListAndLastsUntilTheNext() {
        val list = assertNotNull(
            readChapterList(
                """{"version":"1.2.0","chapters":[
                {"startTime":0,"title":"Intro","img":"a.jpg"},
                {"startTime":10,"toc":false,"img":"b.jpg"},
                {"startTime":20,"title":"Talk","url":"https://example.com/t"},
                {"startTime":30,"title":"End"}]}""",
                "https://example.com/show/chapters.json",
            ),
        )
        assertEquals(listOf("Intro", "Talk", "End"), list.shown.map { it.title })
        assertEquals(20.seconds, list.shown.first().end)
        val hidden = list.hidden.single()
        assertEquals(10.seconds to 20.seconds, hidden.start to hidden.end)
        assertEquals("https://example.com/show/b.jpg", hidden.imageUri)
    }

    /** A file of a server names no file of this device (review of #1730). */
    @Test
    fun aPictureOnThisDeviceCountsOnlyInAFileOfThisDevice() {
        fun picture(uri: String, picture: String) = io.github.yuroyami.kiteplayer.internal.ChapterFiles(MediaItem(uri), uri).also {
            it.tag = listOf(io.github.yuroyami.kiteplayer.internal.Id3Chapter(0, 1, null, null, picture))
        }.tagged().single().imageUri
        assertEquals(null, picture("https://a.test/e.mp3", "file:///sdcard/x.jpg"))
        assertEquals(null, picture("smb://nas/e.mp3", "/etc/x.jpg"))
        assertEquals("https://a.test/x.jpg", picture("https://a.test/e.mp3", "https://a.test/x.jpg"))
        assertEquals("file:///sdcard/x.jpg", picture("/music/e.mp3", "file:///sdcard/x.jpg"))
        assertEquals(null, picture("/music/e.mp3", "id3-chapter:x"))
    }
}
