package io.github.yuroyami.kiteplayer.carplay

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.session.LibraryLoad
import io.github.yuroyami.kiteplayer.session.LibraryNode
import io.github.yuroyami.kiteplayer.session.LibraryPick
import io.github.yuroyami.kiteplayer.session.LibraryPickTarget
import io.github.yuroyami.kiteplayer.session.LibraryRequest
import io.github.yuroyami.kiteplayer.session.MediaLibrary
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSProcessInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the CarPlay adapter shows and does, against a fake car screen. Every library call answers at
 * once and runs unconfined, so each step finishes before the next line.
 */
class CarPlayAdapterTest {

    private val albums = LibraryNode(id = "albums", title = "Albums", browsable = true)
    private val podcasts = LibraryNode(id = "podcasts", title = "Podcasts", browsable = true)
    private val blue = LibraryNode(id = "blue", title = "Blue", playable = true)
    private val mix = LibraryNode(id = "mix", title = "Mix", playable = true, browsable = true)

    private val tree = mutableMapOf(
        MediaLibrary.ROOT_ID to listOf(albums, podcasts),
        "albums" to listOf(mix),
        "podcasts" to listOf(blue),
        "mix" to listOf(blue),
    )
    private val picks = mutableMapOf<String, LibraryPick>("blue" to LibraryPick.Queue(listOf(MediaItem("/blue.mp3"))))

    private val library = object : MediaLibrary() {
        override suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad =
            tree[parentId]?.let { LibraryLoad.Loaded(it) } ?: LibraryLoad.Failed("gone")

        override suspend fun pick(id: String): LibraryPick = picks[id] ?: LibraryPick.Refused("no $id")
    }

    private val host = FakeHost()
    private val player = FakePlayer()
    private val car = KitePlayerCarPlay(library, { player }, CarPlayLabels(), Dispatchers.Unconfined, Dispatchers.Unconfined, 8.seconds)

    @AfterTest
    fun close() = car.close()

    @Test
    fun twoFoldersAtTheTopBecomeTabsThatLoad() {
        car.attach(host)
        val tabs = assertIs<CarScreen.Tabs>(host.root)
        assertEquals(listOf("Albums", "Podcasts"), tabs.tabs.map { it.node.title })
        val podcastsList = assertIs<CarScreen.Rows>(host.updates.getValue(tabs.tabs[1].key))
        assertEquals(listOf("Blue"), podcastsList.sections.single().rows.map { it.title })
    }

    @Test
    fun aTopLevelWithSomethingToPlayIsOneList() {
        tree[MediaLibrary.ROOT_ID] = listOf(albums, blue)
        car.attach(host)
        val rows = assertIs<CarScreen.Rows>(host.root)
        assertEquals(listOf(CarRowKind.Folder, CarRowKind.Play), rows.sections.single().rows.map { it.kind })
    }

    @Test
    fun aFolderOpensAfterItsChildrenLoad() {
        car.attach(host)
        val albumsKey = assertIs<CarScreen.Tabs>(host.root).tabs[0].key
        val mixRow = assertIs<CarScreen.Rows>(host.updates.getValue(albumsKey)).sections.single().rows.single()
        var done = 0
        car.carEvents.rowTapped(albumsKey, mixRow) { done++ }
        val pushed = assertIs<CarScreen.Rows>(host.pushed.values.single())
        assertEquals(listOf(CarRowKind.PlayAll, CarRowKind.Play), pushed.sections.flatMap { it.rows }.map { it.kind })
        assertEquals(1, done, "the completion block runs once")
    }

    @Test
    fun aPickPlaysTheQueueThenShowsNowPlaying() {
        car.attach(host)
        val key = assertIs<CarScreen.Tabs>(host.root).tabs[1].key
        val row = assertIs<CarScreen.Rows>(host.updates.getValue(key)).sections.single().rows.single()
        var done = 0
        car.carEvents.rowTapped(key, row) { done++ }
        assertEquals(listOf("/blue.mp3"), player.opened)
        assertTrue(player.played)
        assertEquals(1, host.nowPlaying)
        assertEquals(1, done)
    }

