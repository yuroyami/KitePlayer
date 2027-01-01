package io.github.yuroyami.kiteplayer.ffmpeg

import com.sun.management.UnixOperatingSystemMXBean
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.RandomAccessFile
import java.lang.invoke.MethodHandle
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Plays one item after another and checks that the player gives everything back (#1817).
 *
 * The short form belongs to the normal tests. `KITEPLAYER_LEVEL_MINUTES=480` plays for as long as it says
 * and writes a line each minute; `scripts/memory-level.sh` sets it. No item here has other qualities to change to.
 */
class MemoryStaysLevelTest {

    private val directory = File(System.getenv("KITEPLAYER_TESTMEDIA"))

    /** What the process holds at one moment, after a collection of the heap. */
    private class Held(val opens: Int, val heap: Long, val native: Long, val process: Long, val files: Long, val threads: Long) {
        override fun toString() = "opens $opens, heap ${heap / 1024} KiB, native ${native / 1024} KiB, " +
            "process ${process / 1024} KiB, files $files, threads $threads"
    }

    @Test
    fun hundredsOfItemsLeaveNothingBehind() = runBlocking {
        val minutes = System.getenv("KITEPLAYER_LEVEL_MINUTES")?.toDouble()
        val samples = if (minutes == null) {
            play(SHORT_SAMPLES) { it % OPENS_PER_SAMPLE == 0 }
        } else {
            val began = TimeSource.Monotonic.markNow()
            var next = 1.minutes
            val count = minutes.toInt().coerceAtLeast(6)
            play(count) { (began.elapsedNow() >= next).also { due -> if (due) next += 1.minutes } }
        }
        assertEquals(emptyList(), growth(samples), "the second half needs more than the first:\n${samples.joinToString("\n")}")
    }

    /** The test above makes few players, so what each one leaves shows here. */
    @Test
    fun manyPlayersLeaveNothingBehind() = runBlocking {
        val samples = play(SHORT_SAMPLES, opensPerPlayer = 1) { it % 8 == 0 }
        assertEquals(emptyList(), growth(samples), "the later players need more than the first:\n${samples.joinToString("\n")}")
    }

    /** The check sees a leak of each kind, so a green run means something. */
    @Test
    fun aLeakOfEachKindIsSeen() = runBlocking {
        val kept = ArrayList<Any>()
        val media = File(directory, "sync1080p30.mp4")
        try {
            val samples = play(9, leak = {
                kept += ByteArray(LEAK_BYTES)
                kept += ByteBuffer.allocateDirect(NATIVE_LEAK_BYTES)
                kept += RandomAccessFile(media, "r")
                kept += Thread { runCatching { Thread.sleep(Long.MAX_VALUE) } }.apply { isDaemon = true; start() }
            }) { it % 8 == 0 }
            // Windows counts neither the open files nor the memory of native code.
            val counted = setOfNotNull("heap", "threads", "native".takeIf { samples.last().native > 0 }, "files".takeIf { samples.last().files > 0 })
            assertEquals(counted, growth(samples).map { it.substringBefore(' ') }.toSet(), samples.joinToString("\n"))
        } finally {
            kept.forEach { if (it is RandomAccessFile) it.close() else if (it is Thread) it.interrupt() }
        }
    }

    /** What grew from the middle of [samples] to their end, by more than what one opened item may leave. */
    private fun growth(samples: List<Held>): List<String> {
        val settled = samples.drop(samples.size / 3)
        val first = settled.take(settled.size / 2)
        val last = settled.takeLast(settled.size / 2)
        // The least of each half, because a compiler thread of the JVM can hold many megabytes for a moment.
        fun List<Held>.least(of: (Held) -> Long) = minOf(of)
        val opens = last.first().opens - first.first().opens
        return listOf(
            Triple("heap", Held::heap, HEAP_SLACK + opens * BYTES_PER_OPEN),
            Triple("native", Held::native, NATIVE_SLACK + opens * BYTES_PER_OPEN),
            Triple("files", Held::files, COUNT_SLACK),
            Triple("threads", Held::threads, COUNT_SLACK),
        ).mapNotNull { (name, of, most) ->
            val grew = last.least(of) - first.least(of)
            if (grew > most) "$name grew by $grew in $opens opens, at most $most" else null
        }
    }

    private suspend fun play(samples: Int, opensPerPlayer: Int = OPENS_PER_PLAYER, leak: () -> Unit = {}, due: (opens: Int) -> Boolean): List<Held> {
        val media = MEDIA.map { File(directory, it) }.onEach { assertTrue(it.exists(), "$it is missing: run scripts/testmedia.sh") }
        val held = ArrayList<Held>()
        var opens = 0
        while (held.size < samples) {
            // An app that plays for weeks makes a new player now and then.
            val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
            try {
                repeat(opensPerPlayer) {
                    playOne(player, media, opens)
                    leak()
                    opens++
                    if (held.size < samples && due(opens)) held += measure(opens).also { println("memory: $it") }
                }
            } finally {
                player.closeAndAwait()
            }
        }
        return held
    }

    private suspend fun playOne(player: KitePlayer, media: List<File>, count: Int) = withTimeout(30.seconds) {
        val file = media[count % media.size]
        // The view of a player goes and comes, as when its screen is left.
        if (count % 4 == 0) player.attachRendererAndAwait(FlashRecorder())
        if (count % 5 == 0) {
            player.openQueue(listOf(MediaItem(file.absolutePath), MediaItem(media[(count + 1) % media.size].absolutePath)))
        } else {
            player.open(MediaItem(file.absolutePath))
        }
        player.play()
        player.playsFor(80.milliseconds)
        player.seek(600.milliseconds, if (count % 2 == 0) SeekMode.Precise else SeekMode.Keyframe)
        val tracks = player.state.value.tracks
        for ((kind, all) in listOf(TrackKind.Audio to tracks.audio, TrackKind.Subtitle to tracks.subtitles)) {
            if (all.size > 1) player.selectTrack(kind, all[count % all.size].id)
        }
        player.pause()
        if (file.extension == "mkv" || file.extension == "mp4") {
            // A busy machine can take longer than these calls wait, and that is no leak.
            val _ = runCatching { player.stepFrame(StepDirection.Forward) }
            val _ = runCatching { player.captureFrame().close() }
        }
        player.play()
        player.playsFor(40.milliseconds)
        if (count % 5 == 0) player.next()
        player.stop()
    }

    private suspend fun KitePlayer.playsFor(time: Duration) {
        val from = position()
        while (position() < from + time && state.value.status != PlaybackStatus.Ended) delay(5)
    }

    private fun measure(opens: Int): Held {
        // The second collection takes what the finalizers of the first one let go.
        repeat(3) {
            System.gc()
            Thread.sleep(50)
        }
        val runtime = Runtime.getRuntime()
        val system = ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean
        return Held(
            opens = opens,
            heap = runtime.totalMemory() - runtime.freeMemory(),
            native = leastNative(),
            process = processBytes(),
            files = system?.openFileDescriptorCount ?: 0,
            threads = ManagementFactory.getThreadMXBean().threadCount.toLong(),
        )
    }

    /** The compiler of the JVM takes its memory from the same allocator, and holds megabytes of it while it works. */
    private fun leastNative(): Long = (1..10).minOf { round ->
        if (round > 1) Thread.sleep(40)
        NativeHeap.bytes()
    }

    private fun processBytes(): Long = runCatching {
        ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString()).start()
            .inputStream.readBytes().decodeToString().trim().toLong() * 1024
    }.getOrDefault(0)

    /**
     * The bytes that native code holds from the allocator of the system, which is where FFmpeg takes its own.
     * The memory of the process says less, because an allocator keeps what was given back. The classes that call C
     * are newer than the Java 11 that the tests compile for, so they are found by name.
     */
    private object NativeHeap {
        private val mac = System.getProperty("os.name").startsWith("Mac")
        private val arena = Class.forName("java.lang.foreign.Arena")
        private val segment = Class.forName("java.lang.foreign.MemorySegment")

        /** `mstats()` on a Mac and `mallinfo2()` with glibc, which both answer a structure of longs. */
        private val call: MethodHandle? = runCatching {
            val linkerType = Class.forName("java.lang.foreign.Linker")
            val layout = Class.forName("java.lang.foreign.MemoryLayout")
            val descriptor = Class.forName("java.lang.foreign.FunctionDescriptor")
            val options = Class.forName("java.lang.foreign.Linker\$Option")
            fun arrayOf(type: Class<*>, count: Int, value: Any? = null) =
                java.lang.reflect.Array.newInstance(type, count).also { array -> repeat(count) { java.lang.reflect.Array.set(array, it, value) } }
            val linker = linkerType.getMethod("nativeLinker").invoke(null)
            val lookup = linkerType.getMethod("defaultLookup").invoke(linker)
            val found = Class.forName("java.lang.foreign.SymbolLookup").getMethod("find", String::class.java)
                .invoke(lookup, if (mac) "mstats" else "mallinfo2") as java.util.Optional<*>
            val long = Class.forName("java.lang.foreign.ValueLayout").getField("JAVA_LONG").get(null)
            val struct = layout.getMethod("structLayout", arrayOf(layout, 0).javaClass).invoke(null, arrayOf(layout, if (mac) 5 else 10, long))
            val answers = descriptor.getMethod("of", layout, arrayOf(layout, 0).javaClass).invoke(null, struct, arrayOf(layout, 0))
            linkerType.getMethod("downcallHandle", segment, descriptor, arrayOf(options, 0).javaClass)
                .invoke(linker, found.get(), answers, arrayOf(options, 0)) as MethodHandle
        }.onFailure { println("memory: no count of the native heap here: $it") }.getOrNull()

        fun bytes(): Long {
            val handle = call ?: return 0
            val scope = arena.getMethod("ofConfined").invoke(null)
            try {
                val answer = handle.invokeWithArguments(scope)
                val longs = (segment.getMethod("asByteBuffer").invoke(answer) as ByteBuffer).order(ByteOrder.nativeOrder()).asLongBuffer()
                // On a Mac the bytes in use, and with glibc those in the arenas and those mapped on their own.
                return if (mac) longs[2] else longs[7] + longs[4]
            } finally {
                (scope as AutoCloseable).close()
            }
        }
    }

    private companion object {
        val MEDIA = listOf("multitrack.mkv", "chapters.mkv", "audio-aac.m4a", "sync1080p30.mp4", "audio-cover.mp3", "asssubbed.mkv")
        const val SHORT_SAMPLES = 15
        const val OPENS_PER_SAMPLE = 16
        const val OPENS_PER_PLAYER = 32
        const val LEAK_BYTES = 256 * 1024

        /** More than [LEAK_BYTES], because the native heap moves by some megabytes on its own (#1919). */
        const val NATIVE_LEAK_BYTES = 1024 * 1024
        const val BYTES_PER_OPEN = 4 * 1024L
        const val HEAP_SLACK = 1024 * 1024L
        const val NATIVE_SLACK = 4 * 1024 * 1024L
        const val COUNT_SLACK = 6L
    }
}
