/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A local libass chain is compared with the pinned asset by recipe, not by archive bytes (#931, #974). */
class AssChainPinTest {

    private val patch = "0001-fontselect.patch  sha256=1a2b"

    /** A chain as the KiteFFmpeg build writes it, with its patch record in `lib/kiteffmpeg`. */
    private fun built(
        archives: Map<String, String> = mapOf("libass.a" to "ass", "libharfbuzz.a" to "hb"),
        headers: Map<String, String> = mapOf("harfbuzz/hb-version.h" to "#define HB_VERSION_STRING \"15.2.0\""),
        patches: List<String>? = listOf(patch),
    ): AssChain.Chain {
        val root = createTempDirectory("ass-chain").toFile()
        val lib = root.resolve("lib").also { it.mkdirs() }
        archives.forEach { (name, bytes) -> lib.resolve(name).writeText(bytes) }
        lib.resolve("libass.la").writeText("a libtool file the zip leaves out")
        headers.forEach { (path, text) -> root.resolve("include/$path").also { it.parentFile.mkdirs() }.writeText(text) }
        patches?.let { lib.resolve("kiteffmpeg").mkdirs(); lib.resolve("kiteffmpeg/libass-patches.txt").writeText("# Source patches\n" + it.joinToString("\n")) }
        return AssChain.Chain("macos-arm64", root)
    }

    /** A packaged asset, whose patch list sits indented in `CHAIN.txt`. */
    private fun packaged(archives: Map<String, String> = mapOf("libass.a" to "other bytes", "libharfbuzz.a" to "other hb")): AssChain.Chain {
        val chain = built(archives = archives, patches = null)
        chain.root.resolve("CHAIN.txt").writeText("ass-chain for macos-arm64\nwith these patches to libass:\n  $patch\n")
        return chain
    }

    @Test
    fun `a rebuild of the same recipe matches though its archive bytes differ`() {
        assertEquals(emptyList(), AssChain.differingRecipe(built(), packaged()))
    }

    @Test
    fun `a header from another version differs`() {
        val old = built(headers = mapOf("harfbuzz/hb-version.h" to "#define HB_VERSION_STRING \"14.5.0\""))
        assertEquals(listOf("include/harfbuzz/hb-version.h"), AssChain.differingRecipe(old, packaged()))
    }

    @Test
    fun `an archive only one side has differs`() {
        val extra = built(archives = mapOf("libass.a" to "ass", "libharfbuzz.a" to "hb", "libharfbuzz-gpu.a" to "gpu"))
        assertEquals(listOf("libharfbuzz-gpu.a"), AssChain.differingRecipe(extra, packaged()))
        assertEquals(listOf("libharfbuzz-gpu.a"), AssChain.differingRecipe(packaged(), extra))
    }

    @Test
    fun `another patch list or none differs`() {
        assertEquals(listOf("the libass patches"), AssChain.differingRecipe(built(patches = listOf("0002-other.patch  sha256=99")), packaged()))
        assertEquals(listOf("the libass patches"), AssChain.differingRecipe(built(patches = null), packaged()))
    }

    @Test
    fun `both records read as the same list`() {
        assertEquals(listOf(patch), AssChain.patchList(built()))
        assertEquals(listOf(patch), AssChain.patchList(packaged()))
        assertNull(AssChain.patchList(built(patches = null)))
    }
}
