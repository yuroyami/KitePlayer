package io.github.yuroyami.kiteplayer.libass

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The bundled JNI library is written once per build and reused, so a launch adds no folder to the
 * temporary directory (#651). Windows cannot delete a loaded library, so the old loader's folder
 * per launch stayed behind every time.
 */
class BundleExtractionTest {

    private val temp: File = Files.createTempDirectory("bundle-extraction").toFile()

    @AfterTest
    fun clean() {
        temp.deleteRecursively()
    }

    private val bundle = mapOf("libkiteplayer_libass_jni.so" to ByteArray(4096) { it.toByte() })

    @Test
    fun aSecondLaunchReusesTheFirstOnesCopyAndWritesNothing() {
        val first = extractBundle(temp, bundle)
        val library = File(first, "libkiteplayer_libass_jni.so")
        assertContentEquals(bundle.values.single(), library.readBytes())
        val written = library.lastModified()
        library.setLastModified(written - 10_000)

        val second = extractBundle(temp, bundle)
        assertEquals(first, second)
        assertEquals(written - 10_000, library.lastModified(), "the copy was written again")
        assertEquals(1, temp.listFiles()!!.size, "a launch left another folder: ${temp.list()!!.toList()}")
        assertEquals(listOf("libkiteplayer_libass_jni.so"), first.list()!!.toList())
    }

    @Test
    fun anotherBuildGetsItsOwnFolderAndADamagedCopyIsWrittenAgain() {
        val first = extractBundle(temp, bundle)
        val other = extractBundle(temp, mapOf("libkiteplayer_libass_jni.so" to ByteArray(10) { 7 }))
        assertNotEquals(first, other)

        File(first, "libkiteplayer_libass_jni.so").writeBytes(ByteArray(3))
        extractBundle(temp, bundle)
        assertContentEquals(bundle.values.single(), File(first, "libkiteplayer_libass_jni.so").readBytes())
    }

    @Test
    fun theOldLoadersFoldersGoOnceTheyAreAnHourOld() {
        val now = System.currentTimeMillis()
        val stale = File(temp, "${EXTRACT_PREFIX}123456").apply { mkdirs() }
        File(stale, "kiteplayer_libass_jni.dll").writeBytes(ByteArray(8))
        stale.setLastModified(now - 2 * 60 * 60 * 1000L)
        val starting = File(temp, "${EXTRACT_PREFIX}654321").apply { mkdirs() }
        val unrelated = File(temp, "somebody-else").apply { mkdirs() }
        unrelated.setLastModified(now - 2 * 60 * 60 * 1000L)

        extractBundle(temp, bundle, nowMillis = now)
        assertFalse(stale.exists(), "a folder of an earlier launch stayed")
        assertTrue(starting.exists(), "a folder a launch may be about to load from was deleted")
        assertTrue(unrelated.exists(), "a folder of another program was deleted")
    }

    /**
     * On Linux the temporary folder is shared, so another account can plant a link named like an
     * old folder of ours. The cleanup must not follow it into the folder it names (#885).
     */
    @Test
    fun aPlantedLinkIsNotFollowedByTheCleanup() {
        val victim = Files.createTempDirectory("bundle-extraction-victim").toFile()
        try {
            val precious = File(victim, "precious.txt").apply { writeText("keep") }
            val link = File(temp, "${EXTRACT_PREFIX}-planted").toPath()
            Files.createSymbolicLink(link, victim.toPath())
            val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
            Files.setLastModifiedTime(link, java.nio.file.attribute.FileTime.fromMillis(old))
            victim.setLastModified(old)
            extractBundle(temp, bundle)
            assertTrue(precious.exists(), "the cleanup followed a link and deleted what it named")
        } finally {
            victim.deleteRecursively()
        }
    }

    /** A folder of the expected name that is open to others is not trusted (#885). */
    @Test
    fun aFolderOthersCanWriteToIsNotUsed() {
        if ("posix" !in temp.toPath().fileSystem.supportedFileAttributeViews()) return
        val first = extractBundle(temp, bundle)
        Files.setPosixFilePermissions(first.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"))
        val second = extractBundle(temp, bundle)
        assertNotEquals(first, second, "a folder anybody can write to was used")
        assertContentEquals(bundle.values.single(), File(second, "libkiteplayer_libass_jni.so").readBytes())
        second.deleteRecursively()
    }

    /** Loaders that each define KitePlayer's classes of their own, as two plugins of one host do. */
    private fun ownLoader(): URLClassLoader {
        val urls = System.getProperty("java.class.path").split(File.pathSeparator)
            .filter { it.isNotEmpty() }.map { File(it).toURI().toURL() }.toTypedArray()
        return URLClassLoader(urls, ClassLoader.getPlatformClassLoader())
    }

    @Test
    fun twoClassLoadersOfOneJvmBothLoadLibass() {
        val loaders = List(2) { ownLoader() }
        assertEquals(
            listOf<Any?>(true, true),
            loaders.map { loader ->
                val type = loader.loadClass("io.github.yuroyami.kiteplayer.libass.KiteLibass")
                type.getMethod("isAvailable").invoke(type.getField("INSTANCE").get(null))
            },
        )
    }

    @Test
    fun aSharedCopyTheJvmRefusesIsUnpackedOnceMore() {
        val library = bundle.keys.single()
        val asked = ArrayList<String>()
        loadBundle(temp, bundle, library) { path ->
            asked += path
            if (asked.size == 1) throw UnsatisfiedLinkError("already loaded in another classloader")
        }
        assertEquals(2, asked.distinct().size, "the second try must be another copy: $asked")
        assertContentEquals(bundle.values.single(), File(asked[1]).readBytes())

        val failure = assertFailsWith<UnsatisfiedLinkError> {
            loadBundle(temp, bundle, library) { throw UnsatisfiedLinkError("no ${it.length}") }
        }
        assertEquals(1, failure.suppressed.size, "the first refusal was dropped")
    }

    @Test
    fun aTemporaryFolderWithAForeignLetterIsNamedInTheError() {
        val foreign = try {
            File(temp, "\u0141ukasz").also { Files.createDirectory(it.toPath()) }
        } catch (_: java.nio.file.InvalidPathException) {
            return // This JVM runs in a locale that cannot name such a folder at all.
        }
        val failure = assertFailsWith<UnsatisfiedLinkError> {
            loadBundle(foreign, bundle, bundle.keys.single()) { throw UnsatisfiedLinkError("Can't find dependent libraries") }
        }
        assertContains(failure.message.orEmpty(), foreign.path)
        assertContains(failure.message.orEmpty(), "-Djava.io.tmpdir")
        assertContains(failure.message.orEmpty(), "-Dkiteplayer.libass.jni.path")
    }

    @Test
    fun theFolderNameIsAsciiForEveryUserName() {
        val before = System.getProperty("user.name")
        try {
            for (name in listOf("\u0141ukasz", "\u042E\u0440\u0438\u0439")) {
                System.setProperty("user.name", name)
                extractBundle(temp, bundle)
                assertTrue(temp.list()!!.all { file -> file.all { it.code < 128 } }, temp.list()!!.toList().toString())
            }
        } finally {
            System.setProperty("user.name", before)
        }
    }

    @Test
    fun theProviderSaysWhyLibassDidNotLoad() {
        val loader = ownLoader()
        val before = System.getProperty("kiteplayer.libass.jni.path")
        System.setProperty("kiteplayer.libass.jni.path", "libs/libkiteplayer_libass_jni.so")
        try {
            val provider = loader.loadClass("io.github.yuroyami.kiteplayer.libass.LibassTypesetterProvider")
                .getConstructor().newInstance()
            val failure = assertFails { provider.javaClass.getMethod("create").invoke(provider) }
            assertContains(failure.cause?.message.orEmpty(), "absolute path")
            assertTrue(failure.cause?.cause is UnsatisfiedLinkError, "the platform's own error is lost")
        } finally {
            if (before == null) System.clearProperty("kiteplayer.libass.jni.path") else System.setProperty("kiteplayer.libass.jni.path", before)
        }
    }

    @Test
    fun aSystemWithNoLibraryIsRefusedByName() {
        assertEquals("linux-x64", platformDirectoryOf("Linux", "amd64"))
        assertEquals("macos-arm64", platformDirectoryOf("Mac OS X", "aarch64"))
        assertEquals("windows-x64", platformDirectoryOf("Windows 11", "amd64"))
        for ((os, arch) in listOf("Linux" to "riscv64", "FreeBSD" to "amd64")) {
            val message = assertFailsWith<UnsatisfiedLinkError> { platformDirectoryOf(os, arch) }.message.orEmpty()
            assertContains(message, "os.name=$os")
            assertContains(message, "os.arch=$arch")
            assertContains(message, "-Dkiteplayer.libass.jni.path")
        }
    }

    /** The JVM puts the current directory into `java.library.path` on macOS and Windows. */
    @Test
    fun aLibraryOfARelativeFolderIsNotInstalled() {
        val name = "libkite-installed-test.dylib"
        File(temp, name).writeBytes(ByteArray(1))
        val path = listOf(".", "", "relative", temp.absolutePath).joinToString(File.pathSeparator)
        assertEquals(listOf(File(temp, name).absoluteFile), installedLibraries(path, name))
        assertEquals(emptyList(), installedLibraries(".", name))
    }

    /** Any user of Windows can make a junction, a link to a folder that Java does not call a link. */
    @Test
    fun aPlantedJunctionIsNotFollowedByTheCleanup() {
        if ("windows" !in System.getProperty("os.name").lowercase()) return
        val victim = Files.createTempDirectory("bundle-extraction-victim").toFile()
        try {
            val precious = File(victim, "precious.txt").apply { writeText("keep") }
            val link = File(temp, "$EXTRACT_PREFIX-planted")
            assertEquals(0, ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, victim.path).start().waitFor())
            extractBundle(temp, bundle, nowMillis = System.currentTimeMillis() + 2 * 60 * 60 * 1000L)
            assertTrue(precious.exists(), "the cleanup followed a junction")
            val shared = extractBundle(temp, bundle)
            assertTrue(shared.deleteRecursively())
            assertEquals(0, ProcessBuilder("cmd", "/c", "mklink", "/J", shared.path, victim.path).start().waitFor())
            assertNotEquals(shared, extractBundle(temp, bundle), "a junction was taken for the folder of the library")
        } finally {
            victim.deleteRecursively()
        }
    }
}
