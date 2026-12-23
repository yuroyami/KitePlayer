package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride

/** The JNI half: identical pixels to the cinterop one, reached through the packaged shared library. */
internal actual class LibassEngine private constructor(
    private var handle: Long,
) : AutoCloseable {

    private fun live(): Long {
        check(handle != 0L) { "the libass engine is closed" }
        return handle
    }

    /** The last picture, whose bitmaps the next one can use again (#1378). */
    private var previous: List<OverlayImage> = emptyList()

    actual fun openTrack(header: ByteArray): Boolean = LibassNative.openTrack(live(), header)

    actual fun openDocument(script: ByteArray): Boolean = LibassNative.openDocument(live(), script)

    actual fun addEvent(payload: ByteArray, startMillis: Long, durationMillis: Long) =
        LibassNative.addEvent(live(), payload, startMillis, durationMillis)

    actual fun clearEvents() = LibassNative.clearEvents(live())

    actual fun addFont(name: String, data: ByteArray) = LibassNative.addFont(live(), name, data)

    actual fun setFrame(frame: TypesetFrame) {
        val handle = live()
        LibassNative.setFrame(
            handle,
            frame.width, frame.height, frame.storageWidth, frame.storageHeight,
            frame.marginTop, frame.marginBottom, frame.marginLeft, frame.marginRight,
            frame.fontScale.toDouble(), frame.linePosition.toDouble(),
        )
        LibassNative.setVideoColor(handle, frame.videoMatrixCode, frame.videoFullRange)
    }

    actual fun setStyleOverride(style: SubtitleStyleOverride?) = LibassNative.setStyleOverride(
        live(), style.overrideFields, style?.fontFamily?.let { it.encodeToByteArray() + 0 }, style?.fontSizePx?.toDouble() ?: 0.0,
        style?.primaryColor ?: 0, style?.outlineColor ?: 0, style?.shadowColor ?: 0, style?.backgroundColor ?: 0,
        style?.outlineWidthPx?.toDouble() ?: 0.0, style?.shadowOffsetPx?.toDouble() ?: 0.0,
        style?.backgroundPaddingPx?.toDouble() ?: 0.0, style?.bold == true, style?.italic == true,
    )

    actual fun renderImages(timeMillis: Long): List<OverlayImage>? =
        imagesOf(LibassNative.render(live(), timeMillis), previous)?.also { previous = it }

    actual override fun close() {
        val open = handle
        if (open == 0L) return
        handle = 0L
        LibassNative.close(open)
    }

    actual companion object {
        actual fun open(): LibassEngine? {
            if (!LibassNative.isLoaded) return null
            val handle = LibassNative.open()
            return if (handle == 0L) null else LibassEngine(handle)
        }

        actual fun loadFailure(): Throwable? = LibassNative.loadFailure

        actual fun libraryVersion(): Int = if (LibassNative.isLoaded) LibassNative.libraryVersion() else 0
    }
}