    @Test
    fun aRefusedPickShowsTheLibrarysWords() {
        tree["podcasts"] = listOf(LibraryNode(id = "locked", title = "Locked", playable = true))
        car.attach(host)
        val key = assertIs<CarScreen.Tabs>(host.root).tabs[1].key
        val row = assertIs<CarScreen.Rows>(host.updates.getValue(key)).sections.single().rows.single()
        car.carEvents.rowTapped(key, row) {}
        assertEquals(listOf("no locked"), host.alerts)
        assertEquals(0, host.nowPlaying)
        assertEquals(emptyList(), player.opened)
    }

    @Test
    fun aPlayerThatFailsShowsTheAlert() {
        player.start = CarStart.Failed
        car.attach(host)
        val key = assertIs<CarScreen.Tabs>(host.root).tabs[1].key
        val row = assertIs<CarScreen.Rows>(host.updates.getValue(key)).sections.single().rows.single()
        car.carEvents.rowTapped(key, row) {}
        assertEquals(listOf("Cannot play this"), host.alerts)
    }

    @Test
    fun aChangeReloadsTheListsThatShowIt() {
        car.attach(host)
        val key = assertIs<CarScreen.Tabs>(host.root).tabs[1].key
        tree["podcasts"] = listOf(blue, blue.copy(id = "red", title = "Red"))
        library.notifyChanged("podcasts")
        val rows = assertIs<CarScreen.Rows>(host.updates.getValue(key))
        assertEquals(listOf("Blue", "Red"), rows.sections.single().rows.map { it.title })
    }

    /** A folder that is open stays on the screen when the top level gets one more (#1193). */
    @Test
    fun aChangeOfTheTopLevelLeavesTheDriverWhereTheyAre() {
        tree[MediaLibrary.ROOT_ID] = listOf(albums, podcasts, blue.copy(id = "radio", title = "Radio", playable = false, browsable = true))
        car.attach(host)
        val before = assertIs<CarScreen.Tabs>(host.root).tabs
        val mixRow = assertIs<CarScreen.Rows>(host.updates.getValue(before[0].key)).sections.single().rows.single()
        car.carEvents.rowTapped(before[0].key, mixRow) {}
        host.atTop = false
        host.roots.clear()

        val added = LibraryNode(id = "new", title = "New", browsable = true)
        tree["new"] = listOf(blue)
        tree[MediaLibrary.ROOT_ID] = listOf(podcasts, albums, added)
        library.notifyChanged(MediaLibrary.ROOT_ID)
        val after = assertIs<CarScreen.Tabs>(host.roots.single()).tabs
        assertEquals(listOf("Podcasts", "Albums", "New"), after.map { it.node.title })
        assertEquals(listOf(before[1].key, before[0].key), after.take(2).map { it.key }, "a tab that stays keeps its list")
        assertIs<CarScreen.Rows>(host.updates.getValue(after[2].key))
        host.updates.clear()
        library.notifyChanged("mix")
        assertEquals(host.pushed.keys, host.updates.keys.toSet(), "the open folder is still known")
    }

    @Test
    fun aTopLevelThatChangesItsShapeWaitsForTheDriver() {
        car.attach(host)
        host.atTop = false
        host.roots.clear()
        tree[MediaLibrary.ROOT_ID] = listOf(albums, blue)
        library.notifyChanged(MediaLibrary.ROOT_ID)
        assertEquals(emptyList(), host.roots, "the driver is in a folder")
        host.atTop = true
        car.carEvents.backAtTop()
        assertIs<CarScreen.Rows>(host.roots.single())
        car.carEvents.backAtTop()
        assertEquals(1, host.roots.size, "once")

        tree[MediaLibrary.ROOT_ID] = listOf(albums, blue, mix)
        library.notifyChanged(MediaLibrary.ROOT_ID)
        assertEquals(1, host.roots.size, "one list changes in place")
        assertEquals(3, assertIs<CarScreen.Rows>(host.updates.getValue("root")).sections.sumOf { it.rows.size })

        tree.remove(MediaLibrary.ROOT_ID)
        library.notifyChanged(MediaLibrary.ROOT_ID)
        assertEquals(1, host.roots.size, "a reload that fails leaves what is there")
    }

    /** The rule behind each `==` in [UIKitCarHost]: one Apple object comes into Kotlin as two (#1098). */
    @Test
    fun oneAppleObjectIsTwoKotlinObjects() {
        val first = NSProcessInfo.processInfo
        val second = NSProcessInfo.processInfo
        assertTrue(first == second)
        assertTrue(first !== second)
    }

