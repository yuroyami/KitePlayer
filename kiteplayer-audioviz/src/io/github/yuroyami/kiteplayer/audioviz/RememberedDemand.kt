package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember

/** The feed that the surfaces below report their drawings' needs to (#949). */
internal val LocalAnalyserFeed = compositionLocalOf<AudioVizFeed?> { null }

/** A demand on the feed above this surface, released when the surface leaves or the feed changes. */
@Composable
internal fun rememberAnalyserDemand(): AnalyserDemand? {
    val feed = LocalAnalyserFeed.current
    return remember(feed) { feed?.let { RememberedDemand(it.demand()) } }?.demand
}

/**
 * Releases [demand] with the composition that remembers it, also for a composition that Compose
 * started and never applied, for which a disposal does not run (#1251).
 */
private class RememberedDemand(val demand: AnalyserDemand) : RememberObserver {
    override fun onRemembered() = Unit
    override fun onForgotten() = demand.release()
    override fun onAbandoned() = demand.release()
}
