package io.github.yuroyami.kiteplayer.output

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleFacesTest {

    @Test
    fun aFontIsFoundByTheFamilyInItsFile() {
        val faces = SubtitleFaces(listOf(boxFont("Brand Sans"), boxFont("Brand Sans", bold = true))) { font, _ -> font }
        assertEquals(false, faces.find("brand sans", bold = false, italic = false)?.face?.bold)
        assertEquals(true, faces.find("Brand Sans", bold = true, italic = false)?.face?.bold)
        assertNull(faces.find("Brand", bold = false, italic = false))
        assertNull(faces.find(null, bold = false, italic = false))
    }

    @Test
    fun aDamagedFontHasNoFamily() {
        val whole = boxFont("Brand").data
        assertNull(readFontFace(byteArrayOf(1, 2, 3)))
        for (length in whole.indices) readFontFace(whole.copyOf(length))
        for (at in whole.indices) readFontFace(whole.copyOf().also { it[at] = -1 })
    }
}
