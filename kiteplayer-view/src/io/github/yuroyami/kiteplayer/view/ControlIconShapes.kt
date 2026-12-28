package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.vector.KitePath
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** How an [IconLayer] is painted. */
internal enum class IconKind {
    /** Filled by the nonzero rule. */
    Filled,

    /** Filled by the even-odd rule, so an inner outline cuts a hole. */
    FilledEvenOdd,

    /** Stroked [ControlIconShapes.STROKE] units wide, with round caps and joins. */
    Stroked,
}

/** One outline of an icon on the grid of 24 units, with the origin at the top left. */
internal class IconLayer(val kind: IconKind, val path: KitePath)

/**
 * The icons of the default controls of the native views, as `KitePath` outlines that
 * [ControlIconRaster] draws on every toolkit. They are the shapes of `ControlIcons` in
 * `kiteplayer-compose-ui`, so the controls look the same everywhere and no module needs an icon library.
 */
internal object ControlIconShapes {
    val Play = icon { filled { polygon(8.0, 5.0, 19.0, 12.0, 8.0, 19.0) } }

    val Pause = icon {
        filled {
            rect(6.0, 5.0, 4.0, 14.0)
            rect(14.0, 5.0, 4.0, 14.0)
        }
    }

    val Previous = icon {
        filled {
            rect(6.0, 6.0, 2.0, 12.0)
            polygon(18.0, 6.0, 9.5, 12.0, 18.0, 18.0)
        }
    }

    val Next = icon {
        filled {
            polygon(6.0, 6.0, 14.5, 12.0, 6.0, 18.0)
            rect(16.0, 6.0, 2.0, 12.0)
        }
    }

    /** Two triangles that point back, for a step through the film. */
    val StepBack = icon {
        filled {
            polygon(12.0, 6.0, 4.0, 12.0, 12.0, 18.0)
            polygon(20.0, 6.0, 12.0, 12.0, 20.0, 18.0)
        }
    }

    val StepForward = icon {
        filled {
            polygon(4.0, 6.0, 12.0, 12.0, 4.0, 18.0)
            polygon(12.0, 6.0, 20.0, 12.0, 12.0, 18.0)
        }
    }

    val Volume = icon {
        filled { speaker() }
        stroked {
            // The two waves: circles through (15, 9)..(15, 15) and (17, 5.5)..(17, 18.5).
            arc(13.197, 12.0, 3.5, -59.0, 118.0)
            arc(14.402, 12.0, 7.0, -68.2, 136.4)
        }
    }

    val Muted = icon {
        filled { speaker() }
        stroked {
            line(15.5, 9.0, 21.5, 15.0)
            line(21.5, 9.0, 15.5, 15.0)
        }
    }

    /** A note of music, for the audio tracks. */
    val Audio = icon {
        filled {
            rect(13.0, 4.0, 2.0, 12.0)
            polygon(15.0, 4.0, 20.0, 6.0, 20.0, 9.0, 15.0, 7.0)
            circle(11.0, 16.0, 3.5)
        }
    }

    /** A screen with two lines of text. */
    val Subtitles = icon {
        filledEvenOdd {
            rect(2.0, 5.0, 20.0, 14.0)
            rect(4.0, 7.0, 16.0, 10.0)
        }
        filled {
            rect(6.0, 13.0, 5.0, 2.0)
            rect(12.0, 13.0, 6.0, 2.0)
            rect(6.0, 9.5, 8.0, 2.0)
        }
    }

    /** Three sliders, for the qualities. */
    val Quality = icon {
        stroked {
            line(4.0, 7.0, 20.0, 7.0)
            line(4.0, 12.0, 20.0, 12.0)
            line(4.0, 17.0, 20.0, 17.0)
        }
        filled {
            rect(14.0, 4.5, 3.0, 5.0)
            rect(7.0, 9.5, 3.0, 5.0)
            rect(11.0, 14.5, 3.0, 5.0)
        }
    }

    /** A dial with its needle, for the speeds. */
    val Speed = icon {
        stroked {
            arc(12.0, 17.0, 8.0, 180.0, 180.0)
            line(12.0, 15.0, 16.0, 9.0)
        }
        filled { circle(12.0, 15.0, 2.0) }
    }

