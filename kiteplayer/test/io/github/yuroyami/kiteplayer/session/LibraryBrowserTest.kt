@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The car-independent half of the browse tree, on virtual time. */
class LibraryBrowserTest {

    private fun song(id: String, group: String? = null) = LibraryNode(id = id, title = id, playable = true, groupTitle = group)
    private fun folder(id: String) = LibraryNode(id = id, title = id, browsable = true)

    /** A library whose answers the test sets per call. */
    private open class Scripted(
        val children: suspend (String) -> LibraryLoad = { LibraryLoad.Loaded(emptyList()) },
        val pick: suspend (String) -> LibraryPick = { LibraryPick.Handled },
        val item: suspend (String) -> LibraryNode? = { null },
    ) : MediaLibrary() {
        override suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad = children.invoke(parentId)
        override suspend fun pick(id: String): LibraryPick = pick.invoke(id)
        override suspend fun item(id: String): LibraryNode? = item.invoke(id)
    }

    private fun TestScope.browser(library: MediaLibrary) =
        LibraryBrowser(library, context = StandardTestDispatcher(testScheduler))

    @Test
    fun aSlowLoadFailsAtTheDeadline() = runTest {
        val browser = browser(Scripted(children = { delay(20.seconds); LibraryLoad.Loaded(listOf(song("late"))) }))
        val load = browser.children("root", LibraryRequest())
        assertIs<LibraryLoad.Failed>(load)
        assertEquals(8_000, currentTime)
        browser.close()
    }

    @Test
    fun aCallThatIgnoresCancellationIsStillDroppedAtTheDeadline() = runTest {
        val browser = browser(
            Scripted(children = { withContext(NonCancellable) { delay(30.seconds) }; LibraryLoad.Loaded(listOf(song("late"))) }),
        )
        assertIs<LibraryLoad.Failed>(browser.children("root", LibraryRequest()))
        assertEquals(8_000, currentTime)
        browser.close()
    }

    @Test
    fun aLibraryThatThrowsFailsTheLoadNullsTheItemAndRefusesThePick() = runTest {
        val browser = browser(
            Scripted(
                children = { error("offline") },
                pick = { error("offline") },
                item = { error("offline") },
            ),
        )
        assertIs<LibraryLoad.Failed>(browser.children("root", LibraryRequest()))
        assertNull(browser.item("a"))
        assertIs<LibraryPick.Refused>(browser.pick("a"))
        browser.close()
    }

    @Test
    fun aSlowPickIsRefused() = runTest {
        val browser = browser(Scripted(pick = { delay(9.seconds); LibraryPick.Handled }))
        assertIs<LibraryPick.Refused>(browser.pick("a"))
        browser.close()
    }

    @Test
    fun aFailedAnswerKeepsItsMessage() = runTest {
        val browser = browser(Scripted(children = { LibraryLoad.Failed("signed out") }))
        assertEquals(LibraryLoad.Failed("signed out"), browser.children("root", LibraryRequest()))
        browser.close()
    }

    @Test
    fun cancellationPassesThroughAndIsNeverAFailedLoad() = runTest {
        val started = CompletableDeferred<Unit>()
        val browser = browser(Scripted(children = { started.complete(Unit); awaitCancellation() }))
        var result: LibraryLoad? = null
        val caller = launch { result = browser.children("root", LibraryRequest()) }
        started.await()
        caller.cancel()
        advanceUntilIdle()
        assertTrue(caller.isCancelled)
        assertNull(result)
        browser.close()
    }

    /** The app cancelled its own request, at sign out for example, and the car must not wait for ever (#1469). */
    @Test
    fun aRequestTheAppCancelledIsAFailedLoad() = runTest {
        val gone = CompletableDeferred<LibraryLoad>().apply { cancel() }
        val browser = browser(Scripted(children = { gone.await() }))
        assertIs<LibraryLoad.Failed>(browser.children("root", LibraryRequest()))
        browser.close()
    }

