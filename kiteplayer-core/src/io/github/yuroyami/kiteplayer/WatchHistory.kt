package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.WatchHistoryText
import io.github.yuroyami.kiteplayer.internal.causeDetail
import io.github.yuroyami.kiteplayer.internal.withoutQuery
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Remembers where each film was stopped, for a line such as "Continue at 42:10" (#1683). Give it to a player with
 * [PlayerConfig.watchHistory]. Several players can share one. It is off by default, because it is a record of what a person
 * watched.
 *
 * The player notes the position, the length, the tracks and the speed of what plays, at a pause, after a seek, at the end and
 * every five seconds. An item is known by its [MediaItem.id], or by its address without the query and the password when it has
 * none. Items shorter than [WatchHistoryRules.minimumLength], live streams and ads are not noted.
 *
 * With [WatchHistoryRules.resumes], the default, an item of the list opens where it was stopped, with its tracks. An item that
 * names a [MediaItem.startPosition] starts there, and one that was seen to its end starts from the beginning. Without it, the
 * app reads [entryOf] and decides, for example after a question.
 *
 * The list lives in memory. A [WatchHistoryStore] keeps it between two starts of the app:
 *
 * ```kotlin
 * val history = WatchHistory.load(object : WatchHistoryStore {
 *     override suspend fun read() = file.takeIf { it.exists() }?.readText()
 *     override suspend fun write(text: String) = file.writeText(text)
 * })
 * val player = KitePlayer(PlayerConfig(watchHistory = history))
 * ```
 *
 * Every member may be called from any thread.
 *
 * @param entries what the list holds at the start.
 * @param store where each change is written, or null to keep the list in memory only.
 */
public class WatchHistory @JvmOverloads constructor(
    entries: List<WatchEntry> = emptyList(),
    public val rules: WatchHistoryRules = WatchHistoryRules(),
    private val store: WatchHistoryStore? = null,
) {
    private val list = MutableStateFlow(entries.inOrder())

    /** One count for each change, and the last one that was written. */
    private val changes = atomic(0L)
    private val written = MutableStateFlow(0L)
    private val writing = atomic(false)

    /** Everything that was watched, the latest first. */
    public val entries: StateFlow<List<WatchEntry>> = list.asStateFlow()

    /** What is known of [item], or null. */
    public fun entryOf(item: MediaItem): WatchEntry? = keyOf(item).let { key -> list.value.firstOrNull { it.key == key } }

    /** Puts [entry] in the list, in the place of an older one with the same key, as an app does that syncs two devices. */
    public fun put(entry: WatchEntry): Unit = change { all -> all.filter { it.key != entry.key } + entry }

    /** Forgets the entry with [key]. */
    public fun remove(key: String): Unit = change { all -> all.filter { it.key != key } }

    /** Forgets everything. */
    public fun clear(): Unit = change { emptyList() }

    /** Waits until each change so far is written to the store. A write that failed counts too. */
    public suspend fun flush() {
        val wanted = changes.value
        if (store != null) { val _ = written.first { it >= wanted } }
    }

    private fun List<WatchEntry>.inOrder() = distinctBy { it.key }.sortedByDescending { it.watchedAtMillis }.take(rules.maximumEntries)

    private fun change(edit: (List<WatchEntry>) -> List<WatchEntry>) {
        list.update { edit(it).inOrder() }
        changes.incrementAndGet()
        write()
    }

    /** Writes the newest list, one write at a time. A list that is replaced before its turn is never written. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun write() {
        val store = store ?: return
        if (!writing.compareAndSet(expect = false, update = true)) return
        // Not a scope of a player: the last change comes from a player that closes.
        val _ = GlobalScope.launch(Dispatchers.Default) {
            try {
                while (written.value < changes.value) {
                    val now = changes.value
                    try {
                        store.write(WatchHistoryText.write(list.value))
                    } catch (failure: Throwable) {
                        // A cancellation too: nobody cancels this writer, so it is a time limit of the app's.
                        currentCoroutineContext().ensureActive()
                        KiteLog.log("history", "the watch history could not be written${causeDetail(failure)}")
                    }
                    written.value = now
                }
            } finally {
                writing.value = false
            }
            // A change between the last look and the line above found this writer still there.
            if (written.value < changes.value) write()
        }
    }

    public companion object {
        /** The history that [store] holds, or an empty one, which writes each change back. A line that cannot be read is left out. */
        @Throws(CancellationException::class, Exception::class)
        public suspend fun load(store: WatchHistoryStore, rules: WatchHistoryRules = WatchHistoryRules()): WatchHistory =
            WatchHistory(store.read()?.let(WatchHistoryText::read).orEmpty(), rules, store)

        /**
         * The key of [item] in the list: its [MediaItem.id], or its address without the query, the name and the password. The
         * start of a [MediaItem.clip] is part of the second, because an album in one file is many songs.
         */
        @JvmStatic
        public fun keyOf(item: MediaItem): String = item.id ?: buildString {
            append(withoutLogin(item.uri))
            item.clip?.let { append("#").append(it.start.inWholeMilliseconds) }
            // An item of several files is another film than its first file alone.
            item.parts.forEachIndexed { index, part ->
                if (index > 0) append("+").append(withoutLogin(part.uri))
                part.clip?.let { append("@").append(it.start.inWholeMilliseconds) }
            }
        }

        private fun withoutLogin(uri: String): String {
            val address = withoutQuery(uri)
            val host = address.substringAfter("://", "").substringBefore('/')
            return if ('@' in host) address.replaceFirst(host.substringBeforeLast('@') + "@", "") else address
        }
    }
}

