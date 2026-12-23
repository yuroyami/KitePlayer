@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFRelease
import platform.MediaAccessibility.MACaptionAppearanceCopyProfileIDs
import platform.MediaAccessibility.MACaptionAppearanceExecuteBlockForProfileID
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym
import kotlin.test.Test
import kotlin.test.assertTrue

class MacCaptionStyleTest {

    /** Reads each caption style of the system without changing the setting, and finds what the four built-in ones say (#1216). */
    @Test
    fun theBuiltInCaptionStylesComeThrough() {
        val framework = dlopen("/System/Library/Frameworks/MediaAccessibility.framework/MediaAccessibility", RTLD_LAZY)
        // The call came with macOS 26.
        if (dlsym(framework, "MACaptionAppearanceExecuteBlockForProfileID") == null) return
        val looks = ArrayList<SystemCaptionLook>()
        val profiles = checkNotNull(MACaptionAppearanceCopyProfileIDs())
        for (index in 0 until CFArrayGetCount(profiles).toInt()) {
            MACaptionAppearanceExecuteBlockForProfileID(CFArrayGetValueAtIndex(profiles, index.toLong())?.reinterpret()) {
                looks += AppleCaptionAppearance.look()
            }
        }
        CFRelease(profiles)
        val seen = looks.joinToString { "${it.scale} ${it.style} under ${it.underAuthor}" }
        val opaqueBlack = 0xFF000000.toInt()
        assertTrue(looks.any { it.underAuthor?.backgroundColor == opaqueBlack }, "no box of Classic: $seen")
        assertTrue(looks.any { it.underAuthor?.outlineColor == opaqueBlack && it.scale == 1.5f }, "no edge and size of Outline Text: $seen")
        assertTrue(looks.count { it.scale == 1.5f } >= 2, "no size of Large Text: $seen")
    }
}
