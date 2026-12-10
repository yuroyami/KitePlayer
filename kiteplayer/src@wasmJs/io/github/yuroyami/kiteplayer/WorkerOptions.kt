package io.github.yuroyami.kiteplayer

/**
 * How [KitePlayerWorker.start] starts a worker player: where its three modules are, whether it
 * keeps the screen awake, and the [PlayerConfig] the worker builds its player on (#902).
 *
 * A new setting of the worker player joins this class, so it needs no new overload of `start`.
 *
 * @property workerUrl the worker binary, `kiteplayer-web-worker.mjs`, as the page serves it.
 * @property codecUrl the codec module, `kite.mjs`. A relative address is read against the page's,
 *           as [workerUrl] is.
 * @property libassUrl the libass module, `kiteass.mjs`, which draws ASS subtitles as their authors
 *           styled them. A relative address is read against the page's. The worker starts loading
 *           it at once and does not wait for it: an ASS track that opens first is kept until it
 *           lands. Without the module, ASS draws with the built-in styling. Null loads nothing now,
 *           and the first ASS track then looks beside the worker binary.
 * @property keepDisplayAwake whether the page's screen stays awake while the worker plays a picture
 *           on its canvas (#238), which a canvas does not get from the browser by itself.
 * @property config the settings the worker's player is built with. Every field that is a plain
 *           value crosses to the worker. A field that holds code cannot cross a thread, so `start`
 *           refuses a config in which one is set: [Backends.backend], [Backends.output],
 *           [NetworkConfig.ioResolver], [NetworkConfig.segmentStore], [NetworkRecovery.status] and
 *           [AudioConfig.resampler].
 */
public class WorkerOptions(
    public val workerUrl: String = "./kiteplayer-web-worker.mjs",
    public val codecUrl: String = "./kite.mjs",
    public val libassUrl: String? = "./kiteass.mjs",
    public val keepDisplayAwake: Boolean = true,
    public val config: PlayerConfig = PlayerConfig(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkerOptions) return false
        return workerUrl == other.workerUrl &&
            codecUrl == other.codecUrl &&
            libassUrl == other.libassUrl &&
            keepDisplayAwake == other.keepDisplayAwake &&
            config == other.config
    }

    override fun hashCode(): Int {
        var result = workerUrl.hashCode()
        result = 31 * result + codecUrl.hashCode()
        result = 31 * result + (libassUrl?.hashCode() ?: 0)
        result = 31 * result + keepDisplayAwake.hashCode()
        result = 31 * result + config.hashCode()
        return result
    }

    override fun toString(): String =
        "WorkerOptions(workerUrl=$workerUrl, codecUrl=$codecUrl, libassUrl=$libassUrl, " +
            "keepDisplayAwake=$keepDisplayAwake, config=$config)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        workerUrl: String = this.workerUrl,
        codecUrl: String = this.codecUrl,
        libassUrl: String? = this.libassUrl,
        keepDisplayAwake: Boolean = this.keepDisplayAwake,
        config: PlayerConfig = this.config,
    ): WorkerOptions = WorkerOptions(
        workerUrl = workerUrl,
        codecUrl = codecUrl,
        libassUrl = libassUrl,
        keepDisplayAwake = keepDisplayAwake,
        config = config,
    )
}
