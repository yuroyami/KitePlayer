package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.PlaybackError
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** One thing for a [KiteDownloadManager] to download (#1526). */
public class DownloadRequest @Throws(IllegalArgumentException::class) constructor(
    /** What the app calls this download, such as the id of an episode. One manager holds an id once. */
    public val id: String,
    /** The address of the item, which the player is given too. One manager holds an address once. */
    public val uri: String,
    /** Which quality and which languages to take. */
    public val selection: DownloadSelection = DownloadSelection(),
    /** Text of the app's own that is kept with the download, such as a title. */
    public val data: String = "",
) {
    init {
        require(id.isNotEmpty()) { "a download needs an id" }
        require(uri.isNotEmpty()) { "a download needs an address" }
    }

    override fun equals(other: Any?): Boolean = this === other || other is DownloadRequest &&
        id == other.id && uri == other.uri && selection == other.selection && data == other.data

    override fun hashCode(): Int = ((id.hashCode() * 31 + uri.hashCode()) * 31 + selection.hashCode()) * 31 + data.hashCode()

    override fun toString(): String = "DownloadRequest(id=$id, uri=${shownUri(uri)}, selection=$selection, data=$data)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        id: String = this.id,
        uri: String = this.uri,
        selection: DownloadSelection = this.selection,
        data: String = this.data,
    ): DownloadRequest = DownloadRequest(id, uri, selection, data)
}

/** When a [KiteDownloadManager] may download, and how (#1526). */
public class DownloadRules @Throws(IllegalArgumentException::class) constructor(
    /** How many downloads run at the same time. */
    public val maxAtOnce: Int = 2,
    /**
     * True to download only on a network that is not paid for by the byte, such as most Wi-Fi. A platform that
     * cannot tell does not hold a download back: see [DownloadConditions].
     */
    public val unmeteredOnly: Boolean = false,
    /** True to download only while the device charges. A platform that cannot tell does not hold a download back. */
    public val chargingOnly: Boolean = false,
    /** The free space that downloads leave on the storage, in bytes. */
    public val keepFreeBytes: Long = 200L * 1024 * 1024,
    /**
     * How often a download that failed for a reason that may pass is tried again before it is
     * [DownloadStatus.Failed]. Any progress starts the count again.
     */
    public val maxRetries: Int = 10,
    /** How long after [KiteDownloadManager.setWatched] a download is removed by itself, or null to keep it. */
    public val removeWatchedAfter: Duration? = null,
) {
    init {
        require(maxAtOnce > 0) { "maxAtOnce must be positive, was $maxAtOnce" }
        require(keepFreeBytes >= 0) { "keepFreeBytes must not be negative, was $keepFreeBytes" }
        require(maxRetries >= 0) { "maxRetries must not be negative, was $maxRetries" }
        require(removeWatchedAfter == null || removeWatchedAfter >= Duration.ZERO) { "removeWatchedAfter must not be negative" }
    }

    public companion object {
        /** Rules with [removeWatchedAfterMillis] in milliseconds, or -1 to keep what was watched. For Java, which has no [Duration]. */
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(
            maxAtOnce: Int,
            unmeteredOnly: Boolean,
            chargingOnly: Boolean,
            keepFreeBytes: Long,
            maxRetries: Int,
            removeWatchedAfterMillis: Long,
        ): DownloadRules = DownloadRules(
            maxAtOnce, unmeteredOnly, chargingOnly, keepFreeBytes, maxRetries,
            removeWatchedAfterMillis.takeIf { it >= 0 }?.milliseconds,
        )
    }

    override fun equals(other: Any?): Boolean = this === other || other is DownloadRules &&
        maxAtOnce == other.maxAtOnce && unmeteredOnly == other.unmeteredOnly && chargingOnly == other.chargingOnly &&
        keepFreeBytes == other.keepFreeBytes && maxRetries == other.maxRetries && removeWatchedAfter == other.removeWatchedAfter

    override fun hashCode(): Int {
        var result = maxAtOnce
        result = 31 * result + unmeteredOnly.hashCode()
        result = 31 * result + chargingOnly.hashCode()
        result = 31 * result + keepFreeBytes.hashCode()
        result = 31 * result + maxRetries
        result = 31 * result + removeWatchedAfter.hashCode()
        return result
    }

    override fun toString(): String = "DownloadRules(maxAtOnce=$maxAtOnce, unmeteredOnly=$unmeteredOnly, " +
        "chargingOnly=$chargingOnly, keepFreeBytes=$keepFreeBytes, maxRetries=$maxRetries, removeWatchedAfter=$removeWatchedAfter)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        maxAtOnce: Int = this.maxAtOnce,
        unmeteredOnly: Boolean = this.unmeteredOnly,
        chargingOnly: Boolean = this.chargingOnly,
        keepFreeBytes: Long = this.keepFreeBytes,
        maxRetries: Int = this.maxRetries,
        removeWatchedAfter: Duration? = this.removeWatchedAfter,
    ): DownloadRules = DownloadRules(maxAtOnce, unmeteredOnly, chargingOnly, keepFreeBytes, maxRetries, removeWatchedAfter)
}

