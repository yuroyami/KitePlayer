package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The order, the rules and the retries of [KiteDownloadManager] (#1526), over a made-up network and a store in memory. */
@OptIn(ExperimentalCoroutinesApi::class)
class KiteDownloadManagerTest {

    private val files = MemoryStoreFiles()
    private var store = open()

    private fun open(): SegmentStore = assertNotNull(directorySegmentStore(files, "/downloads", Long.MAX_VALUE))

    /** A network where a download takes ten seconds, in ten steps of 1000 bytes, and goes on where it stopped. */
    private inner class Network {
        val came = HashMap<String, Int>()
        val now = LinkedHashSet<String>()
        val begun = ArrayList<String>()
        var most = 0
        val headers = ArrayList<Map<String, String>>()
        var conditions = DownloadConditions(online = true, unmetered = true, charging = true, freeBytes = Long.MAX_VALUE)
        var fillsTheDisk = false
        var step = 1.seconds

        /** A film is one file whose size is known. A stream only states one. */
        var film = false
        var states = STEPS * 1_000L
        var knowsItsSizeAt = 0
        var fails: (name: String, step: Int) -> PlaybackError? = { _, _ -> null }

        fun download(item: MediaItem, selection: DownloadSelection, store: SegmentStore): Flow<DownloadProgress> = flow {
            val name = item.uri.substringAfterLast('/')
            headers += item.headers
            begun += name
            now += name
            most = maxOf(most, now.size)
            try {
                while (true) {
                    val done = came[name] ?: 0
                    val downloads = Downloads(store, offline = false, item.uri)
                    val stated = states.takeIf { done >= knowsItsSizeAt }
                    val state = if (film) DownloadState(done / STEPS, 1, done * 1_000L, selection.key(), stated) else DownloadState(done, STEPS, done * 1_000L, selection.key(), stated)
                    downloads.list(listOf(name))
                    store.open(downloads.stateName).use { it.putRecord(state.encode()) }
                    emit(state.progress())
                    if (done == STEPS) return@flow
                    delay(step)
                    fails(name, done)?.let { throw PlaybackException(it) }
                    came[name] = done + 1
                    if (fillsTheDisk) conditions = conditions.copy(freeBytes = checkNotNull(conditions.freeBytes) - 1_000)
                }
            } finally {
                now -= name
            }
        }
    }

    private val network = Network()

    private fun TestScope.manager(
        rules: DownloadRules = DownloadRules(),
        itemFor: suspend (DownloadRequest) -> MediaItem = { MediaItem(it.uri, headers = mapOf("token" to it.id)) },
    ) = KiteDownloadManager(
        store, rules, { network.conditions }, null, null, itemFor,
        StandardTestDispatcher(testScheduler), testTimeSource, { testScheduler.currentTime }, network::download,
    )

    private fun request(id: String) = DownloadRequest(id, "https://cdn.test/$id", data = "Episode $id")

    private val KiteDownloadManager.order get() = downloads.value.map { it.request.id }
    private fun KiteDownloadManager.status(id: String) = downloads.value.first { it.request.id == id }.status
    private fun lost(reason: SourceFailureReason = SourceFailureReason.NoAnswer) =
        PlaybackError.SourceUnavailable("https://cdn.test/x", null, "lost", reason)

    private fun TestScope.after(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun tenDownloadsRunInTheirOrderAndNeverMoreThanAllowed() = runTest {
        val manager = manager(DownloadRules(maxAtOnce = 3))
        for (each in 0..9) manager.add(request("$each"))
        assertEquals(emptySet<String>(), network.now, "nothing runs before run")
        manager.runUntilDone()
        assertEquals((0..9).map { "$it" }, network.begun)
        assertEquals(3, network.most)
        assertTrue(manager.downloads.value.all { it.status == DownloadStatus.Finished && it.progress?.finished == true })
        assertEquals(mapOf("token" to "0"), network.headers.first())
    }

    @Test
    fun oneThatIsMovedToTheFrontTakesTheTurnOfTheLast() = runTest {
        val manager = manager()
        for (each in 0..9) manager.add(request("$each"))
        val run = launch { manager.run() }
        after(3500.milliseconds)
        assertEquals(setOf("0", "1"), network.now)
        assertTrue(manager.move("9", 0))
        after(100.milliseconds)
        assertEquals(listOf("9", "0", "1"), manager.order.take(3))
        assertEquals(setOf("0", "9"), network.now)
        assertEquals(DownloadStatus.Queued, manager.status("1"))
        after(20.seconds)
        assertEquals(DownloadStatus.Finished, manager.status("1"), "it went on where it stopped")
        assertEquals(2, network.begun.count { it == "1" })
        assertFalse(manager.move("none", 0))
        run.cancel()
    }

    @Test
    fun oneOrAllArePausedAndGoOn() = runTest {
        val manager = manager()
        for (each in 0..3) manager.add(request("$each"))
        val run = launch { manager.run() }
        after(2500.milliseconds)
        assertTrue(manager.pause("0"))
        after(1.seconds)
        assertEquals(DownloadStatus.Paused, manager.status("0"))
        assertEquals(setOf("1", "2"), network.now)
        manager.pauseAll()
        after(1.seconds)
        assertEquals(emptySet<String>(), network.now)
        after(1.hours)
        assertEquals(2, network.came["0"])
        manager.resumeAll()
        after(1.minutes)
        assertTrue(manager.downloads.value.all { it.status == DownloadStatus.Finished })
        run.cancel()
    }

    @Test
    fun theListIsThereAfterARestart() = runTest {
        val first = manager()
        val odd = DownloadRequest("a\tb\\n\n=", "https://cdn.test/odd?a=b", DownloadSelection(720, 5_000_000, listOf("en", "fr"), listOf("de"), picture = DownloadPicture.Never, itemFiles = false, thumbnails = false, maxThumbnailHeight = 90), "Ümlaut\n2")
        first.add(odd)
        for (each in 0..3) first.add(request("$each"))
        first.pause("2")
        first.move("3", 0)
        val run = launch { first.run() }
        after(12.seconds)
        run.cancel()
        runCurrent()
        assertEquals(DownloadStatus.Finished, first.status("3"))
        store.close()
        store = open()
        val second = manager()
        assertEquals(first.order, second.order)
        assertEquals(odd, second.downloads.value[1].request)
        assertEquals(DownloadStatus.Finished, second.status("3"))
        assertEquals(DownloadStatus.Paused, second.status("2"))
        assertEquals(DownloadStatus.Queued, second.status("0"))
        assertEquals(2, second.downloads.value.first { it.request.id == "0" }.progress?.resourcesDone)
        second.runUntilDone()
        assertEquals(DownloadStatus.Finished, second.status("0"))
        assertEquals(DownloadStatus.Paused, second.status("2"))
    }

    @Test
    fun aRemovedDownloadStopsAndItsFilesGo() = runTest {
        val manager = manager()
        for (each in 0..2) manager.add(request("$each"))
        val run = launch { manager.run() }
        after(2500.milliseconds)
        assertTrue(manager.remove("0"))
        assertEquals(listOf("1", "2"), manager.order)
        assertFalse("0" in network.now)
        assertEquals(listOf("https://cdn.test/1"), KiteDownloads.items(store).take(1))
        assertNull(KiteDownloads.status(MediaItem("https://cdn.test/0"), store))
        assertFalse(manager.remove("0"))
        manager.removeAll()
        assertEquals(emptyList(), manager.order)
        assertEquals(emptyList(), KiteDownloads.items(store))
        run.cancel()
    }

    @Test
    fun eachRuleHoldsTheDownloadsAndLetsThemGoOn() = runTest {
        val manager = manager(DownloadRules(unmeteredOnly = true, chargingOnly = true, keepFreeBytes = 1_000_000))
        manager.add(request("0"))
        val good = network.conditions
        val run = launch { manager.run() }
        val held = listOf(
            DownloadConditions(online = false) to DownloadHold.NoNetwork,
            DownloadConditions(online = true, unmetered = false) to DownloadHold.MeteredNetwork,
            DownloadConditions(online = true, unmetered = true, charging = false) to DownloadHold.NotCharging,
            DownloadConditions(freeBytes = 999_999) to DownloadHold.LowSpace,
        )
        for ((conditions, hold) in held) {
            after(1.seconds)
            assertEquals(DownloadStatus.Running, manager.status("0"), "before $hold")
            network.conditions = conditions
            after(6.seconds)
            assertEquals(DownloadStatus.Waiting(hold), manager.status("0"))
            assertEquals(emptySet<String>(), network.now)
            network.came["0"] = 1
            network.conditions = good
            manager.refresh()
            after(1.milliseconds)
        }
        after(20.seconds)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        run.cancel()
    }

    @Test
    fun aDownloadThatDoesNotFitWaitsAndASmallerOneGoesOn() = runTest {
        network.film = true
        val manager = manager(DownloadRules(maxAtOnce = 1, keepFreeBytes = 1_000))
        manager.add(request("big"))
        manager.add(request("small"))
        network.came["small"] = 8
        network.conditions = DownloadConditions(freeBytes = 5_000)
        val run = launch { manager.run() }
        after(4.seconds)
        manager.pause("big")
        after(4.seconds)
        manager.resume("big")
        after(100.milliseconds)
        assertEquals(DownloadStatus.Waiting(DownloadHold.LowSpace), manager.status("big"))
        assertEquals(DownloadStatus.Finished, manager.status("small"))
        run.cancel()
    }

    @Test
    fun aFullDiskIsWaitedForAndAnotherFailureOfTheStoreIsNot() = runTest {
        val manager = manager(DownloadRules(keepFreeBytes = 1_000))
        manager.add(request("0"))
        network.fails = { _, step ->
            PlaybackError.StoreFailed("https://cdn.test/0", null, "disk full").takeIf { step == 3 }?.also {
                network.conditions = DownloadConditions(freeBytes = 10)
            }
        }
        val run = launch { manager.run() }
        after(1.minutes)
        assertEquals(DownloadStatus.Waiting(DownloadHold.LowSpace), manager.status("0"))
        network.fails = { _, step -> PlaybackError.StoreFailed("https://cdn.test/0", null, "no access").takeIf { step == 5 } }
        network.conditions = DownloadConditions(freeBytes = 1_000_000)
        after(1.minutes)
        assertIs<PlaybackError.StoreFailed>(assertIs<DownloadStatus.Failed>(manager.status("0")).error)
        network.fails = { _, _ -> null }
        assertTrue(manager.resume("0"))
        after(1.minutes)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        run.cancel()
    }

    @Test
    fun aFailureThatMayPassIsTriedAgainAfterLongerAndLongerWaits() = runTest {
        val manager = manager(DownloadRules(maxRetries = 4))
        manager.add(request("0"))
        val tries = ArrayList<Long>()
        network.fails = { _, step -> lost().takeIf { step == 2 }?.also { tries += testScheduler.currentTime / 1_000 } }
        val run = launch { manager.run() }
        after(30.seconds)
        assertEquals(DownloadStatus.Retrying(lost(), 3), manager.status("0"))
        after(10.minutes)
        // The waits of 5 to 40 seconds, and the second that each try takes.
        assertEquals(listOf(6L, 11L, 21L, 41L), tries.zipWithNext { a, b -> b - a })
        assertEquals(DownloadStatus.Failed(lost()), manager.status("0"))
        run.cancel()
    }

    @Test
    fun progressStartsTheCountOfFailuresAgain() = runTest {
        val manager = manager(DownloadRules(maxRetries = 1))
        manager.add(request("0"))
        val failed = HashSet<Int>()
        network.fails = { _, step -> lost().takeIf { failed.add(step) } }
        manager.runUntilDone()
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        assertEquals(10, failed.size)
    }

    @Test
    fun aFailureThatStaysIsNotTriedAgain() = runTest {
        val manager = manager()
        manager.add(request("0"))
        manager.add(request("1"))
        network.fails = { name, _ -> lost(SourceFailureReason.NotFound).takeIf { name == "0" } }
        manager.runUntilDone()
        assertIs<DownloadStatus.Failed>(manager.status("0"))
        assertEquals(DownloadStatus.Finished, manager.status("1"))
        assertEquals(1, network.begun.count { it == "0" })
    }

    @Test
    fun aNetworkThatComesBackEndsTheWaitForANewTry() = runTest {
        val manager = manager()
        manager.add(request("0"))
        network.fails = { _, _ -> lost(SourceFailureReason.NoNetwork) }
        val run = launch { manager.run() }
        after(2.minutes)
        network.conditions = DownloadConditions(online = false)
        after(10.seconds)
        assertEquals(DownloadStatus.Waiting(DownloadHold.NoNetwork), manager.status("0"))
        network.fails = { _, _ -> null }
        network.conditions = DownloadConditions(online = true)
        after(5.seconds)
        assertEquals(DownloadStatus.Running, manager.status("0"))
        run.cancel()
    }

    @Test
    fun aWatchedDownloadGoesByItselfAlsoAfterARestart() = runTest {
        val rules = DownloadRules(removeWatchedAfter = 2.days)
        val first = manager(rules)
        first.add(request("0"))
        first.add(request("1"))
        first.runUntilDone()
        assertTrue(first.setWatched("0"))
        val second = manager(rules)
        assertTrue(second.downloads.value.first().watched)
        val run = launch { second.run() }
        after(47.hours)
        assertEquals(listOf("0", "1"), second.order)
        after(2.hours)
        assertEquals(listOf("1"), second.order)
        assertEquals(listOf("https://cdn.test/1"), KiteDownloads.items(store))
        run.cancel()
    }

    @Test
    fun theSpeedAndTheTimeLeftAreTold() = runTest {
        val manager = manager()
        manager.add(request("0"))
        val run = launch { manager.run() }
        after(4500.milliseconds)
        val entry = manager.downloads.value.single()
        assertEquals(1_000, entry.bytesPerSecond)
        assertEquals(6.seconds, entry.timeLeft)
        assertEquals(6_000, entry.timeLeftMillis)
        manager.pause("0")
        assertNull(manager.downloads.value.single().bytesPerSecond)
        run.cancel()
    }

    @Test
    fun anotherChoiceForTheSameDownloadStartsItAgain() = runTest {
        val manager = manager()
        manager.add(request("0"))
        manager.add(request("1"))
        manager.runUntilDone()
        val better = request("0").copy(selection = DownloadSelection(maxVideoHeight = 1080))
        network.came["0"] = 4
        manager.add(better)
        assertEquals(listOf("0", "1"), manager.order)
        assertEquals(DownloadStatus.Queued, manager.status("0"))
        manager.runUntilDone()
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        assertFailsWith<IllegalArgumentException> { manager.add(DownloadRequest("0", "https://cdn.test/other")) }
        assertFailsWith<IllegalArgumentException> { manager.add(DownloadRequest("2", "https://cdn.test/0")) }
        assertEquals(better, manager.downloads.value.first().request)
    }

    @Test
    fun aChangeThatCannotBeStoredIsNotMade() = runTest {
        val manager = manager()
        manager.add(request("0"))
        files.failing = true
        val failure = assertFailsWith<PlaybackException> { manager.add(request("1")) }
        assertIs<PlaybackError.StoreFailed>(failure.error)
        assertFailsWith<PlaybackException> { manager.pause("0") }
        assertEquals(listOf("0"), manager.order)
        assertEquals(DownloadStatus.Queued, manager.status("0"))
        files.failing = false
        assertTrue(manager.pause("0"))
        assertEquals(DownloadStatus.Paused, manager.status("0"))
    }

    @Test
    fun twoThatDoNotFitTogetherGoOneAfterTheOther() = runTest {
        network.film = true
        network.fillsTheDisk = true
        network.conditions = DownloadConditions(freeBytes = 16_000)
        val manager = manager(DownloadRules(keepFreeBytes = 1_000))
        manager.add(request("0"))
        manager.add(request("1"))
        val run = launch { manager.run() }
        after(1.hours)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        assertEquals(DownloadStatus.Waiting(DownloadHold.LowSpace), manager.status("1"))
        network.conditions = DownloadConditions(freeBytes = 30_000)
        after(1.minutes)
        assertEquals(DownloadStatus.Finished, manager.status("1"))
        run.cancel()
    }

    @Test
    fun oneThatCanNeverFitStopsOnceItsSizeIsKnown() = runTest {
        network.film = true
        network.fillsTheDisk = true
        network.conditions = DownloadConditions(freeBytes = 9_000)
        val manager = manager(DownloadRules(maxAtOnce = 1, keepFreeBytes = 0))
        network.came["small"] = 9
        manager.add(request("big"))
        manager.add(request("small"))
        val run = launch { manager.run() }
        after(1.hours)
        assertEquals(DownloadStatus.Waiting(DownloadHold.LowSpace), manager.status("big"))
        assertEquals(DownloadStatus.Finished, manager.status("small"))
        run.cancel()
    }

    /** A stream states its size from its highest bandwidth, which is more than it takes. */
    @Test
    fun aStreamThatFitsIsNotHeldForTheSizeItStates() = runTest {
        network.fillsTheDisk = true
        network.states = 30_000
        network.conditions = DownloadConditions(freeBytes = 16_000)
        val manager = manager(DownloadRules(keepFreeBytes = 1_000))
        manager.add(request("0"))
        manager.add(request("1"))
        val run = launch { manager.run() }
        after(1.hours)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        run.cancel()
    }

    /** A stream that filled the disk waits for the size it states, and does not fill it again and again. */
    @Test
    fun aStreamThatFilledTheDiskWaitsForItsWholeSize() = runTest {
        val manager = manager(DownloadRules(keepFreeBytes = 0))
        manager.add(request("0"))
        network.conditions = DownloadConditions(freeBytes = 3_000)
        network.fails = { _, step -> PlaybackError.StoreFailed("https://cdn.test/0", null, "disk full").takeIf { step == 3 } }
        val run = launch { manager.run() }
        after(1.hours)
        assertEquals(DownloadStatus.Waiting(DownloadHold.LowSpace), manager.status("0"))
        assertEquals(1, network.begun.size)
        network.fails = { _, _ -> null }
        network.conditions = DownloadConditions(freeBytes = 8_000)
        after(1.minutes)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        run.cancel()
    }

    @Test
    fun manyThatStartWithNoKnownSizeDoNotFillTheDiskTogether() = runTest {
        network.fillsTheDisk = true
        network.film = true
        network.knowsItsSizeAt = 1
        network.conditions = DownloadConditions(freeBytes = 17_000)
        val manager = manager(DownloadRules(maxAtOnce = 6, keepFreeBytes = 0))
        for (each in 0..5) manager.add(request("$each"))
        val run = launch { manager.run() }
        after(1.hours)
        assertEquals(DownloadStatus.Finished, manager.status("0"))
        run.cancel()
    }

    @Test
    fun aSlowDownloadKeepsItsSpeedBetweenItsParts() = runTest {
        network.step = 20.seconds
        val manager = manager()
        manager.add(request("0"))
        val run = launch { manager.run() }
        after(41.seconds)
        repeat(120) {
            val speed = assertNotNull(manager.downloads.value.single().bytesPerSecond, "after ${41 + it} s")
            assertTrue(speed in 24..51, "$speed after ${41 + it} s")
            after(1.seconds)
        }
        run.cancel()
    }

    /** An app that writes the codec question in place makes a new object of it each time. */
    @Test
    fun theSameRequestWithItsOwnCodecQuestionLeavesTheDownloadAlone() = runTest {
        val manager = manager()
        fun again(answer: Boolean) = request("0").copy(selection = DownloadSelection(playsCodec = { answer }))
        manager.add(again(true))
        val run = launch { manager.run() }
        repeat(3) {
            after(1500.milliseconds)
            manager.add(again(it > 5))
        }
        assertEquals(1, network.begun.size)
        run.cancel()
    }

    @Test
    fun aStoreThatFailsOnAnEmptyListSaysSoAsAnyFailure() = runTest {
        val whole = store
        store = object : SegmentStore by whole {
            override fun remove(name: String) = throw IllegalStateException("the disk is gone")
        }
        val manager = manager()
        assertIs<PlaybackError.StoreFailed>(assertFailsWith<PlaybackException> { manager.pauseAll() }.error)
    }

    @Test
    fun aFinishedDownloadWhoseStateIsLostStaysInTheList() = runTest {
        val manager = manager()
        manager.add(request("0"))
        manager.runUntilDone()
        store.open(Downloads(store, offline = false, "https://cdn.test/0").stateName).use { it.putRecord(ByteArray(0)) }
        assertNull(KiteDownloads.status(MediaItem("https://cdn.test/0"), store))
        assertEquals(listOf("0"), manager().order)
        assertEquals(DownloadStatus.Queued, manager().status("0"), "it is looked at again")
    }

    /** A login with a time limit of its own throws a cancellation, which is no cancel of the download. */
    @Test
    fun aLoginThatTimesOutIsTriedAgainAsAnyFailure() = runTest {
        var calls = 0
        val manager = manager(DownloadRules(maxRetries = 2)) {
            calls++
            withTimeout(1.seconds) { awaitCancellation() }
        }
        manager.add(request("0"))
        manager.runUntilDone()
        assertEquals(3, calls)
        assertIs<DownloadStatus.Failed>(manager.status("0"))
    }

    @Test
    fun aDownloadIsRemovedOnAFullDisk() = runTest {
        val manager = manager()
        for (each in 0..1) manager.add(request("$each"))
        manager.runUntilDone()
        for (each in 0..1) {
            files.room = 0
            val _ = runCatching { manager.remove("$each") }
            files.room = Long.MAX_VALUE
            assertNull(KiteDownloads.status(MediaItem("https://cdn.test/$each"), store))
            val left = listOf("1").drop(each)
            assertEquals(left, manager.order)
            assertEquals(left, manager().order, "after a restart")
        }
    }

    /** Each try of a server without ranges starts from nothing, and coming as far as before is no progress. */
    @Test
    fun aServerThatStartsOverEachTimeIsNotAskedForEver() = runTest {
        val manager = manager(DownloadRules(maxRetries = 3))
        manager.add(request("0"))
        network.fails = { name, step -> lost().takeIf { step == 5 }?.also { network.came[name] = 0 } }
        manager.runUntilDone()
        assertIs<DownloadStatus.Failed>(manager.status("0"))
        assertEquals(4, network.begun.size)
    }

    @Test
    fun theSameRequestAgainLeavesTheDownloadAlone() = runTest {
        val manager = manager()
        manager.add(request("0"))
        val run = launch { manager.run() }
        repeat(3) {
            after(1500.milliseconds)
            manager.add(request("0"))
        }
        assertEquals(1, network.begun.size)
        run.cancel()
    }

    @Test
    fun aWorkerWaitsForTheListWhileTheAppRunsIt() = runTest {
        val manager = manager()
        manager.add(request("0"))
        val run = launch { manager.run() }
        runCurrent()
        val worker = launch { manager.runUntilDone() }
        after(5.seconds)
        assertFalse(worker.isCompleted)
        after(6.seconds)
        assertTrue(worker.isCompleted)
        assertTrue(run.isActive)
        run.cancel()
    }

    @Test
    fun aDownloadThatStandsStillHasNoSpeed() = runTest {
        val manager = manager()
        manager.add(request("0"))
        val run = launch { manager.run() }
        after(5500.milliseconds)
        assertNotNull(manager.downloads.value.single().bytesPerSecond)
        network.step = 1.hours
        after(1.minutes)
        assertEquals(DownloadStatus.Running, manager.status("0"))
        assertNull(manager.downloads.value.single().bytesPerSecond)
        run.cancel()
    }

    @Test
    fun aResumeThatCannotBeStoredDoesNotTryAgain() = runTest {
        val manager = manager()
        manager.add(request("0"))
        network.fails = { _, _ -> lost(SourceFailureReason.NotFound) }
        val run = launch { manager.run() }
        after(5.seconds)
        files.failing = true
        assertFailsWith<PlaybackException> { manager.resume("0") }
        files.failing = false
        after(1.minutes)
        assertEquals(1, network.begun.size)
        assertIs<DownloadStatus.Failed>(manager.status("0"))
        run.cancel()
    }

    private companion object {
        const val STEPS = 10
    }
}