    @Test
    fun aNewerLoadOfTheSameScreenCancelsTheOlder() = runTest {
        var calls = 0
        val browser = browser(
            Scripted(children = { parent ->
                calls++
                delay(if (calls == 1) 5.seconds else 1.seconds)
                LibraryLoad.Loaded(listOf(song("$parent-$calls")))
            }),
        )
        val results = mutableListOf<LibraryLoad>()
        browser.load("screen", "albums", LibraryRequest()) { results += it }
        runCurrent()
        browser.load("screen", "albums", LibraryRequest()) { results += it }
        advanceUntilIdle()
        assertEquals(listOf<LibraryLoad>(LibraryLoad.Loaded(listOf(song("albums-2")))), results)
        browser.close()
    }

    @Test
    fun loadsOfOtherScreensRunSideBySide() = runTest {
        val browser = browser(Scripted(children = { parent -> delay(1.seconds); LibraryLoad.Loaded(listOf(song(parent))) }))
        val results = mutableListOf<String>()
        browser.load("tab1", "a", LibraryRequest()) { results += (it as LibraryLoad.Loaded).nodes.single().id }
        browser.load("tab2", "b", LibraryRequest()) { results += (it as LibraryLoad.Loaded).nodes.single().id }
        advanceUntilIdle()
        assertEquals(setOf("a", "b"), results.toSet())
        browser.close()
    }

    @Test
    fun cancellingAScreenOrEverythingStopsItsLoads() = runTest {
        val browser = browser(Scripted(children = { delay(1.seconds); LibraryLoad.Loaded(emptyList()) }))
        val results = mutableListOf<String>()
        browser.load("one", "a", LibraryRequest()) { results += "one" }
        browser.load("two", "b", LibraryRequest()) { results += "two" }
        browser.load("three", "c", LibraryRequest()) { results += "three" }
        browser.cancel("one")
        advanceUntilIdle()
        assertEquals(setOf("two", "three"), results.toSet())
        results.clear()
        browser.load("four", "d", LibraryRequest()) { results += "four" }
        browser.cancelAll()
        advanceUntilIdle()
        assertEquals(emptyList(), results)
        browser.close()
    }

    @Test
    fun theAnswerIsTrimmedToTheLimitAndToFolders() = runTest {
        val nodes = listOf(folder("f1"), song("s1"), folder("f2"), song("s2"), folder("f3"))
        val browser = browser(Scripted(children = { LibraryLoad.Loaded(nodes) }))
        assertEquals(nodes, (browser.children("root", LibraryRequest()) as LibraryLoad.Loaded).nodes)
        assertEquals(listOf("f1", "s1"), (browser.children("root", LibraryRequest(limit = 2)) as LibraryLoad.Loaded).nodes.map { it.id })
        assertEquals(
            listOf("f1", "f2"),
            (browser.children("root", LibraryRequest(limit = 2, foldersOnly = true)) as LibraryLoad.Loaded).nodes.map { it.id },
        )
        browser.close()
    }

    @Test
    fun runsOfEqualGroupTitlesMakeSections() {
        val nodes = listOf(song("a", "New"), song("b", "New"), song("c", "Old"), song("d"), song("e", "New"))
        assertEquals(
            listOf(
                LibrarySection("New", listOf(song("a", "New"), song("b", "New"))),
                LibrarySection("Old", listOf(song("c", "Old"))),
                LibrarySection(null, listOf(song("d"))),
                LibrarySection("New", listOf(song("e", "New"))),
            ),
            LibraryBrowser.sections(nodes, maxSections = 10),
        )
        assertEquals(emptyList(), LibraryBrowser.sections(emptyList(), maxSections = 3))
    }

    @Test
    fun sectionsPastTheMaximumMergeIntoOneUntitledSection() {
        val nodes = listOf(song("a", "1"), song("b", "2"), song("c", "3"), song("d", "4"))
        val sections = LibraryBrowser.sections(nodes, maxSections = 3)
        assertEquals(listOf("1", "2", null), sections.map { it.title })
        assertEquals(listOf("c", "d"), sections.last().nodes.map { it.id })
        assertEquals(listOf(null), LibraryBrowser.sections(nodes, maxSections = 1).map { it.title })
    }

    @Test
    fun foldersOpenUpToThreeLevelsBelowTheTop() {
        assertTrue(LibraryBrowser.opensFolders(0))
        assertTrue(LibraryBrowser.opensFolders(2))
        assertEquals(false, LibraryBrowser.opensFolders(3))
        assertEquals(false, LibraryBrowser.opensFolders(4))
    }

