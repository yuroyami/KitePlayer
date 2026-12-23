@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.coroutines.await
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The browser half of picture in picture, driven against fake pages, fake windows and a fake
 * video, so it runs in node and in a browser alike.
 *
 * What a fake cannot prove is left to a real browser: that the browser grants the window inside a
 * click, that a moved canvas keeps drawing, and that a captured canvas plays in the video window.
 */
class WebPictureInPictureTest {

    private data class Viewport(val width: Int, val height: Int, val scale: Float)

    private val viewports = mutableListOf<Viewport>()
    private var plays = 0
    private var pauses = 0
    private val playRequested = MutableStateFlow(true)
    private val seeks = MutableSharedFlow<Unit>()

    private fun build(world: JsAny, documentPictureInPicture: JsAny?): KitePlayerPictureInPicture? =
        webPictureInPictureOrNull(
            documentPictureInPicture = documentPictureInPicture,
            canvas = canvasOf(world),
            setViewport = { width, height, scale -> viewports += Viewport(width, height, scale) },
            play = { plays++ },
            pause = { pauses++ },
            playRequested = playRequested,
            seeks = seeks,
        )

    private fun documentWindow(world: JsAny): KitePlayerPictureInPicture =
        assertNotNull(build(world, documentPictureInPictureOf(world)))

    /** Lets the fake browser's promises settle, the way a real window arrives after the click. */
    private suspend fun settle() {
        nextTask().await<JsAny?>()
    }

    @Test
    fun theDocumentWindowIsChosenFirst() {
        val world = fakeWorld(videoElementAllowed = true)
        assertEquals(WebPictureInPictureMode.DocumentWindow, documentWindow(world).mode)
    }

    @Test
    fun startAsksForTheWindowAtOnceAtTheCanvasSize() {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        // Nothing may be awaited before the request, or a browser no longer counts the click.
        assertEquals(1, requestCount(world), "start must ask before it returns")
        assertEquals(640, requestedWidth(world))
        assertEquals(360, requestedHeight(world))
        assertFalse(pip.isActive, "the window has not arrived yet")
        pip.start()
        assertEquals(1, requestCount(world), "a second start while waiting must not ask again")
    }

    @Test
    fun theCanvasMovesIntoTheWindowBehindAPlaceholder() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()

