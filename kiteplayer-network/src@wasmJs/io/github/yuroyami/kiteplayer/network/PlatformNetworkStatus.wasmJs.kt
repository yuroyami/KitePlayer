@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.NetworkStatus

internal actual fun platformNetworkStatus(): NetworkStatus? = if (hasOnlineEvents()) OnlineEventsNetworkStatus else null

/**
 * The web's network status (#461): the `online` and `offline` events of the page or the worker,
 * starting from `navigator.onLine`. Node has neither, so there is none there.
 */
private object OnlineEventsNetworkStatus : NetworkStatus {
    /** Chromium tells the kind of connection and the data saver, and other browsers tell neither (#1541). */
    override fun isMetered(): Boolean? = when (connectionCost()) {
        1 -> true
        0 -> false
        else -> null
    }

    override fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable {
        val stop = listenOnline { online -> onChange(online) }
        onChange(navigatorOnline())
        return AutoCloseable { callJs(stop) }
    }
}

private fun hasOnlineEvents(): Boolean = js("typeof globalThis.addEventListener === 'function'")

/** 1 for a connection that costs, 0 for one that does not, and -1 when the browser does not tell. */
private fun connectionCost(): Int = js(
    """(() => {
        const connection = globalThis.navigator && globalThis.navigator.connection;
        if (!connection) return -1;
        if (connection.saveData === true || connection.type === 'cellular') return 1;
        return connection.saveData === undefined && connection.type === undefined ? -1 : 0;
    })()""",
)

private fun navigatorOnline(): Boolean = js("!(globalThis.navigator && globalThis.navigator.onLine === false)")

private fun listenOnline(onChange: (Boolean) -> Unit): JsAny = js(
    """(() => {
        const on = () => onChange(true);
        const off = () => onChange(false);
        globalThis.addEventListener('online', on);
        globalThis.addEventListener('offline', off);
        return () => {
            globalThis.removeEventListener('online', on);
            globalThis.removeEventListener('offline', off);
        };
    })()""",
)

private fun callJs(stop: JsAny): Unit = js("stop()")

/** Nothing, because the web has no store for a download. */
internal actual fun platformDownloadConditions(): DownloadConditions = DownloadConditions()