/**
 * What the device says of itself for the [DownloadRules] (#1526). Each is null when it is not known, and what is
 * not known holds no download back.
 *
 * The library knows [online] and [unmetered] on Android and on Apple platforms, and [online] on the desktop. It knows
 * [charging] on Android, and [freeBytes] on each of them.
 */
public class DownloadConditions(
    /** Whether there is a network. */
    public val online: Boolean? = null,
    /** Whether the network is not paid for by the byte. */
    public val unmetered: Boolean? = null,
    /** Whether the device charges, or runs on mains power. */
    public val charging: Boolean? = null,
    /** The free space where the store keeps its files, in bytes. */
    public val freeBytes: Long? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || other is DownloadConditions &&
        online == other.online && unmetered == other.unmetered && charging == other.charging && freeBytes == other.freeBytes

    override fun hashCode(): Int = ((online.hashCode() * 31 + unmetered.hashCode()) * 31 + charging.hashCode()) * 31 + freeBytes.hashCode()

    override fun toString(): String = "DownloadConditions(online=$online, unmetered=$unmetered, charging=$charging, freeBytes=$freeBytes)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        online: Boolean? = this.online,
        unmetered: Boolean? = this.unmetered,
        charging: Boolean? = this.charging,
        freeBytes: Long? = this.freeBytes,
    ): DownloadConditions = DownloadConditions(online, unmetered, charging, freeBytes)
}

/** Answers what the device is like now. An app gives one to a [KiteDownloadManager] when it knows more than the library. */
public fun interface DownloadDevice {
    /**
     * The conditions now. A manager asks every five seconds while it has something to download, off the main thread.
     * It asks the library for each one that is null here.
     */
    public fun conditions(): DownloadConditions
}

/** Why a [KiteDownloadManager] does not start a download, or stopped it for now. */
public enum class DownloadHold {
    /** There is no network. */
    NoNetwork,

    /** The network is paid for by the byte, and [DownloadRules.unmeteredOnly] is on. */
    MeteredNetwork,

    /** The device does not charge, and [DownloadRules.chargingOnly] is on. */
    NotCharging,

    /** What is left to download does not fit while [DownloadRules.keepFreeBytes] stay free. */
    LowSpace,
}

/** Where a download of a [KiteDownloadManager] stands. */
public sealed interface DownloadStatus {
    /** It waits for its turn, or for [KiteDownloadManager.run]. */
    public object Queued : DownloadStatus {
        override fun toString(): String = "Queued"
    }

    /** It is being downloaded. */
    public object Running : DownloadStatus {
        override fun toString(): String = "Running"
    }

    /** [KiteDownloadManager.pause] stopped it, until [KiteDownloadManager.resume]. */
    public object Paused : DownloadStatus {
        override fun toString(): String = "Paused"
    }

    /** All of it is stored, and it plays offline. */
    public object Finished : DownloadStatus {
        override fun toString(): String = "Finished"
    }

    /** A rule holds it back, and it goes on by itself when that is over. */
    public class Waiting(
        /** What it waits for. */
        public val hold: DownloadHold,
    ) : DownloadStatus {
        override fun equals(other: Any?): Boolean = other is Waiting && hold == other.hold
        override fun hashCode(): Int = hold.hashCode()
        override fun toString(): String = "Waiting($hold)"
    }

