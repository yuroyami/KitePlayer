@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One file on a server, open over one connection, for [RemoteFileMediaIo]. It answers one read at a
 * time. A read that is cancelled leaves the file usable: the next one first takes what the server
 * still owes the cancelled one, so a seek costs no new connection (#1472).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface RemoteFile : AutoCloseable {
    /** The file's size when it was opened. */
    public val fileSize: Long

    /** The largest read the server takes. */
    public val readChunk: Int

    /** Holds the bytes of the last [read], from [dataStart] on, until the next one. */
    public val data: ByteArray

    /** Where the bytes of the last [read] begin in [data]. */
    public val dataStart: Int

    /**
     * Asks the server for up to [length] bytes at [offset], at most [readChunk] of them. Answers how
     * many are in [data], or -1 when the file has none there.
     */
    public suspend fun read(offset: Long, length: Int): Int
}

/** What a failure of a [RemoteFile] says about trying again. */
@HiddenFromObjC
@KitePlayerInternalApi
public enum class RemoteFailure {
    /** The connection is gone or silent: open it again, for as long as the player waits for a source. */
    Lost,

    /** The server knows the open file no more, or its answer was changed on the way: open it again once. */
    Stale,

    /** The server answered, and it would answer the same again. */
    Final,
}

/**
 * A file on a network share, read at any position, for the readers of SMB (#704) and NFS (#1011). A
 * seek only moves the position: the next read asks the server for the bytes there.
 *
 * The first read after an open or a seek asks for 64 KiB. Each next one asks for twice as much, up to
 * what the server takes, while the answers come within a quarter of a second. A cut or a jump between
 * two places of the file therefore costs little on a slow link (#1472, #1342).
 *
 * A connection that is lost is opened again at the same position, with growing waits, until the reader
 * was without a byte for [reconnectFor] (#1244). Each try is reported as
 * [PlaybackWarning.SourceReconnecting].
 *
 * A read at the end asks the server each time, so a file that is still written goes on (#1482).
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class RemoteFileMediaIo(
    private var file: RemoteFile?,
    private val label: String,
    private val dispatcher: CoroutineDispatcher,
    private val reconnectFor: Duration,
    private val open: suspend () -> RemoteFile,
    private val classify: (Exception) -> RemoteFailure,
    private val reasonOf: (Exception) -> String,
) : MediaIo {
    private var position = 0L

    @Volatile
    private var closed = false

    @Volatile
    private var warningSink: (PlaybackWarning) -> Unit = {}

    // The last answer, which stands in the file's own buffer.
    private var block = ByteArray(0)
    private var blockFrom = 0
    private var blockStart = 0L
    private var blockLength = 0

    /** What the next read asks for. */
    private var ask = FIRST_READ

    /** The file's size when it was last opened, or where the last read past it ended. */
    private var lastSize = file?.fileSize ?: 0L

    /** The open file, for the tests of each protocol. */
    public val current: RemoteFile? get() = file

    override val size: Long get() = lastSize

    override val seekable: Boolean get() = true

    override val location: String? get() = null

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        warningSink = sink
    }

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        check(!closed) { "the reader is closed" }
        if (position < blockStart || position >= blockStart + blockLength) {
            withContext(dispatcher) { if (position < lastSize) fill() else fillPastTheEnd() }
        }
        if (blockLength <= 0) return -1
        val from = (position - blockStart).toInt()
        val count = minOf(length, blockLength - from)
        block.copyInto(into, offset, blockFrom + from, blockFrom + from + count)
        position += count
        return count
    }

    private suspend fun fill() {
        if (position != blockStart + blockLength || blockLength == 0) ask = FIRST_READ
        val quiet = TimeSource.Monotonic.markNow()
        var tries = 0
        var stale = false
        while (true) {
            try {
                take(file ?: reopen())
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val again = when (classify(failure)) {
                    RemoteFailure.Lost -> quiet.elapsedNow() < reconnectFor
                    RemoteFailure.Stale -> !stale
                    RemoteFailure.Final -> false
                }
                if (closed || !again) throw MediaIoException("$label: ${reasonOf(failure)}")
                file?.close()
                file = null
                ask = FIRST_READ
                if (classify(failure) == RemoteFailure.Stale) {
                    stale = true
                    continue
                }
                tries++
                warningSink(PlaybackWarning.SourceReconnecting(position, tries, reasonOf(failure)))
                delay(minOf(FIRST_WAIT * (1 shl minOf(tries - 1, 8)), LONGEST_WAIT))
            }
        }
    }

    /** One read at or past the end the file had. A failure there is no loss: the end stands. */
    private suspend fun fillPastTheEnd() {
        val active = file
        blockLength = 0
        if (active == null) return
        try {
            take(active)
            if (blockLength > 0) lastSize = maxOf(lastSize, blockStart + blockLength)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            active.close()
            file = null
        }
    }

    private suspend fun take(active: RemoteFile) {
        // The buffer the block stands in is the one the answer goes to.
        blockLength = 0
        val started = TimeSource.Monotonic.markNow()
        val count = active.read(position, minOf(ask, active.readChunk))
        block = active.data
        blockFrom = active.dataStart
        blockStart = position
        blockLength = maxOf(count, 0)
        val took = started.elapsedNow()
        if (took <= QUICK_ANSWER) ask = minOf(ask * 2, active.readChunk) else if (took > QUICK_ANSWER * 2) ask = maxOf(ask / 2, FIRST_READ)
    }

    private suspend fun reopen(): RemoteFile {
        val opened = open()
        file = opened
        lastSize = opened.fileSize
        return opened
    }

    override suspend fun seek(position: Long) {
        require(position >= 0) { "cannot seek to $position" }
        this.position = position
    }

    override fun close() {
        if (closed) return
        closed = true
        file?.close()
        file = null
    }

    public companion object {
        private const val FIRST_READ = 65_536
        private val QUICK_ANSWER = 250.milliseconds
        private val FIRST_WAIT = 500.milliseconds
        private val LONGEST_WAIT = 4.seconds
        private val LONGEST_SILENCE = 10.seconds

        /** How long a connect or an answer may stay silent, in a player whose stall limit is [stall]. */
        public fun silenceLimit(stall: Duration): Duration = minOf(LONGEST_SILENCE, stall)

        /**
         * How long a read keeps opening the connection again. It outlasts [stall] by one wait, so
         * the player's own stall limit ends the item first and says that it stalled, as with HTTP.
         */
        public fun reconnectLimit(stall: Duration): Duration = stall + silenceLimit(stall)
    }
}

