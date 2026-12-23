package io.github.yuroyami.kiteplayer.internal

import java.nio.file.Files
import java.util.ServiceLoader
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One module that cannot load stopped every item from opening on the desktop (#1326). */
class ServiceProvidersTest {

    interface Reader

    class GoodReader : Reader

    class BrokenReader : Reader {
        init {
            throw NoClassDefFoundError("a class of another version")
        }
    }

    @Test
    fun aProviderThatCannotLoadLeavesTheOthersInPlace() {
        val folder = Files.createTempDirectory("services")
        val file = folder.resolve("META-INF/services").createDirectories().resolve(Reader::class.java.name)
        file.writeText("com.example.Gone\n${BrokenReader::class.java.name}\n${GoodReader::class.java.name}\n")
        val loader = java.net.URLClassLoader(arrayOf(folder.toUri().toURL()), Reader::class.java.classLoader)
        val said = mutableListOf<Throwable>()
        val found = loadableProviders(ServiceLoader.load(Reader::class.java, loader).iterator()) { said += it }
        assertEquals(listOf(GoodReader::class), found.map { it::class })
        assertEquals(2, said.size, "each broken provider is said: $said")
        folder.toFile().deleteRecursively()
    }

    @Test
    fun aSearchThatFailsForEverEndsWithWhatItFound() {
        var steps = 0
        val endless = object : Iterator<String> {
            override fun hasNext(): Boolean = true
            override fun next(): String = if (steps++ == 0) "first" else throw java.util.ServiceConfigurationError("broken")
        }
        assertEquals(listOf("first"), loadableProviders(endless) {})
        assertTrue(steps < 100)
    }
}