    /** It failed with [error], which may pass, and is tried again by itself. */
    public class Retrying(
        /** What the last try ended with. */
        public val error: PlaybackError,
        /** How many tries failed since the last progress. */
        public val attempt: Int,
    ) : DownloadStatus {
        override fun equals(other: Any?): Boolean = other is Retrying && error == other.error && attempt == other.attempt
        override fun hashCode(): Int = error.hashCode() * 31 + attempt
        override fun toString(): String = "Retrying(error=$error, attempt=$attempt)"
    }

    /** It failed with [error], and only [KiteDownloadManager.resume], [KiteDownloadManager.add] or a new manager tries it again. */
    public class Failed(
        /** What it ended with. */
        public val error: PlaybackError,
    ) : DownloadStatus {
        override fun equals(other: Any?): Boolean = other is Failed && error == other.error
        override fun hashCode(): Int = error.hashCode()
        override fun toString(): String = "Failed($error)"
    }
}

/** One download of a [KiteDownloadManager], as it stood when the list was written. */
public class DownloadEntry internal constructor(
    /** What was asked for. */
    public val request: DownloadRequest,
    /** Where it stands. */
    public val status: DownloadStatus,
    /** How far it came, or null before its playlist or its size was read. */
    public val progress: DownloadProgress?,
    /** The speed of the last ten seconds, or null while it does not run or that is not known yet. */
    public val bytesPerSecond: Long?,
    /** About how long the rest takes at that speed, or null when that is not known. */
    public val timeLeft: Duration?,
    /** Whether [KiteDownloadManager.setWatched] marked it. */
    public val watched: Boolean,
) {
    /** [timeLeft] in milliseconds, or -1 when it is not known. For Java, which cannot read a [Duration]. */
    public val timeLeftMillis: Long get() = timeLeft?.inWholeMilliseconds ?: -1

    override fun equals(other: Any?): Boolean = this === other || other is DownloadEntry &&
        request == other.request && status == other.status && progress == other.progress &&
        bytesPerSecond == other.bytesPerSecond && timeLeft == other.timeLeft && watched == other.watched

    override fun hashCode(): Int {
        var result = request.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + progress.hashCode()
        result = 31 * result + bytesPerSecond.hashCode()
        result = 31 * result + timeLeft.hashCode()
        result = 31 * result + watched.hashCode()
        return result
    }

    override fun toString(): String = "DownloadEntry(request=$request, status=$status, progress=$progress, " +
        "bytesPerSecond=$bytesPerSecond, timeLeft=$timeLeft, watched=$watched)"
}

