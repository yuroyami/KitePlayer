package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * The browse tree an app shows in a car, and what plays when the driver picks a node.
 *
 * The app subclasses it once. `KitePlayerLibraryService` shows it in Android Auto and Android
 * Automotive, and `KitePlayerCarPlay` in the `kiteplayer-carplay` module shows it in CarPlay.
 *
 * - [children], [item] and [pick] run on `Dispatchers.Default`, possibly at the same time, never on
 *   the main thread.
 * - Each call has 8 seconds. A later answer counts as failed and is dropped.
 * - An exception other than a cancellation counts as a failed load or a refused pick, and is
 *   logged.
 *
 * Write the subclass in Kotlin. Swift does not enforce abstract members, so a Swift subclass
 * without [children] or [pick] compiles and ends the process at the first call.
 */
public abstract class MediaLibrary {

    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The children of [parentId] in display order. [ROOT_ID] asks for the top level. An empty
     * folder is `LibraryLoad.Loaded(emptyList())`.
     *
     * [request] says what the car can show. The library trims a longer answer to
     * [LibraryRequest.limit] and drops nodes that are not folders when
     * [LibraryRequest.foldersOnly] is true, so an app may ignore it.
     */
    public abstract suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad

    /** One node by [id], for a car that names an id it was not just shown. Null when [id] is unknown. */
    public open suspend fun item(id: String): LibraryNode? = null

    /** What plays when the driver picks the playable node [id]. */
    public abstract suspend fun pick(id: String): LibraryPick

    /** Every car that shows [parentId] asks for its children again. [ROOT_ID] reloads the top level. Any thread. */
    public fun notifyChanged(parentId: String) {
        val _ = changes.tryEmit(parentId)
    }

    /** The parent ids passed to [notifyChanged], for the platform hosts. */
    internal val changedParents: SharedFlow<String> get() = changes

    public companion object {
        /** The id of the top level. */
        public const val ROOT_ID: String = "kiteplayer.library"
    }
}

/**
 * One row of the browse tree: a folder, something to play, or both.
 *
 * @param id opaque, unique and stable. The car hands it back to [MediaLibrary.pick] and
 *        [MediaLibrary.children].
 * @param artworkUri a local picture. On Android only a `content:` or `android.resource:` address
 *        shows; on iOS a file path, a `file:` address, an asset name or a system symbol name.
 * @param childrenStyle how a car draws this folder's children. Android reads it; CarPlay ignores it.
 * @param groupTitle a section title. Nodes with the same title must be next to each other.
 * @param progress how much was played, from 0.0 to 1.0, for an episode or a chapter.
 * @param explicit content with explicit words.
 * @throws IllegalArgumentException for a blank id, a node that is neither playable nor browsable,
 *         or a progress outside 0.0 to 1.0.
 */
public class LibraryNode @Throws(IllegalArgumentException::class) constructor(
    public val id: String,
    public val title: String,
    public val subtitle: String? = null,
    public val artworkUri: String? = null,
    public val playable: Boolean = false,
    public val browsable: Boolean = false,
    public val childrenStyle: LibraryStyle? = null,
    public val groupTitle: String? = null,
    public val progress: Double? = null,
    public val explicit: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "a library node needs an id" }
        require(playable || browsable) { "the library node $id must be playable, browsable or both" }
        require(progress == null || progress in 0.0..1.0) { "the progress of $id must be from 0.0 to 1.0, was $progress" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LibraryNode) return false
        return id == other.id &&
            title == other.title &&
            subtitle == other.subtitle &&
            artworkUri == other.artworkUri &&
            playable == other.playable &&
            browsable == other.browsable &&
            childrenStyle == other.childrenStyle &&
            groupTitle == other.groupTitle &&
            progress == other.progress &&
            explicit == other.explicit
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + subtitle.hashCode()
        result = 31 * result + artworkUri.hashCode()
        result = 31 * result + playable.hashCode()
        result = 31 * result + browsable.hashCode()
        result = 31 * result + childrenStyle.hashCode()
        result = 31 * result + groupTitle.hashCode()
        result = 31 * result + progress.hashCode()
        result = 31 * result + explicit.hashCode()
        return result
    }

    override fun toString(): String =
        "LibraryNode(id=$id, title=$title, subtitle=$subtitle, artworkUri=$artworkUri, playable=$playable, " +
            "browsable=$browsable, childrenStyle=$childrenStyle, groupTitle=$groupTitle, progress=$progress, " +
            "explicit=$explicit)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        id: String = this.id,
        title: String = this.title,
        subtitle: String? = this.subtitle,
        artworkUri: String? = this.artworkUri,
        playable: Boolean = this.playable,
        browsable: Boolean = this.browsable,
        childrenStyle: LibraryStyle? = this.childrenStyle,
        groupTitle: String? = this.groupTitle,
        progress: Double? = this.progress,
        explicit: Boolean = this.explicit,
    ): LibraryNode = LibraryNode(
        id = id,
        title = title,
        subtitle = subtitle,
        artworkUri = artworkUri,
        playable = playable,
        browsable = browsable,
        childrenStyle = childrenStyle,
        groupTitle = groupTitle,
        progress = progress,
        explicit = explicit,
    )
}

