package io.github.yuroyami.kiteplayer

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every setter of [KitePlayer] has a field in [PlayerMemento], or its page says that it stays behind (#1217). */
class MementoCoverageTest {

    /** The setters that the page of [PlayerMemento] names as staying behind. Keep the two in step. */
    private val staysBehind = setOf(
        // It fits one film.
        "PictureCrop",
        "Markers", "ExternalClock", "KeyframeChoice", "DuckLevel", "SubtitleSafeArea", "ControlsInset", "SleepTimer",
        "ReplayGain", "LoudnessTarget", "BinauralDownmix", "Crossfeed", "VocalRemoval", "OutputMode", "AudioPurpose", "SubtitleLineFilter",
        // Write into the queue's own item, which the memento holds.
        "ItemDetails", "ItemCover", "ItemChapters",
        // An app that wants it after a restart stores PlayerSnapshot.keptTracks (#1727).
        "KeptTracks",
        // Follows the system, and the binding sets it again (#1303).
        "SystemCaptionLook",
    )

    @Test
    fun everySetterTravelsOrIsNamed() {
        val setters = KitePlayer::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && it.name.startsWith("set") && !it.name.endsWith("\$default") }
            .map { it.name.removePrefix("set").substringBefore('-') }
            // One setter for two fields, maxBitrate and maxVideoHeight (#1175).
            .map { if (it == "VariantLimits") "MaxBitrate" else it }
            .toSortedSet()
        assertTrue("Volume" in setters && "SubtitleDelay" in setters, "the reflection found only $setters")
        val fields = PlayerMemento::class.java.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) }
            .map { it.name.lowercase() }
        // A field can say its unit too, as `pitchSemitones` does, or be one of a pair, as `abLoopA` is.
        val missing = setters.filter { setter -> setter !in staysBehind && fields.none { it.startsWith(setter.lowercase()) } }
        assertEquals(emptyList(), missing, "settings that a restore loses without a word")
        assertEquals(emptySet(), staysBehind - setters, "names that are no setter")
    }
}
