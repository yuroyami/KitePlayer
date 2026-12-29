package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIImage

/** The picture in [bytes], or null for one that UIKit cannot read. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun pictureOf(bytes: ByteArray): UIImage? {
    if (bytes.isEmpty()) return null
    val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.convert()) }
    return UIImage.imageWithData(data)
}