/** How a car draws the children of a folder. */
public enum class LibraryStyle {
    /** One row each. */
    List,

    /** Tiles, for pictures that matter, such as album covers. */
    Grid,
}

/**
 * What a car can show of one folder, as the library hands it to [MediaLibrary.children].
 *
 * @param limit the most nodes the car shows. The library trims a longer answer.
 * @param foldersOnly the car shows only folders at this level. The library drops the other nodes.
 * @param artworkSidePx about how many pixels a side of a picture takes, or null when the car does not say.
 * @throws IllegalArgumentException for a limit below 1 or a side below 1.
 */
public class LibraryRequest @Throws(IllegalArgumentException::class) constructor(
    public val limit: Int = Int.MAX_VALUE,
    public val foldersOnly: Boolean = false,
    public val artworkSidePx: Int? = null,
) {
    init {
        require(limit >= 1) { "the limit must be at least 1, was $limit" }
        require(artworkSidePx == null || artworkSidePx >= 1) { "the artwork side must be at least 1, was $artworkSidePx" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LibraryRequest) return false
        return limit == other.limit && foldersOnly == other.foldersOnly && artworkSidePx == other.artworkSidePx
    }

    override fun hashCode(): Int {
        var result = limit
        result = 31 * result + foldersOnly.hashCode()
        result = 31 * result + artworkSidePx.hashCode()
        return result
    }

    override fun toString(): String = "LibraryRequest(limit=$limit, foldersOnly=$foldersOnly, artworkSidePx=$artworkSidePx)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        limit: Int = this.limit,
        foldersOnly: Boolean = this.foldersOnly,
        artworkSidePx: Int? = this.artworkSidePx,
    ): LibraryRequest = LibraryRequest(limit = limit, foldersOnly = foldersOnly, artworkSidePx = artworkSidePx)
}

/** The answer to [MediaLibrary.children]. */
public sealed class LibraryLoad {

    /** The children, in display order. */
    public class Loaded(public val nodes: List<LibraryNode>) : LibraryLoad() {
        override fun equals(other: Any?): Boolean = this === other || (other is Loaded && nodes == other.nodes)

        override fun hashCode(): Int = nodes.hashCode()

        override fun toString(): String = "Loaded(nodes=$nodes)"

        /** Returns a copy of this value with the given properties replaced. */
        public fun copy(nodes: List<LibraryNode> = this.nodes): Loaded = Loaded(nodes)
    }

    /** The children could not be loaded. CarPlay shows [message] under its failed words. */
    public class Failed(public val message: String? = null) : LibraryLoad() {
        override fun equals(other: Any?): Boolean = this === other || (other is Failed && message == other.message)

        override fun hashCode(): Int = message.hashCode()

        override fun toString(): String = "Failed(message=$message)"

        /** Returns a copy of this value with the given properties replaced. */
        public fun copy(message: String? = this.message): Failed = Failed(message)
    }
}

/** The answer to [MediaLibrary.pick]: what plays. */
public sealed class LibraryPick {

    /**
     * Play [items] from [startIndex]. The library stops the player unless it is Idle, Ended or
     * Failed, opens the queue and plays.
     *
     * @throws IllegalArgumentException for an empty queue or a start index outside it.
     */
    public class Queue @Throws(IllegalArgumentException::class) constructor(
        public val items: List<MediaItem>,
        public val startIndex: Int = 0,
    ) : LibraryPick() {
        init {
            require(items.isNotEmpty()) { "a queue needs at least one item" }
            require(startIndex in items.indices) { "the start index $startIndex is outside the queue of ${items.size}" }
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Queue && items == other.items && startIndex == other.startIndex)

        override fun hashCode(): Int = 31 * items.hashCode() + startIndex

        override fun toString(): String = "Queue(items=$items, startIndex=$startIndex)"

        /** Returns a copy of this value with the given properties replaced. */
        @Throws(IllegalArgumentException::class)
        public fun copy(items: List<MediaItem> = this.items, startIndex: Int = this.startIndex): Queue = Queue(items, startIndex)
    }

    /** The app opened and played the item itself. The library does nothing more. */
    public data object Handled : LibraryPick()

    /** Nothing plays. CarPlay shows [message] in an alert. */
    public class Refused(public val message: String? = null) : LibraryPick() {
        override fun equals(other: Any?): Boolean = this === other || (other is Refused && message == other.message)

        override fun hashCode(): Int = message.hashCode()

        override fun toString(): String = "Refused(message=$message)"

        /** Returns a copy of this value with the given properties replaced. */
        public fun copy(message: String? = this.message): Refused = Refused(message)
    }
}
