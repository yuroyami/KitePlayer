package io.github.yuroyami.kiteplayer.carplay

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.session.LibraryBrowser
import io.github.yuroyami.kiteplayer.session.LibraryLoad
import io.github.yuroyami.kiteplayer.session.LibraryNode
import io.github.yuroyami.kiteplayer.session.LibraryPick
import io.github.yuroyami.kiteplayer.session.LibraryPickOutcome
import io.github.yuroyami.kiteplayer.session.LibraryPickTarget
import io.github.yuroyami.kiteplayer.session.LibraryRequest
import io.github.yuroyami.kiteplayer.session.LibraryRootShape
import io.github.yuroyami.kiteplayer.session.MediaLibrary
import io.github.yuroyami.kiteplayer.session.libraryPickTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.CarPlay.CPInterfaceController
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * Shows a [MediaLibrary] in CarPlay and plays what the driver picks (#1021).
 *
 * The app keeps one instance for the life of the process and forwards its CarPlay scene delegate:
 * [connect] from `templateApplicationScene(_:didConnect:)` and [disconnect] from
 * `templateApplicationScene(_:didDisconnectInterfaceController:)`. Every call is on the main
 * thread.
 *
 * - The top level shows as tabs when it holds two or more folders and nothing else, else as one
 *   list.
 * - A folder opens a list. A node that is a folder and also plays opens a list that starts with a
 *   "Play all" row.
 * - A pick calls [player], plays the library's queue on it, and shows the system's Now Playing
 *   screen once the player plays, fails or 8 seconds pass. A refused or failed pick shows an alert.
 * - [MediaLibrary.notifyChanged] reloads the lists that show the changed folder.
 *
 * [player] runs on the main thread when a pick needs a player. Return the app's player with its
 * media session attached: Now Playing shows what that session publishes.
 */
public class KitePlayerCarPlay internal constructor(
    library: MediaLibrary,
    private val player: () -> CarPlayer,
    private val labels: CarPlayLabels,
    ui: CoroutineContext,
    calls: CoroutineContext,
    deadline: Duration,
) : AutoCloseable {

    /** Shows [library] in CarPlay, playing picks on [player], with the words of [labels]. */
    public constructor(library: MediaLibrary, player: () -> KitePlayer, labels: CarPlayLabels = CarPlayLabels()) : this(
        library = library,
        player = { carPlayer(player()) },
        labels = labels,
        ui = Dispatchers.Main,
        calls = Dispatchers.Default,
        deadline = LibraryBrowser.DEADLINE,
    )

    private val browser = LibraryBrowser(library, deadline, calls)
    private val scope = CoroutineScope(SupervisorJob() + ui)
    private var host: CarHost? = null
    private val lists = mutableMapOf<String, CarList>()
    private var rootJob: Job? = null
    private var pickJob: Job? = null
    private var keys = 0
    private var closed = false

    private val events = object : CarEvents {
        override fun rowTapped(key: String, row: CarRow, done: () -> Unit) = tapped(key, row, done)

        override fun popped(key: String) {
            lists.remove(key)?.job?.cancel()
        }
    }

    init {
        scope.launch { browser.changes.collect { changed(it) } }
    }

    /** The car connected. Builds the top level on [interfaceController]. */
    public fun connect(interfaceController: CPInterfaceController) {
        attach(UIKitCarHost(interfaceController, labels, events))
    }

    /** The car disconnected. Cancels every load and drops every screen. */
    public fun disconnect() {
        forget()
        pickJob?.cancel()
        pickJob = null
        host?.close()
        host = null
    }

    /** Disconnects and stops listening to the library for good. */
    override fun close() {
        if (closed) return
        closed = true
        disconnect()
        scope.cancel()
        browser.close()
    }

    internal fun attach(newHost: CarHost) {
        if (closed) return
        disconnect()
        host = newHost
        showRoot(newHost)
    }

    internal val carEvents: CarEvents get() = events

    private fun showRoot(host: CarHost) {
        forget()
        host.setRoot(ROOT, CarScreen.Message(null, labels.loading, null))
        rootJob = scope.launch {
            val load = browser.children(MediaLibrary.ROOT_ID, request(host))
            if (this@KitePlayerCarPlay.host !== host) return@launch
            val nodes = when (load) {
                is LibraryLoad.Failed -> {
                    host.setRoot(ROOT, carList(null, null, 0, load, labels, host.maxItems, host.maxSections))
                    return@launch
                }
                is LibraryLoad.Loaded -> load.nodes
            }
            when (val shape = LibraryBrowser.rootShape(nodes, host.maxTabs)) {
                is LibraryRootShape.Tabs -> {
                    val tabs = shape.nodes.map { node ->
                        val key = newKey()
                        lists[key] = CarList(node.id, node.title, node, depth = 1)
                        CarTab(key, node, CarScreen.Message(node.title, labels.loading, null))
                    }
                    host.setRoot(ROOT, CarScreen.Tabs(tabs))
                    tabs.forEach { reload(it.key) }
                }
                is LibraryRootShape.Rows -> {
                    lists[ROOT] = CarList(MediaLibrary.ROOT_ID, null, null, depth = 0)
                    host.setRoot(ROOT, carList(null, null, 0, load, labels, host.maxItems, host.maxSections))
                }
            }
        }
    }

    private fun changed(parentId: String) {
        val host = host ?: return
        if (parentId == MediaLibrary.ROOT_ID) {
            showRoot(host)
            return
        }
        lists.filterValues { it.parentId == parentId }.keys.forEach(::reload)
    }

    private fun reload(key: String) {
        val list = lists[key] ?: return
        val host = host ?: return
        list.job?.cancel()
        list.job = scope.launch {
            val load = browser.children(list.parentId, request(host))
            if (lists[key] === list) host.update(key, carList(list.title, list.parent, list.depth, load, labels, host.maxItems, host.maxSections))
        }
    }

    private fun tapped(key: String, row: CarRow, done: () -> Unit) {
        val once = Once(done)
        when (row.kind) {
            CarRowKind.Folder -> open(key, row.node, once)
            CarRowKind.Play, CarRowKind.PlayAll -> pick(row.node.id, once)
            CarRowKind.TooDeep -> once()
        }
    }

    private fun open(fromKey: String, node: LibraryNode, done: Once) {
        val host = host ?: return done()
        val depth = (lists[fromKey]?.depth ?: 0) + 1
        val key = newKey()
        val list = CarList(node.id, node.title, node, depth)
        lists[key] = list
        list.job = scope.launch {
            try {
                val load = browser.children(node.id, request(host))
                if (lists[key] === list && this@KitePlayerCarPlay.host === host) {
                    host.push(key, carList(node.title, node, depth, load, labels, host.maxItems, host.maxSections))
                }
            } finally {
                done()
            }
        }
    }

    private fun pick(id: String, done: Once) {
        pickJob?.cancel()
        pickJob = scope.launch {
            try {
                val pick = browser.pick(id)
                val car = if (pick is LibraryPick.Queue) runCatching(player).getOrElse {
                    KiteLog.log(TAG, "player() failed: $it")
                    done()
                    host?.alert(labels.cannotPlay)
                    return@launch
                } else null
                val outcome = LibraryBrowser.play(car?.target ?: NoTarget, pick)
                val started = if (outcome is LibraryPickOutcome.Started) car?.awaitStart(LibraryBrowser.DEADLINE) else null
                done()
                val host = host ?: return@launch
                when {
                    outcome is LibraryPickOutcome.Refused -> host.alert(outcome.message ?: labels.cannotPlay)
                    outcome is LibraryPickOutcome.Failed || started == CarStart.Failed -> host.alert(labels.cannotPlay)
                    else -> host.showNowPlaying()
                }
            } finally {
                done()
            }
        }
    }

    private fun request(host: CarHost) = LibraryRequest(limit = host.maxItems.coerceAtLeast(1), artworkSidePx = host.artworkSidePx)

    private fun forget() {
        rootJob?.cancel()
        rootJob = null
        lists.values.forEach { it.job?.cancel() }
        lists.clear()
    }

    private fun newKey(): String = "list-${keys++}"

    /** One list on the car screen: the children of [parentId], [depth] levels below the top level. */
    private class CarList(val parentId: String, val title: String?, val parent: LibraryNode?, val depth: Int) {
        var job: Job? = null
    }

    /** Calls a CarPlay completion block at most once. */
    private class Once(private val block: () -> Unit) : () -> Unit {
        private var called = false

        override fun invoke() {
            if (called) return
            called = true
            block()
        }
    }

    private object NoTarget : LibraryPickTarget {
        override val status: PlaybackStatus get() = PlaybackStatus.Idle
        override suspend fun stop() = Unit
        override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) =
            error("a pick that is not a queue opens nothing")
        override fun play() = Unit
    }

    private companion object {
        const val ROOT = "root"
        const val TAG = "MediaLibrary"
    }
}

/** How a picked queue began. */
internal enum class CarStart { Playing, Failed, Late }

/** The player a pick plays on, so a test can pick without a player. */
internal interface CarPlayer {
    val target: LibraryPickTarget

    /** Waits until the player plays or fails, for at most [limit]. */
    suspend fun awaitStart(limit: Duration): CarStart
}

/** [player] as the player of a pick. */
internal fun carPlayer(player: KitePlayer): CarPlayer = object : CarPlayer {
    override val target: LibraryPickTarget = libraryPickTarget(player)

    override suspend fun awaitStart(limit: Duration): CarStart {
        val reached = withTimeoutOrNull(limit) {
            player.state.first { it.status == PlaybackStatus.Playing || it.status == PlaybackStatus.Failed }.status
        }
        return when (reached) {
            PlaybackStatus.Playing -> CarStart.Playing
            PlaybackStatus.Failed -> CarStart.Failed
            else -> CarStart.Late
        }
    }
}