/** Where a [WatchHistory] is kept: a file, the settings of the app, or the storage of a page. */
public interface WatchHistoryStore {
    /** The text of the last [write], or null when there was none. */
    @Throws(CancellationException::class, Exception::class)
    public suspend fun read(): String?

    /** Keeps [text] in the place of the one before. There is one call at a time, on a thread of the background. */
    @Throws(CancellationException::class, Exception::class)
    public suspend fun write(text: String)
}

/**
 * What a [WatchHistory] notes, and what it does with it.
 *
 * @property minimumLength the length from which an item is noted. Five minutes by default, so a song is not. Zero notes all.
 * @property seenAt the part of the length from which an item counts as seen, from 0.5 to 1.0. The rest is the credits.
 * @property maximumEntries how many entries the list has at most. The oldest goes first.
 * @property resumes whether an item opens where it was stopped by itself.
 *
 * @throws IllegalArgumentException when a value is out of its range.
 */
public class WatchHistoryRules @Throws(IllegalArgumentException::class) constructor(
    public val minimumLength: Duration = 5.minutes,
    public val seenAt: Double = 0.95,
    public val maximumEntries: Int = 500,
    public val resumes: Boolean = true,
) {
    init {
        require(!minimumLength.isNegative() && minimumLength.isFinite()) { "minimumLength must be zero or a finite positive duration, was $minimumLength" }
        require(seenAt in 0.5..1.0) { "seenAt must be from 0.5 to 1.0, was $seenAt" }
        require(maximumEntries > 0) { "maximumEntries must be positive, was $maximumEntries" }
    }

    /** [minimumLength] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val minimumLengthMillis: Long get() = minimumLength.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is WatchHistoryRules &&
        minimumLength == other.minimumLength && seenAt.compareTo(other.seenAt) == 0 && maximumEntries == other.maximumEntries && resumes == other.resumes

    override fun hashCode(): Int = 31 * (31 * (31 * minimumLength.hashCode() + seenAt.hashCode()) + maximumEntries) + resumes.hashCode()

    override fun toString(): String =
        "WatchHistoryRules(minimumLength=$minimumLength, seenAt=$seenAt, maximumEntries=$maximumEntries, resumes=$resumes)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        minimumLength: Duration = this.minimumLength,
        seenAt: Double = this.seenAt,
        maximumEntries: Int = this.maximumEntries,
        resumes: Boolean = this.resumes,
    ): WatchHistoryRules = WatchHistoryRules(minimumLength, seenAt, maximumEntries, resumes)

    public companion object {
        /** The rules with the length in milliseconds. For Java, which cannot make a [Duration]. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(minimumLengthMillis: Long, seenAt: Double, maximumEntries: Int, resumes: Boolean): WatchHistoryRules =
            WatchHistoryRules(minimumLengthMillis.milliseconds, seenAt, maximumEntries, resumes)
    }
}

/** One item of a [WatchHistory]. */
public class WatchEntry(
    /** What tells the item from the others. See [WatchHistory.keyOf]. */
    public val key: String,
    /** Where the item was stopped. */
    public val position: Duration,
    /** How long the item is. */
    public val duration: Duration,
    /** When it was watched last, in milliseconds since 1970. */
    public val watchedAtMillis: Long,
    /** True once the item was seen up to its credits. It starts from the beginning then. */
    public val isSeen: Boolean = false,
    /** The sound and the subtitles that played, or null when nothing is known. */
    public val tracks: KeptTracks? = null,
    /** The speed of that time. The player does not go back to it by itself, because the speed belongs to the whole queue. */
    public val speed: Double = 1.0,
    /** The title that the app or the file gave the item, or null. */
    public val title: String? = null,
) {
    /** [position] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val positionMillis: Long get() = position.inWholeMilliseconds

    /** [duration] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val durationMillis: Long get() = duration.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is WatchEntry &&
        key == other.key && position == other.position && duration == other.duration && watchedAtMillis == other.watchedAtMillis &&
        isSeen == other.isSeen && tracks == other.tracks && speed.compareTo(other.speed) == 0 && title == other.title

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + watchedAtMillis.hashCode()
        result = 31 * result + isSeen.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + title.hashCode()
        return result
    }

    /** Without the key and the title, which say what a person watched, so that no log holds them. */
    override fun toString(): String =
        "WatchEntry(position=$position, duration=$duration, watchedAtMillis=$watchedAtMillis, isSeen=$isSeen, tracks=$tracks, speed=$speed)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        key: String = this.key,
        position: Duration = this.position,
        duration: Duration = this.duration,
        watchedAtMillis: Long = this.watchedAtMillis,
        isSeen: Boolean = this.isSeen,
        tracks: KeptTracks? = this.tracks,
        speed: Double = this.speed,
        title: String? = this.title,
    ): WatchEntry = WatchEntry(key, position, duration, watchedAtMillis, isSeen, tracks, speed, title)

    public companion object {
        /** An entry with its times in milliseconds. For Java, which cannot make a [Duration]. */
        @JvmStatic
        public fun ofMillis(
            key: String,
            positionMillis: Long,
            durationMillis: Long,
            watchedAtMillis: Long,
            isSeen: Boolean,
            tracks: KeptTracks?,
            speed: Double,
            title: String?,
        ): WatchEntry = WatchEntry(key, positionMillis.milliseconds, durationMillis.milliseconds, watchedAtMillis, isSeen, tracks, speed, title)
    }
}
