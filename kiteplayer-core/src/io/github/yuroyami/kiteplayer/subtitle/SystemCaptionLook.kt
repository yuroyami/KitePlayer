@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/**
 * The caption look the viewer chose in the system's settings, as the module that reads those hands
 * it to the player (#1303).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class SystemCaptionLook(
    /** What replaces the author's style, or null for nothing. */
    public val style: SubtitleStyleOverride?,
    /** The factor on the size of the text. */
    public val scale: Float,
    /** What shows only where the author states nothing, or null (#1216). */
    public val underAuthor: SubtitleStyleOverride? = null,
)
