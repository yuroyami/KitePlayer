@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.internal.AndroidApplicationContext
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext

/**
 * Plays a Compose Multiplatform resource's `android_asset` address as it is (#457), through
 * [MediaIo.ofResourceUri][ofResourceUri] with the application context that [AndroidApplicationContext]
 * keeps, for every item with no reader of its own. Found by ServiceLoader, so a public class in
 * bytecode with a constructor that takes nothing. Without a context, the open fails with a text that
 * names what the app lacks (#1224).
 */
internal class ResourceUriResolverProvider : MediaIoResolverProvider {
    override val id: String = RESOURCE_RESOLVER_ID

    override fun create(): MediaIoResolver = object : MediaIoResolver {
        override suspend fun resolve(uri: String): MediaIo? {
            // FFmpeg would take the address for a file name and report a missing file.
            val context = AndroidApplicationContext.current ?: return assetNameOf(uri)?.let { throw MediaIoException(NO_CONTEXT) }
            return MediaIo.ofResourceUri(context, uri)?.open()
        }
    }

    // A resource is read from the app itself, so a proxy has nothing to carry (#1005).
    override fun createWith(context: OpenContext): MediaIoResolver = create()
}

/**
 * Keeps the application context from the moment the app starts (#457), as Compose Multiplatform's
 * own resources do, so a bundled asset's address plays with no context passed by hand. It serves
 * no data. The app declares it in its own manifest, because this library's archive carries no
 * manifest entries. An app that does not want it leaves it out and calls `KitePlayer.install(context)`,
 * or passes a context to [MediaIo.ofResourceUri][ofResourceUri].
 */
internal class KiteIoContextProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        AndroidApplicationContext.keep(context)
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** Why a bundled resource does not open. An APK holds the asset, and only a context reads it. */
private const val NO_CONTEXT: String =
    "a resource of the app needs the application context, and nothing gave it to KitePlayer. Add the provider " +
        "io.github.yuroyami.kiteplayer.io.KiteIoContextProvider to the manifest, or call KitePlayer.install(context), " +
        "or open the item with MediaIo.ofResourceUri(context, uri)"
