package io.github.yuroyami.kiteplayer

/**
 * Whether a video asks the display for its own frame rate, on Android 11 and later (#1400).
 *
 * At 60 Hz the pictures of a 24 fps film stay for two and three refreshes in turn, which shows as
 * judder in slow pans. At 24 Hz, or a multiple of it, each picture stays as long as the next.
 */
public enum class DisplayRateMatch {
    /** Asks, and the display changes only where the viewer sees nothing of it, as most phones can. The default. */
    Seamless,

    /**
     * Asks for the change even where the screen goes black for it, for one to two seconds, as a
     * television does when it changes its mode. The view asks when the video opens, with the rate its
     * file states, and corrects it once the pictures were measured.
     *
     * For films and episodes, not for videos of a few minutes. The viewer decides as well, with the
     * setting "Match content frame rate" of the device:
     * `DisplayManager.getMatchContentFrameRateUserPreference()` says whether a switch will come. Before
     * Android 12 this is the same as [Seamless].
     */
    Always,

    /** Never asks. The display keeps the rate the system chose. */
    Off,
}
