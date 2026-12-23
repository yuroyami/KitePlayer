package io.github.yuroyami.kiteplayer.audioviz

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The directory store on real files, through the C library of the platform (#1325). */
class SongMapStoreNativeTest {
    // A letter outside ASCII, which the plain calls of Windows look for in the code page of the system.
    private val base = "build/songmaps-\u00E9-${Random.nextLong().toULong()}"
    private val folder = "$base/a/maps"

    @AfterTest
    fun clean() {
        for (path in SongMapFiles.oldestFirst(folder, "")) SongMapFiles.delete(path)
        // The empty folders are left in the build folder. Each C library removes one in its own way.
    }

    @Test
    fun aMapComesBackFromADirectoryWhoseParentsDidNotExist() = runBlocking {
        val store = SongMapStore.inDirectory(folder)
        assertNull(store.read("9f/1"))
        store.write("9f/1", byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), store.read("9f/1"))
    }

    @Test
    fun aSecondWriteReplacesTheMapAndLeavesNoPartBehind() = runBlocking {
        val store = SongMapStore.inDirectory(folder)
        store.write("9f/1", byteArrayOf(1, 2, 3))
        store.write("9f/1", byteArrayOf(4))
        assertContentEquals(byteArrayOf(4), store.read("9f/1"))
        assertEquals(1, SongMapFiles.oldestFirst(folder, ".songmap").size)
        assertTrue(SongMapFiles.oldestFirst(folder, ".part").isEmpty())
    }

    @Test
    fun aFullDirectoryLosesItsOldestMap() = runBlocking {
        val store = SongMapStore.inDirectory(folder, maximumEntries = 2)
        for (key in listOf("first", "second", "third")) {
            store.write(key, byteArrayOf(1))
            // Longer than the coarsest clock that these file systems stamp a file with.
            platform.posix.usleep(30_000u)
        }
        assertNull(store.read("first"))
        assertContentEquals(byteArrayOf(1), store.read("second"))
        assertContentEquals(byteArrayOf(1), store.read("third"))
    }

    @Test
    fun aRemovedMapIsGone() = runBlocking {
        val store = SongMapStore.inDirectory(folder)
        store.write("9f/1", byteArrayOf(1))
        store.remove("9f/1")
        assertNull(store.read("9f/1"))
    }

    @Test
    fun aScanTakesAtLeastOneWorker() {
        assertTrue(scanWorkerCount() >= 1)
    }
}
