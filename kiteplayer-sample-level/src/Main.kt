package io.github.yuroyami.kiteplayer.sample.level

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.audioviz.SongScanPolicy
import io.github.yuroyami.kiteplayer.audioviz.audioAnalysis
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Plays a file and prints a level meter of it ten times a second, with a mark at each kick. */
fun main(args: Array<String>) {
    val path = args.firstOrNull()
    if (path == null) {
        System.err.println("usage: ./kotlin run -m kiteplayer-sample-level -- <media file> [seconds]")
        exitProcess(2)
    }
    runBlocking { printLevels(path, seconds = args.getOrNull(1)?.toIntOrNull() ?: 10) }
    // The desktop audio system keeps a thread of its own alive.
    exitProcess(0)
}

private suspend fun printLevels(path: String, seconds: Int) {
    val player = KitePlayer()
    // A level meter reads no key and no sections, so the song is not scanned ahead of time.
    val analysis = player.audioAnalysis(songScan = SongScanPolicy.Off)
    try {
        player.open(MediaItem(path))
        player.play()
        repeat(seconds * TIMES_A_SECOND) {
            delay((1_000 / TIMES_A_SECOND).milliseconds)
            val now = analysis.latest()
            println(if (now == null) "no sound yet" else meter(now.level, kick = now.kick > 0f))
        }
    } finally {
        analysis.close()
        player.closeAndAwait()
    }
}

/** [level], from 0 to 1, as a bar of [WIDTH] characters. */
internal fun meter(level: Float, kick: Boolean): String {
    val filled = (level * WIDTH).roundToInt().coerceIn(0, WIDTH)
    return "#".repeat(filled).padEnd(WIDTH, '.') + " %3d%%".format((level * 100).roundToInt()) + if (kick) "  kick" else ""
}

private const val TIMES_A_SECOND = 10
private const val WIDTH = 40
