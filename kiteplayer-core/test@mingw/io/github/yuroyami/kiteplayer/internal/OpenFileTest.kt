@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.wcstr
import platform.posix._wfopen
import platform.posix._wmkdir
import platform.posix._wremove
import platform.posix._wrmdir
import platform.posix.fclose
import platform.posix.fputs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class OpenFileTest {

    /** A folder with letters outside ASCII, which the C library looked for in the system's code page (#1307). */
    @Test
    fun aSubtitleInAFolderWithForeignLettersIsRead() {
        val folder = "videos-\u00E9\u4E2D"
        val path = "$folder/show.srt"
        _wmkdir(folder.wcstr)
        try {
            val file = checkNotNull(_wfopen(path.wcstr, "wb".wcstr))
            fputs("words", file)
            fclose(file)
            assertEquals("words", assertIs<ExternalFile.Read>(readExternalFile(path)).bytes.decodeToString())
        } finally {
            _wremove(path.wcstr)
            _wrmdir(folder.wcstr)
        }
    }
}
