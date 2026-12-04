/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for [DataClassAllowlist], over disposable ABI dumps. */
class DataClassAllowlistTest {

    private val jvmDump = """
        public final class io/github/yuroyami/kiteplayer/VideoSize {
        	public fun <init> (II)V
        	public final fun component1 ()I
        	public final fun copy (II)Lio/github/yuroyami/kiteplayer/VideoSize;
        }

        public abstract interface class io/github/yuroyami/kiteplayer/PlaybackWarning {
        }

        public final class io/github/yuroyami/kiteplayer/PlaybackWarning${'$'}Reconnecting : io/github/yuroyami/kiteplayer/PlaybackWarning {
        	public final fun component1-UwyO8pc ()J
        }

        public final class io/github/yuroyami/kiteplayer/PlayerSnapshot {
        	public final fun copy (Z)Lio/github/yuroyami/kiteplayer/PlayerSnapshot;
        	public fun equals (Ljava/lang/Object;)Z
        }
    """.trimIndent()

    private val klibDump = """
        final class io.github.yuroyami.kiteplayer.subtitle/CueInsets { // io.github.yuroyami.kiteplayer.subtitle/CueInsets|null[0]
            final fun component1(): kotlin/Float // io.github.yuroyami.kiteplayer.subtitle/CueInsets.component1|component1(){}[0]
        }
    """.trimIndent()

    private val allowed = """
        # sizes
        io.github.yuroyami.kiteplayer.VideoSize
        io.github.yuroyami.kiteplayer.PlaybackWarning.Reconnecting
        io.github.yuroyami.kiteplayer.subtitle.CueInsets
    """.trimIndent()

    @Test
    fun `both dump formats name the classes that destructure`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        assertEquals(
            setOf("io.github.yuroyami.kiteplayer.VideoSize", "io.github.yuroyami.kiteplayer.PlaybackWarning.Reconnecting"),
            DataClassAllowlist.destructuringClasses(jvm),
        )
        assertEquals(setOf("io.github.yuroyami.kiteplayer.subtitle.CueInsets"), DataClassAllowlist.destructuringClasses(klib))
    }

    @Test
    fun `a planted data class fails by name and removing it restores green`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        val list = root.resolve(DataClassAllowlist.FILE_NAME).apply { writeText(allowed) }
        DataClassAllowlist.check(root, listOf(jvm, klib), list) {}

        val clean = jvm.readText()
        jvm.writeText(clean.replace("\tpublic final fun copy (Z)", "\tpublic final fun component1 ()Z\n\tpublic final fun copy (Z)"))
        val failure = assertFailsWith<BuildFailure> { DataClassAllowlist.check(root, listOf(jvm, klib), list) {} }
        assertContains(failure.message.orEmpty(), "io.github.yuroyami.kiteplayer.PlayerSnapshot")
        assertContains(failure.message.orEmpty(), "kiteplayer-core/api/jvm/kiteplayer-core.api")
        assertFalse("VideoSize" in failure.message.orEmpty(), "an allowed class was reported")

        jvm.writeText(clean)
        DataClassAllowlist.check(root, listOf(jvm, klib), list) {}
    }

    @Test
    fun `a data class planted only in the klib dump fails too`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        val list = root.resolve(DataClassAllowlist.FILE_NAME).apply { writeText(allowed) }
        klib.appendText(
            "\nfinal class io.github.yuroyami.kiteplayer/Planted {\n" +
                "    final fun component1(): kotlin/Int // io.github.yuroyami.kiteplayer/Planted.component1|component1(){}[0]\n}\n",
        )
        val failure = assertFailsWith<BuildFailure> { DataClassAllowlist.check(root, listOf(jvm, klib), list) {} }
        assertContains(failure.message.orEmpty(), "io.github.yuroyami.kiteplayer.Planted")
    }

    @Test
    fun `a stale line is reported and does not fail`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        val list = root.resolve(DataClassAllowlist.FILE_NAME).apply { writeText("$allowed\nio.github.yuroyami.kiteplayer.Gone\n") }
        val lines = mutableListOf<String>()
        DataClassAllowlist.check(root, listOf(jvm, klib), list) { lines += it }
        assertTrue(lines.any { "io.github.yuroyami.kiteplayer.Gone" in it }, lines.toString())
    }

    @Test
    fun `a malformed or missing allowlist fails`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        val list = root.resolve(DataClassAllowlist.FILE_NAME)
        assertFailsWith<BuildFailure> { DataClassAllowlist.check(root, listOf(jvm, klib), list) {} }
        list.writeText("io/github/yuroyami/kiteplayer/VideoSize\n")
        assertFailsWith<BuildFailure> { DataClassAllowlist.check(root, listOf(jvm, klib), list) {} }
        list.writeText("$allowed\nio.github.yuroyami.kiteplayer.VideoSize\n")
        assertFailsWith<BuildFailure> { DataClassAllowlist.check(root, listOf(jvm, klib), list) {} }
    }

    @Test
    fun `the dumps of every published module are found`() = withFixture { root ->
        val (jvm, klib) = dumps(root)
        root.resolve("kiteplayer-core/api/android").mkdirs()
        val android = root.resolve("kiteplayer-core/api/android/kiteplayer-core.api").apply { writeText(jvmDump) }
        assertEquals(listOf(android, jvm, klib).sorted(), DataClassAllowlist.dumpsOf(root, listOf("kiteplayer-core")).sorted())
    }

    private fun dumps(root: File): Pair<File, File> {
        val api = root.resolve("kiteplayer-core/api").apply { resolve("jvm").mkdirs() }
        val jvm = api.resolve("jvm/kiteplayer-core.api").apply { writeText(jvmDump) }
        val klib = api.resolve("kiteplayer-core.klib.api").apply { writeText(klibDump) }
        return jvm to klib
    }

    private fun withFixture(block: (File) -> Unit) {
        val root = createTempDirectory("data-class-allowlist").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