        assertTrue(pip.isActive)
        assertTrue(pip.active.value)
        assertTrue(canvasIsInWindow(world), "the canvas itself moves into the window")
        assertEquals(-1, indexInPage(world, "canvas"))
        assertEquals(1, indexInPage(world, "placeholder"), "the placeholder takes the canvas's place")
        assertEquals("display:block;width:640px;height:360px", placeholderStyle(world))
        assertEquals("display:block;width:100vw;height:100vh", canvasStyle(world), "the canvas fills the window")
        assertEquals(listOf(Viewport(640, 360, 2f)), viewports, "the renderer is sized for the window")
    }

    @Test
    fun aResizeOfTheWindowReachesTheRenderer() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()
        resizeWindow(world, 800, 450)
        assertEquals(Viewport(800, 450, 2f), viewports.last())
        assertTrue(pip.isActive)
    }

    @Test
    fun closingTheWindowPutsTheCanvasBackAtItsOldSize() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()

        viewerClosesWindow(world)

        assertFalse(pip.isActive)
        assertEquals(1, indexInPage(world, "canvas"), "the canvas is back where it was")
        assertEquals(-1, indexInPage(world, "placeholder"), "and the placeholder is gone")
        assertEquals(3, pageChildCount(world))
        assertEquals("border: 1px solid red", canvasStyle(world), "the page's own style comes back")
        assertEquals(Viewport(1280, 720, 1f), viewports.last(), "the renderer is sized for the page again")
    }

    @Test
    fun stopPutsTheCanvasBackAndClosesTheWindow() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()

        pip.stop()

        assertFalse(pip.isActive)
        assertTrue(windowClosed(world))
        assertEquals(1, indexInPage(world, "canvas"))
        assertEquals(-1, indexInPage(world, "placeholder"))
        // The closed window's own pagehide arrives afterwards and must change nothing.
        viewerClosesWindow(world)
        assertEquals(listOf(Viewport(640, 360, 2f), Viewport(1280, 720, 1f)), viewports)
    }

    @Test
    fun stopBeforeTheWindowArrivesClosesItUnused() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        pip.stop()
        settle()

        assertTrue(windowClosed(world), "a window that arrives after stop is closed at once")
        assertFalse(pip.isActive)
        assertEquals(1, indexInPage(world, "canvas"), "the canvas never left the page")
        assertEquals(-1, indexInPage(world, "placeholder"))
        assertTrue(viewports.isEmpty(), "the renderer was never resized: $viewports")
    }

    /** The last call wins, so a start after a stop keeps the window the browser still opens (#1449). */
    @Test
    fun aStartAfterAStopKeepsTheWindowThatIsStillOpening() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        pip.stop()
        pip.start()
        settle()

        assertEquals(1, requestCount(world))
        assertTrue(pip.isActive, "the window closed although the last call asked for it")
        assertTrue(canvasIsInWindow(world))
    }

    @Test
    fun aRefusedWindowLeavesThePageAloneAndCanBeAskedAgain() = runTest {
        val world = fakeWorld(refuseWindows = true)
        val pip = documentWindow(world)
        pip.start()
        settle()
        assertFalse(pip.isActive)
        assertEquals(1, indexInPage(world, "canvas"))
        pip.start()
        assertEquals(2, requestCount(world), "a refusal must not block the next click")
    }

    @Test
    fun theWindowCanOpenAgainAfterItClosed() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()
        viewerClosesWindow(world)
        pip.start()
        settle()
        assertTrue(pip.isActive)
        assertTrue(canvasIsInWindow(world))
        // The first window's late events belong to a window that is gone.
        fireOnFirstWindow(world, "pagehide")
        assertTrue(pip.isActive, "an event from the old window must not close the new one")
    }

    @Test
    fun closeStopsAndRefusesEveryLaterStart() = runTest {
        val world = fakeWorld()
        val pip = documentWindow(world)
        pip.start()
        settle()
        pip.close()
        assertFalse(pip.isActive)
        assertNull(pip.mode)
        assertFalse(pip.isPossible)
        assertEquals(1, indexInPage(world, "canvas"))
        pip.start()
        assertEquals(1, requestCount(world))
    }

    @Test
    fun withoutTheDocumentWindowTheVideoIsPreparedWhenBuilt() = runTest {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        assertEquals(WebPictureInPictureMode.VideoElement, pip.mode)
        assertTrue(videoIsMuted(world), "the capture must never play sound")
        assertTrue(videoPlaysTheCapture(world), "the video shows a capture of the canvas")
        assertEquals(1, videoPlayCalls(world), "it plays before any click, so start has nothing to wait for")
        settle()
        assertEquals(0, plays, "the video's own start is not the viewer's")
        assertEquals(0, pauses, "nor its pause")
    }

    /** While no window shows, the capture is idle: rate 0, one frame asked for, and the video paused (#944). */
    @Test
    fun whileIdleTheCaptureRunsAtRateZeroAndTheVideoIsPaused() = runTest {
        val world = fakeWorld(videoElementAllowed = true)
        assertNotNull(build(world, documentPictureInPicture = null))
        settle()
        assertEquals(0, captureRate(world, 0), "a live capture costs about 8 CPU seconds a minute")
        assertEquals(1, idleFrameRequests(world), "one frame, so a click finds the video ready")
        assertTrue(videoPaused(world), "the video waits paused for the click")
    }

    /** Inside the click, a live track replaces the idle one in the same stream before the request (#944). */
    @Test
    fun startSwapsALiveTrackIntoTheSameStreamBeforeItAsks() = runTest {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        settle()
        clearLog(world)
        pip.start()
        assertEquals("addTrack,removeTrack,play,request", callLog(world), "all inside start, the request last")
        assertEquals(2, captureCount(world))
        assertEquals(-1, captureRate(world, 1), "the window shows a live capture")
        assertEquals("1", tracksShown(world), "only the live track is in the stream")
        assertTrue(sameSource(world), "the video's source never changes")
        browserOpensVideoWindow(world)
        assertTrue(pip.isActive)
        assertFalse(trackStopped(world, 0), "the idle track waits for the next time")
    }

    /** Leaving the window puts the idle track back, stops the live one and pauses (#944). */
    @Test
    fun leavingTheWindowSwapsTheIdleTrackBack() = runTest {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        settle()
        pip.start()
        browserOpensVideoWindow(world)
        pip.stop()
        assertFalse(pip.isActive)
        assertEquals("0", tracksShown(world), "the idle track is back")
        assertTrue(trackStopped(world, 1), "the live capture stops")
        assertTrue(videoPaused(world))
        assertTrue(sameSource(world))
        assertEquals(0, pauses, "that pause is not the viewer's")

        pip.start()
        assertEquals(3, captureCount(world), "the next window gets a new live capture")
        assertEquals("2", tracksShown(world))
    }

    /** A refused window puts the idle track back, so no live capture is left running (#944). */
    @Test
    fun aRefusedVideoWindowSwapsTheIdleTrackBack() = runTest {
        val world = fakeWorld(videoElementAllowed = true, refuseWindows = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        settle()
        pip.start()
        settle()
        assertEquals("0", tracksShown(world))
        assertTrue(trackStopped(world, 1))
        assertTrue(videoPaused(world))
    }

    @Test
    fun theVideoPathAsksForTheWindowSynchronouslyInsideStart() {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        assertEquals(1, videoWindowRequests(world), "start must ask before it returns")
    }

    @Test
    fun theVideoWindowsButtonsPlayAndPauseThePlayer() {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        browserOpensVideoWindow(world)
        assertTrue(pip.isActive)

        fireOnVideo(world, "pause")
        fireOnVideo(world, "play")
        assertEquals(1, pauses)
        assertEquals(1, plays)

        pip.stop()
        assertFalse(pip.isActive, "leaving the window clears the state")
        fireOnVideo(world, "pause")
        assertEquals(1, pauses, "outside the window the video's pauses are not the viewer's")
    }

    /** A paused element shows no new picture, so the window plays on with the player (#1448). */
    @Test
    fun theVideoWindowFollowsAPlayAndAPauseOfThePage() {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        browserOpensVideoWindow(world)
        // The viewer pauses in the window, and the player answers.
        viewerPausesVideo(world)
        playRequested.value = false
        assertEquals(1, pauses)
        val playCalls = videoPlayCalls(world)

        playRequested.value = true
        assertEquals(playCalls + 1, videoPlayCalls(world), "the element must play again")
        assertFalse(videoPaused(world))
        assertEquals(0, plays, "the element's own play went back to the player")

        playRequested.value = false
        assertTrue(videoPaused(world), "the window still shows a pause button")
        assertEquals(1, pauses, "the element's own pause went back to the player")

        // The buttons still work after that.
        viewerPlaysVideo(world)
        assertEquals(1, plays)
        pip.close()
    }

    @Test
    fun aWindowOpenedWhileThePlayerIsPausedIsPausedToo() {
        playRequested.value = false
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        browserOpensVideoWindow(world)
        assertTrue(videoPaused(world))
        assertEquals(0, pauses)
        pip.close()
    }

    @Test
    fun aSeekWhilePausedPlaysTheElementForOnePicture() = runTest {
        playRequested.value = false
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        browserOpensVideoWindow(world)
        assertTrue(videoPaused(world))

        seeks.emit(Unit)
        assertFalse(videoPaused(world), "the window keeps the picture from before the seek")
        videoShowsAPicture(world)
        assertTrue(videoPaused(world))
        assertEquals(0, plays + pauses, "none of it is the viewer's")
        pip.close()
    }

    @Test
    fun closingTheVideoPathReleasesTheCapture() {
        val world = fakeWorld(videoElementAllowed = true)
        val pip = assertNotNull(build(world, documentPictureInPicture = null))
        pip.start()
        browserOpensVideoWindow(world)
        pip.close()
        assertEquals(2, captureCount(world))
        assertTrue(captureStopped(world), "the idle and the live track both stop")
        assertNull(pip.mode)
        pip.start()
        assertEquals(1, videoWindowRequests(world), "no request after close")
    }

    @Test
    fun withNeitherFeatureThereIsNoPictureInPicture() {
        assertNull(build(fakeWorld(videoElementAllowed = false), documentPictureInPicture = null))
    }

    @Test
    fun aCanvasOutsideAPageHasNoPictureInPicture() {
        val world = fakeWorld()
        assertNull(
            webPictureInPictureOrNull(
                documentPictureInPicture = documentPictureInPictureOf(world),
                canvas = offscreenCanvas(),
                setViewport = { _, _, _ -> },
                play = {},
                pause = {},
            ),
        )
    }
}

