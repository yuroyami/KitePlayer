package io.github.yuroyami.kiteplayer.carplay

/**
 * The words [KitePlayerCarPlay] shows on the car screen. Pass translated words for your app's
 * languages.
 *
 * @param loading a list whose nodes are still loading.
 * @param empty a folder with no nodes.
 * @param failed a folder that could not be loaded. The library's message shows under it.
 * @param cannotPlay the alert after a pick that did not play, when the library gave no message.
 * @param playAll the first row of a node that is a folder and also plays.
 * @param dismiss the button that closes the alert.
 */
public class CarPlayLabels(
    public val loading: String = "Loading",
    public val empty: String = "Nothing here",
    public val failed: String = "Could not load",
    public val cannotPlay: String = "Cannot play this",
    public val playAll: String = "Play all",
    public val dismiss: String = "OK",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CarPlayLabels) return false
        return loading == other.loading &&
            empty == other.empty &&
            failed == other.failed &&
            cannotPlay == other.cannotPlay &&
            playAll == other.playAll &&
            dismiss == other.dismiss
    }

    override fun hashCode(): Int {
        var result = loading.hashCode()
        result = 31 * result + empty.hashCode()
        result = 31 * result + failed.hashCode()
        result = 31 * result + cannotPlay.hashCode()
        result = 31 * result + playAll.hashCode()
        result = 31 * result + dismiss.hashCode()
        return result
    }

    override fun toString(): String =
        "CarPlayLabels(loading=$loading, empty=$empty, failed=$failed, cannotPlay=$cannotPlay, playAll=$playAll, dismiss=$dismiss)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        loading: String = this.loading,
        empty: String = this.empty,
        failed: String = this.failed,
        cannotPlay: String = this.cannotPlay,
        playAll: String = this.playAll,
        dismiss: String = this.dismiss,
    ): CarPlayLabels = CarPlayLabels(loading, empty, failed, cannotPlay, playAll, dismiss)
}
