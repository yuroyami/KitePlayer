package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.Immutable
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderStats

/**
 * Every word of [AudioVizSettings] and [AudioVizBrowser], in English by default. A screen reader
 * reads the same words, so an application in another language passes its own (#1318).
 *
 * The names of the drawings, their settings, the palettes and the ways of changing are keys inside
 * the library, so they stay as they are there and [nameOf] translates them for the screen.
 */
@Immutable
public class AudioVizPanelLabels(
    /** The first heading, from the name of the drawing on screen. */
    public val tune: (String) -> String = { "Tune $it" },
    /** For a drawing with no settings. */
    public val nothingToTune: String = "This drawing has nothing of its own to tune.",
    public val reset: String = "Reset",
    /** The heading over the parts of a drawing that change with the song. */
    public val recipe: String = "Recipe",
    /** The note under [recipe], from the number of changes so far. */
    public val recipeChanges: (Int) -> String = { "These controls shape the current visual. $it changes so far." },
    public val mutateNow: String = "Mutate now",
    public val palette: String = "Palette",
    public val finishing: String = "Finishing",
    public val glow: String = "Glow round bright parts",
    public val fringes: String = "Colour fringes at the edges",
    public val corners: String = "Darker corners",
    public val grain: String = "Film grain",
    public val tear: String = "Tear when a drop lands",
    public val screenLines: String = "Old screen lines",
    public val allBackOn: String = "All back on",
    public val detail: String = "Detail",
    public val trailResolution: String = "Trail resolution",
    /** The note over [trailResolution], from its percentage. */
    public val trailShare: (Int) -> String = { "Trails render at $it% of the view" },
    public val simplify: String = "Simplify the drawing while frames run slow",
    /** Where the time of a frame goes. */
    public val timing: (RenderStats) -> String = ::timing,
    public val motion: String = "Motion",
    public val reducedMotion: String = "Reduced motion",
    public val director: String = "Director",
    public val directed: String = "Change drawings with the music",
    /** Shown when no way of changing is chosen. */
    public val musicDecides: String = "Music decides",
    public val back: String = "Back",
    public val next: String = "Next",
    /** What a screen reader says for one option of a choice, from the choice, the option's number and their count. */
    public val option: (String, Int, Int) -> String = { group, number, count -> "$group, $number of $count" },
    /** The heading of the browser. */
    public val browse: String = "Browse",
    public val searchHint: String = "Search by name",
    /** The note under [browse], from the number of drawings. */
    public val browseNote: (Int) -> String = { "$it presets. Tap one to show it." },
    /** A name of the library on screen: a drawing, a setting or its options, a palette, a way of changing. */
    public val nameOf: (String) -> String = { it },
)

/** One instance for every default parameter, so a default never defeats Compose's skipping. */
internal val DefaultPanelLabels: AudioVizPanelLabels = AudioVizPanelLabels()
