package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The app's own chapters of an item (#1682): in place of the file's, beside them, and late. */
class ItemChaptersTest {

    private val script = MediaScript(
        durationUs = 30_000_000,
        chapters = listOf(
            Chapter(index = 0, start = 0.seconds, end = 10.seconds, title = "one"),
            Chapter(index = 1, start = 10.seconds, end = null, title = "two"),
        ),
    )

    private val given = listOf(Chapter(start = 20.seconds, title = "late"), Chapter(start = 5.seconds, title = "early"))
    private val intro = Chapter(start = 2.seconds, end = 6.seconds, title = "Intro", skipType = ChapterSkipType.OpeningCredits)

    private suspend fun TestScope.opened(item: MediaItem): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(item)
        harness.run(100.milliseconds)
        return harness to KitePlayer(harness.core)
    }

    @Test
    fun theAppsListTakesThePlaceOfTheFilesAndIsPutInOrder() = runTest {
        val (harness, player) = opened(MediaItem("scripted://media", chapters = given))
        assertEquals(
            listOf(Chapter(0, 5.seconds, 20.seconds, "early"), Chapter(1, 20.seconds, null, "late")),
            player.state.value.chapters,
        )
        player.nextChapter()
        harness.run(100.milliseconds)
        assertEquals(5.seconds, player.position())
        player.nextChapter()
        harness.run(100.milliseconds)
        assertEquals(20.seconds, player.position())
        assertEquals("late", player.chapterAt(player.position())?.title)
        harness.close()
    }

    @Test
    fun theAppsListJoinsTheFilesWhenTheAppSaysSo() = runTest {
        val item = MediaItem("scripted://media", chapters = listOf(intro, Chapter(start = 10.seconds, title = "mine")), keepsFileChapters = true)
        val (harness, player) = opened(item)
        assertEquals(listOf("one", "Intro", "mine"), player.state.value.chapters.map { it.title })
        assertEquals(listOf(0, 1, 2), player.state.value.chapters.map { it.index })
        assertEquals(ChapterSkipType.OpeningCredits, player.chapterAt(3.seconds)?.skipType)
        assertEquals("one", player.chapterAt(7.seconds)?.title, "the file's chapter goes on after the intro")
        harness.close()
    }

    @Test
    fun aListThatComesLateIsTakenAndAnnounced() = runTest {
        val (harness, player) = opened(MediaItem("scripted://media"))
        val crossed = mutableListOf<String?>()
        val listening = backgroundScope.launch {
            player.events.collect { if (it is PlayerEvent.ChapterChanged) crossed += it.chapter?.title }
        }
        harness.core.play()
        harness.run(3.seconds)
        crossed.clear()
        player.setItemChapters(listOf(intro))
        harness.run(200.milliseconds)
        assertEquals(listOf<String?>("Intro"), crossed)
        assertEquals(listOf(intro), player.state.value.media?.chapters)
        harness.run(4.seconds)
        assertEquals(listOf("Intro", null), crossed)
        player.setItemChapters(emptyList())
        harness.run(200.milliseconds)
        assertEquals(script.chapters, player.state.value.chapters)
        assertEquals(1, harness.backend.sessions.size, "the item opened again")
        listening.cancel()
        player.stop()
        assertFailsWith<IllegalStateException> { player.setItemChapters(given) }
        harness.close()
    }

    @Test
    fun timesCountFromTheStartOfAClippedItem() = runTest {
        val (harness, player) = opened(MediaItem("scripted://media", clip = MediaClip(5.seconds, 25.seconds), chapters = given, keepsFileChapters = true))
        assertEquals(listOf("one", "early", "late"), player.state.value.chapters.filter { it.title != "two" }.map { it.title })
        player.seekToChapter(1)
        harness.run(100.milliseconds)
        assertEquals(5.seconds, player.position())
        harness.close()
    }

    @Test
    fun aMementoKeepsTheList() {
        val item = MediaItem(
            "a.mp3",
            chapters = listOf(intro.copy(imageUri = "https://example.com/1.png?token=SECRET", link = "https://example.com/1"), Chapter(1, 9.seconds)),
            keepsFileChapters = true,
        )
        val memento = PlayerMemento(
            queue = listOf(item), queueIndex = 0, position = 1.seconds, speed = 1.0, preservePitch = true, volume = 1f, muted = false,
            loop = LoopMode.Off, shuffle = false, subtitleDelay = 0.seconds, audioDelay = 0.seconds,
            audioLanguage = null, subtitleLanguage = null, subtitlesOff = false,
        )
        assertEquals(item, PlayerMemento.fromProperties(memento.asProperties()).queue.single())
        assertEquals(false, memento.asProperties(includeSecrets = false).values.any { "SECRET" in it })
        assertEquals(false, "SECRET" in item.chapters.toString())
    }
}