/**
 * Runs [open] on [dispatcher] and answers what it made. When the caller is cancelled as [open]
 * returns, nobody gets the result, so it is closed here (#1476).
 */
@HiddenFromObjC
@KitePlayerInternalApi
public suspend fun <T : AutoCloseable> openOn(dispatcher: CoroutineDispatcher, open: suspend () -> T): T {
    var made: T? = null
    try {
        return withContext(dispatcher) { open().also { made = it } }
    } catch (failure: Throwable) {
        made?.close()
        throw failure
    }
}

/**
 * [openTcp] for a caller that can be cancelled. The cancel returns at once, also while the system
 * looks up the name of [host], which nothing can cut short. The connect that is left behind ends
 * within a quarter of a second of the lookup, and what it opened is closed (#1475).
 */
@HiddenFromObjC
@KitePlayerInternalApi
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
public suspend fun connectTcp(host: String, port: Int, timeout: Duration): Connection {
    val context = currentCoroutineContext()
    // A scope of its own: a child of the caller would keep the caller waiting for it.
    val wanted = AtomicBoolean(true)
    val opening = CoroutineScope(context.minusKey(Job)).async { openTcp(host, port, timeout, active = { wanted.load() }) }
    try {
        return opening.await()
    } catch (cancelled: CancellationException) {
        // The job is not cancelled, because a cancelled one would lose the connection it still makes.
        wanted.store(false)
        opening.invokeOnCompletion { failure -> if (failure == null) opening.getCompleted().close() }
        throw cancelled
    }
}
