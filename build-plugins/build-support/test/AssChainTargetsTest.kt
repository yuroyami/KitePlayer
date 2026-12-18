/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import kotlin.test.Test
import kotlin.test.assertEquals

/** Each Apple target of kiteplayer-libass gets a chain folder and the archive format Apple's linker reads. */
class AssChainTargetsTest {

    @Test
    fun everyAppleTargetMergesInTheDarwinFormat() {
        listOf("macos_arm64", "ios_arm64", "ios_simulator_arm64", "ios_x64", "tvos_arm64", "tvos_simulator_arm64")
            .forEach { assertEquals("darwin", AssChain.archiveFormat(it), it) }
        listOf("linux_x64", "linux_arm64", "mingw_x64", "android_arm64")
            .forEach { assertEquals("gnu", AssChain.archiveFormat(it), it) }
    }

    @Test
    fun theTvosTargetsHaveTheirChainFolders() {
        assertEquals("tvos-arm64", AssChain.NATIVE_CHAIN_DIRS["tvos_arm64"])
        assertEquals("tvos-simulator-arm64", AssChain.NATIVE_CHAIN_DIRS["tvos_simulator_arm64"])
    }
}