/**
 * A page with one canvas between two paragraphs, a fake `documentPictureInPicture` that opens fake
 * windows, and a document that can make a fake video element.
 */
@JsFun(
    """(videoElementAllowed, refuseWindows) => {
      const log = [];
      const element = (doc, tag) => {
        const el = { tagName: tag, ownerDocument: doc, parentNode: null, children: [], style: { cssText: '' },
          className: '', listeners: {}, offsetWidth: 0, offsetHeight: 0 };
        const detach = (child) => { if (child.parentNode) child.parentNode.removeChild(child); };
        el.removeChild = (child) => {
          const i = el.children.indexOf(child);
          if (i >= 0) el.children.splice(i, 1);
          child.parentNode = null;
          return child;
        };
        el.append = (child) => { detach(child); el.children.push(child); child.parentNode = el; };
        el.insertBefore = (child, before) => {
          detach(child);
          const i = el.children.indexOf(before);
          el.children.splice(i < 0 ? el.children.length : i, 0, child);
          child.parentNode = el;
          return child;
        };
        el.replaceChild = (child, old) => {
          detach(child);
          const i = el.children.indexOf(old);
          el.children[i] = child;
          child.parentNode = el;
          old.parentNode = null;
          return old;
        };
        el.addEventListener = (type, f) => { (el.listeners[type] = el.listeners[type] || []).push(f); };
        el.fire = (type) => { (el.listeners[type] || []).slice().forEach((f) => f({ type: type })); };
        if (tag === 'video') {
          el.paused = true; el.readyState = 0; el.playCalls = 0; el.windowRequests = 0;
          el.play = () => { log.push('play'); el.playCalls++; el.paused = false; el.fire('play'); return Promise.resolve(); };
          el.pause = () => { el.paused = true; el.fire('pause'); };
          el.requestVideoFrameCallback = (f) => { el.onPicture = f; };
          el.requestPictureInPicture = () => {
            log.push('request');
            el.windowRequests++;
            return refuseWindows ? Promise.reject(new Error('refused')) : Promise.resolve({});
          };
        }
        return el;
      };
      const doc = { pictureInPictureEnabled: videoElementAllowed, pictureInPictureElement: null, defaultView: null, created: [] };
      doc.createElement = (tag) => { const el = element(doc, tag); doc.created.push(el); return el; };
      doc.exitPictureInPicture = () => {
        const v = doc.pictureInPictureElement;
        doc.pictureInPictureElement = null;
        if (v) v.fire('leavepictureinpicture');
        return Promise.resolve();
      };
      const page = element(doc, 'div');
      const canvas = element(doc, 'canvas');
      canvas.width = 1280; canvas.height = 720; canvas.offsetWidth = 640; canvas.offsetHeight = 360;
      canvas.style.cssText = 'border: 1px solid red';
      // Each capture records its rate and holds one track; a stream adds and removes tracks in place.
      const captures = [];
      canvas.captureStream = (rate) => {
        const track = { kind: 'video', stopped: false, frameRequests: 0, stop() { this.stopped = true; },
          requestFrame() { this.frameRequests++; } };
        const stream = { tracks: [track] };
        stream.getTracks = () => stream.tracks.slice();
        stream.getVideoTracks = () => stream.tracks.slice();
        stream.addTrack = (t) => { log.push('addTrack'); if (!stream.tracks.includes(t)) stream.tracks.push(t); };
        stream.removeTrack = (t) => { log.push('removeTrack'); stream.tracks = stream.tracks.filter((x) => x !== t); };
        captures.push({ rate: rate, stream: stream, track: track });
        return stream;
      };
      page.append(element(doc, 'p'));
      page.append(canvas);
      page.append(element(doc, 'p'));
      const dpip = { requests: [], windows: [] };
      dpip.requestWindow = (options) => {
        dpip.requests.push(options);
        if (refuseWindows) return Promise.reject(new Error('refused'));
        const pipDoc = {};
        pipDoc.createElement = (tag) => element(pipDoc, tag);
        pipDoc.body = element(pipDoc, 'body');
        const win = { document: pipDoc, innerWidth: options.width || 300, innerHeight: options.height || 150,
          devicePixelRatio: 2, closed: false, listeners: {} };
        win.addEventListener = (type, f) => { (win.listeners[type] = win.listeners[type] || []).push(f); };
        win.fire = (type) => { (win.listeners[type] || []).slice().forEach((f) => f({ type: type })); };
        win.close = () => { if (win.closed) return; win.closed = true; win.fire('pagehide'); };
        dpip.windows.push(win);
        return Promise.resolve(win);
      };
      return { doc: doc, page: page, canvas: canvas, dpip: dpip, captures: captures, log: log };
    }""",
)
private external fun fakeWorldOf(videoElementAllowed: Boolean, refuseWindows: Boolean): JsAny

