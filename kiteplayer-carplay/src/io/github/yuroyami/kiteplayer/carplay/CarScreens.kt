package io.github.yuroyami.kiteplayer.carplay

import io.github.yuroyami.kiteplayer.session.LibraryBrowser
import io.github.yuroyami.kiteplayer.session.LibraryLoad
import io.github.yuroyami.kiteplayer.session.LibraryNode

/**
 * What one car screen shows, as plain values a test can check. The CarPlay host turns each one into
 * templates.
 */
internal sealed class CarScreen {
    /** A list in sections. */
    data class Rows(val title: String?, val sections: List<CarSection>) : CarScreen()

    /** A list with no rows and [text] in their place: loading, empty or failed. */
    data class Message(val title: String?, val text: String, val detail: String?) : CarScreen()

    /** One tab per top-level folder. */
    data class Tabs(val tabs: List<CarTab>) : CarScreen()
}

/** A run of rows under one title, or under none. */
internal data class CarSection(val title: String?, val rows: List<CarRow>)

/** One tab: the folder [node], shown as the screen [key]. */
internal data class CarTab(val key: String, val node: LibraryNode, val screen: CarScreen)

/** What a tap on a row does. */
internal enum class CarRowKind {
    /** Opens the folder. */
    Folder,

    /** Picks the node. */
    Play,

    /** Picks the folder's own node, from the first row of its list. */
    PlayAll,

    /** Does nothing: a folder below the deepest level a car opens. Drawn disabled. */
    TooDeep,
}

/** One row: [node], drawn with [title], doing [kind]. */
internal data class CarRow(val node: LibraryNode, val title: String, val kind: CarRowKind) {
    val enabled: Boolean get() = kind != CarRowKind.TooDeep
}

/** The row for [node] in a list [depth] levels below the top level. */
internal fun carRow(node: LibraryNode, depth: Int): CarRow {
    val kind = when {
        node.browsable && LibraryBrowser.opensFolders(depth) -> CarRowKind.Folder
        node.playable -> CarRowKind.Play
        else -> CarRowKind.TooDeep
    }
    return CarRow(node, node.title, kind)
}

/**
 * The list of [parent]'s children, [depth] levels below the top level. Null [parent] is the top
 * level. A parent that also plays starts with a "Play all" row. At most [maxItems] rows in at most
 * [maxSections] sections.
 */
internal fun carList(
    title: String?,
    parent: LibraryNode?,
    depth: Int,
    load: LibraryLoad,
    labels: CarPlayLabels,
    maxItems: Int,
    maxSections: Int,
): CarScreen {
    val nodes = when (load) {
        is LibraryLoad.Failed -> return CarScreen.Message(title, labels.failed, load.message)
        is LibraryLoad.Loaded -> load.nodes
    }
    val playAll = parent?.takeIf { LibraryBrowser.startsWithPlayAll(it) }?.let { CarRow(it, labels.playAll, CarRowKind.PlayAll) }
    if (nodes.isEmpty() && playAll == null) return CarScreen.Message(title, labels.empty, null)
    val room = (maxItems - if (playAll != null) 1 else 0).coerceAtLeast(0)
    val kept = nodes.take(room)
    val sectionRoom = (maxSections - if (playAll != null) 1 else 0).coerceAtLeast(1)
    val sections = if (kept.isEmpty()) emptyList() else LibraryBrowser.sections(kept, sectionRoom).map { section ->
        CarSection(section.title, section.nodes.map { carRow(it, depth) })
    }
    if (playAll == null) return CarScreen.Rows(title, sections)
    val first = sections.firstOrNull()
    // With room for one section only, the play-all row joins the first one.
    return if (first != null && sections.size >= maxSections) {
        CarScreen.Rows(title, listOf(first.copy(rows = listOf(playAll) + first.rows)) + sections.drop(1))
    } else {
        CarScreen.Rows(title, listOf(CarSection(null, listOf(playAll))) + sections)
    }
}

/** Where a node's artwork comes from on iOS. */
internal sealed class CarArtworkSource {
    /** A file at [path]. */
    data class File(val path: String) : CarArtworkSource()

    /** A file at the `file:` address [address]. */
    data class FileAddress(val address: String) : CarArtworkSource()

    /** An asset of the app, or else a system symbol, named [name]. */
    data class Named(val name: String) : CarArtworkSource()
}

/** The source of [uri]: a path or a `file:` address is a file, any other text a name. Null for none. */
internal fun carArtworkSource(uri: String?): CarArtworkSource? {
    if (uri.isNullOrBlank()) return null
    if (uri.startsWith("/")) return CarArtworkSource.File(uri)
    if (uri.startsWith("file:", ignoreCase = true)) return CarArtworkSource.FileAddress(uri)
    return CarArtworkSource.Named(uri)
}
