package io.github.yuroyami.kiteplayer.session

import android.media.browse.MediaBrowser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * How a library node reads in Android's media browser. A host test cannot build bundles, so the
 * extras are checked as the plain map the bundle is filled from.
 */
class LibraryItemsTest {

    private val song = LibraryNode(id = "song", title = "Song", playable = true)

    @Test
    fun aPlainNodeCarriesNoExtras() {
        assertEquals(emptyMap(), libraryExtras(song))
    }

    @Test
    fun theChildrenStyleSetsBothHints() {
        val grid = LibraryNode(id = "albums", title = "Albums", browsable = true, childrenStyle = LibraryStyle.Grid)
        assertEquals(mapOf<String, Any>(LibraryKeys.STYLE_BROWSABLE to 2, LibraryKeys.STYLE_PLAYABLE to 2), libraryExtras(grid))
        val list = grid.copy(childrenStyle = LibraryStyle.List)
        assertEquals(mapOf<String, Any>(LibraryKeys.STYLE_BROWSABLE to 1, LibraryKeys.STYLE_PLAYABLE to 1), libraryExtras(list))
    }

    @Test
    fun theGroupTitleAndTheExplicitMarkAreExtras() {
        val node = song.copy(groupTitle = "New", explicit = true)
        assertEquals(mapOf<String, Any>(LibraryKeys.GROUP_TITLE to "New", LibraryKeys.EXPLICIT to 1L), libraryExtras(node))
        assertEquals("android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT", LibraryKeys.GROUP_TITLE)
        assertEquals("android.media.IS_EXPLICIT", LibraryKeys.EXPLICIT)
    }

    @Test
    fun progressBecomesTheCompletionStatus() {
        assertEquals(mapOf<String, Any>(LibraryKeys.COMPLETION_STATUS to 0), libraryExtras(song.copy(progress = 0.0)))
        assertEquals(
            mapOf<String, Any>(LibraryKeys.COMPLETION_STATUS to 1, LibraryKeys.COMPLETION_PERCENTAGE to 0.5),
            libraryExtras(song.copy(progress = 0.5)),
        )
        assertEquals(mapOf<String, Any>(LibraryKeys.COMPLETION_STATUS to 2), libraryExtras(song.copy(progress = 1.0)))
    }

    @Test
    fun theFlagsFollowPlayableAndBrowsable() {
        assertEquals(MediaBrowser.MediaItem.FLAG_PLAYABLE, libraryFlags(song))
        assertEquals(MediaBrowser.MediaItem.FLAG_BROWSABLE, libraryFlags(LibraryNode(id = "f", title = "f", browsable = true)))
        assertEquals(
            MediaBrowser.MediaItem.FLAG_PLAYABLE or MediaBrowser.MediaItem.FLAG_BROWSABLE,
            libraryFlags(song.copy(browsable = true)),
        )
    }

    @Test
    fun onlyLocalArtworkAddressesReachTheCar() {
        assertEquals("content://app.covers/1", libraryArtwork("content://app.covers/1"))
        assertEquals("android.resource://app/drawable/cover", libraryArtwork("android.resource://app/drawable/cover"))
        assertEquals("CONTENT://app.covers/1", libraryArtwork("CONTENT://app.covers/1"))
        assertNull(libraryArtwork("https://example.com/cover.jpg"))
        assertNull(libraryArtwork("file:///sdcard/cover.jpg"))
        assertNull(libraryArtwork("/sdcard/cover.jpg"))
        assertNull(libraryArtwork(null))
    }

    @Test
    fun noHintsAtTheTopMeansFourFolders() {
        assertEquals(LibraryRequest(limit = 4, foldersOnly = true), libraryRequestFor(MediaLibrary.ROOT_ID, null))
    }

    @Test
    fun theTopLevelFollowsTheCarsLimitAndFlags() {
        val browsableOnly = LibraryHints(rootChildrenLimit = 6, rootChildrenFlags = MediaBrowser.MediaItem.FLAG_BROWSABLE, artSizePx = 320)
        assertEquals(LibraryRequest(limit = 6, foldersOnly = true, artworkSidePx = 320), libraryRequestFor(MediaLibrary.ROOT_ID, browsableOnly))
        val both = LibraryHints(
            rootChildrenLimit = 6,
            rootChildrenFlags = MediaBrowser.MediaItem.FLAG_BROWSABLE or MediaBrowser.MediaItem.FLAG_PLAYABLE,
            artSizePx = null,
        )
        assertEquals(LibraryRequest(limit = 6, foldersOnly = false), libraryRequestFor(MediaLibrary.ROOT_ID, both))
        assertEquals(LibraryRequest(), libraryRequestFor(MediaLibrary.ROOT_ID, LibraryHints(null, null, null)))
        assertEquals(LibraryRequest(), libraryRequestFor(MediaLibrary.ROOT_ID, LibraryHints(0, null, 0)))
    }

    @Test
    fun deeperLevelsTakeOnlyThePictureSize() {
        val hints = LibraryHints(rootChildrenLimit = 4, rootChildrenFlags = MediaBrowser.MediaItem.FLAG_BROWSABLE, artSizePx = 256)
        assertEquals(LibraryRequest(artworkSidePx = 256), libraryRequestFor("albums", hints))
        assertEquals(LibraryRequest(), libraryRequestFor("albums", null))
    }

    @Test
    fun theKeysMatchWhatCarsRead() {
        assertEquals("androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT", LibraryKeys.ROOT_CHILDREN_LIMIT)
        assertEquals("androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS", LibraryKeys.ROOT_CHILDREN_FLAGS)
        assertEquals("android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS", LibraryKeys.ART_SIZE)
        assertEquals("android.media.extra.PLAYBACK_STATUS", LibraryKeys.COMPLETION_STATUS)
        assertEquals("androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE", LibraryKeys.COMPLETION_PERCENTAGE)
        assertEquals("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", LibraryKeys.STYLE_BROWSABLE)
        assertEquals("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", LibraryKeys.STYLE_PLAYABLE)
    }
}
