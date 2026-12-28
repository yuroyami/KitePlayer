package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Works through a list of downloads (#1526): in their order, a few at a time, by the [DownloadRules], and again
 * after a failure that may pass. [KiteDownloads] does the downloading, so a player plays the result in the same way.
 *
 * ```kotlin
 * val manager = KiteDownloadManager(store, DownloadRules(unmeteredOnly = true))
 * scope.launch { manager.run() }
 * for (episode in season) manager.add(DownloadRequest(episode.id, episode.address, data = episode.title))
 * manager.downloads.collect { list -> show(list) }
 * ```
 *
 * The list is kept in [store], so it is there after a restart, with its order and what was paused. Make one manager
 * for a store, off the main thread, because it reads the list. Nothing is downloaded before [run] or [runUntilDone].
 *
 * Every function here can be called from any thread, and does its files elsewhere. One that changes the list
 * returns when the change is stored, and throws a [PlaybackException] with [PlaybackError.StoreFailed] when it
 * cannot be.
 */
public class KiteDownloadManager internal constructor(
    private val store: SegmentStore,
    rules: DownloadRules,
    private val device: DownloadDevice?,
    private val playsCodec: ((String) -> Boolean)?,
    private val decodesInHardware: (suspend (codec: String, width: Int?, height: Int?) -> Boolean?)?,
    private val itemFor: suspend (DownloadRequest) -> MediaItem,
    private val dispatcher: CoroutineDispatcher,
    private val time: TimeSource,
    private val wallMillis: () -> Long,
    private val download: (MediaItem, DownloadSelection, SegmentStore) -> Flow<DownloadProgress>,
) {
    /**
     * A manager of the downloads in [store].
     *
     * [device] answers what the library cannot know, such as whether an iPhone charges. [playsCodec] is the
     * [DownloadSelection.playsCodec] of every download, and [decodesInHardware] its [DownloadSelection.decodesInHardware],
     * because a restart cannot keep those of a request.
     * Every request goes through [proxy] when there is one, as [KiteDownloads.download] says (#1528), or through the
     * app's own [reader] (#1529).
     *
     * [itemFor] makes the item of a request before each try, so it is the place to add headers or a fresh login,
     * which are not kept. The item it answers keeps the address of the request. A failure of it is tried again like one
     * of the network, and a [PlaybackException] that it throws ends as that error says.
     *
     * Throws when the list in [store] cannot be read.
     */
    @Throws(Exception::class)
    public constructor(
        store: SegmentStore,
        rules: DownloadRules = DownloadRules(),
        device: DownloadDevice? = null,
        playsCodec: ((String) -> Boolean)? = null,
        proxy: NetworkProxy? = null,
        reader: MediaIoResolver? = null,
        decodesInHardware: (suspend (codec: String, width: Int?, height: Int?) -> Boolean?)? = null,
        itemFor: suspend (DownloadRequest) -> MediaItem = { MediaItem(it.uri) },
    ) : this(
        store, rules, device, playsCodec, decodesInHardware, itemFor, Dispatchers.Default, TimeSource.Monotonic,
        { Clock.System.now().toEpochMilliseconds() },
        { item, selection, files -> KiteDownloads.download(item, selection, files, proxy, reader) },
    )

    private class Task(var kept: KeptDownload) {
        val id: String get() = kept.request.id
        var progress: DownloadProgress? = null
        var speed = DownloadSpeed()
        var hold: DownloadHold? = null
        var failed: PlaybackError? = null
        var lastError: PlaybackError? = null

        /** The most bytes that were ever stored. A server without ranges starts from nothing at each try, which is no progress. */
        var most = -1L
        var attempts = 0
        var retryAt: TimeMark? = null

        /** The disk was full once, so from then on it runs only when all that its stream states fits. */
        var ranOut = false

        val isOpen: Boolean get() = !kept.paused && !kept.finished && !kept.removing && failed == null

        fun forgetFailures() {
            failed = null
            lastError = null
            attempts = 0
            retryAt = null
        }
    }

    private class Run(val task: Task, val job: Job)

    /** Held by one change of the list at a time, also while it waits for a download to stop. */
    private val changes = Mutex()

    /** Guards everything below. */
    private val state = Mutex()
    private var tasks: List<Task> = emptyList()

    /** The downloads that run now, by their id, those that are being stopped included. */
    private val active = HashMap<String, Run>()

    @Volatile
    private var ruled = rules
    private var wasOffline = false

    private val running = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val started = time.markNow()
    private val listName = sha256Hex(listOf("download queue", store.namespace).joinToString("\u0000").encodeToByteArray())

    init {
        val record = store.open(listName).use { it.record }
        tasks = record?.let(KeptDownload::decode).orEmpty().mapNotNull { kept ->
            val task = Task(kept)
            val status = runCatching { KiteDownloads.status(MediaItem(kept.request.uri), store) }
            // A finished one with no files was removed, by the app itself or on a disk too full to store the list after it.
            val gone = status.isSuccess && status.getOrNull() == null && runCatching { Downloads(store, offline = false, kept.request.uri).listed().isEmpty() }.getOrDefault(false)
            if (kept.finished && !kept.removing && gone) return@mapNotNull null
            task.progress = status.getOrNull()
            if (kept.finished && status.isSuccess && task.progress?.finished != true) task.kept = kept.with(finished = false)
            task
        }
    }

    private val list = MutableStateFlow(entries())

    /** The downloads in their order, the first to run first, each time that one of them changes. */
    public val downloads: StateFlow<List<DownloadEntry>> = list.asStateFlow()

    /** The rules now. See [setRules]. */
    public val rules: DownloadRules get() = ruled

    /**
     * Downloads until it is cancelled, which stops every download where it is. Call it once, in a scope that lives as
     * long as the app may download. A second call waits for the first to end.
     */
    public suspend fun run(): Unit = running.withLock { work(untilDone = false) }

    /**
     * As [run], but returns once each download is finished, paused or failed. For a worker of the system that has to
     * end, such as one of WorkManager. It goes on waiting while a rule holds a download back. While [run] works on
     * the list already, this call only waits for that.
     */
    public suspend fun runUntilDone() {
        while (!running.tryLock()) {
            // Another call downloads already, so this one waits for the list only.
            val done = withTimeoutOrNull(1.seconds) {
                list.first { all -> all.all { it.status is DownloadStatus.Finished || it.status is DownloadStatus.Paused || it.status is DownloadStatus.Failed } }
            }
            if (done != null) return
        }
        try {
            work(untilDone = true)
        } finally {
            running.unlock()
        }
    }

    /** Looks at the conditions of the device at once, instead of within five seconds. */
    public fun refresh() {
        val _ = wake.trySend(Unit)
    }

    /**
     * Adds [request] at [position] in the list, or at its end. When the list has its id already, that download keeps
     * its place unless [position] is given, and takes the new selection and data. One that failed is tried again. With a
     * [SegmentStore.addressRule], an address that means the same file is the same address, and the new one is asked from now on.
     * Throws [IllegalArgumentException]
     * when the id stands for another address, or the address for another id: remove that download first.
     */
    @Throws(PlaybackException::class, IllegalArgumentException::class, CancellationException::class)
    public suspend fun add(request: DownloadRequest, position: Int? = null) {
        change {
            val same = tasks.firstOrNull { it.id == request.id || store.nameOf(it.kept.request.uri) == store.nameOf(request.uri) }
            require(same == null || same.id == request.id && store.nameOf(same.kept.request.uri) == store.nameOf(request.uri)) {
                "a download has the id ${same?.id} already, with the address or the id of this one"
            }
            // The same request again, as from an app that adds a whole season each time, leaves a download that runs alone.
            // Its codec question can be another object each time, and is asked from now on.
            val added = same?.takeIf { !it.kept.removing && it.failed == null && it.kept.request.asksFor(request) }?.also { it.kept = it.kept.with(request = request) }
                ?: Task(KeptDownload(request))
            if (same != null && added !== same) {
                added.progress = same.progress
                val stays = !same.kept.removing
                val chosen = stays && same.kept.request.selection.key() == request.selection.key()
                added.kept = KeptDownload(request, same.kept.paused && stays, same.kept.finished && chosen, same.kept.watchedAt.takeIf { stays })
            }
            val others = tasks.toMutableList()
            val place = position ?: tasks.indexOf(same).takeIf { it >= 0 } ?: others.size
            others.remove(same)
            others.add(place.coerceIn(0, others.size), added)
            tasks = others
        }
    }

    /** Moves the download [id] to [position] in the list. One that runs stops when others now go before it. False when there is none. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun move(id: String, position: Int): Boolean = change(id) { task ->
        val others = tasks - task
        val place = position.coerceIn(0, others.size)
        tasks = others.take(place) + task + others.drop(place)
    }

    /** Stops the download [id] until [resume]. What it stored stays. False when there is none. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun pause(id: String): Boolean = change(id) { it.pause() }

    /** Lets the download [id] go on after [pause], or tries it again after a failure. False when there is none. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun resume(id: String): Boolean = change(id) { it.resume() }

    /** [pause] for every download of the list. One that is added later runs. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun pauseAll(): Unit = change { tasks.forEach { it.pause() } }

    /** [resume] for every download of the list. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun resumeAll(): Unit = change { tasks.forEach { it.resume() } }

    /** Takes the download [id] off the list and removes its files, and returns when they are gone. False when there is none. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun remove(id: String): Boolean = removeWhere { it.id == id }

    /** [remove] for every download of the list. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun removeAll() {
        val _ = removeWhere { true }
    }

    /** Says that the viewer watched the download [id], or did not. See [DownloadRules.removeWatchedAfter]. False when there is none. */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun setWatched(id: String, watched: Boolean = true): Boolean = change(id) {
        it.kept = it.kept.with(watchedAt = if (watched) it.kept.watchedAt ?: wallMillis() else null)
    }

    /** Replaces the rules. They are not kept in the store, so give them to the next manager too. */
    public suspend fun setRules(rules: DownloadRules) {
        state.withLock { ruled = rules }
        refresh()
    }

    /** The downloads that the change under way resumes. They forget their failures once it is stored. */
    private val resumed = ArrayList<Task>()

    private fun Task.pause() {
        if (!kept.finished) kept = kept.with(paused = true)
    }

    private fun Task.resume() {
        kept = kept.with(paused = false)
        resumed += this
    }

    private suspend fun change(id: String, block: (Task) -> Unit): Boolean {
        var found = false
        change {
            val task = tasks.firstOrNull { it.id == id && !it.kept.removing } ?: return@change
            found = true
            block(task)
        }
        return found
    }

    /** Runs [block] on the list and stores it. A list that cannot be stored is left as it was. */
    private suspend fun change(block: () -> Unit) = changes.withLock { edit(block = block) }

    /** With [mustStore] off the change is made even if it cannot be stored, as on a full disk that a removal makes room on. */
    private suspend fun edit(mustStore: Boolean = true, block: () -> Unit) {
        // A change that was begun is not left half made by a cancel.
        withContext(NonCancellable + dispatcher) {
            state.withLock {
                ignoring { purge() }
                val before = tasks.map { it to it.kept }
                try {
                    block()
                    if (mustStore) save() else ignoring { save() }
                } catch (failure: Throwable) {
                    for ((task, kept) in before) task.kept = kept
                    tasks = before.map { it.first }
                    resumed.clear()
                    throw failure
                }
                resumed.forEach { it.forgetFailures() }
                resumed.clear()
                publish()
            }
            refresh()
        }
    }

    private suspend fun removeWhere(wanted: (Task) -> Boolean): Boolean = changes.withLock {
        val jobs = ArrayList<Job>()
        var found = false
        edit(mustStore = false) {
            for (task in tasks) if (wanted(task) && !task.kept.removing) {
                found = true
                task.kept = task.kept.with(removing = true)
                active[task.id]?.let { jobs += it.job }
            }
        }
        if (found) withContext(NonCancellable + dispatcher) {
            for (job in jobs) job.cancelAndJoin()
            state.withLock { purge() }
        }
        found
    }

    private inline fun ignoring(block: () -> Unit) {
        val _ = runCatching(block)
    }

    /** Removes the files of the downloads that are marked for it and do not run. One that fails does not hold up the others. */
    private fun purge() {
        val gone = tasks.filter { it.kept.removing && it.id !in active }
        if (gone.isEmpty()) return
        var failure: Throwable? = null
        for (task in gone) {
            val uri = task.kept.request.uri
            try {
                KiteDownloads.remove(MediaItem(uri), ReportingStore(store, uri))
                tasks = tasks - task
            } catch (failed: Exception) {
                failure = failed
            }
        }
        save()
        failure?.let { throw it }
    }

    private fun save() {
        // This needs no space, unlike a list of none.
        if (tasks.isEmpty()) return ReportingStore(store, "").remove(listName)
        val uri = tasks.firstOrNull()?.kept?.request?.uri.orEmpty()
        ReportingStore(store, uri).open(listName).use { it.putRecord(KeptDownload.encode(tasks.map { task -> task.kept })) }
    }

    private fun publish() {
        list.value = entries()
    }

    private fun entries(): List<DownloadEntry> = tasks.filter { !it.kept.removing }.map { task ->
        val hold = task.hold
        val error = task.lastError
        val failed = task.failed
        val runs = active[task.id]?.task === task
        val status = when {
            task.kept.finished -> DownloadStatus.Finished
            failed != null -> DownloadStatus.Failed(failed)
            task.kept.paused -> DownloadStatus.Paused
            hold != null -> DownloadStatus.Waiting(hold)
            runs -> DownloadStatus.Running
            error != null -> DownloadStatus.Retrying(error, task.attempts)
            else -> DownloadStatus.Queued
        }
        val speed = task.speed.takeIf { status == DownloadStatus.Running }
        DownloadEntry(task.kept.request, status, task.progress, speed?.bytesPerSecond, task.progress?.let { speed?.timeLeft(it) }, task.kept.watchedAt != null)
    }

    private suspend fun work(untilDone: Boolean) {
        withContext(dispatcher) {
            try {
                coroutineScope {
                    while (true) {
                        val wait = state.withLock { pass(this, untilDone) } ?: break
                        withTimeoutOrNull(wait) { wake.receive() }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    state.withLock {
                        tasks.forEach { it.hold = null }
                        publish()
                    }
                }
            }
        }
    }

    /** Starts and stops what the list, the rules and the device ask for. Answers how long to wait for the next look, or null when all is done. */
    private fun pass(scope: CoroutineScope, untilDone: Boolean): Duration? {
        val watched = removeWatched()
        // Files that do not go now go at a later look.
        active.values.forEach { it.task.speed.tick(started.elapsedNow()) }
        val stuck = runCatching { purge() }.isFailure
        val open = tasks.filter { it.isOpen }
        if (open.isNotEmpty()) holdBack(open, conditions())
        val ready = open.filter { it.hold == null && it.retryAt?.hasPassedNow() != false }.take(ruled.maxAtOnce)
        for (run in active.values) if (run.task !in ready) run.job.cancel()
        for (task in ready) if (task.id !in active && active.size < ruled.maxAtOnce) start(scope, task)
        publish()
        if (untilDone && open.isEmpty() && active.isEmpty()) return null
        val retry = open.mapNotNull { it.retryAt }.filter { !it.hasPassedNow() }.minOfOrNull { -it.elapsedNow() }
        return listOfNotNull(watched, retry, CHECK_EVERY.takeIf { open.isNotEmpty() || stuck }).minOrNull() ?: Duration.INFINITE
    }

    /** Marks what was watched long enough ago, and answers how long the next one still has. */
    private fun removeWatched(): Duration? {
        val after = ruled.removeWatchedAfter ?: return null
        val now = wallMillis()
        var next: Duration? = null
        var marked = false
        for (task in tasks) {
            val left = after - (now - (task.kept.watchedAt ?: continue)).milliseconds
            if (left <= Duration.ZERO) {
                if (!task.kept.removing) marked = true
                task.kept = task.kept.with(removing = true)
            } else {
                next = minOf(next ?: left, left)
            }
        }
        // Before the files go, or a process that dies then leaves a finished download with no files.
        if (marked) ignoring { save() }
        return next
    }

    private fun conditions(): DownloadConditions {
        val told = runCatching { device?.conditions() }.getOrNull() ?: DownloadConditions()
        val own = runCatching { platformDownloadConditions() }.getOrNull() ?: DownloadConditions()
        return DownloadConditions(
            told.online ?: own.online, told.unmetered ?: own.unmetered, told.charging ?: own.charging,
            told.freeBytes ?: runCatching { (store as? FreeSpace)?.freeBytes() }.getOrNull(),
        )
    }

    private fun holdBack(open: List<Task>, now: DownloadConditions) {
        val all = when {
            now.online == false -> DownloadHold.NoNetwork
            ruled.unmeteredOnly && now.unmetered == false -> DownloadHold.MeteredNetwork
            ruled.chargingOnly && now.charging == false -> DownloadHold.NotCharging
            else -> null
        }
        // The network is back, so what failed without it does not wait on.
        if (wasOffline && now.online != false) open.forEach { it.retryAt = null }
        wasOffline = now.online == false
        // Those that go first take their space first, or two that run together fill the disk and neither ends.
        var free = now.freeBytes
        var places = ruled.maxAtOnce
        for (task in open) {
            task.hold = all ?: DownloadHold.LowSpace.takeIf { !fits(task, free, first = places == ruled.maxAtOnce) }
            if (task.hold == null && places > 0 && task.retryAt?.hasPassedNow() != false) {
                places--
                free = free?.minus(rest(task))
            }
        }
    }

    /**
     * Whether [task] has the space it needs. A stream states up to several times what it takes, so the [first] in line
     * is not held for that: it runs until ten of its files tell how much it really takes, or the disk is full.
     */
    private fun fits(task: Task, freeBytes: Long?, first: Boolean): Boolean {
        if (freeBytes == null) return true
        val unsure = first && !task.ranOut && task.progress?.let { it.resourcesTotal != 1 && it.measuredBytes() == null } == true
        return freeBytes - (if (unsure) 0 else rest(task)) >= ruled.keepFreeBytes
    }

    /** How many bytes the rest of [task] takes. A stream states more than it needs, so once a part of it is there, that part tells. */
    private fun rest(task: Task): Long {
        val progress = task.progress ?: return 0
        val stated = ((progress.bytesExpected ?: 0) - progress.bytesDone).coerceAtLeast(0)
        return when {
            progress.resourcesTotal == 1 -> stated
            else -> progress.measuredBytes()?.minus(progress.bytesDone)?.coerceAtLeast(0) ?: stated
        }
    }

    private fun start(scope: CoroutineScope, task: Task) {
        task.speed = DownloadSpeed()
        // Atomic, so that a download which is stopped before it began still takes itself off the active ones.
        @OptIn(DelicateCoroutinesApi::class)
        val job = scope.launch(start = CoroutineStart.ATOMIC) {
            var whole = false
            var failure: PlaybackError? = null
            try {
                fetch(task)
                whole = true
            } catch (cancelled: CancellationException) {
                // One of the app's own, as from a login with a time limit, is a failure.
                currentCoroutineContext().ensureActive()
                failure = PlaybackError.SourceUnavailable(task.kept.request.uri, cancelled, cancelled.message)
            } catch (failed: PlaybackException) {
                failure = failed.error
            } catch (failed: Exception) {
                failure = PlaybackError.SourceUnavailable(task.kept.request.uri, failed, failed.message)
            } finally {
                withContext(NonCancellable) { state.withLock { ended(task, whole, failure) } }
                refresh()
            }
        }
        active[task.id] = Run(task, job)
    }

    private suspend fun fetch(task: Task) {
        val request = task.kept.request
        val selection = request.selection.copy(
            playsCodec = playsCodec ?: request.selection.playsCodec,
            decodesInHardware = decodesInHardware ?: request.selection.decodesInHardware,
        )
        download(itemFor(request).copy(uri = request.uri), selection, store).collect { progress ->
            state.withLock {
                // Something came, so the network and the server are there again.
                if (task.most in 0..<progress.bytesDone) task.forgetFailures()
                task.most = maxOf(task.most, progress.bytesDone)
                // How much it takes is known from now on, so the space is shared out again at once.
                if (task.progress?.bytesExpected != progress.bytesExpected || (task.progress?.measuredBytes() == null) != (progress.measuredBytes() == null)) refresh()
                task.progress = progress
                task.speed.note(started.elapsedNow(), progress.bytesDone)
                publish()
            }
        }
    }

    private fun ended(task: Task, whole: Boolean, failure: PlaybackError?) {
        val _ = active.remove(task.id)
        if (whole) {
            task.forgetFailures()
            task.kept = task.kept.with(finished = true)
            // The next process reads from the files that it is finished, and stores it then.
            ignoring { save() }
        } else if (failure != null) {
            failed(task, failure)
        }
        publish()
    }

    private fun failed(task: Task, error: PlaybackError) {
        // With too little space the next look holds it back, and it goes on once there is more.
        if (error is PlaybackError.StoreFailed && !fits(task, conditions().freeBytes, first = false)) {
            task.ranOut = true
            return
        }
        task.lastError = error
        task.attempts++
        if (!mayPass(error) || task.attempts > ruled.maxRetries) {
            task.failed = error
            return
        }
        val wait = (RETRY_FIRST * (1 shl (task.attempts - 1).coerceAtMost(10))).coerceAtMost(RETRY_LAST)
        val asked = (error as? PlaybackError.SourceUnavailable)?.retryAfter ?: Duration.ZERO
        task.retryAt = time.markNow() + maxOf(wait, asked)
    }

    private fun mayPass(error: PlaybackError): Boolean = error is PlaybackError.SourceUnavailable && when (error.reason) {
        SourceFailureReason.NotFound, SourceFailureReason.NotAllowed, SourceFailureReason.CertificateNotTrusted,
        SourceFailureReason.NoFileAccess, SourceFailureReason.PageNotAllowed, SourceFailureReason.InsecureAddress,
        -> false
        else -> true
    }

    private companion object {
        /** How often the conditions of the device are looked at while there is something to download. */
        val CHECK_EVERY = 5.seconds

        /** The wait before the first new try. Each one after it is twice as long, up to [RETRY_LAST]. */
        val RETRY_FIRST = 5.seconds
        val RETRY_LAST = 10.minutes
    }
}
