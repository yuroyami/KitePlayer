package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlin.time.Duration

/**
 * What the default controls do beyond their buttons and their words. The Compose controls and the native
 * views take the same one.
 */
public class PlayerControlsOptions(
    /**
     * How long the sound takes to fade out before the sleep timer of the controls pauses, or zero for no fade.
     * Ten seconds by default. See [KitePlayer.setSleepTimer].
     */
    public val sleepFade: Duration = KitePlayer.DEFAULT_SLEEP_FADE,
) {
    init {
        require(sleepFade.isFinite() && sleepFade >= Duration.ZERO) { "sleepFade must be finite and not negative, was $sleepFade" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsOptions && sleepFade == other.sleepFade

    override fun hashCode(): Int = sleepFade.hashCode()

    override fun toString(): String = "PlayerControlsOptions(sleepFade=$sleepFade)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(sleepFade: Duration = this.sleepFade): PlayerControlsOptions = PlayerControlsOptions(sleepFade = sleepFade)

    public companion object {
        /** The defaults, one instance for every default parameter. */
        public val Default: PlayerControlsOptions = PlayerControlsOptions()
    }
}
