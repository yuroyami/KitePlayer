@file:OptIn(
    kotlin.js.ExperimentalWasmJsInterop::class,
    io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class,
    io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class,
)

package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetters
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.WebRgbaPixels
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The web half against the real module: `kiteass.mjs` is imported from beside the compiled test,
 * the corpus is streamed and rendered whole, and the two must match byte for byte, the same
 * comparison the hosts make. Under node a system font is read through `node:fs`; in a browser,
 * where there is no filesystem and no system font, the corpus is drawn with the authored colour
 * test font, so both runs always have a font and always assert that some picture is visible (#725).
 */
class LibassWebTest {

    private val frame = TypesetFrame(width = 1280, height = 720, videoWidth = 640, videoHeight = 360)

    /**
     * Under node the module sits beside the compiled test, as a resource of this module; under
     * karma the test bundle lives in a temporary directory and the module is served from the
     * root through the proxies in karma.config.d, so the second spelling is tried when the first
     * cannot be fetched.
     */
    private suspend fun loadModule() {
        if (!KiteLibassWeb.isLoaded) {
            runCatching { KiteLibassWeb.load("./kiteass.mjs") }.onFailure { KiteLibassWeb.load("/kiteass.mjs") }
        }
        assertTrue(KiteLibassWeb.isLoaded, "kiteass.mjs did not load")
    }

    /** A sans-serif TrueType file from the host, or null where there is no filesystem. */
    private suspend fun hostFont(): ByteArray? {
        val candidates = listOf(
            "/System/Library/Fonts/Supplemental/Arial.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
            "/usr/share/fonts/dejavu/DejaVuSans.ttf",
        )
        for (path in candidates) {
            val packed = runCatching { webReadFileLatin1(path).await<JsAny?>() }.getOrNull() ?: continue
            val text = packed.toString()
            if (text.isEmpty()) continue
            return ByteArray(text.length) { text[it].code.toByte() }
        }
        return null
    }

    private fun visible(images: List<OverlayImage>): Long {
        var count = 0L
        images.forEach { image ->
            val px = image.bitmap.pixels
            var at = 3
            while (at < px.size) {
                if ((px[at].toInt() and 0xFF) > 32) count++
                at += 4
            }
        }
        return count
    }

    private fun assertSameImages(name: String, at: Long, a: List<OverlayImage>, b: List<OverlayImage>) {
        assertEquals(a.size, b.size, "$name at $at ms: region counts differ")
        a.zip(b).forEachIndexed { index, (x, y) ->
            assertEquals(x.x to x.y, y.x to y.y, "$name at $at ms: region $index sits elsewhere")
            assertTrue(x.bitmap.pixels.contentEquals(y.bitmap.pixels), "$name at $at ms: region $index pixels differ")
        }
    }

    @Test
    fun theModuleRegistersItsProviderByBeingPresent() {
        assertTrue(KiteLibass.PROVIDER_ID in SubtitleTypesetters.installed(), "installed: ${SubtitleTypesetters.installed()}")
    }

    @Test
    fun theWebModuleLoadsAndReportsItsVersion() = runTest {
        loadModule()
        assertTrue(KiteLibass.libraryVersion() >= 0x01700000, "libass ${KiteLibass.libraryVersion().toString(16)}")
        assertTrue(KiteLibass.isAvailable())
    }

    @Test
    fun everyCorpusScriptStreamsToTheBytesItsWholeDocumentRenders() = runTest {
        loadModule()
        // A browser has no host font, and a run with none compared empty pictures (#725).
        val font = hostFont() ?: libassColorTestFont()
        var visibleSomewhere = false
        TypesetCorpus.scripts.forEach { (name, lines) ->
            val document = LibassTypesetter()
            val streamed = LibassTypesetter()
            try {
                document.addFont("HostSans.ttf", font)
                streamed.addFont("HostSans.ttf", font)
                document.openDocument((TypesetCorpus.header + lines.joinToString("\n") + "\n").encodeToByteArray())
                streamed.openTrack(TypesetCorpus.header.encodeToByteArray())
                TypesetCorpus.chunks(lines).forEach { chunk ->
                    streamed.addEvent(chunk.payload.encodeToByteArray(), chunk.startMillis, chunk.durationMillis)
                }
                var lastDocument: List<OverlayImage> = emptyList()
                var lastStreamed: List<OverlayImage> = emptyList()
                listOf(500L, 1_500L, 2_200L, 3_000L, 4_450L, 6_000L).forEach { at ->
                    val a = document.render(at, frame)
                    val b = streamed.render(at, frame)
                    assertEquals(a == null, b == null, "$name at $at ms: one path changed and the other did not")
                    a?.let { lastDocument = it }
                    b?.let { lastStreamed = it }
                    assertSameImages(name, at, lastDocument, lastStreamed)
                    if (visible(lastDocument) > 0) visibleSomewhere = true
                }
            } finally {
                document.close()
                streamed.close()
            }
        }
        assertTrue(visibleSomewhere, "a font was loaded and nothing ever drew a visible pixel")
    }

    /**
     * The web module matches a script's colours to the video as the hosts do (#499): a solid box in
     * 0x3080c0 under no header comes out 0x287dc4 over BT.709 video, the ffmpeg command line's answer
     * that `AssColorMatchingTest` and the C suite `test_ass_color` check too, and as authored with no
     * video colour. Even a vector drawing needs font selection and metrics. The authored fixture
     * supplies those in both Node and a browser, without installing a font or adding a build dependency.
     */
    @Test
    fun theWebModuleMatchesAScriptsColoursToTheVideo() = runTest {
        loadModule()
        val script = """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 640
            PlayResY: 360

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,KiteColorBox,20,&H00C08030,&H00C08030,&H00C08030,&H00C08030,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,{\pos(100,100)\p1}m 0 0 l 100 0 100 100 0 100{\p0}
        """.trimIndent() + "\n"
        fun middle(video: ColorSpaceInfo?): Int = LibassTypesetter().use { typesetter ->
            typesetter.addFont("KiteColorBox.ttf", libassColorTestFont())
            typesetter.openDocument(script.encodeToByteArray())
            val images = assertNotNull(typesetter.render(1_000, frame.copy(videoColor = video)), "the first render answered unchanged")
            val box = assertNotNull(images.maxByOrNull { it.bitmap.width * it.bitmap.height }, "the box drew nothing")
            val at = ((box.bitmap.height / 2) * box.bitmap.width + box.bitmap.width / 2) * 4
            val px = box.bitmap.pixels
            assertEquals(255, px[at + 3].toInt() and 0xFF, "the middle of the box is not opaque")
            ((px[at].toInt() and 0xFF) shl 16) or ((px[at + 1].toInt() and 0xFF) shl 8) or (px[at + 2].toInt() and 0xFF)
        }
        assertEquals("287dc4", middle(ColorSpaceInfo(matrix = ColorMatrix.Bt709)).toString(16).padStart(6, '0'))
        assertEquals("3080c0", middle(null).toString(16).padStart(6, '0'))
    }

    /**
     * A rendered picture keeps its pixels in JavaScript, as a copy of the module's memory, and
     * nothing builds the Kotlin bytes on the way (#898). Read later, they still hold the picture
     * as it was, though the next render reused that memory.
     */
    @Test
    fun aRenderedPictureStaysInJavaScript() = runTest {
        loadModule()
        LibassTypesetter().use { typesetter ->
            typesetter.addFont("HostSans.ttf", hostFont() ?: libassColorTestFont())
            typesetter.openTrack(TypesetCorpus.header.encodeToByteArray())
            TypesetCorpus.chunks(TypesetCorpus.scripts.getValue("moving-sign")).forEach {
                typesetter.addEvent(it.payload.encodeToByteArray(), it.startMillis, it.durationMillis)
            }
            val first = assertNotNull(typesetter.render(2_000, frame), "the first render must answer")
            assertTrue(first.isNotEmpty(), "the sign drew nothing")
            val sources = first.map { image ->
                assertNotNull(image.bitmap.source as? WebRgbaPixels, "a region's pixels left JavaScript")
            }
            assertEquals(listOf(0), sources.map { it.copies }.distinct(), "rendering built the Kotlin pixels")
            assertNotNull(typesetter.render(2_500, frame), "a moving sign half a second later is a changed picture")
            val again = assertNotNull(typesetter.render(2_000, frame), "going back is a changed picture")
            assertSameImages("moving-sign read after later renders", 2_000, first, again)
        }
    }

    @Test
    fun anEnginePendingTheModuleReplaysWhatItWasToldOnceTheModuleLands() = runTest {
        // Whatever the order of the tests, the module is loaded by now; a fresh engine is not
        // pending. The pending path is exercised by the corpus test's first LibassTypesetter when
        // this test class runs first, and by the browser page every time. Here the contract that
        // matters after loading is checked: clear empties, re-feed restores, unchanged is null.
        loadModule()
        val font = hostFont()
        LibassTypesetter().use { typesetter ->
            font?.let { typesetter.addFont("HostSans.ttf", it) }
            typesetter.openTrack(TypesetCorpus.header.encodeToByteArray())
            val chunks = TypesetCorpus.chunks(TypesetCorpus.scripts.getValue("moving-sign"))
            chunks.forEach { typesetter.addEvent(it.payload.encodeToByteArray(), it.startMillis, it.durationMillis) }
            val first = assertNotNull(typesetter.render(2_000, frame), "the first render must answer")
            if (font != null) assertTrue(first.isNotEmpty(), "a font was loaded and the sign drew nothing")
            if (first.isNotEmpty()) {
                typesetter.clearEvents()
                assertEquals(emptyList(), typesetter.render(2_000, frame), "a clear must empty the picture")
                chunks.forEach { typesetter.addEvent(it.payload.encodeToByteArray(), it.startMillis, it.durationMillis) }
                val again = assertNotNull(typesetter.render(2_000, frame), "re-fed events must redraw")
                assertSameImages("moving-sign after clear", 2_000, first, again)
            } else {
                // No font anywhere (a browser): the picture is empty before and after a clear. A clear
                // forces one redraw by design, so the answer is an empty picture or "unchanged", never
                // a region; re-fed events with no font draw nothing new either.
                typesetter.clearEvents()
                val cleared = typesetter.render(2_000, frame)
                assertTrue(cleared == null || cleared.isEmpty(), "a clear with no font drew $cleared")
                chunks.forEach { typesetter.addEvent(it.payload.encodeToByteArray(), it.startMillis, it.durationMillis) }
                val refed = typesetter.render(2_000, frame)
                assertTrue(refed == null || refed.isEmpty(), "re-fed events with no font drew $refed")
            }
            assertNull(typesetter.render(2_000, frame), "the same instant again is not a change")
        }
    }
}

// Node only: the promise rejects in a browser, which the caller treats as "no font here".
@JsFun("(p) => import(/* webpackIgnore: true */ 'node:fs').then(fs => fs.existsSync(p) ? fs.readFileSync(p, 'latin1') : null)")
private external fun webReadFileLatin1(path: String): Promise<JsAny?>