private fun fakeWorld(videoElementAllowed: Boolean = false, refuseWindows: Boolean = false): JsAny =
    fakeWorldOf(videoElementAllowed, refuseWindows)

@JsFun("(w) => w.canvas")
private external fun canvasOf(world: JsAny): JsAny

@JsFun("(w) => w.dpip")
private external fun documentPictureInPictureOf(world: JsAny): JsAny

@JsFun("() => ({ width: 640, height: 360, getContext: () => null })")
private external fun offscreenCanvas(): JsAny

@JsFun("() => new Promise((resolve) => setTimeout(() => resolve(null), 0))")
private external fun nextTask(): Promise<JsAny?>

@JsFun("(w) => w.dpip.requests.length")
private external fun requestCount(world: JsAny): Int

@JsFun("(w) => w.dpip.requests[0].width")
private external fun requestedWidth(world: JsAny): Int

@JsFun("(w) => w.dpip.requests[0].height")
private external fun requestedHeight(world: JsAny): Int

@JsFun("(w) => { const last = w.dpip.windows[w.dpip.windows.length - 1]; return !!last && w.canvas.parentNode === last.document.body; }")
private external fun canvasIsInWindow(world: JsAny): Boolean

/** Where the canvas, or the placeholder, sits among the page's children, or -1 when it is not there. */
@JsFun(
    """(w, which) => w.page.children.findIndex((c) =>
      which === 'canvas' ? c === w.canvas : c.className === 'kiteplayer-pip-placeholder')""",
)
private external fun indexInPage(world: JsAny, which: String): Int

