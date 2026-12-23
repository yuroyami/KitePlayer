@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The part of a car host that does not depend on the car: bounded calls into a [MediaLibrary],
 * one load per screen, trimming, sections, the depth rule and the pick sequence.
 *
 * - Each call into the library has [deadline]. A later answer is dropped, even from code that
 *   ignores cancellation, such as a Swift implementation.
 * - An exception becomes a failed load, a null item or a refused pick, and is logged. So does a
 *   cancellation of the application's own work. A cancellation of the caller passes through.
 * - [load] keeps one job per key: a newer load with the same key cancels the older one.
 *
 * The Android service and `kiteplayer-carplay` share it.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class LibraryBrowser(
    public val library: MediaLibrary,
    private val deadline: Duration = DEADLINE,
    context: CoroutineContext = Dispatchers.Default,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + context)
    private val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())

    /** The parent ids the library passed to [MediaLibrary.notifyChanged]. */
    public val changes: Flow<String> get() = library.changedParents

    /** The children of [parentId], within the deadline, trimmed to [request]. */
    public suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad =
        when (val answer = bounded("children of $parentId") { library.children(parentId, request) }) {
            is Bounded.Answer -> when (val load = answer.value) {
                is LibraryLoad.Loaded -> LibraryLoad.Loaded(shaped(load.nodes, request))
                is LibraryLoad.Failed -> load
            }
            Bounded.Late, Bounded.Thrown -> LibraryLoad.Failed()
        }

    /** One node by [id], within the deadline. Null for an unknown id, a late answer or a failure. */
    public suspend fun item(id: String): LibraryNode? =
        (bounded("item $id") { library.item(id) } as? Bounded.Answer)?.value

    /** What [id] plays, within the deadline. A late answer or a failure is a refusal. */
    public suspend fun pick(id: String): LibraryPick =
        (bounded("pick $id") { library.pick(id) } as? Bounded.Answer)?.value ?: LibraryPick.Refused()

    /**
     * Loads the children of [parentId] for the screen [key] and hands the result to [onResult], in
     * this browser's context. A newer load with the same key cancels this one, and a cancelled load
     * calls nothing.
     */
    public fun load(key: String, parentId: String, request: LibraryRequest, onResult: (LibraryLoad) -> Unit): Job {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            onResult(children(parentId, request))
        }
        var older: Job? = null
        jobs.update { held ->
            older = held[key]
            held + (key to job)
        }
        older?.cancel()
        job.invokeOnCompletion { jobs.update { held -> if (held[key] === job) held - key else held } }
        job.start()
        return job
    }

    /** Cancels the load of the screen [key], if one runs. */
    public fun cancel(key: String) {
        var held: Job? = null
        jobs.update { all ->
            held = all[key]
            all - key
        }
        held?.cancel()
    }

    /** Cancels every load. */
    public fun cancelAll() {
        var held: Map<String, Job> = emptyMap()
        jobs.update { all ->
            held = all
            emptyMap()
        }
        held.values.forEach { it.cancel() }
    }

    /** Cancels every call and load for good. */
    override fun close() {
        cancelAll()
        scope.cancel()
    }

    private suspend fun <T> bounded(what: String, call: suspend () -> T): Bounded<T> {
        // The call runs apart from the waiter, so the deadline holds even for a call that never
        // looks at its cancellation.
        val answer = scope.async { call() }
        return try {
            Bounded.Answer(withTimeout(deadline) { answer.await() })
        } catch (late: TimeoutCancellationException) {
            answer.cancel()
            KiteLog.log(TAG, "the library did not answer $what within $deadline")
            Bounded.Late
        } catch (cancelled: CancellationException) {
            answer.cancel()
            // Throws when the caller itself was cancelled. Otherwise the application cancelled its own
            // request, or closed its HTTP client, and that is a failed load like any other (#1469).
            currentCoroutineContext().ensureActive()
            KiteLog.log(TAG, "the library cancelled $what: $cancelled")
            Bounded.Thrown
        } catch (failure: Exception) {
            KiteLog.log(TAG, "the library failed $what: $failure")
            Bounded.Thrown
        }
    }

    private sealed class Bounded<out T> {
        class Answer<T>(val value: T) : Bounded<T>()
        data object Late : Bounded<Nothing>()
        data object Thrown : Bounded<Nothing>()
    }

    public companion object {
        /** How long the library has for each call. */
        public val DEADLINE: Duration = 8.seconds

        /** The most browse levels below the top level, on every car. */
        public const val MAX_BROWSE_DEPTH: Int = 3

        /** Whether a list [depth] levels below the top level may open folders: the top level is 0. */
        public fun opensFolders(depth: Int): Boolean = depth < MAX_BROWSE_DEPTH

        /** Whether the list of [node]'s children starts with a row that plays [node] itself. */
        public fun startsWithPlayAll(node: LibraryNode): Boolean = node.playable && node.browsable

        /** [nodes] with only folders when [LibraryRequest.foldersOnly], then at most [LibraryRequest.limit]. */
        public fun shaped(nodes: List<LibraryNode>, request: LibraryRequest): List<LibraryNode> {
            val kept = if (request.foldersOnly) nodes.filter { it.browsable } else nodes
            return if (kept.size > request.limit) kept.take(request.limit) else kept
        }

        /**
         * One section per run of equal [LibraryNode.groupTitle]. Past [maxSections], the rest merge
         * into one untitled last section.
         */
        public fun sections(nodes: List<LibraryNode>, maxSections: Int): List<LibrarySection> {
            require(maxSections >= 1) { "at least one section, was $maxSections" }
            val runs = mutableListOf<LibrarySection>()
            for (node in nodes) {
                val last = runs.lastOrNull()
                if (last != null && last.title == node.groupTitle) {
                    runs[runs.lastIndex] = LibrarySection(last.title, last.nodes + node)
                } else {
                    runs += LibrarySection(node.groupTitle, listOf(node))
                }
            }
            if (runs.size <= maxSections) return runs
            val kept = runs.take(maxSections - 1)
            return kept + LibrarySection(null, runs.drop(maxSections - 1).flatMap { it.nodes })
        }

        /**
         * Tabs when the top level holds two or more folders and nothing else, trimmed to [maxTabs].
         * Otherwise one list.
         */
        public fun rootShape(nodes: List<LibraryNode>, maxTabs: Int): LibraryRootShape =
            if (nodes.size >= 2 && maxTabs >= 2 && nodes.all { it.browsable && !it.playable }) {
                LibraryRootShape.Tabs(nodes.take(maxTabs))
            } else {
                LibraryRootShape.Rows(nodes)
            }

        /**
         * Plays [pick] on [target]: stops it unless it is Idle, Ended or Failed, opens the queue and
         * plays. A failure of the open or the play is an outcome, never a throw.
         */
        public suspend fun play(target: LibraryPickTarget, pick: LibraryPick): LibraryPickOutcome = when (pick) {
            LibraryPick.Handled -> LibraryPickOutcome.Handled
            is LibraryPick.Refused -> LibraryPickOutcome.Refused(pick.message)
            is LibraryPick.Queue -> try {
                if (target.status !in OPENABLE) target.stop()
                target.openQueue(pick.items, pick.startIndex)
                target.play()
                LibraryPickOutcome.Started
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                KiteLog.log(TAG, "the picked queue did not open: $failure")
                LibraryPickOutcome.Failed(failure)
            }
        }

        private val OPENABLE = setOf(PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed)
        private const val TAG = "MediaLibrary"
    }
}

