@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.io

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * A bundled resource in an app whose manifest lacks the library's provider (#1224). It used to play
 * as a file name and fail as a missing file. A host test has no provider either, so nobody has given
 * the library a context here.
 */
class MissingContextProviderTest {

    @Test
    fun aResourceAddressWithNoContextNamesTheProvider() = runTest {
        val failure = assertFailsWith<MediaIoException> {
            ResourceUriResolverProvider().create().resolve("file:///android_asset/x.mp4")
        }
        val message = failure.message.orEmpty()
        assertTrue(KiteIoContextProvider::class.java.name in message, message)
        assertTrue("KitePlayer.install" in message, message)
    }

    @Test
    fun anyOtherAddressIsLeftToTheNextReader() = runTest {
        assertNull(ResourceUriResolverProvider().create().resolve("https://host.example/x.mp4"))
        assertNull(ResourceUriResolverProvider().create().resolve("/sdcard/x.mp4"))
    }
}
