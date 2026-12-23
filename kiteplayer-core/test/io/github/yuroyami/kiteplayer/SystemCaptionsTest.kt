package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The track an open chooses for what the viewer asked the system about captions (#1333). */
class SystemCaptionsTest {

    private val english = TrackId(2)
    private val french = TrackId(3)

    private fun film(audio: String) = MediaScript(
        durationUs = 2_000_000,
        hasAudio = false,
        additionalAudioTracks = listOf(ScriptedAudioTrack(index = 1, marker = 1f, language = audio, isDefault = true)),
        additionalSubtitleTracks = listOf(
            ScriptedSubtitleTrack(index = 2, cues = emptyList(), language = "eng", isDefault = true),
            ScriptedSubtitleTrack(index = 3, cues = emptyList(), language = "fra"),
        ),
    )

    private suspend fun kotlinx.coroutines.test.TestScope.chosen(audio: String, captions: SystemCaptions?): TrackId? {
        val config = PlayerConfig(subtitles = SubtitleConfig(autoSelect = false).withSystemCaptions(captions))
        val harness = CoreHarness(this, script = film(audio), config = config)
        harness.openWithRenderer()
        return harness.core.snapshots.value.tracks.selectedSubtitle.also { harness.close() }
    }

    @Test
    fun aViewerWhoWantsCaptionsGetsThemUnderAnySound() = runTest {
        val always = SystemCaptions(CaptionsWanted.Always, listOf("fr-CA"))
        assertEquals(french, chosen("fra", always))
        assertEquals(french, chosen("eng", always))
        assertEquals(english, chosen("eng", SystemCaptions(CaptionsWanted.Always, listOf("de"))), "a film without the language shows its default track")
    }

    @Test
    fun aViewerWhoWantsForeignSoundCaptionedGetsThemOnlyThere() = runTest {
        val foreign = SystemCaptions(CaptionsWanted.OtherLanguage, listOf("fr"))
        assertEquals(french, chosen("eng", foreign))
        assertEquals(null, chosen("fra", foreign))
    }

    @Test
    fun aViewerWhoWantsNoneGetsNone() = runTest {
        assertEquals(null, chosen("eng", SystemCaptions(CaptionsWanted.No, listOf("fr"))))
        assertEquals(null, chosen("eng", null), "a system that cannot say changes nothing")
    }

    @Test
    fun theOwnLanguagesOfTheAppComeAfterTheViewers() {
        val config = SubtitleConfig(preferredLanguages = listOf("en", "fr")).withSystemCaptions(SystemCaptions(CaptionsWanted.Always, listOf("fr", "de")))
        assertEquals(listOf("fr", "de", "en"), config.preferredLanguages)
    }
}
