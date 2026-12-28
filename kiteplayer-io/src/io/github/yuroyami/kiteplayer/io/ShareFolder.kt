@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlin.native.HiddenFromObjC

/**
 * One name that a server lists. A [name] that starts with `/` is a path of several names.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class ShareName(public val name: String, public val isFolder: Boolean, public val size: Long?, public val changedAtMillis: Long?)

/**
 * A folder of a server at [address] (#1566), for the modules that read shares. [read] connects, gives the names in
 * the parts that the server sends, and closes the connection. It runs on [dispatcher], and stops when the caller does.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class ShareFolder(
    private val address: String,
    private val dispatcher: CoroutineDispatcher,
    private val read: suspend (address: String, found: suspend (List<ShareName>) -> Unit) -> Unit,
) : MediaFolder {
    override suspend fun entries(): List<MediaFolderEntry> = parts().toList().flatten()

    override fun parts(): Flow<List<MediaFolderEntry>> = flow {
        read(address) { names -> emit(names.mapNotNull(::entry)) }
    }.flowOn(dispatcher)

    /** Null for a name that no address can hold, which could not be played. */
    private fun entry(found: ShareName): MediaFolderEntry? {
        val name = found.name
        val parts = if (name.startsWith('/')) name.split('/').filter { it.isNotEmpty() } else listOf(name)
        if (parts.isEmpty() || parts.any { part -> part.isEmpty() || part == "." || part == ".." || part.any { it == '/' || it == '\\' || it == '\u0000' } }) return null
        // The login and the settings of this folder's address count for what is in it.
        val whole = address.substringBefore('#')
        val query = whole.substring(whole.substringBefore('?').length)
        val uri = whole.substringBefore('?').trimEnd('/') + parts.joinToString("") { "/" + FileUri.percentEncoded(it) } + query
        return MediaFolderEntry(
            name, uri, if (found.isFolder) ShareFolder(uri, dispatcher, read) else null,
            size = if (found.isFolder) null else found.size, changedAtMillis = found.changedAtMillis,
        )
    }

    /** Without the address, which can hold a login. */
    override fun toString(): String = "ShareFolder"
}