@JsFun("(w) => w.page.children.length")
private external fun pageChildCount(world: JsAny): Int

@JsFun("(w) => { const p = w.page.children.find((c) => c.className === 'kiteplayer-pip-placeholder'); return p ? p.style.cssText : ''; }")
private external fun placeholderStyle(world: JsAny): String

@JsFun("(w) => w.canvas.style.cssText")
private external fun canvasStyle(world: JsAny): String

@JsFun(
    """(w, width, height) => {
      const last = w.dpip.windows[w.dpip.windows.length - 1];
      last.innerWidth = width; last.innerHeight = height; last.fire('resize');
    }""",
)
private external fun resizeWindow(world: JsAny, width: Int, height: Int)

/** What a browser does when the viewer closes the window: the window's page hides. */
@JsFun("(w) => { const last = w.dpip.windows[w.dpip.windows.length - 1]; last.closed = true; last.fire('pagehide'); }")
private external fun viewerClosesWindow(world: JsAny)

@JsFun("(w, type) => { w.dpip.windows[0].fire(type); }")
private external fun fireOnFirstWindow(world: JsAny, type: String)

@JsFun("(w) => { const last = w.dpip.windows[w.dpip.windows.length - 1]; return !!last && last.closed; }")
private external fun windowClosed(world: JsAny): Boolean

