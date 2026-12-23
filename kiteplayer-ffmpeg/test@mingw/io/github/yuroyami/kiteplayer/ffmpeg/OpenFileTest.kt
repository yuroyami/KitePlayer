@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.wcstr
import platform.posix._wfopen
import platform.posix._wmkdir
import platform.posix._wremove
import platform.posix._wrmdir
import platform.posix.fclose
import kotlin.test.Test
import kotlin.test.assertNotNull

class OpenFileTest {

    /** A recording into a folder with letters outside ASCII is created at that very path (#1307). */
    @Test
    fun aRecordingInAFolderWithForeignLettersIsCreated() {
        val folder = "videos-\u00E9\u4E2D"
        val path = "$folder/show.mkv"
        _wmkdir(folder.wcstr)
        try {
            createEmptyFile(path)
            fclose(assertNotNull(_wfopen(path.wcstr, "rb".wcstr), "the file is not where the path says"))
        } finally {
            _wremove(path.wcstr)
            _wrmdir(folder.wcstr)
        }
    }
}