    @Test
    fun aPoppedListNoLongerReloads() {
        car.attach(host)
        val albumsKey = assertIs<CarScreen.Tabs>(host.root).tabs[0].key
        val mixRow = assertIs<CarScreen.Rows>(host.updates.getValue(albumsKey)).sections.single().rows.single()
        car.carEvents.rowTapped(albumsKey, mixRow) {}
        val pushedKey = host.pushed.keys.single()
        car.carEvents.popped(pushedKey)
        host.updates.clear()
        library.notifyChanged("mix")
        assertTrue(pushedKey !in host.updates, "a popped list is forgotten")
    }

    @Test
    fun aFailedTopLevelShowsTheFailedWords() {
        tree.remove(MediaLibrary.ROOT_ID)
        car.attach(host)
        assertEquals(CarScreen.Message(null, "Could not load", "gone"), host.root)
    }

    @Test
    fun aListStartsWithPlayAllAndKeepsToTheRowLimit() {
        val nodes = (1..5).map { LibraryNode(id = "s$it", title = "S$it", playable = true) }
        val screen = assertIs<CarScreen.Rows>(carList("Mix", mix, 1, LibraryLoad.Loaded(nodes), CarPlayLabels(), maxItems = 4, maxSections = 5))
        val rows = screen.sections.flatMap { it.rows }
        assertEquals(listOf("Play all", "S1", "S2", "S3"), rows.map { it.title })
        assertEquals("mix", rows.first().node.id)
    }

    @Test
    fun anEmptyFolderShowsTheEmptyWords() {
        assertEquals(CarScreen.Message("Albums", "Nothing here", null), carList("Albums", albums, 1, LibraryLoad.Loaded(emptyList()), CarPlayLabels(), 10, 5))
    }

    @Test
    fun aFolderBelowTheDeepestLevelIsDisabled() {
        assertEquals(CarRowKind.Folder, carRow(albums, 2).kind)
        assertEquals(CarRowKind.TooDeep, carRow(albums, 3).kind)
        assertEquals(false, carRow(albums, 3).enabled)
        assertEquals(CarRowKind.Play, carRow(mix, 3).kind, "a folder that plays still plays at the bottom")
    }

    @Test
    fun artworkIsAFileOrAName() {
        assertEquals(CarArtworkSource.File("/covers/a.png"), carArtworkSource("/covers/a.png"))
        assertEquals(CarArtworkSource.FileAddress("file:///covers/a.png"), carArtworkSource("file:///covers/a.png"))
        assertEquals(CarArtworkSource.Named("music.note"), carArtworkSource("music.note"))
        assertEquals(null, carArtworkSource(""))
        assertEquals(null, carArtworkSource(null))
    }

    @Test
    fun theLabelsAreAPlainValue() {
        val labels = CarPlayLabels()
        assertEquals(labels, labels.copy())
        assertEquals("Laden", labels.copy(loading = "Laden").loading)
        assertEquals(labels.hashCode(), CarPlayLabels().hashCode())
    }

    private class FakeHost : CarHost {
        var root: CarScreen? = null
        val pushed = mutableMapOf<String, CarScreen>()
        val updates = mutableMapOf<String, CarScreen>()
        val alerts = mutableListOf<String>()
        var nowPlaying = 0
        val roots = mutableListOf<CarScreen>()

        override var atTop = true
        override val maxItems = 12
        override val maxSections = 5
        override val maxTabs = 4
        override val artworkSidePx: Int? = 90

        override fun setRoot(key: String, screen: CarScreen) {
            root = screen
            roots += screen
        }

        override fun push(key: String, screen: CarScreen) {
            pushed[key] = screen
        }

        override fun update(key: String, screen: CarScreen) {
            updates[key] = screen
        }

        override fun showNowPlaying() {
            nowPlaying++
        }

        override fun alert(message: String) {
            alerts += message
        }

        override fun close() = Unit
    }

    private class FakePlayer : CarPlayer {
        val opened = mutableListOf<String>()
        var played = false
        var start = CarStart.Playing

        override val target = object : LibraryPickTarget {
            override val status: PlaybackStatus get() = PlaybackStatus.Idle
            override suspend fun stop() = Unit
            override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) {
                opened += items.map { it.uri }
            }
            override fun play() {
                played = true
            }
        }

        override suspend fun awaitStart(limit: Duration): CarStart = start
    }
}
