package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteffmpeg.MediaByteSource
import kotlinx.coroutines.Job

/**
 * Adapts the engine's suspending [MediaIo] onto KiteFFmpeg's blocking [MediaByteSource].
 *
 * Every target that HAS a blocking primitive bridges with `runBlocking`, which is real and
 * deliberate: FFmpeg's demuxer pulls bytes synchronously on the demux worker, the one thread
 * [MediaIo]'s contract already confines it to, so parking that worker parks nothing else.
 *
 * The web has no such primitive, which is why this is expect/actual rather than one shared file
 * Blocking is forbidden on the browser's main thread, so the wasmJs actual stages
 * the bytes instead and says so when it cannot.
 *
 * The members are declared here as well as in each actual. An `expect class` that names a
 * supertype must still carry that supertype's abstract members, and leaving them out compiles
 * for every real target while failing only `compileCommonMainKotlinMetadata`, which is the klib
 * a publication is built from. That is why this was red from the day the expect/actual split
 * landed until the first publish after it.
 */
internal expect class BlockingMediaIo(io: MediaIo, lifetime: Job) : MediaByteSource {
    override val size: Long?
    override val seekable: Boolean
    override fun read(into: ByteArray, offset: Int, length: Int): Int
    override fun seek(position: Long)
    override fun close()

    /**
     * The address the reader's bytes came from, which FFmpeg's HLS reader resolves a playlist's
     * addresses against. It differs from the address asked for after a redirect.
     */
    override val location: String?

    /** The tags the reader's last read brought, a radio station's song (#423), which FFmpeg merges into its tags. */
    override fun takeTags(): Map<String, String>?

    /**
     * Ends the read or seek in flight and makes every later one fail at once, by cancelling the
     * lifetime. Every bridge of one source shares that lifetime: the playlist's and those of the
     * segments it names. FFmpeg's own interrupt flag cannot do this, because FFmpeg reads that flag
     * before it calls the bridge and never while the bridge waits. One way, because the source
     * this bridge feeds is being given up. Safe from any thread.
     */
    fun interrupt()
}

/**
 * Runs [block] to its end on this thread, as a child of [lifetime], or throws on a target that
 * cannot block. The HLS opener calls it, because FFmpeg asks for each address synchronously.
 */
internal expect fun <T> blockingIn(lifetime: Job, block: suspend () -> T): T

/**
 * Whether the HLS opener may hand FFmpeg a nested opener. True on every target; on the web a related
 * address must open without suspending, which [blockingIn] refuses otherwise.
 */
internal expect val nestedOpensSupported: Boolean

/**
 * Whether the HLS opener may ask for addresses before FFmpeg does (#1850). False on the web, where
 * the one thread that reads would also have to run the early requests.
 */
internal expect val opensAheadSupported: Boolean