@JsFun("(w) => { const v = w.doc.created.find((e) => e.tagName === 'video'); return !!v && v.muted === true; }")
private external fun videoIsMuted(world: JsAny): Boolean

@JsFun("(w) => { const v = w.doc.created.find((e) => e.tagName === 'video'); return !!v && !!v.srcObject && v.srcObject.getTracks()[0] === w.captures[0].track; }")
private external fun videoPlaysTheCapture(world: JsAny): Boolean

/** The rate of capture [index], or -1 for a capture made with no rate, which is a live one. */
@JsFun("(w, index) => { const r = w.captures[index].rate; return r === undefined ? -1 : r; }")
private external fun captureRate(world: JsAny, index: Int): Int

@JsFun("(w) => w.captures.length")
private external fun captureCount(world: JsAny): Int

@JsFun("(w) => w.captures[0].track.frameRequests")
private external fun idleFrameRequests(world: JsAny): Int

@JsFun("(w) => w.doc.created.find((e) => e.tagName === 'video').paused")
private external fun videoPaused(world: JsAny): Boolean

/** Which captures' tracks the video's stream holds now, by index, such as "1". */
@JsFun(
    """(w) => { const v = w.doc.created.find((e) => e.tagName === 'video');
      return v.srcObject.getTracks().map((t) => w.captures.findIndex((c) => c.track === t)).join(','); }""",
)
private external fun tracksShown(world: JsAny): String

/** True while the video's source is still the stream of the first capture. */
@JsFun("(w) => w.doc.created.find((e) => e.tagName === 'video').srcObject === w.captures[0].stream")
private external fun sameSource(world: JsAny): Boolean

@JsFun("(w, index) => w.captures[index].track.stopped === true")
private external fun trackStopped(world: JsAny, index: Int): Boolean

@JsFun("(w) => w.log.join(',')")
private external fun callLog(world: JsAny): String

@JsFun("(w) => { w.log.length = 0; }")
private external fun clearLog(world: JsAny)

@JsFun("(w) => w.doc.created.find((e) => e.tagName === 'video').playCalls")
private external fun videoPlayCalls(world: JsAny): Int

@JsFun("(w) => { const v = w.doc.created.find((e) => e.tagName === 'video'); return v ? v.windowRequests : 0; }")
private external fun videoWindowRequests(world: JsAny): Int

/** What a browser does once it has opened the video's window. */
@JsFun("(w) => { const v = w.doc.created.find((e) => e.tagName === 'video'); w.doc.pictureInPictureElement = v; v.fire('enterpictureinpicture'); }")
private external fun browserOpensVideoWindow(world: JsAny)

@JsFun("(w, type) => { w.doc.created.find((e) => e.tagName === 'video').fire(type); }")
private external fun fireOnVideo(world: JsAny, type: String)

@JsFun("(w) => w.captures.every((c) => c.track.stopped === true)")
private external fun captureStopped(world: JsAny): Boolean

@JsFun("(w) => { w.doc.created.find((e) => e.tagName === 'video').pause(); }")
private external fun viewerPausesVideo(world: JsAny)

@JsFun("(w) => { w.doc.created.find((e) => e.tagName === 'video').play(); }")
private external fun viewerPlaysVideo(world: JsAny)

@JsFun("(w) => { w.doc.created.find((e) => e.tagName === 'video').onPicture(); }")
private external fun videoShowsAPicture(world: JsAny)
