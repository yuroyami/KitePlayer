@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * A folder with films or songs in it (#1685). `MediaFolder(path)` is one on the disk, and `MediaFolder(resolver, treeUri)`
 * one that the viewer of an Android app picked. `SmbFolder` of `kiteplayer-smb` and `NfsFolder` of `kiteplayer-nfs` are
 * folders of a share (#1566). An application implements it for a folder somewhere else.
 */
public fun interface MediaFolder {
    /** What is in the folder itself, in any order. A folder that cannot be read has nothing in it or throws. */
    public suspend fun entries(): List<MediaFolderEntry>

    /**
     * What is in the folder, in parts as they arrive, for a list on the screen that grows while a long folder is read.
     * Stop collecting, and the reading stops too. A folder that has no parts of its own gives everything at once.
     */
    public fun parts(): Flow<List<MediaFolderEntry>> = flow { emit(entries()) }
}

/**
 * One name in a [MediaFolder].
 *
 * @param name the name with its ending, which says whether it is a film or a song, and gives its place.
 * @param uri the address that plays it.
 * @param folder the folder behind the name, or null when it is a file.
 * @param io reads the file, for an address that the player cannot read by itself.
 * @param size how many bytes the file has, or null for a folder and where it is not known.
 * @param changedAtMillis when the file or the folder last changed, in milliseconds since 1970, or null where it is not known.
 */
public class MediaFolderEntry @kotlin.jvm.JvmOverloads constructor(
    public val name: String,
    public val uri: String,
    public val folder: MediaFolder? = null,
    public val io: MediaIoFactory? = null,
    public val size: Long? = null,
    public val changedAtMillis: Long? = null,
) {
    public fun copy(
        name: String = this.name,
        uri: String = this.uri,
        folder: MediaFolder? = this.folder,
        io: MediaIoFactory? = this.io,
        size: Long? = this.size,
        changedAtMillis: Long? = this.changedAtMillis,
    ): MediaFolderEntry = MediaFolderEntry(name, uri, folder, io, size, changedAtMillis)

    override fun equals(other: Any?): Boolean =
        this === other || other is MediaFolderEntry && name == other.name && uri == other.uri && folder == other.folder && io == other.io &&
            size == other.size && changedAtMillis == other.changedAtMillis

    override fun hashCode(): Int =
        31 * (31 * (31 * (31 * (31 * name.hashCode() + uri.hashCode()) + folder.hashCode()) + io.hashCode()) + size.hashCode()) + changedAtMillis.hashCode()

    /** Without the address, which can hold a login. */
    override fun toString(): String = "MediaFolderEntry(name=$name, folder=${folder != null}, io=${io != null}, size=$size, changedAtMillis=$changedAtMillis)"
}

/**
 * Which files of a folder count.
 *
 * @param subfolders whether the folders inside count as well, each one after the files beside it.
 * @param films whether films count.
 * @param songs whether files with sound only count. The commentary beside a film, `Film.commentary.ac3`, never does.
 * @param samples whether the short sample of a film counts, such as `sample.mkv` or `film-sample.mkv`.
 */
public class MediaFolderOptions @kotlin.jvm.JvmOverloads constructor(
    public val subfolders: Boolean = false,
    public val films: Boolean = true,
    public val songs: Boolean = true,
    public val samples: Boolean = false,
) {
    public fun copy(
        subfolders: Boolean = this.subfolders,
        films: Boolean = this.films,
        songs: Boolean = this.songs,
        samples: Boolean = this.samples,
    ): MediaFolderOptions = MediaFolderOptions(subfolders, films, songs, samples)

    override fun equals(other: Any?): Boolean =
        this === other || other is MediaFolderOptions && subfolders == other.subfolders && films == other.films && songs == other.songs && samples == other.samples

    override fun hashCode(): Int = 31 * (31 * (31 * (subfolders.hashCode()) + films.hashCode()) + songs.hashCode()) + samples.hashCode()

    override fun toString(): String = "MediaFolderOptions(subfolders=$subfolders, films=$films, songs=$songs, samples=$samples)"
}

/** The folder at [path] on the disk, a path or a `file:` address. A browser shows a page no folder, so it is empty there. */
public fun MediaFolder(path: String): MediaFolder = DiskFolder(FileUri.localPath(path) ?: path)

private class DiskFolder(private val path: String) : MediaFolder {
    override suspend fun entries(): List<MediaFolderEntry> = withContext(Dispatchers.Default) {
        val start = if (path.endsWith('/') || path.endsWith('\\')) path else "$path/"
        namesInFolder(path).map { name ->
            val facts = factsOf(start + name)
            val inner = if (facts?.folder == true) DiskFolder(start + name) else null
            MediaFolderEntry(name, start + name, inner, size = if (inner == null) facts?.size else null, changedAtMillis = facts?.modified)
        }
    }
}

/** What the disk says about one name. [modified] is in milliseconds since 1970. */
internal class FileFacts(val folder: Boolean, val size: Long, val modified: Long)

/** What is at [path], or null when nothing there can be asked. */
internal expect fun factsOf(path: String): FileFacts?

/**
 * The films and songs of this folder, in the order that a person expects: episode 2 before episode 10. Hidden files,
 * subtitles and samples are left out.
 *
 * ```kotlin
 * player.openQueue(MediaFolder("/films/Show").items())
 * ```
 */
public suspend fun MediaFolder.items(options: MediaFolderOptions = MediaFolderOptions()): List<MediaItem> =
    withContext(Dispatchers.Default) { chosen(options, depth = 0) { false }.map { it.item() } }

/**
 * Adds the files beside the item that is open to the queue, those before it in front and the others behind, so that
 * episode 4 follows episode 3 (#1685). The item plays on. Beside a film only films are added, and beside a song only songs.
 *
 * ```kotlin
 * player.open(MediaItem("/films/Show/Episode 3.mkv"))
 * player.play()
 * player.addFolderToQueue()
 * ```
 *
 * Call it after the start, as here, and a folder with thousands of files holds nothing up. When another item was
 * opened meanwhile, nothing is added. A file that is in the queue already is not added again.
 *
 * @param folder where the item is, or null for its folder on the disk.
 * @return how many items were added.
 */
@Throws(Exception::class)
public suspend fun KitePlayer.addFolderToQueue(folder: MediaFolder? = null, options: MediaFolderOptions = MediaFolderOptions()): Int {
    val open = state.value.media ?: return 0
    val path = FileUri.localPath(open.uri)
    val where = folder ?: DiskFolder(path?.folderOf() ?: return 0)
    val (before, after) = withContext(Dispatchers.Default) {
        val same = { entry: MediaFolderEntry -> entry.uri == open.uri || samePlace(entry.uri, open.uri) }
        val isSong = where.entries().firstOrNull(same)?.let { it.name.ending() in SONGS } ?: return@withContext null
        val kind = MediaFolderOptions(options.subfolders, films = options.films && !isSong, songs = options.songs && isSong, options.samples)
        val all = where.chosen(kind, depth = 0, same)
        val at = all.indexOfFirst(same)
        if (at < 0) null else all.subList(0, at) to all.subList(at + 1, all.size)
    } ?: return 0
    val now = state.value
    if (now.media?.uri != open.uri) return 0
    // One item that was opened alone is a queue of one for the first edit.
    val at = maxOf(now.queueIndex, 0)
    val there = now.queue.ifEmpty { listOf(open) }.mapTo(HashSet()) { placeOf(it.uri) }
    fun fresh(entries: List<MediaFolderEntry>) = entries.map { it.item() }.filter { placeOf(it.uri) !in there }
    val behind = fresh(after)
    val inFront = fresh(before)
    if (behind.isNotEmpty()) addToQueue(behind, at + 1)
    if (inFront.isNotEmpty()) addToQueue(inFront, at)
    return behind.size + inFront.size
}

/** An address that the player cannot read may not hold the name either. A song says its title itself. */
private fun MediaFolderEntry.item(): MediaItem = MediaItem(uri, io = io, title = if (io != null && name.ending() in FILMS) name.stem() else null)

/** The path of a file, and the address of anything else with its `%XX` read, which a share's address may have or not. */
private fun placeOf(uri: String): String =
    FileUri.localPath(uri) ?: if (SHARES.any { uri.startsWith(it) }) FileUri.percentDecoded(uri) else uri

/**
 * Android names one document in several ways, with and without the folder that the viewer allowed. An address on a share
 * can write a letter as itself or as `%XX`.
 */
private fun samePlace(one: String, two: String): Boolean =
    placeOf(one) == placeOf(two) || one.startsWith("content://") && two.startsWith("content://") && "/document/" in one && "/document/" in two &&
        one.substringAfterLast("/document/") == two.substringAfterLast("/document/") &&
        one.removePrefix("content://").substringBefore('/') == two.removePrefix("content://").substringBefore('/')

private fun String.folderOf(): String {
    val end = lastIndexOfAny(charArrayOf('/', '\\'))
    return if (end < 0) "." else substring(0, end + 1)
}

/** The files that count, sorted. One that [always] answers yes to counts whatever it is. */
private suspend fun MediaFolder.chosen(options: MediaFolderOptions, depth: Int, always: (MediaFolderEntry) -> Boolean): List<MediaFolderEntry> {
    val all = entries().map { it to NaturalKey(it.name.stem()) }.sortedWith(compareBy({ it.second }, { it.first.name })).map { it.first }
    coroutineContext.ensureActive()
    val stems = all.filter { it.folder == null && it.name.ending() in FILMS }.map { it.name.stem().lowercase() + "." }
    fun counts(name: String): Boolean = when {
        name.startsWith('.') -> false
        name.ending() in FILMS -> options.films && (options.samples || !name.isSample())
        name.ending() in SONGS -> options.songs && stems.none { name.lowercase().startsWith(it) }
        else -> false
    }

    val files = all.filterTo(ArrayList()) { it.folder == null && (always(it) || counts(it.name)) }
    if (options.subfolders && depth < DEEPEST) {
        for (inner in all) {
            val name = inner.name
            if (inner.folder == null || name.startsWith('.') || name.lowercase() in NO_MEDIA_FOLDERS) continue
            if (!options.samples && name.lowercase() in SAMPLE_FOLDERS) continue
            // One folder that refuses is no reason to lose the others.
            val inside = try {
                inner.folder.chosen(options, depth + 1, always)
            } catch (refused: Exception) {
                coroutineContext.ensureActive()
                emptyList()
            }
            files += inside
        }
    }
    return files
}

/** `sample`, or a name that has it at one end behind a dot, a dash or an underscore. A title such as "Free Sample" is none. */
private fun String.isSample(): Boolean {
    val name = stem().lowercase()
    return name == "sample" || SAMPLE_MARKS.any { name.endsWith("${it}sample") || name.startsWith("sample$it") }
}

private val SHARES = listOf("smb://", "nfs://")
private const val SAMPLE_MARKS = "._-"
private val SAMPLE_FOLDERS = setOf("sample", "samples")

/** What systems and disk stations keep for themselves. */
private val NO_MEDIA_FOLDERS = setOf("\$recycle.bin", "system volume information", "@eadir", "#recycle", "lost+found")

/** A link that leads back up would go on for ever. */
private const val DEEPEST = 12
