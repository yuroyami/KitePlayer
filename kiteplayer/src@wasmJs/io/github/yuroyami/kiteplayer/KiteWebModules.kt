@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteffmpeg.AsyncMediaRuntime
import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteffmpeg.WebAsyncCodecArtifacts

/**
 * Which codec module a page may load (#58).
 *
 * A multi-threaded build of the codec module needs `SharedArrayBuffer`, which a browser gives
 * only to a page that is cross-origin isolated: one served with
 * `Cross-Origin-Opener-Policy: same-origin` and `Cross-Origin-Embedder-Policy: require-corp`.
 * Imported on a page without them, such a module hangs rather than failing, and the page never
 * finishes loading with nothing in the console. So the choice is made here, before the import:
 *
 * ```kotlin
 * KiteFFmpegWeb.load(KiteWebModules.codecModuleUrl(threaded = "./kite-mt.mjs"))
 * ```
 *
 * KiteFFmpeg publishes only the single-threaded module today, which needs no headers and which
 * every page gets from [codecModuleUrl] with no threaded module named. A worker is isolated
 * exactly when the page that started it is, so `KitePlayerWorker.start` takes the same answer as
 * its `codecUrl`.
 *
 * A player on the page reads network media only through an async codec module (#906). Load one
 * after the codec module, and every player made afterwards reads through it:
 *
 * ```kotlin
 * KiteFFmpegWeb.load("./kite.mjs")
 * KiteWebModules.loadAsyncCodec()
 * val player = KitePlayer()
 * player.open(MediaItem("https://example.com/clip.mp4"))
 * ```
 */
public object KiteWebModules {

    /**
     * True when this page, or the worker this runs in, is cross-origin isolated and may use
     * `SharedArrayBuffer`. False in a runtime with no such notion, such as Node.
     */
    public val isCrossOriginIsolated: Boolean
        get() = webCrossOriginIsolated()

    /**
     * [threaded] when there is one and this page is cross-origin isolated, and [singleThreaded]
     * otherwise. Ask before the import: it is the import of a threaded module on a page that is not
     * isolated that hangs.
     */
    public fun codecModuleUrl(singleThreaded: String = "./kite.mjs", threaded: String? = null): String =
        chooseCodecModule(isCrossOriginIsolated, singleThreaded, threaded)

    /** The runtime of the async codec module that [loadAsyncCodec] loaded, or null before it. */
    internal var asyncRuntime: AsyncMediaRuntime? = null
        private set

    /** True once [loadAsyncCodec] has loaded an async codec module on this page. */
    public val isAsyncCodecLoaded: Boolean get() = asyncRuntime != null

    /**
     * Loads one of KiteFFmpeg's async codec modules (#906). Every player made on this page
     * afterwards reads its items through it, so a read that waits for the network suspends, and an
     * `http` or `https` item plays on the page. A player made before keeps its blocking reads.
     *
     * The module is `kite-jspi.mjs` when the browser has JavaScript Promise Integration and
     * `kite-asyncify.mjs` otherwise. Both are in the `kiteffmpeg-web-async` jar of the KiteFFmpeg
     * release this KitePlayer pins. A second call does nothing.
     *
     * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the module cannot load.
     */
    public suspend fun loadAsyncCodec(
        jspiUrl: String? = "./kite-jspi.mjs",
        asyncifyUrl: String? = "./kite-asyncify.mjs",
    ) {
        if (asyncRuntime != null) return
        val loaded = KiteFFmpegWeb.loadAsyncRuntime(WebAsyncCodecArtifacts(jspiUrl, asyncifyUrl))
        // Two calls in flight: the first to finish keeps its runtime, and the other closes its own.
        if (asyncRuntime == null) asyncRuntime = loaded else loaded.close()
    }
}

/** The choice of [KiteWebModules.codecModuleUrl], for a page whose isolation is [isolated]. */
internal fun chooseCodecModule(isolated: Boolean, singleThreaded: String, threaded: String?): String =
    if (threaded != null && isolated) threaded else singleThreaded

@JsFun("() => globalThis.crossOriginIsolated === true && typeof SharedArrayBuffer === 'function'")
private external fun webCrossOriginIsolated(): Boolean
