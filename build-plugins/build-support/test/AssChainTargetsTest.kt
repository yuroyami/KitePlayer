/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Each Apple target of kiteplayer-libass gets a chain folder and the archive format Apple's linker reads. */
class AssChainTargetsTest {

    @Test
    fun everyAppleTargetMergesInTheDarwinFormat() {
        listOf("macos_arm64", "ios_arm64", "ios_simulator_arm64", "ios_x64", "tvos_arm64", "tvos_simulator_arm64")
            .forEach { assertEquals("darwin", AssChain.archiveFormat(it), it) }
        listOf("linux_x64", "linux_arm64", "mingw_x64", "android_arm64")
            .forEach { assertEquals("gnu", AssChain.archiveFormat(it), it) }
    }

    /** The JVM jar carries libass for each desktop host of KiteFFmpeg 0.10.2, Intel Macs included (#1172). */
    @Test
    fun everyDesktopHostHasAChainFolderAndALinker() {
        val hosts = setOf("macos-arm64", "macos-x64", "linux-x64", "linux-arm64", "windows-x64")
        assertEquals(hosts, LibassAdapters.CHAIN_DIR_FOR_HOST.keys)
        assertEquals(hosts, LibassAdapters.KONAN_TARGET_FOR_HOST.keys)
        val pinFile = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { File(it, "kiteplayer-libass/ass-chain.sha256") }.first { it.isFile }
        val pins = AssChain.readPins(pinFile)
        LibassAdapters.CHAIN_DIR_FOR_HOST.values.forEach { assertTrue(it in pins, "ass-chain.sha256 has no line for $it") }
    }

    @Test
    fun theTvosTargetsHaveTheirChainFolders() {
        assertEquals("tvos-arm64", AssChain.NATIVE_CHAIN_DIRS["tvos_arm64"])
        assertEquals("tvos-simulator-arm64", AssChain.NATIVE_CHAIN_DIRS["tvos_simulator_arm64"])
    }
}