    @Test
    fun theTopLevelIsTabsOnlyForTwoOrMoreFoldersAndNothingElse() {
        assertIs<LibraryRootShape.Rows>(LibraryBrowser.rootShape(emptyList(), maxTabs = 4))
        assertIs<LibraryRootShape.Rows>(LibraryBrowser.rootShape(listOf(folder("a")), maxTabs = 4))
        val two = LibraryBrowser.rootShape(listOf(folder("a"), folder("b")), maxTabs = 4)
        assertEquals(listOf("a", "b"), assertIs<LibraryRootShape.Tabs>(two).nodes.map { it.id })
        val five = LibraryBrowser.rootShape((1..5).map { folder("f$it") }, maxTabs = 4)
        assertEquals(listOf("f1", "f2", "f3", "f4"), assertIs<LibraryRootShape.Tabs>(five).nodes.map { it.id })
        assertIs<LibraryRootShape.Rows>(LibraryBrowser.rootShape(listOf(folder("a"), song("s")), maxTabs = 4))
        val both = LibraryNode(id = "both", title = "both", playable = true, browsable = true)
        assertIs<LibraryRootShape.Rows>(LibraryBrowser.rootShape(listOf(folder("a"), both), maxTabs = 4))
    }

    @Test
    fun aNodeThatPlaysAndBrowsesStartsItsListWithPlayAll() {
        assertTrue(LibraryBrowser.startsWithPlayAll(LibraryNode(id = "a", title = "a", playable = true, browsable = true)))
        assertEquals(false, LibraryBrowser.startsWithPlayAll(folder("a")))
        assertEquals(false, LibraryBrowser.startsWithPlayAll(song("a")))
    }

    private class Target(override var status: PlaybackStatus, val failOpen: Boolean = false) : LibraryPickTarget {
        val calls = mutableListOf<String>()
        override suspend fun stop() {
            calls += "stop"
            status = PlaybackStatus.Idle
        }

        override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) {
            calls += "open ${items.size} at $startIndex"
            if (failOpen) error("not media")
            status = PlaybackStatus.Paused
        }

        override fun play() {
            calls += "play"
        }
    }

    private val queue = LibraryPick.Queue(listOf(MediaItem("https://example.com/a.mp3"), MediaItem("https://example.com/b.mp3")), 1)

    @Test
    fun aPickOnAPlayerThatPlaysStopsItFirst() = runTest {
        for (status in listOf(PlaybackStatus.Playing, PlaybackStatus.Paused, PlaybackStatus.Buffering, PlaybackStatus.Opening)) {
            val target = Target(status)
            assertSame(LibraryPickOutcome.Started, LibraryBrowser.play(target, queue))
            assertEquals(listOf("stop", "open 2 at 1", "play"), target.calls, "from $status")
        }
    }

    @Test
    fun aPickOnAnIdleEndedOrFailedPlayerOpensAtOnce() = runTest {
        for (status in listOf(PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed)) {
            val target = Target(status)
            assertSame(LibraryPickOutcome.Started, LibraryBrowser.play(target, queue))
            assertEquals(listOf("open 2 at 1", "play"), target.calls, "from $status")
        }
    }

    @Test
    fun handledAndRefusedPicksTouchNoPlayer() = runTest {
        val target = Target(PlaybackStatus.Playing)
        assertSame(LibraryPickOutcome.Handled, LibraryBrowser.play(target, LibraryPick.Handled))
        assertEquals("no rights", assertIs<LibraryPickOutcome.Refused>(LibraryBrowser.play(target, LibraryPick.Refused("no rights"))).message)
        assertEquals(emptyList(), target.calls)
    }

    @Test
    fun anOpenThatFailsIsAnOutcomeAndPlaysNothing() = runTest {
        val target = Target(PlaybackStatus.Idle, failOpen = true)
        val outcome = assertIs<LibraryPickOutcome.Failed>(LibraryBrowser.play(target, queue))
        assertEquals("not media", outcome.error.message)
        assertEquals(listOf("open 2 at 1"), target.calls)
    }
}
