@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** What a viewer picks in one item of a queue plays in the next ones too (#1727). */
class KeptTracksTest {

    private val line = listOf(SubtitleCue.Text(0L, 2_000_000L, listOf(StyledSpan("A line"))))

    private fun episode(sounds: List<String>, subtitles: List<String>, forced: String? = null, title: String? = null) = MediaScript(
        durationUs = 3_000_000,
        hasVideo = false,
        hasAudio = false,
        additionalAudioTracks = sounds.mapIndexed { at, language ->
            ScriptedAudioTrack(at, marker = 0.1f, language = language, isDefault = at == 0, title = title.takeIf { at == sounds.lastIndex })
        },
        additionalSubtitleTracks = subtitles.mapIndexed { at, language -> ScriptedSubtitleTrack(10 + at, line, language, isDefault = at == 0) } +
            listOfNotNull(forced?.let { ScriptedSubtitleTrack(20, line, it, isForced = true) }),
    )

    private suspend fun TestScope.queue(scripts: List<MediaScript>, queue: QueueConfig): CoreHarness {
        val harness = CoreHarness(this, script = scripts.first(), config = PlayerConfig(queue = queue))
        harness.backend.scriptFor = { item -> scripts[item.uri.substringAfterLast('/').toInt()] }
        harness.core.openQueue(scripts.indices.map { MediaItem("scripted://host/$it") }, 0)
        harness.run(100.milliseconds)
        return harness
    }

    private val CoreHarness.state get() = core.snapshots.value

    private suspend fun CoreHarness.pick(kind: TrackKind, track: Int?) {
        val reply = CompletableDeferred<TrackChange>()
        core.post(CoreCommand.SelectTrack(kind, track?.let(::TrackId), reply))
        run(300.milliseconds)
        reply.await()
    }

    /** The languages of the sound and of the subtitles that play. */
    private fun CoreHarness.languages(): Pair<String?, String?> = state.tracks.let { tracks ->
        fun of(id: TrackId?) = tracks.all.firstOrNull { it.id == id }?.language
        of(tracks.selectedAudio) to of(tracks.selectedSubtitle)
    }

    private val series = listOf(
        episode(listOf("eng", "jpn"), listOf("jpn", "eng")),
        episode(listOf("ger", "eng"), listOf("ger")),
        episode(listOf("jpn", "eng"), listOf("eng", "jpn")),
    )

    @Test
    fun theNextItemsPlayTheChosenLanguages() = runTest {
        for (gapless in listOf(true, false)) {
            val harness = queue(series, QueueConfig(gapless = gapless, keepTrackChoice = true))
            harness.pick(TrackKind.Audio, 1)
            harness.pick(TrackKind.Subtitle, 11)
            assertEquals(KeptTracks(KeptTrack("jpn"), KeptTrack("eng")), harness.state.keptTracks)
            harness.core.play()
            harness.run(4.seconds)
            assertEquals(1, harness.state.queueIndex)
            assertEquals("ger" to "ger", harness.languages(), "an item without them follows the normal rules, gapless $gapless")
            harness.run(3.seconds)
            assertEquals(2, harness.state.queueIndex)
            assertEquals("jpn" to "eng", harness.languages(), "gapless $gapless")
            harness.close()
        }
    }

    @Test
    fun nothingIsKeptWithoutTheSetting() = runTest {
        val harness = queue(series.filterIndexed { at, _ -> at != 1 }, QueueConfig())
        harness.pick(TrackKind.Subtitle, 11)
        assertNull(harness.state.keptTracks)
        harness.core.queueNext()
        harness.run(300.milliseconds)
        assertEquals("jpn" to "eng", harness.languages(), "the defaults of the file")
        harness.close()
    }

    @Test
    fun subtitlesStayOffExceptTheForcedLines() = runTest {
        val scripts = listOf(
            episode(listOf("eng"), listOf("eng")),
            episode(listOf("eng"), listOf("eng")),
            episode(listOf("eng"), listOf("eng"), forced = "eng"),
        )
        val harness = queue(scripts, QueueConfig(keepTrackChoice = true))
        assertEquals("eng" to "eng", harness.languages())
        harness.pick(TrackKind.Subtitle, null)
        harness.core.queueNext()
        harness.run(300.milliseconds)
        assertEquals("eng" to null, harness.languages())
        harness.core.queueNext()
        harness.run(300.milliseconds)
        assertEquals(TrackId(20), harness.state.tracks.selectedSubtitle)
        harness.close()
    }

    @Test
    fun aCommentaryIsKeptAsOneAndTheChoiceCanBeForgotten() = runTest {
        val scripts = List(3) { episode(listOf("eng", "eng"), emptyList(), title = "Commentary") }
        val harness = queue(scripts, QueueConfig(keepTrackChoice = true))
        harness.pick(TrackKind.Audio, 1)
        harness.core.queueNext()
        harness.run(300.milliseconds)
        assertEquals(TrackId(1), harness.state.tracks.selectedAudio)
        harness.core.post(CoreCommand.SetKeptTracks(null, CompletableDeferred()))
        harness.run(20.milliseconds)
        assertNull(harness.state.keptTracks)
        harness.core.queueNext()
        harness.run(300.milliseconds)
        assertEquals(TrackId(0), harness.state.tracks.selectedAudio)
        harness.close()
    }

    /** The choice comes back with the player, and what a restore picks is no choice of the viewer (review of #1727). */
    @Test
    fun aRestoreBringsTheChoiceBack() = runTest {
        val config = QueueConfig(keepTrackChoice = true)
        val first = queue(series, config)
        first.pick(TrackKind.Audio, 1)
        first.core.queueNext()
        first.run(500.milliseconds)
        first.pick(TrackKind.Subtitle, null)
        val memento = PlayerMemento.fromProperties(KitePlayer(first.core).memento().asProperties())
        assertEquals(KeptTracks(KeptTrack("jpn"), subtitlesOff = true), memento.keptTracks)
        first.close()
        for (wanted in listOf(memento, memento.copy(keptTracks = null, audioLanguage = "eng"))) {
            val again = queue(series, config)
            val player = KitePlayer(again.core)
            player.stop()
            player.restore(wanted)
            again.run(500.milliseconds)
            assertEquals(1, again.state.queueIndex)
            assertEquals(wanted.keptTracks, again.state.keptTracks)
            again.close()
        }
    }
}
