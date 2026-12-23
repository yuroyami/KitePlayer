package io.github.yuroyami.kiteplayer.internal

import android.content.Context
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.concurrent.Volatile

/**
 * The application context that the modules share (#1224). The content provider of `kiteplayer-io`,
 * the one of `kiteplayer-network` and `KitePlayer.install(context)` each keep it here, so an app
 * needs one of the three for a bundled resource and for the network status alike.
 */
@KitePlayerInternalApi
public object AndroidApplicationContext {
    /** The application's context, or null while nobody has given one. */
    @Volatile
    public var current: Context? = null
        private set

    /** Keeps the application context of [context]. A null leaves what is kept. */
    public fun keep(context: Context?) {
        // A provider starts before Application.onCreate, where a context has no application yet.
        val application = context?.applicationContext ?: context ?: return
        current = application
    }
}
