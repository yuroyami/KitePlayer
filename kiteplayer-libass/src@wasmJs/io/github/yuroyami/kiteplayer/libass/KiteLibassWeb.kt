@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.libass

import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.await

/**
 * The web half's one setup step, and usually not even that.
 *
 * On every other platform libass is linked in. In a browser it is a separate wasm module,
 * `kiteass.mjs` beside `kiteass.wasm`, which the page hosts the way it hosts the codec module. The
 * two files come as the libass `web` zip on the project's GitHub release page, because a Kotlin
 * Toolchain publication carries no extra files. The first ASS track a player meets starts loading
 * [DEFAULT_URL] on its own. That address is a dynamic import inside the Kotlin/Wasm glue module,
 * so it resolves beside that module, not beside the page: a page that serves the two files next
 * to its compiled Kotlin needs no code here, and a page that keeps them in another folder calls
 * [load] with an absolute address, or hands the worker player its `libassUrl`. Until the module arrives the track draws nothing:
 * the engine keeps what it was told and hands it over the moment the module lands, and
 * typesetting begins there. A load that fails, or that has not finished after ten seconds, hands
 * the track to the built-in styling, with a warning. A module that lands later still serves the
 * next player.
 * A page that wants no blank first seconds calls [load] (or [attach] with a module it instantiated
 * itself) before it creates a player; a page that keeps the files elsewhere must.
 *
 * There is no system font on the web. Fonts reach libass as container attachments, through
 * `SubtitleConfig.fonts`, or from the script's own `[Fonts]` section. The built-in styling draws a
 * track that comes with none of these, with a warning (#1363).
 */
public object KiteLibassWeb {

    internal var module: JsAny? = null
    internal var loadFailure: Throwable? = null
    private var loading: Boolean = false
    private var loadStarted: TimeMark? = null

    /** The [load] calls in flight. A background load that fails beside one leaves the outcome to it (#897). */
    private var explicitLoads: Int = 0

    /** True while a failed background load waits for an explicit one to decide. */
    private var waitingOnExplicit: Boolean = false

    /** Bumped by [resetForTesting], so a load started before a reset cannot land after it. */
    private var loadGeneration: Int = 0

    /** How long a background load may take before pending engines fall back (#291). */
    internal var loadDeadline: Duration = LOAD_DEADLINE_SECONDS.seconds

    /** The module import. A test replaces it with a promise it controls. */
    internal var importModule: (String) -> Promise<JsAny> = ::webImportModule

    /** Seconds a background load may take before a waiting track uses the built-in styling. */
    internal const val LOAD_DEADLINE_SECONDS: Int = 10

    public val isLoaded: Boolean get() = module != null

    /**
     * Where the first ASS track looks for the module when nothing was loaded or attached. It
     * resolves against the Kotlin/Wasm module that imports it, not against the page.
     */
    public const val DEFAULT_URL: String = "./kiteass.mjs"

    /** Adopts a module the page instantiated itself: `(await import("./kiteass.mjs")).default()`. */
    public fun attach(libassModule: JsAny) {
        val established = module
        if (established != null) {
            if (established === libassModule) return
            throw IllegalStateException("a different libass module is already attached; attach once per page.")
        }
        if (!webIsLibassModule(libassModule)) {
            throw IllegalArgumentException(
                "This is not the libass web module: it lacks _kass_open or HEAPU8. Host the kiteass.mjs " +
                    "and kiteass.wasm that kiteplayer-libass builds, with HEAPU8 among the exported runtime methods.",
            )
        }
        module = libassModule
        loadFailure = null
    }

    /** Fetches and instantiates the module at [url]. Calling twice is a no-op. */
    public suspend fun load(url: String = DEFAULT_URL) {
        if (module != null) return
        val generation = loadGeneration
        explicitLoads++
        try {
            val loaded = importModule(url).await<JsAny>()
            if (module != null) return
            attach(loaded)
        } catch (failure: Throwable) {
            // The background load already failed and left the waiting engines to this one.
            if (generation == loadGeneration && module == null && waitingOnExplicit && explicitLoads == 1) {
                loadFailure = IllegalStateException("kiteass.mjs could not be loaded from $url: ${failure.message ?: failure}")
            }
            throw failure
        } finally {
            if (generation == loadGeneration) {
                explicitLoads--
                if (explicitLoads == 0 && waitingOnExplicit) {
                    waitingOnExplicit = false
                    loading = false
                }
            }
        }
    }

    /** Starts [load] without waiting; the pending engine polls the outcome on its next call. */
    internal fun loadInBackground(url: String = DEFAULT_URL) {
        if (module != null || loading || loadFailure != null) return
        loading = true
        loadStarted = TimeSource.Monotonic.markNow()
        val generation = loadGeneration
        // A [load] may be running beside this one, as the worker player's is (#100), and whichever
        // lands first serves every engine. The other one's outcome is set aside rather than
        // recorded: the second attach refuses a different module, and a failure kept here would
        // send the engines still waiting to the built-in styling with a module already in place.
        val _ = importModule(url).then(
            { loaded ->
                if (generation == loadGeneration) {
                    loading = false
                    // A module that outlived the deadline still lands, for the next player.
                    if (module == null) runCatching { attach(loaded) }.exceptionOrNull()?.let { loadFailure = it }
                }
                null
            },
            { error ->
                if (generation == loadGeneration) {
                    if (module == null && explicitLoads > 0) {
                        // The default address can fail fast while the page's own load is still on
                        // its way (#897), as a worker served from another folder than the module
                        // finds. The waiting engines then wait for that load, under the same deadline.
                        waitingOnExplicit = true
                    } else {
                        loading = false
                        if (module == null) {
                            loadFailure = IllegalStateException("kiteass.mjs could not be loaded from $url: ${webErrorMessage(error)}")
                        }
                    }
                }
                null
            },
        )
    }

    /**
     * Why a pending engine cannot wait any longer, or null while waiting is still right: a load
     * that failed, or a background load older than [loadDeadline].
     */
    internal fun pendingFailure(): Throwable? {
        loadFailure?.let { return it }
        val started = loadStarted ?: return null
        if (module != null || !loading || started.elapsedNow() < loadDeadline) return null
        val late = IllegalStateException("kiteass.mjs did not load within $loadDeadline")
        loadFailure = late
        return late
    }

    /** Forgets every module and load, for a test that needs a fresh page. */
    internal fun resetForTesting() {
        module = null
        loadFailure = null
        loading = false
        loadStarted = null
        explicitLoads = 0
        waitingOnExplicit = false
        loadGeneration++
        loadDeadline = LOAD_DEADLINE_SECONDS.seconds
        importModule = ::webImportModule
    }
}

// `webpackIgnore` matters: a bundler that sees a bare import(url) resolves it at BUILD time and
// answers "Cannot find module" at run time. The module is fetched by the page at run time.
@JsFun("(url) => import(/* webpackIgnore: true */ url).then(m => m.default())")
private external fun webImportModule(url: String): Promise<JsAny>

@JsFun("(m) => !!m && typeof m._kass_open === 'function' && typeof m._kass_render === 'function' && m.HEAPU8 !== undefined")
private external fun webIsLibassModule(module: JsAny): Boolean

@JsFun("(e) => (e && e.message) ? String(e.message) : String(e)")
private external fun webErrorMessage(error: JsAny): String
