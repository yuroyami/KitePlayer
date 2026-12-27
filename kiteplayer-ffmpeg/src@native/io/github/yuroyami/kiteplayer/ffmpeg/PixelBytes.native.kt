// size_t has 32 bits on some platforms of this folder, and the size below is converted to it.
@file:OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.memcpy

/** Every native platform of this module stores the lowest byte of a number first. */
internal actual fun writePixels(pixels: IntArray, count: Int, out: ByteArray, at: Int) {
    if (count == 0) return
    require(count <= pixels.size && at >= 0 && at + count * 4 <= out.size) { "no room for $count pixels at $at" }
    pixels.usePinned { from -> out.usePinned { to -> memcpy(to.addressOf(at), from.addressOf(0), (count * 4).convert()) } }
}
