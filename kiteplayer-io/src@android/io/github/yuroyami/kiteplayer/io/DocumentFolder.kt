package io.github.yuroyami.kiteplayer.io

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The folder at [tree] that the viewer picked with `ACTION_OPEN_DOCUMENT_TREE` (#1685), or a folder below it, by its
 * document address in that tree. It asks the provider of the documents, which takes a moment for a long folder.
 */
public fun MediaFolder(resolver: ContentResolver, tree: Uri): MediaFolder {
    // `tree/<id>/document/<id>` names a folder below the one that was picked.
    val isBelow = tree.pathSegments.let { it.size >= 4 && it[2] == "document" }
    return DocumentFolder(resolver, tree, if (isBelow) DocumentsContract.getDocumentId(tree) else DocumentsContract.getTreeDocumentId(tree))
}

private class DocumentFolder(private val resolver: ContentResolver, private val tree: Uri, private val id: String) : MediaFolder {
    override suspend fun entries(): List<MediaFolderEntry> = withContext(Dispatchers.IO) {
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val found = ArrayList<MediaFolderEntry>()
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)?.use { rows ->
            while (rows.moveToNext()) {
                val child = rows.getString(0) ?: continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child)
                val isFolder = rows.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                found += MediaFolderEntry(
                    name = rows.getString(1) ?: child,
                    uri = uri.toString(),
                    folder = if (isFolder) DocumentFolder(resolver, tree, child) else null,
                    io = if (isFolder) null else MediaIo.ofUri(resolver, uri),
                    size = if (isFolder || rows.isNull(3)) null else rows.getLong(3),
                    changedAtMillis = if (rows.isNull(4)) null else rows.getLong(4),
                )
            }
        }
        found
    }
}
