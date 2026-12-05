package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.MediaItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** The value types of the car browse tree: equality, copy, text and every refusal. */
class LibraryValuesTest {

    private val node = LibraryNode(
        id = "album:1",
        title = "Blue",
        subtitle = "An Artist",
        artworkUri = "android.resource://app/drawable/blue",
        browsable = true,
        playable = true,
        childrenStyle = LibraryStyle.Grid,
        groupTitle = "Albums",
        progress = 0.5,
        explicit = true,
    )

    @Test
    fun aNodeEqualsItsCopy() {
        assertEquals(node, node.copy())
        assertEquals(node.hashCode(), node.copy().hashCode())
        assertNotEquals(node, node.copy(title = "Red"))
        assertNotEquals(node, node.copy(progress = 0.6))
        assertNotEquals(node, node.copy(explicit = false))
        assertEquals("Red", node.copy(title = "Red").title)
    }

    @Test
    fun aNodePrintsEveryField() {
        assertEquals(
            "LibraryNode(id=album:1, title=Blue, subtitle=An Artist, artworkUri=android.resource://app/drawable/blue, " +
                "playable=true, browsable=true, childrenStyle=Grid, groupTitle=Albums, progress=0.5, explicit=true)",
            node.toString(),
        )
    }

    @Test
    fun aNodeKeepsItsDefaults() {
        val plain = LibraryNode(id = "song", title = "Song", playable = true)
        assertEquals(null, plain.subtitle)
        assertEquals(null, plain.artworkUri)
        assertEquals(false, plain.browsable)
        assertEquals(null, plain.childrenStyle)
        assertEquals(null, plain.groupTitle)
        assertEquals(null, plain.progress)
        assertEquals(false, plain.explicit)
    }

    @Test
    fun aNodeRefusesABlankId() {
        assertFailsWith<IllegalArgumentException> { LibraryNode(id = " ", title = "x", playable = true) }
        assertFailsWith<IllegalArgumentException> { node.copy(id = "") }
    }

    @Test
    fun aNodeMustBePlayableOrBrowsable() {
        assertFailsWith<IllegalArgumentException> { LibraryNode(id = "a", title = "x") }
        assertFailsWith<IllegalArgumentException> { node.copy(playable = false, browsable = false) }
    }

    @Test
    fun aNodeRefusesAProgressOutsideTheRange() {
        assertFailsWith<IllegalArgumentException> { node.copy(progress = -0.1) }
        assertFailsWith<IllegalArgumentException> { node.copy(progress = 1.1) }
        assertFailsWith<IllegalArgumentException> { node.copy(progress = Double.NaN) }
        assertEquals(0.0, node.copy(progress = 0.0).progress)
        assertEquals(1.0, node.copy(progress = 1.0).progress)
    }

    @Test
    fun aRequestEqualsItsCopyAndRefusesBadSizes() {
        val request = LibraryRequest(limit = 4, foldersOnly = true, artworkSidePx = 256)
        assertEquals(request, request.copy())
        assertNotEquals(request, request.copy(limit = 5))
        assertEquals("LibraryRequest(limit=4, foldersOnly=true, artworkSidePx=256)", request.toString())
        assertEquals(LibraryRequest(Int.MAX_VALUE, false, null), LibraryRequest())
        assertFailsWith<IllegalArgumentException> { LibraryRequest(limit = 0) }
        assertFailsWith<IllegalArgumentException> { LibraryRequest(artworkSidePx = 0) }
    }

    @Test
    fun loadsCompareByValue() {
        assertEquals(LibraryLoad.Loaded(listOf(node)), LibraryLoad.Loaded(listOf(node)))
        assertEquals(LibraryLoad.Failed("offline"), LibraryLoad.Failed("offline").copy())
        assertNotEquals<LibraryLoad>(LibraryLoad.Failed(), LibraryLoad.Loaded(emptyList()))
        assertEquals("Loaded(nodes=[])", LibraryLoad.Loaded(emptyList()).toString())
        assertEquals("Failed(message=null)", LibraryLoad.Failed().toString())
    }

    @Test
    fun aQueueRefusesAnEmptyListOrAStartOutsideIt() {
        val items = listOf(MediaItem("https://example.com/one.mp3"), MediaItem("https://example.com/two.mp3"))
        assertEquals(LibraryPick.Queue(items, 1), LibraryPick.Queue(items, 1).copy())
        assertNotEquals(LibraryPick.Queue(items, 0), LibraryPick.Queue(items, 1))
        assertFailsWith<IllegalArgumentException> { LibraryPick.Queue(emptyList()) }
        assertFailsWith<IllegalArgumentException> { LibraryPick.Queue(items, 2) }
        assertFailsWith<IllegalArgumentException> { LibraryPick.Queue(items, -1) }
    }

    @Test
    fun theOtherPicksCompareByValue() {
        assertSame(LibraryPick.Handled, LibraryPick.Handled)
        assertEquals(LibraryPick.Refused("no rights"), LibraryPick.Refused("no rights").copy())
        assertEquals("Refused(message=null)", LibraryPick.Refused().toString())
    }

    @Test
    fun theRootIdKeepsItsValue() {
        assertEquals("kiteplayer.library", MediaLibrary.ROOT_ID)
    }
}