/**
 * A run of nodes under one section title, or under none.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class LibrarySection(public val title: String?, public val nodes: List<LibraryNode>) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is LibrarySection && title == other.title && nodes == other.nodes)

    override fun hashCode(): Int = 31 * title.hashCode() + nodes.hashCode()

    override fun toString(): String = "LibrarySection(title=$title, nodes=${nodes.map { it.id }})"
}

/**
 * How a car draws the top level.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public sealed class LibraryRootShape {
    public abstract val nodes: List<LibraryNode>

    /** One tab per folder. */
    public class Tabs(override val nodes: List<LibraryNode>) : LibraryRootShape()

    /** One list. */
    public class Rows(override val nodes: List<LibraryNode>) : LibraryRootShape()
}

/**
 * The few player calls a pick makes, so a test can run a pick without a player.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface LibraryPickTarget {
    public val status: PlaybackStatus
    public suspend fun stop()
    public suspend fun openQueue(items: List<MediaItem>, startIndex: Int)
    public fun play()
}

/** [player] as the target of a pick. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun libraryPickTarget(player: KitePlayer): LibraryPickTarget = object : LibraryPickTarget {
    override val status: PlaybackStatus get() = player.state.value.status
    override suspend fun stop() = player.stop()
    override suspend fun openQueue(items: List<MediaItem>, startIndex: Int) = player.openQueue(items, startIndex)
    override fun play() = player.play()
}

/**
 * What became of a pick.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public sealed class LibraryPickOutcome {
    /** The queue opened and play was asked for. */
    public data object Started : LibraryPickOutcome()

    /** The app played the item itself. */
    public data object Handled : LibraryPickOutcome()

    /** The app refused, with its words. */
    public class Refused(public val message: String?) : LibraryPickOutcome()

    /** The queue did not open. */
    public class Failed(public val error: Throwable) : LibraryPickOutcome()
}
