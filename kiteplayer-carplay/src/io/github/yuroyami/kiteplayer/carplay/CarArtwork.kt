package io.github.yuroyami.kiteplayer.carplay

import platform.Foundation.NSURL
import platform.UIKit.UIImage

/** The picture of [uri] for a car row, or null when there is none or it does not load. */
internal fun carImage(uri: String?): UIImage? = when (val source = carArtworkSource(uri)) {
    null -> null
    is CarArtworkSource.File -> UIImage.imageWithContentsOfFile(source.path)
    is CarArtworkSource.FileAddress -> NSURL.URLWithString(source.address)?.path?.let { UIImage.imageWithContentsOfFile(it) }
    is CarArtworkSource.Named -> UIImage.imageNamed(source.name) ?: UIImage.systemImageNamed(source.name)
}
