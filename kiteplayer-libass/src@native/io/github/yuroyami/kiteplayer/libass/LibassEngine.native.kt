@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import libass.ass_library_version
import libass.kite_ass
import libass.kite_ass_add_event
import libass.kite_ass_add_font
import libass.kite_ass_clear_events
import libass.kite_ass_close
import libass.kite_ass_open
import libass.kite_ass_open_document
import libass.kite_ass_open_track
import libass.kite_ass_render
import libass.kite_ass_set_frame
import libass.kite_ass_set_style_override
import libass.kite_ass_set_video_color
import platform.posix.memcpy

/** The cinterop half: the shared C driver reached directly, with the chain linked into the binary. */
internal actual class LibassEngine private constructor(
    private val self: CPointer<kite_ass>,
) : AutoCloseable {

    /** The last picture, whose bitmaps the next one can use again (#1378). */
    private var previous: List<OverlayImage> = emptyList()

    actual fun openTrack(header: ByteArray): Boolean {
        if (header.isEmpty()) return kite_ass_open_track(self, null, 0) != 0
        return header.usePinned { pinned -> kite_ass_open_track(self, pinned.addressOf(0), header.size) != 0 }
    }

    actual fun openDocument(script: ByteArray): Boolean {
        if (script.isEmpty()) return false
        return script.usePinned { pinned ->
            kite_ass_open_document(self, pinned.addressOf(0), script.size.convert()) != 0
        }
    }

    actual fun addEvent(payload: ByteArray, startMillis: Long, durationMillis: Long) {
        if (payload.isEmpty()) return
        payload.usePinned { pinned ->
            kite_ass_add_event(self, pinned.addressOf(0), payload.size, startMillis, durationMillis)
        }
    }

    actual fun clearEvents() = kite_ass_clear_events(self)

    actual fun addFont(name: String, data: ByteArray) {
        if (data.isEmpty()) return
        memScoped {
            data.usePinned { pinned -> kite_ass_add_font(self, name.cstr.ptr, pinned.addressOf(0), data.size) }
        }
    }

    actual fun setFrame(frame: TypesetFrame) {
        kite_ass_set_frame(
            self,
            frame.width, frame.height, frame.storageWidth, frame.storageHeight,
            frame.marginTop, frame.marginBottom, frame.marginLeft, frame.marginRight,
            frame.fontScale.toDouble(), frame.linePosition.toDouble(),
        )
        kite_ass_set_video_color(self, frame.videoMatrixCode, if (frame.videoFullRange) 1 else 0)
    }

    actual fun setStyleOverride(style: SubtitleStyleOverride?) = kite_ass_set_style_override(
        self, style.overrideFields, style?.fontFamily, style?.fontSizePx?.toDouble() ?: 0.0,
        (style?.primaryColor ?: 0).toUInt(), (style?.outlineColor ?: 0).toUInt(),
        (style?.shadowColor ?: 0).toUInt(), (style?.backgroundColor ?: 0).toUInt(),
        style?.outlineWidthPx?.toDouble() ?: 0.0, style?.shadowOffsetPx?.toDouble() ?: 0.0,
        style?.backgroundPaddingPx?.toDouble() ?: 0.0, if (style?.bold == true) 1 else 0, if (style?.italic == true) 1 else 0,
    )

    actual fun renderImages(timeMillis: Long): List<OverlayImage>? = imagesOf(render(timeMillis), previous)?.also { previous = it }

    /** The packed picture when it changed, null when unchanged, empty when it could not be built. */
    private fun render(timeMillis: Long): ByteArray? = memScoped {
        val out = alloc<CPointerVar<UByteVar>>()
        val size = alloc<IntVar>()
        when (kite_ass_render(self, timeMillis, out.ptr, size.ptr)) {
            0 -> null
            1 -> out.value?.let { copyOut(it, size.value) } ?: ByteArray(0)
            else -> ByteArray(0)
        }
    }

    actual override fun close() = kite_ass_close(self)

    actual companion object {
        actual fun open(): LibassEngine? = kite_ass_open()?.let(::LibassEngine)

        actual fun loadFailure(): Throwable? = null

        actual fun libraryVersion(): Int = ass_library_version()
    }
}

/**
 * [size] bytes at [source] in a new array, in one C copy. cinterop's `readBytes` stores one byte
 * per loop turn and measured about 1,300 times slower on a pack of this size class.
 */
internal fun copyOut(source: CPointer<*>, size: Int): ByteArray {
    val bytes = ByteArray(size)
    if (size > 0) bytes.usePinned { memcpy(it.addressOf(0), source, size.convert()) }
    return bytes
}
