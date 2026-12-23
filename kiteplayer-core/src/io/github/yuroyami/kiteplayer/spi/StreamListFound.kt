@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * What [MediaBackend.open] throws for an item that is a list of stream addresses and no media, such
 * as the PLS or M3U link of a radio station (#1312). The player then opens the entries of the list
 * itself, each as an item of its own with the headers and names the list gives it, and plays the
 * first that opens. A backend has closed the item's reader when it throws this.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class StreamListFound(
    /** The list as its server or its file holds it, not decoded yet. */
    public val bytes: ByteArray,
    /** Where the list was read, which its relative addresses start from. */
    public val address: String,
) : Exception("this is a list of streams. A player opens it, and KitePlayer.readPlaylist reads its entries")
