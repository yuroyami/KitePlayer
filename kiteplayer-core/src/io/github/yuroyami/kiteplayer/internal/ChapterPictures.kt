package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.MediaItem
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Job

/**
 * What the player read of the chapters of [item] beside what its source lists (#1730): the list at its
 * [MediaItem.chaptersUri] and the chapter frames of its ID3 tag. [uri] is the address that the app gave. The actor alone changes it.
 */
internal class ChapterFiles(val item: MediaItem, val uri: String) {
    var read: Job? = null
    var list: ChapterList? = null
    var tag: List<Id3Chapter> = emptyList()

    fun isOf(other: MediaItem): Boolean = other.uri == uri && other.chaptersUri == item.chaptersUri

    /**
     * The chapters of the tag, in the file's time. The address of a picture is [EMBEDDED] and the chapter's place in [tag] for one
     * inside the file. These never leave the engine. The tag of a file from elsewhere names no file of this device.
     */
    fun tagged(): List<Chapter> {
        val local = item.isOnTheDevice()
        return tag.mapIndexed { index, chapter ->
            Chapter(
                start = chapter.startMs.milliseconds,
                link = chapter.link,
                imageUri = if (chapter.picture != null) "$EMBEDDED$index" else chapter.pictureUri?.takeIf { (local || isOnTheWeb(it)) && !it.startsWith(EMBEDDED) },
            )
        }
    }

    companion object {
        const val EMBEDDED: String = "id3-chapter:"

        /** The pictures of a tag are kept up to this size together, and read again when they are asked for above it. */
        const val KEPT_BYTES: Int = 8 * 1024 * 1024
    }
}

/** Whether [address] is one of http or https. */
internal fun isOnTheWeb(address: String): Boolean =
    address.startsWith("http://", ignoreCase = true) || address.startsWith("https://", ignoreCase = true)

/** Stands for the bytes of a picture that is in the tag and is not kept. */
internal val NOT_KEPT: ByteArray = ByteArray(0)

/** One picture of a chapter, at [uri], from [start] until [end] or the end of the item. [files] has it when it is in the tag. */
internal class ChapterPicturePlace(val start: Duration, val end: Duration?, val uri: String, val item: MediaItem?, val files: ChapterFiles?) {
    fun holds(position: Duration): Boolean = position >= start && (end == null || position < end)

    override fun equals(other: Any?): Boolean = other is ChapterPicturePlace && start == other.start && end == other.end &&
        uri == other.uri && item == other.item && files === other.files

    override fun hashCode(): Int = 31 * start.hashCode() + uri.hashCode()
}

/** The picture at [position]: that of the chapter which began last among those that play there and have one. */
internal fun List<ChapterPicturePlace>.at(position: Duration): ChapterPicturePlace? =
    filter { it.holds(position) }.maxByOrNull { it.start }

/** This list of the file with the links of [tagged], whose chapters start at the same times. */
internal fun List<Chapter>.withLinksOf(tagged: List<Chapter>): List<Chapter> {
    if (tagged.isEmpty()) return this
    return map { chapter -> chapter.sameStartIn(tagged)?.link?.let { if (chapter.link == null) chapter.copy(link = it) else chapter } ?: chapter }
}

/** The chapter of [others] that starts where this one does. The clock of a file can start some milliseconds after its tag's. */
internal fun Chapter.sameStartIn(others: List<Chapter>): Chapter? =
    others.minByOrNull { (it.start - start).absoluteValue }?.takeIf { (it.start - start).absoluteValue < 100.milliseconds }

/** The start of a file for its ID3 tag: the whole tag, or the header of a file with none. */
internal val Id3TagStart: FilePart = FilePart(0) { bytes, length ->
    if (length < 10) 10 else (id3Size(bytes) ?: 10L).coerceAtMost(Id3TagLimit.bytes + 1L).toInt()
}

/** What the ID3 tag of an episode may hold. Forty chapters with a picture of 1 MB each fit. */
internal val Id3TagLimit: FileLimit = FileLimit(64 * 1024 * 1024, "tag")

/** What a chapter list may hold. */
internal val ChapterFileLimit: FileLimit = FileLimit(4 * 1024 * 1024, "chapter list")