/** What a manager writes down of one download. */
internal class KeptDownload(
    val request: DownloadRequest,
    val paused: Boolean = false,
    val finished: Boolean = false,
    /** When the app said that it was watched, in milliseconds since 1970, or null. */
    val watchedAt: Long? = null,
    /** Its files are being removed. A process that dies then goes on with that in the next one. */
    val removing: Boolean = false,
) {
    fun with(
        request: DownloadRequest = this.request,
        paused: Boolean = this.paused,
        finished: Boolean = this.finished,
        watchedAt: Long? = this.watchedAt,
        removing: Boolean = this.removing,
    ) = KeptDownload(request, paused, finished, watchedAt, removing)

    companion object {
        private const val HEADER = "kite-download-queue 1"

        fun encode(all: List<KeptDownload>): ByteArray = (listOf(HEADER) + all.map { it.line() }).joinToString("\n").encodeToByteArray()

        /** What [record] holds. A line that does not read, as from a later version, is left out. */
        fun decode(record: ByteArray): List<KeptDownload> {
            val lines = record.decodeToString().split('\n')
            if (lines.firstOrNull() != HEADER) return emptyList()
            return lines.drop(1).mapNotNull { line -> runCatching { read(line) }.getOrNull() }
        }

        private fun KeptDownload.line(): String = buildList {
            fun put(key: String, value: Any?) {
                if (value != null) add("$key=" + escape(value.toString()))
            }
            put("id", request.id)
            put("uri", request.uri)
            put("height", request.selection.maxVideoHeight)
            put("bitrate", request.selection.maxBitrate)
            for (language in request.selection.audioLanguages) put("audio", language)
            for (language in request.selection.subtitleLanguages) put("subtitle", language)
            if (request.selection.picture != DownloadPicture.Wanted) put("picture", request.selection.picture.name)
            if (request.data.isNotEmpty()) put("data", request.data)
            if (paused) put("paused", 1)
            if (finished) put("finished", 1)
            put("watched", watchedAt)
            if (removing) put("removing", 1)
        }.joinToString("\t")

        private fun read(line: String): KeptDownload {
            val fields = line.split('\t').map { it.substringBefore('=') to unescape(it.substringAfter('=', "")) }
            fun one(key: String) = fields.firstOrNull { it.first == key }?.second
            fun all(key: String) = fields.filter { it.first == key }.map { it.second }
            val selection = DownloadSelection(one("height")?.toInt(), one("bitrate")?.toLong(), all("audio"), all("subtitle"), picture = one("picture")?.let(DownloadPicture::valueOf) ?: DownloadPicture.Wanted)
            return KeptDownload(
                DownloadRequest(one("id").orEmpty(), one("uri").orEmpty(), selection, one("data").orEmpty()),
                paused = one("paused") != null,
                finished = one("finished") != null,
                watchedAt = one("watched")?.toLong(),
                removing = one("removing") != null,
            )
        }

        private fun escape(text: String) = text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private fun unescape(text: String): String = buildString {
            var at = 0
            while (at < text.length) {
                val char = text[at++]
                if (char != '\\' || at == text.length) {
                    append(char)
                } else {
                    append(when (val next = text[at++]) { 't' -> '\t'; 'n' -> '\n'; else -> next })
                }
            }
        }
    }
}

/** True when [other] is this request again. The codec question of its selection is code, which nothing can compare. */
internal fun DownloadRequest.asksFor(other: DownloadRequest): Boolean =
    selection.key() == other.selection.key() && copy(selection = other.selection) == other

/** The speed of a download over the last ten seconds, or longer when parts come further apart, and how long the rest takes. */
internal class DownloadSpeed {
    /** When bytes came, and how many were there then. */
    private val seen = ArrayDeque<Pair<Duration, Long>>()
    private var now = Duration.ZERO

    /** Notes that [bytes] are stored at [at], a time on any steady clock. */
    fun note(at: Duration, bytes: Long) {
        if (seen.lastOrNull()?.second != bytes) seen.addLast(at to bytes)
        tick(at)
    }

    /** Notes that nothing more came by [at], so the speed of a download that stands still falls. */
    fun tick(at: Duration) {
        now = at
        while (seen.size > 2 && at - seen[1].first > WINDOW) seen.removeFirst()
    }

    val bytesPerSecond: Long?
        get() {
            val (from, before) = seen.firstOrNull() ?: return null
            val (to, after) = seen.last()
            if (to - from < 1_000.milliseconds || after <= before) return null
            // Nothing for twice as long as the parts are apart is a standstill.
            if (now - to > maxOf(WINDOW, (to - from) * 2 / (seen.size - 1))) return null
            return (after - before) * 1_000 / (now - from).inWholeMilliseconds
        }

    /** How long the rest of [progress] takes. A stream states more than it needs, so its size comes from what is there. */
    fun timeLeft(progress: DownloadProgress): Duration? {
        val speed = bytesPerSecond ?: return null
        val whole = progress.measuredBytes() ?: progress.bytesExpected ?: return null
        return ((whole - progress.bytesDone).coerceAtLeast(0) * 1_000.0 / speed).toLong().milliseconds
    }

    private companion object {
        val WINDOW = 10_000.milliseconds
    }
}

/** How many bytes a stream takes, by the part of it that is there, or null before ten of its files are. */
internal fun DownloadProgress.measuredBytes(): Long? =
    if (resourcesDone < 10) null else (bytesDone.toDouble() * resourcesTotal / resourcesDone).toLong()

/** The conditions that this platform tells, with no free space, which the store tells. */
internal expect fun platformDownloadConditions(): DownloadConditions

/** A store that knows how much space is left where it keeps its files. */
internal interface FreeSpace {
    fun freeBytes(): Long?
}