    val FullScreen = icon {
        stroked {
            corner(4.0, 9.0, 4.0, 4.0, 9.0, 4.0)
            corner(15.0, 4.0, 20.0, 4.0, 20.0, 9.0)
            corner(20.0, 15.0, 20.0, 20.0, 15.0, 20.0)
            corner(9.0, 20.0, 4.0, 20.0, 4.0, 15.0)
        }
    }

    val ExitFullScreen = icon {
        stroked {
            corner(9.0, 4.0, 9.0, 9.0, 4.0, 9.0)
            corner(20.0, 9.0, 15.0, 9.0, 15.0, 4.0)
            corner(15.0, 20.0, 15.0, 15.0, 20.0, 15.0)
            corner(4.0, 15.0, 9.0, 15.0, 9.0, 20.0)
        }
    }

    /** Three dots, for the menu of the buttons with no place. */
    val More = icon {
        filled {
            circle(5.0, 12.0, 2.0)
            circle(12.0, 12.0, 2.0)
            circle(19.0, 12.0, 2.0)
        }
    }

    val PictureInPicture = icon {
        filledEvenOdd {
            rect(2.0, 4.0, 20.0, 16.0)
            rect(4.0, 6.0, 16.0, 12.0)
        }
        filled { rect(11.0, 11.0, 7.0, 5.0) }
    }

    val Lock = icon {
        filled { rect(5.0, 11.0, 14.0, 10.0) }
        stroked {
            line(8.0, 11.0, 8.0, 8.0)
            arc(12.0, 8.0, 4.0, 180.0, 180.0)
            line(16.0, 8.0, 16.0, 11.0)
        }
    }

    /** An arrow to the start of the line. Turned round in a right-to-left layout. */
    val Back: List<IconLayer> = icon {
        stroked {
            line(4.0, 12.0, 20.0, 12.0)
            corner(11.0, 5.0, 4.0, 12.0, 11.0, 19.0)
        }
    }

    /** Every icon, for the checks that cover all of them. */
    val All: List<List<IconLayer>> = listOf(
        Play, Pause, Previous, Next, Volume, Muted, Audio, Subtitles, Quality, Speed, FullScreen, ExitFullScreen, More,
        PictureInPicture, Back, Lock, StepBack, StepForward,
    )

    /** The side of the grid every icon is drawn on. */
    const val GRID = 24.0

    /** The width of a stroked outline, in grid units. */
    const val STROKE = 2.0
}

private class IconBuilder {
    val layers = mutableListOf<IconLayer>()

    fun filled(shape: KitePath.Builder.() -> Unit) = add(IconKind.Filled, shape)
    fun filledEvenOdd(shape: KitePath.Builder.() -> Unit) = add(IconKind.FilledEvenOdd, shape)
    fun stroked(shape: KitePath.Builder.() -> Unit) = add(IconKind.Stroked, shape)

    private fun add(kind: IconKind, shape: KitePath.Builder.() -> Unit) {
        layers += IconLayer(kind, KitePath.Builder().apply(shape).build())
    }
}

private fun icon(build: IconBuilder.() -> Unit): List<IconLayer> = IconBuilder().apply(build).layers

private fun KitePath.Builder.polygon(vararg points: Double) {
    moveTo(points[0], points[1])
    for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
    close()
}

private fun KitePath.Builder.rect(x: Double, y: Double, width: Double, height: Double) =
    polygon(x, y, x + width, y, x + width, y + height, x, y + height)

private fun KitePath.Builder.line(x1: Double, y1: Double, x2: Double, y2: Double) {
    moveTo(x1, y1)
    lineTo(x2, y2)
}

/** Two lines that meet at the middle point. */
private fun KitePath.Builder.corner(x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double) {
    moveTo(x1, y1)
    lineTo(x2, y2)
    lineTo(x3, y3)
}

/** A new piece of outline along a circle, in degrees that grow clockwise on screen. */
private fun KitePath.Builder.arc(cx: Double, cy: Double, radius: Double, start: Double, sweep: Double) {
    // The move starts a new subpath, so no line joins the arc to the outline before it.
    val angle = start * PI / 180
    moveTo(cx + radius * cos(angle), cy + radius * sin(angle))
    arc(cx, cy, radius, start, sweep)
}

private fun KitePath.Builder.circle(cx: Double, cy: Double, radius: Double) {
    arc(cx, cy, radius, 0.0, 360.0)
    close()
}

private fun KitePath.Builder.speaker() = polygon(3.0, 9.0, 7.0, 9.0, 12.0, 4.5, 12.0, 19.5, 7.0, 15.0, 3.0, 15.0)
